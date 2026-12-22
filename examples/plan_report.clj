;; From the repository root: clojure -M examples/plan_report.clj
(ns plan-report
  (:require
    [clojure.pprint :refer [print-table]]
    [grafir.core :as grafir]))


(set! *warn-on-reflection* true)


(defn offline
  [& _]
  (throw (AssertionError. "The demo must never call a resolver")))


(defn example-schema
  [loader]
  (grafir/compile-schema
    {:types {:User {:fields {:id {:type :ID}
                             :detail {:type :String :resolve offline}
                             :score {:type [:non-null :Int] loader offline}}}
             :Query {:fields {:users {:type [:list [:non-null :User]]
                                      :args {:limit {:type :Int}}
                                      :max 100 :resolve offline}}}
             :Mutation {:fields {:save {:type [:non-null :User]
                                        :auth :allow :resolve offline}}}}}))


(defn review
  [loader query]
  (let [report (grafir/plan-report (grafir/explain (example-schema loader) query))]
    (println query)
    (println "Cost bound:" (:cost-bound report) " Authorization:" (:authorization report))
    (print-table [:path :step :max-parents :null-at :rollback-null-at] (:fields report))))


(doseq [loader [:resolve :batch-resolve]]
  (review loader "query Leaderboard { users(limit: 50) { id score } }"))


(review :resolve "mutation Save { save { id detail } }")
