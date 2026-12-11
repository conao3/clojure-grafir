(ns grafir.http-batch-apq-test
  (:require
    [clojure.data.json :as json]
    [clojure.test :refer [deftest is testing]]
    [grafir.exec :as exec]
    [grafir.gql.parser :as parser]
    [grafir.gql.validate :as validate]
    [grafir.http :as http]
    [grafir.plan :as plan]
    [grafir.schema.core :as schema]))


(def ^:private calls (atom []))


(def ^:private test-schema
  (schema/compile-schema
    {:auth-mode :permissive
     :types {:Item {:kind :object
                    :fields {:id {:type [:non-null :ID]}}}
             :Query {:fields {:hello {:type :String
                                      :resolve (fn [ctx _ _]
                                                 (swap! calls conj :hello)
                                                 (str "Hello, " (:user ctx "anon")))}
                              :items {:type [:list :Item]
                                      :max 10
                                      :resolve (fn [_ _ _]
                                                 (swap! calls conj :items)
                                                 [{:id "1"}])}}}
             :Mutation {:fields {:bump {:type :String
                                        :resolve (fn [_ _ _]
                                                   (swap! calls conj :bump)
                                                   "bumped")}}}}}))


(defn- body
  [resp]
  (json/read-str (:body resp) :key-fn keyword))


(defn- post
  ([payload]
   (post payload "application/json"))
  ([payload accept]
   {:request-method :post
    :headers {"content-type" "application/json" "accept" accept}
    :body (json/write-str payload)}))


