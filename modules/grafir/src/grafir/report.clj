(ns grafir.report
  "Offline review of a Grafir Plan IR. Only public selections and an explicit
   subset of plan attributes are included."
  (:require
    [grafir.schema.core :as schema]))


(defn- child-scope
  "Each list adds an index to the response path. Its items have their own
   nullability, independent of the list's nullability."
  [scope field]
  (loop [scope scope
         t (:type field)]
    (let [t (if (schema/non-null-type? t) (second t) t)]
      (if (schema/list-type? t)
        (let [item (second t)
              path (conj (:path scope) :*)]
          (recur (cond-> (-> scope
                             (assoc :path path)
                             (update :max-parents *' (:list-max field)))
                   (not (schema/non-null-type? item)) (assoc :null-at path))
                 item))
        scope))))


(defn- field-rows
  [steps scope fields]
  (mapcat
    (fn [field]
      (let [path (conj (:path scope) (:response-name field))
            null-at (if (:non-null? field) (:null-at scope) path)
            step (get steps (:step/id field))
            row (cond-> {:path path
                         :field [(:parent-type field) (:field-name field)]
                         :max-parents (:max-parents scope)
                         :null-at null-at}
                  step (assoc :step (:step/kind step) :step/id (:step/id step))
                  (or (:step/batch? step) (= :batch-resolve (:step/kind step))) (assoc :batch? true)
                  (:type-conditions field) (assoc :type-conditions (:type-conditions field))
                  (:rollback-null-at scope) (assoc :rollback-null-at (:rollback-null-at scope)))
            child (cond-> (assoc scope :path path :null-at null-at)
                    (= :mutation (:step/kind step)) (assoc :rollback-null-at null-at))]
        (cons row
              (when (seq (:children field))
                (field-rows steps (child-scope child field) (:children field))))))
    (remove :internal? fields)))


(defn plan-report
  "Summarizes a v1 plan without running it. See grafir.core/plan-report."
  [plan]
  (when-not (= 1 (:plan/version plan))
    (throw (ex-info "Expected a Grafir v1 plan from explain" {})))
  (let [steps (into {} (map (juxt :step/id identity)) (:plan/steps plan))
        auth (:plan/auth plan)]
    {:operation (:plan/operation plan)
     :cost-bound (:plan/cost-bound plan)
     :depth (:plan/depth plan)
     :authorization (:status auth)
     :checks (mapv #(select-keys % [:path :type :field :static :on-deny]) (:predicates auth))
     :fields (vec (field-rows steps
                              {:path [] :null-at [] :max-parents 1}
                              (:fields (:plan/shape plan))))}))
