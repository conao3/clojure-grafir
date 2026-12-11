(ns grafir.pg.adapter
  "Implementation of grafir.adapter/DataSourceAdapter for PostgreSQL (:pg)."
  (:require
    [grafir.adapter :as adapter]
    [grafir.auth :as auth]
    [grafir.pg.exec :as pg-exec]
    [grafir.pg.sql :as pg-sql]
    [grafir.pg.types :as types]
    [grafir.schema.core :as schema]))


(defn- validate-table-spec!
  [table-spec]
  (if (map? table-spec)
    (do
      (when-let [s (:schema table-spec)]
        (types/validate-ident! s))
      (types/validate-ident! (:table table-spec))
      table-spec)
    (do
      (types/validate-ident! table-spec)
      table-spec)))


(defn- validate-join-spec!
  [join-spec]
  (when-not (map? join-spec)
    (throw (ex-info (str "Invalid :pg/join specification: " (pr-str join-spec))
                    {:grafir/error :invalid-join-spec
                     :join join-spec})))
  (let [{:keys [through parent-col child-col child-pk]} join-spec]
    (when-not (and through parent-col child-col)
      (throw (ex-info ":pg/join requires :through, :parent-col, and :child-col"
                      {:grafir/error :invalid-join-spec
                       :join join-spec})))
    (validate-table-spec! through)
    (types/validate-ident! parent-col)
    (types/validate-ident! child-col)
    (when (some? child-pk)
      (types/validate-ident! child-pk))
    join-spec))


(defn- validate-filters-spec!
  [filters-spec]
  (when-not (map? filters-spec)
    (throw (ex-info (str ":pg/filters must be a map, got: " (pr-str filters-spec))
                    {:grafir/error :invalid-filter-spec})))
  (doseq [[fk fspec] filters-spec]
    (let [col (if (map? fspec) (or (:column fspec) fk) fspec)]
      (types/validate-ident! col))
    (when (map? fspec)
      (when-let [op (:op fspec)]
        (when-not (contains? pg-sql/supported-filter-ops op)
          (throw (ex-info (str "Unsupported filter operator " (pr-str op) " on " fk)
                          {:grafir/error :invalid-filter-op
                           :filter fk
                           :op op}))))
      (when-let [ops (:ops fspec)]
        (doseq [op ops]
          (when-not (contains? pg-sql/supported-filter-ops op)
            (throw (ex-info (str "Unsupported filter operator " (pr-str op) " on " fk)
                            {:grafir/error :invalid-filter-op
                             :filter fk
                             :op op})))))
      (when-let [pt (:pg-type fspec)]
        (types/validate-pg-type! pt))))
  filters-spec)


(defn- validate-sorts-spec!
  [sorts-spec]
  (cond
    (map? sorts-spec)
    (doseq [[sk sspec] sorts-spec]
      (if (map? sspec)
        (do
          (types/validate-ident! (or (:column sspec) sk))
          (when-let [pt (:pg-type sspec)]
            (types/validate-pg-type! pt)))
        (types/validate-ident! sspec)))

    (or (set? sorts-spec) (sequential? sorts-spec))
    (doseq [sk sorts-spec]
      (types/validate-ident! sk))

    :else
    (throw (ex-info (str "Invalid :pg/sorts specification: " (pr-str sorts-spec))
                    {:grafir/error :invalid-sort-spec})))
  sorts-spec)


