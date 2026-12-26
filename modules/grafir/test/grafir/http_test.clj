(ns grafir.http-test
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.adapter]
    [grafir.http :as http]
    [grafir.plan :as plan]
    [grafir.schema.core :as schema]))


(set! *warn-on-reflection* true)


(def ^:private test-schema
  (schema/compile-schema
    {:auth-mode :permissive
     :default-list-max 20
     :types {:Item {:kind :object
                    :fields {:id {:type [:non-null :ID]}
                             :name {:type [:non-null :String]}}}
             :Query {:fields {:hello {:type :String
                                      :args {:who {:type :String :default "world"}}
                                      :resolve (fn [_ {:keys [who]} _] (str "Hello, " who))}
                              :items {:type [:list :Item]
                                      :max 20
                                      :resolve (fn [_ _ _] [{:id "1" :name "A"}])}}}
             :Mutation {:fields {:ping {:type :String
                                        :resolve (fn [_ _ _] "pong")}}}}}))


(defn- parse-body
  [resp]
  (json/read-str (:body resp) :key-fn keyword))


(deftest post-and-get-requests-test
  (let [handler (http/ring-handler {:schema test-schema})]
    (testing "POST application/json with query and variables"
      (let [resp (handler {:request-method :post
                           :headers {"content-type" "application/json"
                                     "accept" "application/graphql-response+json"}
                           :body (json/write-str {:query "query Hi($w: String) { hello(who: $w) }"
                                                  :variables {:w "Grafir"}
                                                  :operationName "Hi"})})]
        (is (= 200 (:status resp)))
        (is (str/starts-with? (get-in resp [:headers "content-type"]) "application/graphql-response+json"))
        (is (= {:data {:hello "Hello, Grafir"}} (parse-body resp)))))

    (testing "POST application/graphql"
      (let [resp (handler {:request-method :post
                           :headers {"content-type" "application/graphql"}
                           :body "{ hello }"})]
        (is (= 200 (:status resp)))
        (is (= {:data {:hello "Hello, world"}} (parse-body resp)))))

    (testing "GET query succeeds"
      (let [resp (handler {:request-method :get
                           :headers {"accept" "application/json"}
                           :query-string "query=%7B+hello+%7D"})]
        (is (= 200 (:status resp)))
        (is (str/starts-with? (get-in resp [:headers "content-type"]) "application/json"))
        (is (= {:data {:hello "Hello, world"}} (parse-body resp)))))

    (testing "GET rejects Mutation with HTTP 405"
      (let [resp (handler {:request-method :get
                           :headers {"accept" "application/graphql-response+json"}
                           :query-params {"query" "mutation { ping }"}})]
        (is (= 405 (:status resp)))
        (is (seq (:errors (parse-body resp))))))))


(deftest content-negotiation-and-cost-limit-test
  (let [handler (http/ring-handler {:schema test-schema
                                    :max-cost 5})]
    (testing "application/graphql-response+json returns HTTP 400 on validation/cost error"
      (let [resp-val (handler {:request-method :post
                               :headers {"content-type" "application/json" "accept" "application/graphql-response+json"}
                               :body (json/write-str {:query "{ nonexistent }"})})
            resp-cost (handler {:request-method :post
                                :headers {"content-type" "application/json" "accept" "application/graphql-response+json"}
                                :body (json/write-str {:query "{ items { id name } }"})})]
        (is (= 400 (:status resp-val)))
        (is (= 400 (:status resp-cost)))
        (is (= "COST_LIMIT_EXCEEDED" (get-in (parse-body resp-cost) [:errors 0 :extensions :code])))))

    (testing "application/json returns HTTP 200 on GraphQL validation/cost error"
      (let [resp (handler {:request-method :post
                           :headers {"content-type" "application/json" "accept" "application/json"}
                           :body (json/write-str {:query "{ nonexistent }"})})]
        (is (= 200 (:status resp)))
        (is (seq (:errors (parse-body resp))))))))


