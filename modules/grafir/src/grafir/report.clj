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
  [project-row steps scope fields]
  (mapcat
    (fn [field]
      (let [path (conj (:path scope) (:response-name field))
            null-at (if (:non-null? field) (:null-at scope) path)
            step (get steps (:step/id field))
            branches (cond-> (:branches scope)
                       (seq (:type-conditions field))
                       (conj {:path path :type-conditions (:type-conditions field)}))
            row (cond-> {:path path
                         :field [(:parent-type field) (:field-name field)]
                         :max-parents (:max-parents scope)
                         :null-at null-at}
                  step (assoc :step (:step/kind step) :step/id (:step/id step))
                  (or (:step/batch? step) (= :batch-resolve (:step/kind step))) (assoc :batch? true)
                  (:type-conditions field) (assoc :type-conditions (:type-conditions field))
                  (:rollback-null-at scope) (assoc :rollback-null-at (:rollback-null-at scope)))
            child (cond-> (assoc scope :path path :null-at null-at :branches branches)
                    (= :mutation (:step/kind step)) (assoc :rollback-null-at null-at))]
        (cons (project-row row field step branches)
              (when (seq (:children field))
                (field-rows project-row steps (child-scope child field) (:children field))))))
    (remove :internal? fields)))


(defn- inspect-plan
  [plan project-row]
  (when-not (= 1 (:plan/version plan))
    (throw (ex-info "Expected a Grafir v1 plan from explain" {})))
  (let [steps (into {} (map (juxt :step/id identity)) (:plan/steps plan))
        auth (:plan/auth plan)]
    {:operation (:plan/operation plan)
     :cost-bound (:plan/cost-bound plan)
     :depth (:plan/depth plan)
     :authorization (:status auth)
     :checks (mapv #(select-keys % [:path :type :field :static :on-deny]) (:predicates auth))
     :fields (vec (field-rows project-row steps
                              {:path [] :null-at [] :max-parents 1 :branches []}
                              (:fields (:plan/shape plan))))}))


(defn plan-report
  "Summarizes a v1 plan without running it. See grafir.core/plan-report."
  [plan]
  (inspect-plan plan (fn [row & _] row)))


(defn- diff-row
  [row field step branches]
  (cond-> (-> row
              (dissoc :step/id :type-conditions)
              (assoc :type (:type field) :static-auth (:static-auth field)))
    (seq branches) (assoc :branches branches)
    (:list? field) (assoc :list-max (:list-max field))
    (not (keyword? (:step row))) (dissoc :step)
    (keyword? (:step/adapter step)) (assoc :adapter (:step/adapter step))))


(defn- value-change
  [before after]
  (when (not= before after)
    {:before before :after after}))


(defn- number-change
  [before after]
  (when-let [change (value-change before after)]
    (assoc change :delta (-' after before))))


(defn- check-difference
  [left right]
  (into []
        (mapcat (fn [check]
                  (repeat (- (get left check) (get right check 0)) check)))
        (sort-by (juxt :path :type :field :static :on-deny) (keys left))))


(defn- authorization-changes
  [before after]
  (let [old-checks (frequencies (:checks before))
        new-checks (frequencies (:checks after))
        added (check-difference new-checks old-checks)
        removed (check-difference old-checks new-checks)
        checks (cond-> {} (seq added) (assoc :added added) (seq removed) (assoc :removed removed))
        status (value-change (:authorization before) (:authorization after))]
    (cond-> {}
      status (assoc :status status)
      (seq checks) (assoc :checks checks))))


(defn- index-fields
  [fields]
  (into {} (map (juxt #(select-keys % [:path :branches]) identity)) fields))


(defn- field-order
  [{:keys [path branches]}]
  [(mapv str path)
   (mapv (fn [branch] [(mapv str (:path branch)) (:type-conditions branch)]) branches)])


(defn- row-change
  [identity before after]
  (let [attributes (into (set (keys before)) (keys after))
        changes (into (sorted-map)
                      (keep (fn [attr]
                              (when-let [change (value-change (get before attr) (get after attr))]
                                [attr change])))
                      attributes)]
    (when (seq changes)
      (cond-> (assoc identity :changes changes)
        (and (:batch? before) (or (:step after) (:adapter after)) (not (:batch? after)))
        (assoc :batching-regression? true)))))


(defn- field-changes
  [before after]
  (let [old-fields (index-fields before)
        new-fields (index-fields after)
        identities (sort-by field-order (into (set (keys old-fields)) (keys new-fields)))]
    (reduce (fn [delta identity]
              (let [old (get old-fields identity)
                    new (get new-fields identity)]
                (cond
                  (nil? old) (update delta :added (fnil conj []) new)
                  (nil? new) (update delta :removed (fnil conj []) old)
                  :else (if-let [change (row-change identity old new)]
                          (update delta :changed (fnil conj []) change)
                          delta))))
            {}
            identities)))


(defn- mutation-order
  [report]
  (when (= :mutation (get-in report [:operation :type]))
    (into [] (comp (map :path) (filter #(= 1 (count %))) (map first)) (:fields report))))


(defn plan-diff
  "Compares the public projections of two v1 plans. See grafir.core/plan-diff."
  [before after]
  (let [before (inspect-plan before diff-row)
        after (inspect-plan after diff-row)
        operation (value-change (:operation before) (:operation after))
        cost (number-change (:cost-bound before) (:cost-bound after))
        depth (number-change (:depth before) (:depth after))
        authorization (authorization-changes before after)
        fields (field-changes (:fields before) (:fields after))
        order (value-change (mutation-order before) (mutation-order after))
        changes (cond-> {}
                  operation (assoc :operation operation)
                  cost (assoc :cost-bound cost)
                  depth (assoc :depth depth)
                  (seq authorization) (assoc :authorization authorization)
                  (seq fields) (assoc :fields fields)
                  order (assoc :mutation-order order))]
    (assoc changes :changed? (boolean (seq changes)))))


(defn union-coverage
  "Index selected unions by the same response identity as plan-diff. An
   applicable selection of __typename alone carries no member payload."
  [compiled plan]
  (letfn [(payload?
            [member child]
            (and (not= :__typename (:field-name child))
                 (not (:internal? child))
                 (every? #(schema/subtype? compiled member %) (:type-conditions child))))
          (project
            [row field _ branches]
            (let [named (schema/unwrap-type (:type field))
                  t (schema/get-type compiled named)]
              (when (= :union (:kind t))
                (let [members (sort (:members t))]
                  [(cond-> {:path (:path row)} (seq branches) (assoc :branches branches))
                   {:type named
                    :members (vec members)
                    :unselected (filterv (fn [m] (not-any? #(payload? m %) (:children field))) members)}]))))]
    (into {} (keep identity) (:fields (inspect-plan plan project)))))
