(ns grafir.plan-inputs-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as grafir]
    [grafir.gql.parser :as parser]
    [grafir.plan :as plan]))


(def ^:private schema
  (grafir/compile-schema
    {:types {:Item {:fields {:id {:type [:non-null :ID]}}}
             :Query {:fields {:echo {:type :String
                                     :args {:text {:type :String}}
                                     :resolve (fn [_ args _] (:text args))}
                              :items {:type [:list :Item]
                                      :args {:limit {:type :Int}}
                                      :max 50
                                      :resolve (fn [_ args _]
                                                 (mapv (fn [i] {:id (str i)})
                                                       (range (or (:limit args) 1))))}}}}}))


(def ^:private echo-query
  "query A($t: String) { echo(text: $t) } query B { echo(text: \"b\") }")


;; ---------------------------------------------------------------------------
;; Pre-compiled Plan IR inputs
;; ---------------------------------------------------------------------------

(deftest precompiled-plan-rebinds-explicit-inputs-test
  (let [plan (grafir/explain schema echo-query {:operation-name "A" :variables {"t" "one"}})]
    (testing "without explicit inputs the plan runs as planned"
      (is (= {:data {:echo "one"}} (grafir/execute schema plan))))
    (testing "equal explicit inputs reuse the plan"
      (is (= {:data {:echo "one"}}
             (grafir/execute schema plan {:operation-name "A" :variables {"t" "one"}}))))
    (testing "different :variables re-plan from the recorded source"
      (is (= {:data {:echo "two"}}
             (grafir/execute schema plan {:variables {"t" "two"}}))))
    (testing "a different :operation-name re-plans from the recorded source"
      (is (= {:data {:echo "b"}}
             (grafir/execute schema plan {:operation-name "B" :variables nil}))))
    (testing "an explicit nil clears the planned variables"
      (is (= {:data {:echo nil}}
             (grafir/execute schema plan {:variables nil}))))))


(deftest precompiled-plan-without-source-rejects-other-inputs-test
  (let [plan (grafir/explain schema echo-query {:operation-name "A" :variables {"t" "one"}})
        sourceless (vary-meta plan dissoc :grafir/source)
        bare (with-meta plan nil)]
    (is (= {:data {:echo "one"}} (grafir/execute schema sourceless)))
    (is (= "PLAN_INPUT_MISMATCH"
           (get-in (grafir/execute schema sourceless {:variables {"t" "two"}})
                   [:errors 0 :extensions :code])))
    (is (= "PLAN_INPUT_MISMATCH"
           (get-in (grafir/execute schema sourceless {:operation-name "B"})
                   [:errors 0 :extensions :code])))
    (is (= "PLAN_CTX_MISMATCH"
           (get-in (grafir/execute schema bare {:variables {"t" "two"}})
                   [:errors 0 :extensions :code])))))


(deftest replanned-plan-honors-caller-bounds-test
  (let [query "query Q($n: Int) { items(limit: $n) { id } }"
        plan (grafir/explain schema query {:variables {"n" 1}})]
    (testing "caller :max-cost applies to the plan re-planned for new variables"
      (is (= "COST_LIMIT_EXCEEDED"
             (get-in (grafir/execute schema plan {:variables {"n" 40} :max-cost 20})
                     [:errors 0 :extensions :code])))
      (is (= 3 (count (get-in (grafir/execute schema plan {:variables {"n" 3} :max-cost 20})
                              [:data :items])))))
    (testing "caller :budget applies to the plan re-planned for a new ctx"
      (is (some? (:errors (grafir/execute schema plan {:ctx {:user-id "u1"}
                                                       :budget {:response-nodes 1}}))))
      (is (= {:data {:items [{:id "0"}]}}
             (grafir/execute schema plan {:ctx {:user-id "u1"}}))))
    (testing "caller :limits apply to the plan re-planned for a new ctx"
      (let [aliased (grafir/explain schema "{ a: echo(text: \"x\") b: echo(text: \"y\") }")]
        (is (= {:data {:a "x" :b "y"}} (grafir/execute schema aliased {:ctx {:user-id "u1"}})))
        (is (some? (:errors (grafir/execute schema aliased {:ctx {:user-id "u1"}
                                                            :limits {:max-aliases 1}}))))))))