(deftest trusted-only-and-wrap-plan-middleware-test
  (let [q "{ hello }"
        store (plan/trusted-store test-schema {:hi q})
        seen-in-mw (atom nil)
        seen-in-hook (atom nil)
        base-handler (http/ring-handler {:schema test-schema
                                         :trusted-store store
                                         :trusted-only? true})
        wrapped ((http/wrap-plan test-schema {:trusted-store store
                                              :trusted-only? true
                                              :on-plan (fn [_ p] (reset! seen-in-hook p))})
                 (fn [req]
                   (reset! seen-in-mw {:plan (:grafir/plan req)
                                       :cost (:grafir/cost-bound req)})
                   (base-handler req)))]

    (testing "rejects ad-hoc query when trusted-only? is true"
      (let [resp (wrapped {:request-method :post
                           :headers {"content-type" "application/json"
                                     "accept" "application/graphql-response+json"}
                           :body (json/write-str {:query q})})]
        (is (= 400 (:status resp)))
        (is (= "UNTRUSTED_DOCUMENT" (get-in (parse-body resp) [:errors 0 :extensions :code])))))

    (testing "accepts registered documentId and exposes plan + cost-bound to Ring middleware"
      (let [resp (wrapped {:request-method :post
                           :headers {"content-type" "application/json"
                                     "accept" "application/graphql-response+json"}
                           :body (json/write-str {:documentId "hi"})})]
        (is (= 200 (:status resp)))
        (is (= {:data {:hello "Hello, world"}} (parse-body resp)))
        (is (some? (:plan @seen-in-mw)))
        (is (= (:plan @seen-in-mw) @seen-in-hook))
        (is (pos-int? (:cost @seen-in-mw)))))))


(deftest content-type-and-body-limit-test
  (let [handler (http/ring-handler {:schema test-schema :max-body-bytes 64})
        q (json/write-str {:query "{ hello }"})]
    (testing "rejects POST bodies without a GraphQL Content-Type with HTTP 415"
      (doseq [ct [nil "text/plain" "application/x-www-form-urlencoded" "multipart/form-data"
                  "application/graphql-response+json"]]
        (let [resp (handler {:request-method :post
                             :headers (cond-> {"accept" "application/json"}
                                        ct (assoc "content-type" ct))
                             :body q})]
          (is (= 415 (:status resp)) (str ct))
          (is (= "UNSUPPORTED_MEDIA_TYPE" (get-in (parse-body resp) [:errors 0 :extensions :code]))))))

    (testing "accepts Content-Type parameters"
      (let [resp (handler {:request-method :post
                           :headers {"content-type" "application/json; charset=utf-8"}
                           :body q})]
        (is (= 200 (:status resp)))))

    (testing "rejects bodies over :max-body-bytes with HTTP 413 for strings and streams"
      (let [big (json/write-str {:query (str "{ hello }" (apply str (repeat 100 " ")))})]
        (doseq [body [big
                      (java.io.ByteArrayInputStream. (.getBytes ^String big "UTF-8"))
                      (java.io.StringReader. big)]]
          (let [resp (handler {:request-method :post
                               :headers {"content-type" "application/json"}
                               :body body})]
            (is (= 413 (:status resp)))
            (is (= "PAYLOAD_TOO_LARGE" (get-in (parse-body resp) [:errors 0 :extensions :code])))))))

    (testing "reads stream bodies within the limit"
      (let [resp (handler {:request-method :post
                           :headers {"content-type" "application/json"}
                           :body (java.io.ByteArrayInputStream. (.getBytes ^String q "UTF-8"))})]
        (is (= {:data {:hello "Hello, world"}} (parse-body resp)))))))


