(ns grafir.review
  "Rehearse all registered documents against a candidate schema without execution."
  (:require
    [grafir.budget :as budget]
    [grafir.plan :as plan]
    [grafir.report :as report]))


(defn- union-changes
  [before after]
  (let [paths (sort-by pr-str (into (set (keys before)) (keys after)))]
    (into []
          (keep (fn [path]
                  (let [a (get before path)
                        b (get after path)]
                    (when (not= a b)
                      (let [known (set (:unselected a))]
                        (assoc path :before a :after b
                               :newly-unselected (filterv (complement known) (:unselected b))))))))
          paths)))


(defn- attempt
  [schema document opts]
  (try
    {:plan (plan/explain schema document opts)}
    (catch clojure.lang.ExceptionInfo e
      ;; Messages and validation errors can contain literals or variables.
      (if-let [kind (:grafir/error-kind (ex-data e))]
        {:error kind}
        (throw e)))))


(defn- review-case
  [store after entry op scenario limits]
  (let [before (:schema store)
        opts (cond-> (assoc (select-keys scenario [:ctx :variables]) :operation-name (:name op))
               (some? (:limits store)) (assoc :limits (:limits store)))
        id {:document (:trusted/id entry) :operation (:name op) :scenario (:label scenario)}
        baseline (attempt before entry opts)
        ;; Validation on the old schema is not evidence about the new one.
        candidate (attempt after (:source entry) opts)]
    (if (or (:error baseline) (:error candidate))
      (assoc id :status (if (:error baseline) :invalid-baseline :incompatible)
             :before-error (:error baseline) :after-error (:error candidate))
      (let [a (:plan baseline)
            b (:plan candidate)
            diff (report/plan-diff a b)
            unions (union-changes (report/union-coverage before a)
                                  (report/union-coverage after b))
            violations (:violations (budget/budget-report b limits))
            findings (cond-> []
                       (some (comp seq :newly-unselected) unions) (conj :unselected-variant)
                       (some :batching-regression? (get-in diff [:fields :changed])) (conj :lost-batching)
                       (:authorization diff) (conj :authorization-change)
                       (pos? (get-in diff [:cost-bound :delta] 0)) (conj :cost-increase)
                       (seq violations) (conj :over-budget))]
        (cond-> (assoc id :status (if (or (:changed? diff) (seq unions) (seq violations))
                                    :review :unchanged))
          (:changed? diff) (assoc :diff diff)
          (seq unions) (assoc :unions unions)
          (seq violations) (assoc :violations violations)
          (seq findings) (assoc :findings findings))))))


(defn review-operations
  [store candidate {:keys [scenarios budget] :or {scenarios [{:label :default}] budget {}}}]
  (when-not (and (:trusted/store? store) (seq (:entries store)))
    (throw (ex-info "Expected a nonempty baseline trusted store" {})))
  (when-not (and (vector? scenarios) (seq scenarios)
                 (every? #(or (keyword? (:label %)) (string? (:label %))) scenarios)
                 (= (count scenarios) (count (distinct (map :label scenarios)))))
    (throw (ex-info "Expected nonempty scenarios with distinct labels" {})))
  (let [entries (->> (:entries store) vals (distinct) (sort-by :trusted/id))
        rows (vec (for [entry entries
                        op (:trusted/operations entry)
                        scenario scenarios]
                    (review-case store candidate entry op scenario budget)))]
    {:summary (frequencies (map :status rows))
     :checks rows}))


(defn check!
  "Clojure CLI entry point. The supplied symbols name trusted application
   vars containing a baseline store and candidate schema."
  [{:keys [store candidate] :as opts}]
  (let [result (review-operations (var-get (requiring-resolve store))
                                  (var-get (requiring-resolve candidate))
                                  (dissoc opts :store :candidate))]
    (prn result)
    (when (some #(not= :unchanged (:status %)) (:checks result))
      (throw (ex-info "Operation review requires attention" (:summary result))))))