(deftest accept-header-negotiation-test
  (let [neg #(http/negotiate-media-type {:headers {"accept" %}})]
    (is (= :graphql-response+json (http/negotiate-media-type {:headers {}})))
    (is (= :json (neg "application/json, text/plain, */*")))
    (is (= :graphql-response+json (neg "*/*")))
    (is (= :graphql-response+json (neg "application/*")))
    (is (= :json (neg "application/graphql-response+json;q=0.5, application/json")))
    (is (= :graphql-response+json (neg "application/graphql-response+json, application/json;q=0.9")))
    (is (= :json (neg "application/graphql-response+json;q=0, */*")))
    (is (= :json (neg "Application/JSON")))
    (is (= :graphql-response+json (neg "text/html")))
    (is (= :json (neg "application/json; charset=utf-8; q=0.8, text/html")))
    (is (= :graphql-response+json (neg "application/json;q=0.2, application/*;q=0.9")))))


(deftest apq-persisted-query-test
  (let [q "{ hello }"
        h (plan/sha256-hex q)
        store (plan/trusted-store test-schema {:hi q})
        dev (http/ring-handler {:schema test-schema :trusted-store store})
        dev-no-store (http/ring-handler {:schema test-schema})
        prod (http/ring-handler {:schema test-schema :trusted-store store :trusted-only? true})
        apq (fn [hash query]
              (cond-> {:extensions {:persistedQuery {:version 1 :sha256Hash hash}}}
                query (assoc :query query)))]
    (testing "a registered APQ hash executes without a query"
      (is (= {:data {:hello "Hello, anon"}} (body (dev (post (apq h nil))))))
      (is (= {:data {:hello "Hello, anon"}} (body (prod (post (apq h nil)))))))
    (testing "an unregistered hash without a query returns PERSISTED_QUERY_NOT_FOUND"
      (is (= "PERSISTED_QUERY_NOT_FOUND"
             (get-in (body (dev (post (apq "deadbeef" nil)))) [:errors 0 :extensions :code])))
      (is (= "PERSISTED_QUERY_NOT_FOUND"
             (get-in (body (dev-no-store (post (apq "deadbeef" nil)))) [:errors 0 :extensions :code])))
      (is (= "PERSISTED_QUERY_NOT_FOUND"
             (get-in (body (prod (post (apq "deadbeef" nil)))) [:errors 0 :extensions :code]))))
    (testing "an unregistered hash with a query falls back to the query in dev mode"
      (is (= {:data {:items [{:id "1"}]}}
             (body (dev (post (apq "deadbeef" "{ items { id } }"))))))
      (is (= {:data {:items [{:id "1"}]}}
             (body (dev-no-store (post (apq "deadbeef" "{ items { id } }")))))))
    (testing "trusted-only rejects unregistered hashes and document IDs with UNTRUSTED_DOCUMENT"
      (is (= "UNTRUSTED_DOCUMENT"
             (get-in (body (prod (post (apq "deadbeef" "{ items { id } }")))) [:errors 0 :extensions :code])))
      (is (= "UNTRUSTED_DOCUMENT"
             (get-in (body (prod (post {:documentId "nope"}))) [:errors 0 :extensions :code]))))
    (testing "APQ over GET reads the extensions query parameter"
      (let [resp (dev {:request-method :get
                       :headers {"accept" "application/json"}
                       :query-params {"extensions" (json/write-str {:persistedQuery {:version 1 :sha256Hash h}})}})]
        (is (= {:data {:hello "Hello, anon"}} (body resp)))))))


(deftest trusted-documents-reuse-parsed-structure-test
  (let [store (plan/trusted-store test-schema {:hi "query Hi { hello } query Items { items { id } }"})
        entry (plan/resolve-trusted store :hi)]
    (testing "entries cache operations and fragments, never a ctx-bound plan"
      (is (= 2 (count (:trusted/operations entry))))
      (is (map? (:trusted/fragments entry)))
      (is (not (contains? entry :static-plan))))
    (testing "explain and execute never parse or validate a trusted entry again"
      (with-redefs [parser/parse-document (fn [& _] (throw (ex-info "parsed again" {})))
                    validate/validate-document (fn [& _] (throw (ex-info "validated again" {})))]
        (is (= {:data {:hello "Hello, ann"}}
               (exec/execute test-schema entry {:operation-name "Hi" :ctx {:user "ann"}})))
        (is (= {:data {:hello "Hello, bob"}}
               (exec/execute test-schema entry {:operation-name "Hi" :ctx {:user "bob"}})))
        (is (= :query (get-in (plan/explain test-schema entry {:operation-name "Items"})
                              [:plan/operation :type])))))))


(deftest bounded-batching-test
  (let [handler (http/ring-handler {:schema test-schema :allow-batch? true :max-batch-size 3 :max-cost 30})
        single (http/ring-handler {:schema test-schema})]
    (testing "a batch returns responses in matching order"
      (reset! calls [])
      (let [resp (handler (post [{:query "{ hello }"} {:query "mutation { bump }"} {:query "{ nope }"}]))]
        (is (= 200 (:status resp)))
        (is (= [{:data {:hello "Hello, anon"}}
                {:data {:bump "bumped"}}]
               (take 2 (body resp))))
        (is (= "GRAPHQL_VALIDATION_FAILED" (get-in (vec (body resp)) [2 :errors 0 :extensions :code])))
        (is (= [:hello :bump] @calls))))
    (testing "empty and oversized batches are rejected with HTTP 400"
      (let [empty-resp (handler (post []))
            big-resp (handler (post (vec (repeat 4 {:query "{ hello }"}))))]
        (is (= 400 (:status empty-resp)))
        (is (= "BAD_USER_INPUT" (get-in (body empty-resp) [:errors 0 :extensions :code])))
        (is (= 400 (:status big-resp)))
        (is (= "BATCH_LIMIT_EXCEEDED" (get-in (body big-resp) [:errors 0 :extensions :code])))))
    (testing "the summed cost bound is checked before any operation executes"
      (reset! calls [])
      (let [resp (handler (post [{:query "mutation { bump }"}
                                 {:query "{ items { id } }"}
                                 {:query "{ items { id } }"}]))]
        (is (= 400 (:status resp)))
        (is (= "COST_LIMIT_EXCEEDED" (get-in (body resp) [:errors 0 :extensions :code])))
        (is (= [] @calls))))
    (testing "batching is disabled by default"
      (is (= 400 (:status (single (post [{:query "{ hello }"}]))))))
    (testing "wrap-plan attaches batch plans for the handler"
      (let [seen (atom [])
            wrapped ((http/wrap-plan test-schema {:allow-batch? true
                                                  :on-plan (fn [_ p] (swap! seen conj (:plan/cost-bound p)))})
                     handler)
            resp (wrapped (post [{:query "{ hello }"} {:query "{ hello }"}]))]
        (is (= 2 (count @seen)))
        (is (= 2 (count (body resp))))))))