(deftest internal-errors-and-hooks-test
  (testing "an exception in :context-fn returns HTTP 500 and is reported to :on-error"
    (let [seen (atom nil)
          handler (http/ring-handler {:schema test-schema
                                      :context-fn (fn [_] (throw (RuntimeException. "db down")))
                                      :on-error #(reset! seen %)})
          resp (handler {:request-method :post
                         :headers {"content-type" "application/json"}
                         :body (json/write-str {:query "{ hello }"})})]
      (is (= 500 (:status resp)))
      (is (= [{:message "Internal server error" :extensions {:code "INTERNAL_SERVER_ERROR"}}]
             (:errors (parse-body resp))))
      (is (= "db down" (.getMessage ^Throwable (:throwable @seen))))))

  (testing "validation errors carry GRAPHQL_VALIDATION_FAILED"
    (let [handler (http/ring-handler {:schema test-schema})
          resp (handler {:request-method :post
                         :headers {"content-type" "application/json"}
                         :body (json/write-str {:query "{ nonexistent }"})})]
      (is (= "GRAPHQL_VALIDATION_FAILED" (get-in (parse-body resp) [:errors 0 :extensions :code])))))

  (testing "variable coercion errors carry BAD_USER_INPUT"
    (let [handler (http/ring-handler {:schema test-schema})
          resp (handler {:request-method :post
                         :headers {"content-type" "application/json"}
                         :body (json/write-str {:query "query($w: String) { hello(who: $w) }"
                                                :variables {:w 42}})})]
      (is (= "BAD_USER_INPUT" (get-in (parse-body resp) [:errors 0 :extensions :code])))))

  (testing ":adapter-ctx-fn supplies per-request adapter context"
    (let [seen (atom nil)
          s (schema/compile-schema
              {:auth-mode :permissive
               :adapters {:mem (reify grafir.adapter/DataSourceAdapter
                                 (compile-type [_ _ _ _] nil)

                                 (compile-field [_ _ _ _ _] nil)

                                 (validate-plan-field [_ _ _ _] :ok)

                                 (plan-step
                                   [_ ctx]
                                   {:step/id (:step/id ctx)
                                    :step/level (:step/level ctx)
                                    :step/depends-on (:step/depends-on ctx)
                                    :step/kind :mem/get})

                                 (execute-step
                                   [_ exec-ctx _ _]
                                   (reset! seen exec-ctx)
                                   "ok"))}
               :types {:Query {:fields {:v {:type :String :adapter :mem}}}}})
          handler (http/ring-handler {:schema s
                                      :adapter-ctx {:static 1}
                                      :context-fn (fn [_] {:user-id "u1"})
                                      :adapter-ctx-fn (fn [req ctx]
                                                        {:tenant (get-in req [:headers "x-tenant"])
                                                         :uid (:user-id ctx)})})
          resp (handler {:request-method :post
                         :headers {"content-type" "application/json" "x-tenant" "t1"}
                         :body (json/write-str {:query "{ v }"})})]
      (is (= {:data {:v "ok"}} (parse-body resp)))
      (is (= {:static 1 :tenant "t1" :uid "u1"} (select-keys @seen [:static :tenant :uid]))))))


(defn- timeout-probe-schema
  [seen]
  (schema/compile-schema
    {:auth-mode :permissive
     :adapters {:mem (reify grafir.adapter/DataSourceAdapter
                       (compile-type [_ _ _ _] nil)

                       (compile-field [_ _ _ _ _] nil)

                       (validate-plan-field [_ _ _ _] :ok)

                       (plan-step
                         [_ ctx]
                         {:step/id (:step/id ctx)
                          :step/level (:step/level ctx)
                          :step/depends-on (:step/depends-on ctx)
                          :step/kind :mem/get})

                       (execute-step
                         [_ exec-ctx _ _]
                         (swap! seen conj (:timeout-ms exec-ctx))
                         "ok"))}
     :types {:Query {:fields {:v {:type :String :adapter :mem}}}}}))


(defn- post-query
  ([body]
   (post-query body {}))
  ([body extra]
   (merge {:request-method :post
           :headers {"content-type" "application/json"}
           :body (json/write-str body)}
          extra)))


(deftest dynamic-timeout-test
  (testing ":timeout-ms-fn resolves the budget per request"
    (let [seen (atom [])
          budgets (atom [5000 9000])
          handler (http/ring-handler {:schema (timeout-probe-schema seen)
                                      :timeout-ms 100000
                                      :timeout-ms-fn (fn [_]
                                                       (let [b (first @budgets)]
                                                         (swap! budgets rest)
                                                         b))})]
      (is (= {:data {:v "ok"}} (parse-body (handler (post-query {:query "{ v }"})))))
      (is (= {:data {:v "ok"}} (parse-body (handler (post-query {:query "{ v }"})))))
      (let [[a b] @seen]
        (is (< 4000 (long a) 5001))
        (is (< 8000 (long b) 9001)))))

  (testing ":timeout-ms-fn takes precedence over :grafir/timeout-ms, which takes precedence over :timeout-ms"
    (let [seen (atom [])
          s (timeout-probe-schema seen)
          by-fn (http/ring-handler {:schema s :timeout-ms 100000 :timeout-ms-fn (constantly 3000)})
          fn-nil (http/ring-handler {:schema s :timeout-ms 100000 :timeout-ms-fn (constantly nil)})
          static (http/ring-handler {:schema s :timeout-ms 100000})]
      (by-fn (post-query {:query "{ v }"} {:grafir/timeout-ms 7000}))
      (fn-nil (post-query {:query "{ v }"} {:grafir/timeout-ms 7000}))
      (static (post-query {:query "{ v }"}))
      (let [[a b c] @seen]
        (is (< 2000 (long a) 3001))
        (is (< 6000 (long b) 7001))
        (is (< 99000 (long c) 100001)))))

  (testing "a dynamic-only timeout reaches every operation of a batch"
    (let [seen (atom [])
          handler (http/ring-handler {:schema (timeout-probe-schema seen)
                                      :allow-batch? true
                                      :timeout-ms-fn (constantly 4000)})
          resp (handler (post-query [{:query "{ v }"} {:query "{ v }"}]))]
      (is (= [{:data {:v "ok"}} {:data {:v "ok"}}] (parse-body resp)))
      (is (= 2 (count @seen)))
      (is (every? #(< 3000 (long %) 4001) @seen))))

  (testing "a request already planned by wrap-plan executes under the dynamic timeout"
    (let [seen (atom [])
          s (timeout-probe-schema seen)
          opts {:schema s :timeout-ms-fn (constantly 6000)}
          handler ((http/wrap-plan s opts) (http/ring-handler opts))]
      (is (= {:data {:v "ok"}} (parse-body (handler (post-query {:query "{ v }"})))))
      (is (< 5000 (long (first @seen)) 6001))))

  (testing "an exhausted budget answers TIMEOUT without running adapter steps"
    (let [seen (atom [])
          handler (http/ring-handler {:schema (timeout-probe-schema seen)
                                      :timeout-ms-fn (constantly -5)})
          body (parse-body (handler (post-query {:query "{ v }"})))]
      (is (= "TIMEOUT" (get-in body [:errors 0 :extensions :code])))
      (is (empty? @seen)))))


(deftest graphql-post-variables-and-duplicate-params-test
  (let [errors-seen (atom [])
        handler (http/ring-handler {:schema test-schema
                                    :max-body-bytes 64
                                    :on-error #(swap! errors-seen conj %)})]
    (testing "POST application/graphql rejects non-map variables with HTTP 400 and zero :on-error calls"
      (doseq [qs ["variables=123" "variables=true" "variables=%22str%22" "variables=%5B1%5D"]]
        (let [resp (handler {:request-method :post
                             :headers {"content-type" "application/graphql"
                                       "accept" "application/graphql-response+json"}
                             :query-string qs
                             :body "query($w: String) { hello(who: $w) }"})]
          (is (= 400 (:status resp)) qs)
          (is (empty? @errors-seen) qs))))

    (testing "POST application/graphql accepts valid map variables"
      (let [resp (handler {:request-method :post
                           :headers {"content-type" "application/graphql"}
                           :query-string "variables=%7B%22w%22%3A%22Ada%22%7D"
                           :body "query($w: String) { hello(who: $w) }"})]
        (is (= 200 (:status resp)))
        (is (= {:data {:hello "Hello, Ada"}} (parse-body resp)))))

    (testing "duplicate query parameters (raw query-string or Ring vector :query-params) return HTTP 400"
      (doseq [req [{:request-method :get
                    :headers {"accept" "application/graphql-response+json"}
                    :query-string "query=%7Bhello%7D&variables=a&variables=b"}
                   {:request-method :get
                    :headers {"accept" "application/graphql-response+json"}
                    :query-params {"query" "{ hello }"
                                   "variables" ["{}" "{}"]}}
                   {:request-method :post
                    :headers {"content-type" "application/graphql"}
                    :query-params {"variables" ["{}" "{}"]}
                    :body "{ hello }"}]]
        (let [resp (handler req)]
          (is (= 400 (:status resp)))
          (is (empty? @errors-seen)))))

    (testing "oversized byte[] body without Content-Length is rejected with HTTP 413"
      (let [oversized (byte-array 100 (byte 65))
            resp (handler {:request-method :post
                           :headers {"content-type" "application/graphql"}
                           :body oversized})]
        (is (= 413 (:status resp)))
        (is (= "PAYLOAD_TOO_LARGE" (get-in (parse-body resp) [:errors 0 :extensions :code])))
        (is (empty? @errors-seen))))))


(deftest http-throwable-and-deep-json-test
  (testing "deeply nested JSON body triggers HTTP 400 BAD_USER_INPUT instead of uncaught StackOverflowError"
    (let [errors-seen (atom [])
          handler (http/ring-handler {:schema test-schema
                                      :on-error #(swap! errors-seen conj %)})
          deep-json (apply str (repeat 50000 "["))
          resp (handler {:request-method :post
                         :headers {"content-type" "application/json"
                                   "accept" "application/graphql-response+json"}
                         :body deep-json})]
      (is (= 400 (:status resp)))
      (is (= "BAD_USER_INPUT" (get-in (parse-body resp) [:errors 0 :extensions :code])))
      (is (empty? @errors-seen))))

  (testing "AssertionError in :context-fn is caught as HTTP 500 and reported once to :on-error"
    (let [errors-seen (atom [])
          handler (http/ring-handler {:schema test-schema
                                      :context-fn (fn [_] (assert false "ctx boom"))
                                      :on-error #(swap! errors-seen conj %)})
          resp (handler {:request-method :post
                         :headers {"content-type" "application/json"}
                         :body (json/write-str {:query "{ hello }"})})]
      (is (= 500 (:status resp)))
      (is (= "INTERNAL_SERVER_ERROR" (get-in (parse-body resp) [:errors 0 :extensions :code])))
      (is (= 1 (count @errors-seen)))
      (is (instance? AssertionError (:throwable (first @errors-seen)))))))


(deftest single-deadline-handoff-and-batch-graphql-stage-test
  (testing "FB-11: single-request execution shares planning deadline-ns rather than restarting budget"
    (let [seen (atom [])
          s (timeout-probe-schema seen)
          exhaust-opts {:schema s
                        :timeout-ms 40
                        :result-headers {"x-gql" "1"}
                        :on-plan (fn [_ _] (Thread/sleep 70))}
          partial-opts {:schema s
                        :timeout-ms 5000
                        :on-plan (fn [_ _] (Thread/sleep 60))}]
      (doseq [h [(http/ring-handler exhaust-opts)
                 ((http/wrap-plan s exhaust-opts) (http/ring-handler exhaust-opts))]]
        (let [resp (h (post-query {:query "{ v }"}))
              body (parse-body resp)]
          (is (= "TIMEOUT" (get-in body [:errors 0 :extensions :code])))
          (is (= "1" (get-in resp [:headers "x-gql"])))
          (is (empty? @seen))))
      (let [resp ((http/ring-handler partial-opts) (post-query {:query "{ v }"}))]
        (is (= {:data {:v "ok"}} (parse-body resp)))
        (is (= 1 (count @seen)))
        (is (< 4000 (long (first @seen)) 4960)))))

  (testing "FB-14: batch :max-cost, :budget, and :on-plan errors stay in GraphQL stage with :result-headers and skip :error-response-fn"
    (let [http-stage-calls (atom [])
          errors-seen (atom [])
          base-opts {:schema test-schema
                     :allow-batch? true
                     :result-headers {"cache-control" "no-store"}
                     :error-response-fn (fn [_ kind resp]
                                          (swap! http-stage-calls conj kind)
                                          (assoc resp :body "http-rejected"))
                     :on-error #(swap! errors-seen conj %)}
          single-cost (:plan/cost-bound (plan/explain test-schema "{ items { id name } }"))
          cost-handler (http/ring-handler (assoc base-opts :max-cost (inc single-cost)))
          budget-handler (http/ring-handler (assoc base-opts :budget {:step-calls 0}))
          wrapped-budget ((http/wrap-plan test-schema {:allow-batch? true}) budget-handler)
          on-plan-batch (http/ring-handler (assoc base-opts
                                                  :on-plan (fn [_ _] (throw (RuntimeException. "plan hook boom")))))
          on-plan-single (http/ring-handler (assoc (dissoc base-opts :allow-batch?)
                                                   :on-plan (fn [_ _] (throw (RuntimeException. "single hook boom")))))]
      (let [resp (cost-handler (post-query [{:query "{ items { id name } }"} {:query "{ items { id name } }"}]))]
        (is (= 400 (:status resp)))
        (is (= "COST_LIMIT_EXCEEDED" (get-in (parse-body resp) [:errors 0 :extensions :code])))
        (is (= "no-store" (get-in resp [:headers "cache-control"])))
        (is (empty? @http-stage-calls)))
      (doseq [h [budget-handler wrapped-budget]]
        (let [resp (h (post-query [{:query "{ hello }"}]))]
          (is (= 400 (:status resp)))
          (is (= "BUDGET_EXCEEDED" (get-in (parse-body resp) [:errors 0 :extensions :code])))
          (is (= "no-store" (get-in resp [:headers "cache-control"])))
          (is (empty? @http-stage-calls))))
      (doseq [[h payload] [[on-plan-batch [{:query "{ hello }"}]]
                           [on-plan-single {:query "{ hello }"}]]]
        (reset! errors-seen [])
        (let [resp (h (post-query payload))]
          (is (= 500 (:status resp)))
          (is (= "INTERNAL_SERVER_ERROR" (get-in (parse-body resp) [:errors 0 :extensions :code])))
          (is (= "no-store" (get-in resp [:headers "cache-control"])))
          (is (= 1 (count @errors-seen)))
          (is (empty? @http-stage-calls)))))))


(deftest accept-range-syntax-test
  (doseq [note ["a, application/graphql-response+json, b"
                "a\\\", application/graphql-response+json, b"
                "a;q=0;b"]]
    (is (= [{:type "application" :subtype "json" :q 0.5}]
           (http/parse-accept (str "application/json;note=\"" note "\";q=0.5")))))
  (is (= [{:type "text" :subtype "plain" :q 1.0}
          {:type "application" :subtype "graphql-response+json" :q 1.0}
          {:type "*" :subtype "*" :q 1.0}]
         (http/parse-accept "text/plain, invalid/type/extra, bad type/x, Application/graphql-response+json, */*"))))