(defn- collect-masked-info
  [fields]
  (reduce-kv
    (fn [acc fk fdef]
      (if (= :mask (:on-deny fdef))
        (let [col (or (:pg/column fdef)
                      (get-in fdef [:adapter-meta :pg/column])
                      fk)]
          (-> acc
              (update :masked-fields conj fk)
              (update :masked-columns conj col)))
        acc))
    {:masked-fields #{}
     :masked-columns #{}}
    fields))


(defn- extract-masked-set
  [field-ir auth-meta]
  (into #{}
        (concat
          (:masked-fields auth-meta)
          (:masked-columns auth-meta)
          (:pg/masked-fields auth-meta)
          (:pg/masked-columns auth-meta)
          (:pg/masked-fields field-ir)
          (:pg/masked-columns field-ir)
          (get-in field-ir [:adapter-meta :pg/masked-fields])
          (get-in field-ir [:adapter-meta :pg/masked-columns])
          (get-in field-ir [:target-type :adapter-meta :pg/masked-fields])
          (get-in field-ir [:target-type :adapter-meta :pg/masked-columns]))))


(defn- extract-sort-key
  [sort-arg]
  (cond
    (map? sort-arg) (:by sort-arg)
    (vector? sort-arg) (first sort-arg)
    (keyword? sort-arg) sort-arg
    :else nil))


(defn- resolve-sort-column
  [sorts-spec sort-key]
  (cond
    (map? sorts-spec)
    (let [entry (get sorts-spec sort-key)]
      (cond
        (map? entry) (or (:column entry) sort-key)
        (keyword? entry) entry
        :else sort-key))
    :else sort-key))


(defn- extract-field-types
  [columns col-types]
  (let [from-cols (reduce (fn [acc col]
                            (if (and (map? col) (:pg-type col))
                              (let [k (or (:field col) (:name col) (:column col))]
                                (assoc acc k (:pg-type col)))
                              acc))
                          {}
                          columns)]
    (merge col-types from-cols)))


(defn- pg-field-kind
  "Plans a :pg field: :root for a root field over a table, :child for a nested
   relation (:pg/fk, :pg/join, or :pg/table) or an object type over a table,
   and nil for a plain column."
  [{:keys [level field-def target-type-def]}]
  (let [fmeta (:adapter-meta field-def)
        tmeta (:adapter-meta target-type-def)
        table (or (:pg/table fmeta) (:pg/table tmeta))
        has-relation? (or (some? (:pg/fk fmeta))
                          (some? (:pg/join fmeta))
                          (some? (:pg/table fmeta)))]
    (cond
      (and (zero? (long level)) (some? table))
      :root

      (and (pos? (long level))
           (or has-relation?
               (and (= :object (:kind target-type-def)) (some? table))))
      :child

      :else nil)))


(defn- pg-parent-key
  [{:keys [field-def parent-type-def]}]
  (or (get-in field-def [:adapter-meta :pg/parent-key])
      (get-in parent-type-def [:adapter-meta :pg/pk])
      :id))


(defn- collect-col-types
  [target-type-def]
  (let [pk (or (get-in target-type-def [:adapter-meta :pg/pk]) :id)
        pk-type (get-in target-type-def [:adapter-meta :pg/pk-type])
        from-fields (reduce-kv
                      (fn [acc fk fdef]
                        (if-let [pt (get-in fdef [:adapter-meta :pg/type])]
                          (let [col (or (get-in fdef [:adapter-meta :pg/column]) fk)]
                            (assoc acc fk pt col pt))
                          acc))
                      {}
                      (:fields target-type-def))]
    (cond-> from-fields
      (some? pk-type) (assoc pk pk-type))))


(defn- build-columns
  "Builds the :columns vector for a step from the selected child shape fields."
  [target-type-def selection]
  (let [type-fields (:fields target-type-def)
        pk (or (get-in target-type-def [:adapter-meta :pg/pk]) :id)
        seen (volatile! #{})
        cols (volatile! [])
        add-col! (fn [fkw]
                   (when-not (contains? @seen fkw)
                     (when-let [fdef (get type-fields fkw)]
                       ;; Only scalar/enum or direct column fields (not child relation steps)
                       (when-not (or (get-in fdef [:adapter-meta :pg/fk])
                                     (get-in fdef [:adapter-meta :pg/join])
                                     (:resolve fdef)
                                     (:batch-resolve fdef))
                         (vswap! seen conj fkw)
                         (let [fmeta (:adapter-meta fdef)
                               col-spec (cond-> {:field fkw
                                                 :column (or (:pg/column fmeta) fkw)}
                                          (:pg/type fmeta) (assoc :pg-type (:pg/type fmeta))
                                          (some? (:auth fdef)) (assoc :auth (:auth fdef)
                                                                      :on-deny (:on-deny fdef)))]
                           (vswap! cols conj col-spec))))))]
    (doseq [sf selection]
      (when-not (:meta-field? sf)
        (add-col! (:field-name sf))))
    ;; Ensure at least one column (the pk) is always selected
    (when (empty? @cols)
      (if (contains? type-fields pk)
        (add-col! pk)
        (vswap! cols conj {:field pk :column pk})))
    @cols))


(defn- derive-step-ctx
  "Derives the flat :pg step keys from grafir's adapter-agnostic step-ctx
   (:field-def, :target-type-def, :parent-type-def, :selection)."
  [step-ctx]
  (if-not (contains? step-ctx :field-def)
    step-ctx
    (let [{:keys [field-def target-type-def parent-type-def selection kind parent-key-field]} step-ctx
          fmeta (:adapter-meta field-def)
          tmeta (:adapter-meta target-type-def)
          child? (= :child kind)
          derived (cond-> {:table (or (:pg/table fmeta) (:pg/table tmeta))
                           :pk (or (:pg/pk tmeta) :id)
                           :pk-type (:pg/pk-type tmeta)
                           :columns (build-columns target-type-def selection)
                           :col-types (collect-col-types target-type-def)
                           :row-authz (or (:pg/row-authz fmeta) (:pg/row-authz tmeta))
                           :filters-spec (:pg/filters fmeta)
                           :sorts-spec (:pg/sorts fmeta)}
                    child?
                    (assoc :fk (:pg/fk fmeta)
                           :join (:pg/join fmeta)
                           :parent-key-type (or (:pg/parent-key-type fmeta)
                                                (get-in parent-type-def [:adapter-meta :pg/pk-type])
                                                (get-in parent-type-def [:fields parent-key-field :adapter-meta :pg/type]))))]
      (merge derived step-ctx))))


(defrecord PgAdapter
  [opts]

  adapter/PlanningAdapter

  (plan-field-kind
    [_ field-info]
    (pg-field-kind field-info))


  (plan-parent-key
    [_ field-info]
    (pg-parent-key field-info))


  adapter/DataSourceAdapter

  (compile-type
    [_ type-name type-def schema-opts]
    (let [policies (:policies schema-opts)
          table (:pg/table type-def)
          pg-schema (:pg/schema type-def)
          pk (or (:pg/pk type-def) :id)
          pk-type (:pg/pk-type type-def)
          row-authz (:pg/row-authz type-def)
          {:keys [masked-fields masked-columns]} (collect-masked-info (:fields type-def))]
      (when (some? pg-schema)
        (types/validate-ident! pg-schema))
      (when (some? table)
        (validate-table-spec! table))
      (types/validate-ident! pk)
      (when (some? pk-type)
        (types/validate-pg-type! pk-type))
      (when (some? row-authz)
        (auth/validate-rule row-authz policies))
      (cond-> {:pg/type-name type-name
               :pg/pk pk
               :pg/masked-fields masked-fields
               :pg/masked-columns masked-columns}
        (some? table) (assoc :pg/table (if (and pg-schema (not (map? table)))
                                         {:schema pg-schema :table table}
                                         table))
        (some? pk-type) (assoc :pg/pk-type pk-type)
        (some? row-authz) (assoc :pg/row-authz row-authz))))


  (compile-field
    [_ type-name field-name field-def schema-opts]
    (let [policies (:policies schema-opts)
          field-type (:type field-def)
          on-deny (:on-deny field-def)]
      (when (and (= :mask on-deny) (schema/non-null-type? field-type))
        (throw (ex-info (str "Cannot use :on-deny :mask on Non-Null field "
                             (name type-name) "." (name field-name))
                        {:grafir/error :mask-on-non-null
                         :type type-name
                         :field field-name
                         :field-type field-type})))
      (let [pg-col (:pg/column field-def)
            pg-type (:pg/type field-def)
            pg-table (:pg/table field-def)
            pg-fk (:pg/fk field-def)
            pg-parent-key (:pg/parent-key field-def)
            pg-parent-key-type (:pg/parent-key-type field-def)
            pg-join (:pg/join field-def)
            pg-filters (:pg/filters field-def)
            pg-sorts (:pg/sorts field-def)
            pg-pagination (:pg/pagination field-def)
            pg-row-authz (:pg/row-authz field-def)]
        (when (some? pg-col)
          (types/validate-ident! pg-col))
        (when (some? pg-type)
          (types/validate-pg-type! pg-type))
        (when (some? pg-table)
          (validate-table-spec! pg-table))
        (when (some? pg-fk)
          (types/validate-ident! pg-fk))
        (when (some? pg-parent-key)
          (types/validate-ident! pg-parent-key))
        (when (some? pg-parent-key-type)
          (types/validate-pg-type! pg-parent-key-type))
        (when (some? pg-join)
          (validate-join-spec! pg-join))
        (when (some? pg-filters)
          (validate-filters-spec! pg-filters))
        (when (some? pg-sorts)
          (validate-sorts-spec! pg-sorts))
        (when (some? pg-pagination)
          (let [modes (if (coll? pg-pagination) (set pg-pagination) #{pg-pagination})]
            (doseq [m modes]
              (when-not (contains? #{:offset :cursor} m)
                (throw (ex-info (str "Unsupported :pg/pagination mode: " (pr-str m))
                                {:grafir/error :invalid-pagination-mode
                                 :mode m}))))))
        (when (some? pg-row-authz)
          (auth/validate-rule pg-row-authz policies))
        (cond-> {:pg/column (or pg-col field-name)}
          (some? pg-type) (assoc :pg/type pg-type)
          (some? pg-table) (assoc :pg/table pg-table)
          (some? pg-fk) (assoc :pg/fk pg-fk)
          (some? pg-parent-key) (assoc :pg/parent-key pg-parent-key)
          (some? pg-parent-key-type) (assoc :pg/parent-key-type pg-parent-key-type)
          (some? pg-join) (assoc :pg/join pg-join)
          (some? pg-filters) (assoc :pg/filters pg-filters)
          (some? pg-sorts) (assoc :pg/sorts pg-sorts)
          (some? pg-pagination) (assoc :pg/pagination pg-pagination)
          (some? pg-row-authz) (assoc :pg/row-authz pg-row-authz)))))


  (validate-plan-field
    [_ field-ir args auth-meta]
    (let [masked (extract-masked-set field-ir auth-meta)
          filters-spec (or (:pg/filters field-ir)
                           (get-in field-ir [:adapter-meta :pg/filters])
                           {})
          sorts-spec (or (:pg/sorts field-ir)
                         (get-in field-ir [:adapter-meta :pg/sorts])
                         {})
          filter-arg (:filter args)
          sort-arg (:sort args)
          cursor-arg (or (:cursor args) (:after args))]
      (when (seq masked)
        ;; Check :filter arguments
        (when (map? filter-arg)
          (doseq [fk (keys filter-arg)]
            (let [fspec (get filters-spec fk)
                  col (cond
                        (map? fspec) (or (:column fspec) fk)
                        (keyword? fspec) fspec
                        :else fk)]
              (when (or (contains? masked fk) (contains? masked col))
                (throw (ex-info (str "Cannot filter on masked column: " (pr-str col))
                                {:grafir/error :masked-column-in-filter
                                 :filter fk
                                 :column col}))))))
        ;; Check :sort arguments
        (when (some? sort-arg)
          (let [sk (extract-sort-key sort-arg)
                col (resolve-sort-column sorts-spec sk)]
            (when (or (contains? masked sk) (contains? masked col))
              (throw (ex-info (str "Cannot sort on masked column: " (pr-str col))
                              {:grafir/error :masked-column-in-sort
                               :sort sk
                               :column col})))))
        ;; Check :cursor / :after arguments against active sort or explicit cursor column
        (when (some? cursor-arg)
          (let [active-sort-key (or (extract-sort-key sort-arg)
                                    (:pg/default-sort field-ir)
                                    (get-in field-ir [:adapter-meta :pg/default-sort])
                                    (:pg/pk field-ir)
                                    (get-in field-ir [:target-type :adapter-meta :pg/pk])
                                    :id)
                active-sort-col (resolve-sort-column sorts-spec active-sort-key)]
            (when (or (contains? masked active-sort-key)
                      (contains? masked active-sort-col))
              (throw (ex-info (str "Cannot use cursor pagination over masked column: " (pr-str active-sort-col))
                              {:grafir/error :masked-column-in-cursor
                               :column active-sort-col}))))))
      :ok))


  (plan-step
    [_ step-ctx]
    (let [step-ctx (derive-step-ctx step-ctx)
          child? (or (= :child (:kind step-ctx))
                     (some? (:fk step-ctx))
                     (some? (:join step-ctx)))
          args (or (:args step-ctx) {})
          sql-spec {:table (:table step-ctx)
                    :pk (or (:pk step-ctx) :id)
                    :pk-type (:pk-type step-ctx)
                    :columns (:columns step-ctx)
                    :row-authz (:row-authz step-ctx)
                    :ctx (:ctx step-ctx)
                    :policies (:policies step-ctx)
                    :filters-spec (:filters-spec step-ctx)
                    :filter (or (:filter step-ctx) (:filter args))
                    :sorts-spec (:sorts-spec step-ctx)
                    :sort (or (:sort step-ctx) (:sort args))
                    :cursor (or (:cursor step-ctx) (:cursor args) (:after args))
                    :limit (or (:limit step-ctx) (:limit args) (:first args))
                    :field-max (or (:field-max step-ctx) 100)
                    :offset (or (:offset step-ctx) (:offset args))
                    :cardinality (or (:cardinality step-ctx) :many)
                    :col-types (:col-types step-ctx)
                    :fk (:fk step-ctx)
                    :join (:join step-ctx)
                    :parent-key-type (:parent-key-type step-ctx)
                    :parent-keys (:parent-keys step-ctx)}
          sql-vec (if child?
                    (pg-sql/compile-child-batch-select sql-spec)
                    (pg-sql/compile-root-select sql-spec))
          field-types (extract-field-types (:columns step-ctx) (:col-types step-ctx))]
      (cond-> {:step/id (or (:step/id step-ctx) 0)
               :step/level (or (:step/level step-ctx) 0)
               :step/depends-on (vec (:step/depends-on step-ctx))
               :step/kind (if child? :pg/batch-select :pg/root-select)
               :step/adapter :pg
               :pg/sql sql-vec
               :pg/table (:table step-ctx)
               :pg/field-types field-types
               :pg/cardinality (or (:cardinality step-ctx) :many)}
        child? (assoc :pg/parent-key-field (or (:parent-key-field step-ctx) :id)
                      :pg/parent-key-type (:parent-key-type step-ctx)
                      :step/batch? true
                      :step/batch-parent-key (or (:parent-key-field step-ctx) :id)))))


  (execute-step
    [_ exec-ctx step parent-rows]
    (let [merged-ctx (merge opts exec-ctx)]
      (pg-exec/execute-step merged-ctx step parent-rows))))


(defn make-adapter
  "Creates a PgAdapter instance implementing grafir.adapter/DataSourceAdapter."
  ([]
   (make-adapter {}))
  ([opts]
   (->PgAdapter (or opts {}))))
