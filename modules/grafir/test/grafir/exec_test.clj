(ns grafir.exec-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.exec :as exec]
    [grafir.schema.core :as schema]))


(set! *warn-on-reflection* true)


(deftest batching-and-query-execution-test
  (let [batch-calls (atom [])
        s (schema/compile-schema
            {:auth-mode :permissive
             :types {:Post {:kind :object
                            :fields {:id {:type [:non-null :ID]}
                                     :title {:type [:non-null :String]}}}
                     :User {:kind :object
                            :fields {:id {:type [:non-null :ID]}
                                     :name {:type [:non-null :String]}
                                     :email {:type :String
                                             :auth [:or [:role :admin] [:self :id]]
                                             :on-deny :mask}
                                     :ssn {:type [:non-null :String]
                                           :auth [:role :admin]
                                           :on-deny :error}
                                     :posts {:type [:list :Post]
                                             :batch-resolve (fn [_ _ parents]
                                                              (swap! batch-calls conj (mapv :id parents))
                                                              (into {}
                                                                    (map (fn [p]
                                                                           [p [{:id (str (:id p) "-p1")
                                                                                :title (str "Post of " (:name p))}]]))
                                                                    parents))}}}
                     :Query {:fields {:users {:type [:list :User]
                                              :resolve (fn [_ _ _]
                                                         [{:id "1" :name "Alice" :email "a@x.com" :ssn "111"}
                                                          {:id "2" :name "Bob" :email "b@x.com" :ssn "222"}
                                                          {:id "3" :name "Carol" :email "c@x.com" :ssn "333"}])}}}}})]

    (testing "per-level batching calls batch-resolve ONCE for all sibling parents"
      (reset! batch-calls [])
      (let [res (exec/execute s "{ users { id name posts { id title } } }" {:ctx {:user-id "1"}})]
        (is (= 1 (count @batch-calls)))
        (is (= [["1" "2" "3"]] @batch-calls))
        (is (nil? (:errors res)))
        (is (= 3 (count (get-in res [:data :users]))))
        (is (= "Post of Alice" (get-in res [:data :users 0 :posts 0 :title])))))

    (testing "dynamic :auth :mask silently nulls without error and prunes :requires"
      (let [res (exec/execute s "{ users { name email } }" {:ctx {:user-id "2"}})]
        (is (nil? (:errors res)))
        ;; :id was injected as :requires for [:self :id], must NOT appear in shaped data
        (is (= [{:name "Alice" :email nil}
                {:name "Bob" :email "b@x.com"}
                {:name "Carol" :email nil}]
               (get-in res [:data :users])))))

    (testing "Non-Null denial bubbles up to nearest nullable ancestor with exact path"
      (let [res (exec/execute s "{ users { id ssn } }" {:ctx {:user-id "1"}})]
        ;; Each User in [:list :User] is nullable, so each element bubbles to nil
        (is (= [nil nil nil] (get-in res [:data :users])))
        (is (= 3 (count (:errors res))))
        (is (= ["users" 0 "ssn"] (:path (first (:errors res)))))
        (is (= "Not authorized" (:message (first (:errors res)))))))))


(deftest serial-mutations-and-ctx-handoff-test
  (let [order (atom [])
        seen-tx (atom nil)
        s (schema/compile-schema
            {:policies {:allow-all true}
             :types {:Item {:kind :object
                            :fields {:id {:type [:non-null :ID]}
                                     :label {:type [:non-null :String]
                                             :resolve (fn [ctx _ parent]
                                                        (reset! seen-tx (:pg/tx ctx))
                                                        (str (:label parent) "@" (:pg/tx ctx)))}}}
                     :Query {:fields {:ping {:type :String :resolve (fn [_ _ _] "pong")}}}
                     :Mutation {:fields {:firstOp {:type :Item
                                                   :auth :allow-all
                                                   :resolve (fn [_ _ _]
                                                              (swap! order conj :first)
                                                              {:grafir/value {:id "1" :label "one"}
                                                               :grafir/ctx-updates {:pg/tx "tx-123"}})}
                                         :secondOp {:type :String
                                                    :auth :allow-all
                                                    :resolve (fn [_ _ _]
                                                               (swap! order conj :second)
                                                               "done")}}}}})
        res (exec/execute s "mutation { firstOp { id label } secondOp }")]
    (is (= [:first :second] @order))
    (is (= "tx-123" @seen-tx))
    (is (= {:data {:firstOp {:id "1" :label "one@tx-123"}
                   :secondOp "done"}}
           res))))


