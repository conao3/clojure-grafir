(ns grafir.error-locations-test
  (:require
    [clojure.data.json :as json]
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as g]
    [grafir.gql.parser :as parser]))


(def ^:private schema
  (g/compile-schema
    {:types
     {:Query {:fields
              {:results {:type [:list :Result]
                         :resolve (constantly [{:__typename :Alpha} {:__typename :Beta}])}
               :grid {:type [:list [:list [:non-null :Int]]]
                      :resolve (constantly [[nil]])}
               :private {:type [:non-null :Int]
                         :auth [:role :admin]
                         :resolve (constantly 42)}
               :take {:type :Int
                      :args {:input {:type [:non-null :Payload]}}
                      :resolve (constantly 0)}}}
      :Mutation {:fields {:save {:type [:non-null :Alpha]
                                 :auth :allow
                                 :resolve (constantly {})}}}
      :Result {:kind :union :members [:Alpha :Beta]}
      :Alpha {:fields {:broken {:type [:non-null :Int]}}}
      :Beta {:fields {:broken {:type [:non-null :Int]}}}
      :Payload {:kind :input-object
                :fields {:numbers {:type [:list :Int]}}}}}))


(def ^:private selection-query
  "query Choice($hide: Boolean!) {
  alias: results @skip(if: $hide) { __typename }
  alias: results {
    ... on Alpha {
      value: broken
    }
    ...AlphaFields
    ...AlphaFields
    ...BetaFields
  }
}
fragment AlphaFields on Alpha {
  value: broken
}
fragment BetaFields on Beta {
  value: broken
}")


(def ^:private selection-locations
  {["alias" 0 "value"] [{:line 5 :column 7} {:line 13 :column 3}]
   ["alias" 1 "value"] [{:line 16 :column 3}]})


(defn- by-path
  [response]
  (into {} (map (juxt :path :locations)) (:errors response)))


(deftest locations-follow-executed-selections-test
  (let [opts {:variables {"hide" true} :error-locations? true}
        plan (g/explain schema selection-query opts)
        doc (get-in (g/trusted-store schema {:selection selection-query}) [:entries :selection])]
    (testing "raw text, parsed AST, trusted entry and precompiled plan agree"
      (doseq [query [selection-query (parser/parse-document selection-query) doc plan]]
        (let [result (g/execute schema query opts)]
          (is (= {:alias [nil nil]} (:data result)))
          (is (= 2 (count (:errors result))))
          (is (= selection-locations (by-path result))))))
    (testing "locations are opt-in, including for measured execution"
      (is (= {["alias" 0 "value"] nil ["alias" 1 "value"] nil}
             (by-path (g/execute schema plan))))
      (is (= selection-locations (by-path (:response (g/analyze schema plan opts))))))))


(deftest locations-for-shaper-and-mutation-errors-test
  (let [opts {:error-locations? true}]
    (testing "nested list item errors use the enclosing field selection location"
      (let [result (g/execute schema "{\n  grid\n}" opts)]
        (is (= {:grid [nil]} (:data result)))
        (is (= {["grid" 0 0] [{:line 2 :column 3}]} (by-path result)))))
    (testing "fail-closed root authorization still reports the denied field"
      (let [result (g/execute schema "{\n  alias: private\n}" opts)]
        (is (nil? (:data result)))
        (is (= {["alias"] [{:line 2 :column 3}]} (by-path result)))))
    (testing "transaction rollback preserves the original child location"
      (let [opts (assoc opts :wrap-mutation (fn [_ _ thunk] (thunk)))
            result (g/execute schema "mutation {\n  save {\n    bad: broken\n  }\n}" opts)]
        (is (nil? (:data result)))
        (is (= {["save" "bad"] [{:line 3 :column 5}]} (by-path result)))))))


(deftest ring-locations-use-the-effective-plan-test
  (let [opts {:allow-batch? true :error-locations? true}
        handler (g/ring-handler (assoc opts :schema schema))
        wrapped ((g/wrap-plan schema opts) handler)
        request {:request-method :post :headers {"content-type" "application/json"}}
        body {:query selection-query :variables {"hide" true}}]
    (doseq [ring [handler wrapped]]
      (let [single (ring (assoc request :body (json/write-str body)))
            batch (ring (assoc request :body (json/write-str [body body])))]
        (is (= 200 (:status single) (:status batch)))
        (is (= selection-locations (by-path (json/read-str (:body single) :key-fn keyword))))
        (is (= [selection-locations selection-locations]
               (mapv by-path (json/read-str (:body batch) :key-fn keyword))))))))


(deftest variable-errors-add-definition-location-and-retain-input-path-test
  (let [response (g/execute schema "query Input(\n  $input: Payload!\n) { take(input: $input) }"
                            {:variables {:input {:numbers ["bad"]}}})
        err (first (:errors response))]
    (is (not (contains? response :data)))
    (is (= [{:line 2 :column 3}] (:locations err)))
    (is (nil? (:path err)))
    (is (= {:code "BAD_USER_INPUT" :argumentPath ["input" "numbers" 0]} (:extensions err)))))
