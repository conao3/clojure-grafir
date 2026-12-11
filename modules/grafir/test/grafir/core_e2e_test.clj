(ns grafir.core-e2e-test
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.adapter :as adapter]
    [grafir.core :as grafir]))


(deftest core-facade-e2e-test
  (let [s (grafir/compile-schema
            {:policies {:is-admin [:role :admin]}
             :types {:User {:kind :object
                            :fields {:id {:type [:non-null :ID]}
                                     :name {:type [:non-null :String]}
                                     :email {:type :String
                                             :auth [:or :is-admin [:self :id]]
                                             :on-deny :mask}}}
                     :Query {:fields {:user {:type :User
                                             :args {:id {:type [:non-null :ID]}}
                                             :resolve (fn [_ {:keys [id]} _]
                                                        {:id id :name "Alice" :email "alice@example.com"})}}}
                     :Mutation {:fields {:updateEmail {:type :User
                                                       :auth :is-admin
                                                       :args {:id {:type [:non-null :ID]}
                                                              :email {:type [:non-null :String]}}
                                                       :resolve (fn [_ {:keys [id email]} _]
                                                                  {:id id :name "Alice" :email email})}}}}})
        sdl (grafir/print-sdl s)
        store (grafir/trusted-store s {:get-user "query GetUser($id: ID!) { user(id: $id) { name email } }"})
        handler (grafir/ring-handler {:schema s
                                      :trusted-store store
                                      :trusted-only? true
                                      :context-fn (fn [req] (or (:auth/ctx req) {}))})]

    (testing "SDL printing round-trip contains declared types"
      (is (str/includes? sdl "type User"))
      (is (str/includes? sdl "type Query"))
      (is (str/includes? sdl "type Mutation")))

    (testing "explain + execute via public core facade"
      (let [p (grafir/explain s "{ user(id: \"42\") { name email } }" {:ctx {:user-id "42"}})
            res (grafir/execute s p {:ctx {:user-id "42"}})]
        (is (= 1 (:plan/version p)))
        (is (= {:data {:user {:name "Alice" :email "alice@example.com"}}} res)))

      (let [res-other (grafir/execute s "{ user(id: \"42\") { name email } }" {:ctx {:user-id "99"}})]
        (is (= {:data {:user {:name "Alice" :email nil}}} res-other))))

    (testing "Ring handler with trusted document over HTTP"
      (let [resp (handler {:request-method :post
                           :headers {"content-type" "application/json"}
                           :auth/ctx {:user-id "42"}
                           :body (json/write-str {:documentId "get-user"
                                                  :variables {:id "42"}})})
            body (json/read-str (:body resp) :key-fn keyword)]
        (is (= 200 (:status resp)))
        (is (= {:data {:user {:name "Alice" :email "alice@example.com"}}} body))))))


(deftest adapter-execution-via-verified-kernel-test
  (testing "adapter execution through grafir/execute shapes results via Verified Kernel"
    (let [stub-adapter (reify adapter/DataSourceAdapter
                         (compile-type [_ _ _ _] {:pg/pk :id :pg/table :users})

                         (compile-field [_ _ field-name _ _] {:pg/column field-name})

                         (validate-plan-field [_ _ _ _] :ok)

                         (plan-step
                           [_ step-ctx]
                           {:step/id (:step/id step-ctx)
                            :step/level (:step/level step-ctx)
                            :step/depends-on (:step/depends-on step-ctx)
                            :step/kind :stub/root-select
                            :step/adapter :stub-pg
                            :stub/query "SELECT id, name, email FROM users"})

                         (execute-step
                           [_ _ _ _]
                           [{:id "1" :name "Alice" :email "alice@secret.com"}
                            {:id "2" :name "Bob" :email "bob@secret.com"}]))
          s2 (grafir/compile-schema
               {:adapters {:stub-pg stub-adapter}
                :types {:User {:kind :object
                               :adapter :stub-pg
                               :fields {:id {:type [:non-null :ID]}
                                        :name {:type [:non-null :String]}
                                        :email {:type :String
                                                :auth [:self :id]
                                                :on-deny :mask}}}
                        :Query {:fields {:users {:type [:list :User]
                                                 :adapter :stub-pg}}}}})
          res (grafir/execute s2 "{ users { name email } }" {:ctx {:user-id "1"}})]
      (is (= {:data {:users [{:name "Alice" :email "alice@secret.com"}
                             {:name "Bob" :email nil}]}}
             res)))))