(deftest exception-masking-and-introspection-test
  (let [s (schema/compile-schema
            {:auth-mode :permissive
             :introspection? true
             :types {:Query {:fields {:boom {:type :String
                                             :resolve (fn [_ _ _]
                                                        (throw (RuntimeException. "jdbc:postgresql://secret-host/db")))}
                                      :domainErr {:type :String
                                                  :resolve (fn [_ _ _]
                                                             (throw (ex-info "Not found"
                                                                             {:grafir/public? true
                                                                              :extensions {:code "NOT_FOUND"}})))}
                                      :nonNullBoom {:type [:non-null :String]
                                                    :resolve (fn [_ _ _]
                                                               (throw (RuntimeException. "secret")))}}}}})]

    (testing "masks internal exceptions and preserves public domain errors"
      (let [res (exec/execute s "{ boom domainErr }")]
        (is (= {:boom nil :domainErr nil} (:data res)))
        (is (= 2 (count (:errors res))))
        (is (= {:message "Internal server error" :path ["boom"] :extensions {:code "INTERNAL_SERVER_ERROR"}}
               (first (filter #(= ["boom"] (:path %)) (:errors res)))))
        (is (= {:message "Not found" :path ["domainErr"] :extensions {:code "NOT_FOUND"}}
               (first (filter #(= ["domainErr"] (:path %)) (:errors res)))))))

    (testing "Non-Null resolver exception bubbles to root data nil with single masked error"
      (let [res (exec/execute s "{ nonNullBoom }")]
        (is (nil? (:data res)))
        (is (= [{:message "Internal server error" :path ["nonNullBoom"] :extensions {:code "INTERNAL_SERVER_ERROR"}}]
               (:errors res)))))

    (testing "introspection __schema, __type, __typename"
      (let [res (exec/execute s "{ __typename __type(name: \"Query\") { name kind } __schema { queryType { name } } }")]
        (is (nil? (:errors res)))
        (is (= "Query" (get-in res [:data :__typename])))
        (is (= {:name "Query" :kind "OBJECT"} (get-in res [:data :__type])))
        (is (= "Query" (get-in res [:data :__schema :queryType :name])))))))


(deftest telemetry-and-timeout-test
  (let [events (atom [])
        s (schema/compile-schema
            {:auth-mode :permissive
             :types {:Query {:fields {:hello {:type :String
                                              :resolve (fn [_ _ _] "world")}
                                      :slow {:type :String
                                             :resolve (fn [_ _ _]
                                                        (Thread/sleep 30)
                                                        "late")}}}}})]
    (testing "emits structured telemetry events"
      (let [res (exec/execute s "{ hello }" {:on-event #(swap! events conj (:event %))})]
        (is (= {:data {:hello "world"}} res))
        (is (= [:parse :validate :plan :step :shape :complete] @events))))

    (testing "enforces timeout-ms deadline"
      (let [res (exec/execute s "{ a: slow b: slow }" {:timeout-ms 15})]
        (is (seq (:errors res)))
        (is (some #(= "TIMEOUT" (get-in % [:extensions :code])) (:errors res)))))))


(deftest interface-field-uses-per-implementor-resolver
  (let [s (schema/compile-schema
            {:auth-mode :permissive
             :types {:Pet {:kind :interface
                           :fields {:name {:type [:non-null :String]}}}
                     :Dog {:interfaces [:Pet]
                           :fields {:name {:type [:non-null :String]
                                           :resolve (fn [_ _ _] "dog")}}}
                     :Cat {:interfaces [:Pet]
                           :fields {:name {:type [:non-null :String]
                                           :resolve (fn [_ _ _] "cat")}}}
                     :Bird {:interfaces [:Pet]
                            :fields {:name {:type [:non-null :String]}}}
                     :Query {:fields {:pets {:type [:non-null [:list [:non-null :Pet]]]
                                             :resolve (fn [_ _ _]
                                                        [{:__typename "Dog"}
                                                         {:__typename "Cat"}])}
                                      :birdThenDog {:type [:non-null [:list [:non-null :Pet]]]
                                                    :resolve (fn [_ _ _]
                                                               [{:__typename "Bird" :name "kiwi"}
                                                                {:__typename "Dog" :name "fallback"}])}}}}})]
    (is (= {:data {:pets [{:name "dog"} {:name "cat"}]}}
           (exec/execute s "{ pets { name } }")))
    (is (= {:data {:birdThenDog [{:name "kiwi"} {:name "dog"}]}}
           (exec/execute s "{ birdThenDog { name } }")))))


(deftest introspection-disabled-is-a-validation-error-test
  (let [calls (atom 0)
        s (schema/compile-schema
            {:auth-mode :permissive
             :introspection? false
             :types {:Query {:fields {:hello {:type :String
                                              :resolve (fn [_ _ _]
                                                         (swap! calls inc)
                                                         "world")}}}}})]
    (testing "__schema is rejected during validation with no data and no step execution"
      (let [res (exec/execute s "{ hello __schema { queryType { name } } }")]
        (is (not (contains? res :data)))
        (is (= 0 @calls))
        (is (= 1 (count (:errors res))))
        (is (= "GRAPHQL_VALIDATION_FAILED" (get-in res [:errors 0 :extensions :code])))
        (is (re-find #"introspection has been disabled" (get-in res [:errors 0 :message])))))
    (testing "__type is rejected during validation"
      (let [res (exec/execute s "{ __type(name: \"Query\") { name } }")]
        (is (not (contains? res :data)))
        (is (= "GRAPHQL_VALIDATION_FAILED" (get-in res [:errors 0 :extensions :code])))))
    (testing "__typename stays allowed"
      (is (= {:data {:__typename "Query" :hello "world"}}
             (exec/execute s "{ __typename hello }"))))))
