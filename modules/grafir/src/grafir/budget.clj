(ns grafir.budget
  "Static admission and measured work are separate checks. Neither executes a plan."
  (:require
    [grafir.report :as report]))


(defn planned
  [plan]
  (let [projection (report/plan-report plan)
        steps (into {} (map (juxt :step/id identity)) (:plan/steps plan))]
    {:response-nodes (:cost-bound projection)
     :depth (:depth projection)
     :step-calls (reduce +' 0
                         (for [{:keys [step/id max-parents batch?]} (:fields projection)
                               :when (some? id)]
                           ;; Abstract parents can split into one group per concrete type.
                           (if (and batch? (:step/concrete-parent? (steps id)))
                             (min 1 max-parents)
                             max-parents)))}))


(defn- check
  [phase usage limits]
  (when-not (and (map? limits)
                 (every? (fn [[k n]] (and (contains? usage k) (nat-int? n))) limits))
    (throw (ex-info "Budget requires known dimensions with non-negative integer limits"
                    {:phase phase :available (sort (keys usage))})))
  (let [violations (into []
                         (keep (fn [[k limit]]
                                 (let [value (usage k)]
                                   (when (> value limit)
                                     {:dimension k :value value :limit limit}))))
                         (sort-by key limits))]
    {:phase phase :usage usage :violations violations :ok? (empty? violations)}))


(defn budget-report
  ([input limits]
   (budget-report input limits nil))
  ([input limits external-requests]
   (cond
     (:plan/version input)
     (do
       (when (some? external-requests)
         (throw (ex-info "External counts require an analysis" {})))
       (check :planned (planned input) limits))

     (and (:report input) (vector? (:steps input)))
     (let [steps (:steps input)]
       (when-not (or (nil? external-requests) (nat-int? external-requests))
         (throw (ex-info "Invalid external request count" {})))
       (check :measured (cond-> {:step-calls (reduce +' 0 (map :calls steps))
                                 :sql-statements (reduce +' 0 (map :statements steps))}
                          (some? external-requests) (assoc :external-requests external-requests))
              limits))

     :else (throw (ex-info "Expected a plan or analysis with a successful planning phase" {})))))


(defn enforce!
  "Sum work across a request and keep the deepest operation. Never run a partial batch."
  [plans limits]
  (let [usage (reduce (fn [acc plan]
                        (let [work (planned plan)]
                          (-> (merge-with +' acc work)
                              (assoc :depth (max (:depth acc) (:depth work))))))
                      {:depth 0 :response-nodes 0 :step-calls 0}
                      plans)
        result (check :planned usage limits)]
    (when-not (:ok? result)
      (throw (ex-info "Operation exceeds execution budget"
                      {:grafir/error-kind :cost-limit
                       :grafir/public? true
                       :grafir/http-status 400
                       :extensions {:code "BUDGET_EXCEEDED"
                                    :violations (:violations result)}})))))
