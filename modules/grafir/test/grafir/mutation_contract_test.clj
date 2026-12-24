(ns grafir.mutation-contract-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as grafir]
    [grafir.schema.sdl :as sdl]))


(set! *warn-on-reflection* true)


(deftest root-mutation-requires-resolver-test
  (testing "a root Mutation field without a :resolve function fails compilation"
    (doseq [field [{:type :Boolean :auth :allow}
                   {:type :Boolean :auth :allow :batch-resolve (fn [_ _ parents] parents)}
                   {:type :Boolean :auth :allow :resolve :not-a-function}]]
      (is (= {:grafir/error :unbound-root-field :type :Mutation :field :touch}
             (select-keys (ex-data (try (grafir/compile-schema
                                          {:types {:Query {:fields {:ok {:type :Boolean}}}
                                                   :Mutation {:fields {:touch field}}}})
                                        (catch clojure.lang.ExceptionInfo e e)))
                          [:grafir/error :type :field])))))
  (testing "SDL :default-resolve? binds unbound root Mutation fields to a nil resolver"
    (let [sdl-text "type Query { ok: Boolean } type Mutation { touch: Boolean }"
          schema (sdl/compile-sdl sdl-text {:default-resolve? true
                                            :auth {:Mutation {:touch :allow}}})]
      (is (= {:data {:touch nil}} (grafir/execute schema "mutation { touch }")))
      (is (= :unbound-root-field
             (:grafir/error (ex-data (try (sdl/compile-sdl sdl-text {:auth {:Mutation {:touch :allow}}})
                                          (catch clojure.lang.ExceptionInfo e e)))))))))


(deftest wrap-mutation-retry-clears-earlier-attempt-errors-test
  (let [attempts (atom 0)
        schema (grafir/compile-schema
                 {:types {:Result {:fields {:id {:type [:non-null :ID]}
                                            :note {:type :String
                                                   :resolve (fn [_ _ _]
                                                              (if (= 1 @attempts)
                                                                (throw (ex-info "serialization failure"
                                                                                {:grafir/public? true}))
                                                                "stored"))}}}
                          :Query {:fields {:ok {:type :Boolean}}}
                          :Mutation {:fields {:save {:type :Result
                                                     :auth :allow
                                                     :resolve (fn [_ _ _]
                                                                (swap! attempts inc)
                                                                {:id (str @attempts)})}}}}})
        retry-once (fn [_ctx _field-info thunk]
                     (try
                       (thunk)
                       (catch clojure.lang.ExceptionInfo _
                         (thunk))))]
    (testing "a successful retry answers without the first attempt's error"
      (is (= {:data {:save {:id "2" :note "stored"}}}
             (grafir/execute schema "mutation { save { id note } }" {:wrap-mutation retry-once})))
      (is (= 2 @attempts)))
    (testing "without a retry the failed attempt keeps its error path"
      (reset! attempts 0)
      (let [result (grafir/execute schema "mutation { save { id note } }"
                                   {:wrap-mutation (fn [_ _ thunk] (thunk))})]
        (is (= {:save nil} (:data result)))
        (is (= [["save" "note"]] (mapv :path (:errors result))))))))


(deftest loaders-receive-the-request-deadline-test
  (let [seen (atom {})
        record! (fn [k ctx] (swap! seen assoc k (:grafir/deadline-ns ctx)))
        schema (grafir/compile-schema
                 {:types {:Item {:fields {:id {:type [:non-null :ID]}
                                          :name {:type :String
                                                 :batch-resolve (fn [ctx _ parents]
                                                                  (record! :batch ctx)
                                                                  (mapv :id parents))}}}
                          :Query {:fields {:items {:type [:list :Item]
                                                   :resolve (fn [ctx _ _]
                                                              (record! :resolve ctx)
                                                              [{:id "1"}])}}}
                          :Mutation {:fields {:touch {:type :Boolean
                                                      :auth :allow
                                                      :resolve (fn [ctx _ _]
                                                                 (record! :mutation ctx)
                                                                 true)}}}}})]
    (testing "a request with :timeout-ms passes its deadline to every loader"
      (let [before (System/nanoTime)]
        (is (= {:data {:items [{:name "1"}]}}
               (grafir/execute schema "{ items { name } }" {:timeout-ms 60000})))
        (is (= {:data {:touch true}}
               (grafir/execute schema "mutation { touch }" {:timeout-ms 60000})))
        (doseq [k [:resolve :batch :mutation]]
          (is (integer? (get @seen k)) (str k))
          (is (< 0 (- (long (get @seen k)) before) 61000000000) (str k)))))
    (testing "a request without a deadline passes none"
      (reset! seen {})
      (grafir/execute schema "{ items { name } }")
      (is (= {:resolve nil :batch nil} @seen)))))