;; ---------------------------------------------------------------------------
;; Parser depth limit
;; ---------------------------------------------------------------------------

(defn- nested-list-query
  [depth]
  (str "{ echo(text: " (apply str (repeat depth "[")) (apply str (repeat depth "]")) ") }"))


(deftest max-parse-depth-limit-test
  (testing "the default parse depth is 128"
    (is (= 128 (:max-parse-depth parser/default-opts)))
    (is (map? (parser/parse-document (nested-list-query 120))))
    (is (= :max-parse-depth
           (:grafir/limit-kind (ex-data (try (parser/parse-document (nested-list-query 200))
                                             (catch clojure.lang.ExceptionInfo e e)))))))
  (testing ":limits :max-parse-depth tightens and relaxes the bound"
    (is (= {:grafir/limit-kind :max-parse-depth :limit 4}
           (select-keys (ex-data (try (parser/parse-document (nested-list-query 8) {:max-parse-depth 4})
                                      (catch clojure.lang.ExceptionInfo e e)))
                        [:grafir/limit-kind :limit])))
    (is (map? (parser/parse-document (nested-list-query 200) {:max-parse-depth 256}))))
  (testing "explain and execute report the limit as a request error"
    (let [result (grafir/execute schema (nested-list-query 8) {:limits {:max-parse-depth 4}})]
      (is (nil? (:data result)))
      (is (re-find #"parse depth of 4" (get-in result [:errors 0 :message]))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"parse depth of 4"
          (grafir/explain schema (nested-list-query 8) {:limits {:max-parse-depth 4}}))))
  (testing "an invalid limit is rejected"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid :max-parse-depth"
          (parser/parse-document "{ echo }" {:max-parse-depth 0})))))


;; ---------------------------------------------------------------------------
;; Trusted Documents store
;; ---------------------------------------------------------------------------

(deftest trusted-store-keyword-ids-keep-their-namespace-test
  (let [store (grafir/trusted-store schema {:shop/echo "{ echo(text: \"shop\") }"
                                            :plain "{ echo(text: \"plain\") }"})]
    (is (= "shop/echo" (:trusted/id (plan/find-trusted store :shop/echo))))
    (is (= "shop/echo" (:trusted/id (plan/find-trusted store "shop/echo"))))
    (is (nil? (plan/find-trusted store "echo")))
    (is (= "plain" (:trusted/id (plan/find-trusted store "plain"))))
    (is (= {:data {:echo "shop"}}
           (grafir/execute schema (plan/resolve-trusted store "shop/echo"))))))


(deftest trusted-store-rejects-duplicate-ids-test
  (testing "two sources under one string ID are rejected"
    (is (= {:grafir/error :duplicate-trusted-document-id :document-id "a/b"}
           (select-keys (ex-data (try (grafir/trusted-store schema {:a/b "{ echo(text: \"1\") }"
                                                                    "a/b" "{ echo(text: \"2\") }"})
                                      (catch clojure.lang.ExceptionInfo e e)))
                        [:grafir/error :document-id]))))
  (testing "one source under several IDs is accepted"
    (let [store (grafir/trusted-store schema {:a/b "{ echo(text: \"1\") }"
                                              "a/b" "{ echo(text: \"1\") }"
                                              :other "{ echo(text: \"1\") }"})]
      (is (= "{ echo(text: \"1\") }" (:source (plan/find-trusted store :other)))))))


(deftest trusted-store-limits-test
  (let [deep (nested-list-query 8)
        aliases "{ a: echo b: echo c: echo }"]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"parse depth of 4"
          (grafir/trusted-store schema {:deep deep} {:limits {:max-parse-depth 4}})))
    (is (thrown? clojure.lang.ExceptionInfo
          (grafir/trusted-store schema {:aliases aliases} {:limits {:max-aliases 2}})))
    (let [limits {:max-aliases 8}
          store (grafir/trusted-store schema {:aliases aliases} {:limits limits})]
      (is (= limits (:limits store)))
      (is (= {:data {:a nil :b nil :c nil}}
             (grafir/execute schema (plan/find-trusted store :aliases)))))
    (is (not (contains? (grafir/trusted-store schema {:aliases aliases}) :limits)))))
