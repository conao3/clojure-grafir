(ns grafir.budget-test
  (:require
    [clojure.data.json :as json]
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as g]))


(def query "{ users { score } }")


(defn- board
  [calls batched?]
  (g/compile-schema
    {:types {:Query {:fields {:users {:type [:list :User] :max 5
                                      :resolve (fn [_ _ _]
                                                 (swap! calls inc)
                                                 [{:n 1} {:n 2}])}}}
             :User {:fields {:score (if batched?
                                      {:type :Int :batch-resolve (fn [_ _ rows] (mapv :n rows))}
                                      {:type :Int :resolve (fn [_ _ row] (:n row))})}}}}))


(deftest admission-test
  (let [calls (atom 0)
        schema (board calls false)
        p (g/explain schema query)
        limits {:step-calls 2 :depth 2}
        opts {:budget limits}
        check (g/budget-report p limits)]
    (is (= [{:dimension :step-calls :value 6 :limit 2}] (:violations check)))
    (is (thrown? clojure.lang.ExceptionInfo (g/explain schema query opts)))
    (doseq [q [query p (get-in (g/trusted-store schema {:a query}) [:entries :a])]]
      (is (= "BUDGET_EXCEEDED" (get-in (g/execute schema q opts) [:errors 0 :extensions :code]))))
    (is (zero? @calls))
    (is (false? (:ok? (g/budget-report p {:depth 1}))))
    (is (false? (:ok? (g/budget-report p {:response-nodes 0}))))
    (is (thrown? clojure.lang.ExceptionInfo (g/budget-report p {:sql-statements 1})))
    (is (thrown? clojure.lang.ExceptionInfo (g/budget-report p {:step-calls -1})))
    (let [batch (board calls true)
          run (g/analyze batch query opts)]
      (is (= {:users [{:score 1} {:score 2}]} (get-in run [:response :data])))
      (is (= 1 @calls))
      (is (= 2 (get-in (g/budget-report (g/explain batch query) limits) [:usage :step-calls])))
      (is (= {:phase :measured :ok? false
              :usage {:step-calls 2 :sql-statements 0 :external-requests 3}
              :violations [{:dimension :external-requests :value 3 :limit 1}]}
             (g/budget-report run {:step-calls 2 :sql-statements 0 :external-requests 1} 3)))
      (is (thrown? clojure.lang.ExceptionInfo (g/budget-report run {:external-requests 1})))
      (is (thrown? clojure.lang.ExceptionInfo (g/budget-report (g/analyze batch "{ missing }") {}))))))


(deftest ring-budget-test
  (let [calls (atom 0)
        schema (board calls true)
        handler (g/ring-handler {:schema schema :allow-batch? true :budget {:depth 2 :step-calls 3}})
        req {:request-method :post :headers {"content-type" "application/json"}}
        batch (assoc req :body (json/write-str [{:query query} {:query query}]))]
    (testing "all plans must fit together, even when middleware planned them"
      (doseq [h [handler ((g/wrap-plan schema {:allow-batch? true}) handler)]]
        (let [r (h batch)]
          (is (= 400 (:status r)))
          (is (= "BUDGET_EXCEEDED" (get-in (json/read-str (:body r) :key-fn keyword)
                                           [:errors 0 :extensions :code])))))
      (is (zero? @calls)))
    (is (= 200 (:status (handler (assoc req :body (json/write-str {:query query}))))))
    (is (= 1 @calls))))
