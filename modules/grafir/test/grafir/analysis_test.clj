(ns grafir.analysis-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as g]))


(defn- sample
  [load-users]
  (g/compile-schema
    {:types {:Query {:fields {:users {:type [:list :User] :max 5 :resolve load-users}}}
             :User {:fields {:id {:type :ID}
                             :rank {:type :Int :resolve (fn [_ _ row] (inc (:n row)))}
                             :score {:type :Int :batch-resolve (fn [_ _ rows] (mapv :n rows))}}}}}))


(def query "{ leaders: users { id rank score } }")


(deftest actual-calls-and-distinct-parents
  (let [events (atom [])
        rows [{:id "1" :n 1} {:id "1" :n 1} {:id "2" :n 2}]
        schema (sample (constantly rows))
        result (g/analyze schema query {:ctx {:secret "private"} :on-event #(swap! events conj %)})
        {:keys [response steps report duration-ns]} result
        by-id (into {} (map (juxt :step-id identity)) steps)
        by-path (into {} (map (fn [f] [(:path f) (get by-id (:step/id f))])) (:fields report))]
    (is (= (g/execute schema query) response))
    (is (= 1 (:calls (by-path ["leaders"]))))
    (is (= 3 (:calls (by-path ["leaders" :* "rank"]))))
    (is (= 1 (:calls (by-path ["leaders" :* "score"]))))
    (is (= [2] (:batch-sizes (by-path ["leaders" :* "score"]))))
    (is (= [1 1 2] (mapv :score (get-in response [:data :leaders]))))
    (is (= 3 (count steps)))
    (is (every? #(<= 0 (:duration-ns %) duration-ns) steps))
    (is (= :complete (:event (last @events))))
    (is (not (re-find #"private" (pr-str result))))))


(deftest no-work-and-failed-work
  (let [schema (sample (constantly []))
        plan (g/explain schema query)]
    (testing "unreached steps stay in plan order"
      (is (= [1 0 0] (mapv :calls (:steps (g/analyze schema plan))))))
    (testing "the original executor enforces budgets before the report is exposed"
      (doseq [input [query plan "{ invalid }"]]
        (let [result (g/analyze schema input {:max-cost 0})]
          (is (seq (get-in result [:response :errors])))
          (is (nil? (:report result)))
          (is (empty? (:steps result))))))
    (testing "masked resolver errors count failing parents"
      (let [result (g/analyze (sample (constantly [{:n nil} {:n nil}])) query)]
        (is (= 2 (count (get-in result [:response :errors]))))
        (is (= 2 (reduce + (map :errors (:steps result)))))))))


(deftest execute-mutation-once
  (let [count! (atom 0)
        schema (g/compile-schema
                 {:types {:Query {:fields {:counter {:type :Int :resolve (fn [& _] @count!)}}}
                          :Mutation {:fields {:bump {:type :Int :auth :allow :resolve (fn [& _] (swap! count! inc))}}}}})
        result (g/analyze schema "mutation { bump }")]
    (is (= 1 @count!))
    (is (= {:data {:bump 1}} (:response result)))
    (is (= [1] (mapv :calls (:steps result))))))
