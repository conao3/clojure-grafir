(ns grafir.pg.adapter
  "Implementation of grafir.adapter/DataSourceAdapter for PostgreSQL (:pg),
   together with the optional PlanningAdapter, FieldValueAdapter, and
   OperationAdapter extensions."
  (:require
    [grafir.adapter :as adapter]
    [grafir.auth :as auth]
    [grafir.pg.exec :as pg-exec]
    [grafir.pg.sql :as pg-sql]
    [grafir.pg.sql.authz :as pg-sql-authz]
    [grafir.pg.sql.filter :as pg-sql-filter]
    [grafir.pg.sql.sort :as pg-sql-sort]
    [grafir.pg.types :as types]
    [grafir.schema.core :as schema]))


(defmacro ^:private with-type-mappers
  "Evaluates body with the adapter's custom :type-mappers bound."
  [opts & body]
  `(let [mappers# (:type-mappers ~opts)]
     (if (seq mappers#)
       (binding [types/*type-mappers* mappers#]
         ~@body)
       (do ~@body))))


;; ---------------------------------------------------------------------------
;; Schema compile-time validation
;; ---------------------------------------------------------------------------

(def ^:private input-limit-keys
  "Per-field client input limit keys (:in list size and :ilike pattern bounds)."
  [:pg/max-in-values :pg/max-ilike-length :pg/max-ilike-wildcards])


(defn- validate-input-limit!
  [k v context]
  (when-not (and (int? v)
                 (if (= :pg/max-ilike-wildcards k)
                   (not (neg? (long v)))
                   (pos? (long v))))
    (throw (ex-info (str "Invalid " k " on " context ": must be a "
                         (if (= :pg/max-ilike-wildcards k) "non-negative" "positive") " integer")
                    {:grafir/error :invalid-input-limit
                     :key k
                     :value v}))))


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


(defn- validate-filter-op!
  [fk op]
  (when-not (contains? pg-sql-filter/supported-filter-ops op)
    (throw (ex-info (str "Unsupported filter operator " (pr-str op) " on " fk)
                    {:grafir/error :invalid-filter-op
                     :filter fk
                     :op op}))))


(defn- validate-filters-spec!
  [filters-spec]
  (when-not (map? filters-spec)
    (throw (ex-info (str ":pg/filters must be a map, got: " (pr-str filters-spec))
                    {:grafir/error :invalid-filter-spec})))
  (doseq [[fk fspec] filters-spec]
    (let [col (if (map? fspec) (or (:column fspec) fk) fspec)]
      (types/validate-ident! col))
    (when (map? fspec)
      (let [has-op? (contains? fspec :op)
            has-ops? (contains? fspec :ops)
            op (:op fspec)
            ops (:ops fspec)]
        (when (and has-op? has-ops?)
          (throw (ex-info (str "Filter " fk " cannot specify both :op and :ops")
                          {:grafir/error :invalid-filter-spec
                           :filter fk})))
        (when (and (nil? op) (nil? ops))
          (throw (ex-info (str "Filter " fk " map specification must declare either :op or :ops")
                          {:grafir/error :invalid-filter-spec
                           :filter fk})))
        (when (some? op)
          (validate-filter-op! fk op))
        (when (some? ops)
          (when-not (and (coll? ops) (seq ops))
            (throw (ex-info (str "Filter " fk " :ops must be a non-empty collection of operators")
                            {:grafir/error :invalid-filter-spec
                             :filter fk})))
          (doseq [o ops]
            (validate-filter-op! fk o)))
        (when-let [cols (:columns fspec)]
          (when-not (and (sequential? cols) (seq cols))
            (throw (ex-info (str ":columns on filter " fk " must be a non-empty vector")
                            {:grafir/error :invalid-filter-spec
                             :filter fk})))
          (run! types/validate-ident! cols))
        (when (and (or (= :ilike-any op)
                       (and (coll? ops) (contains? (set ops) :ilike-any)))
                   (empty? (:columns fspec)))
          (throw (ex-info (str "Filter " fk " with :ilike-any requires :columns")
                          {:grafir/error :invalid-filter-spec
                           :filter fk})))
        (when-let [pt (:pg-type fspec)]
          (types/validate-pg-type! pt)))))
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


(defn- validate-args-spec!
  [type-name field-name args-spec field-args]
  (when-not (map? args-spec)
    (throw (ex-info (str ":pg/args must be a map on " (name type-name) "." (name field-name))
                    {:grafir/error :invalid-pg-args})))
  (doseq [[ak spec] args-spec]
    (when-not (contains? field-args ak)
      (throw (ex-info (str ":pg/args maps undeclared argument " (pr-str ak) " on "
                           (name type-name) "." (name field-name))
                      {:grafir/error :invalid-pg-args
                       :arg ak})))
    (let [{:keys [column op pg-type]} (pg-sql-filter/normalize-arg-spec ak spec)]
      (types/validate-ident! column)
      (when-not (contains? pg-sql-filter/supported-arg-ops op)
        (throw (ex-info (str "Unsupported :pg/args operator " (pr-str op) " on " (pr-str ak))
                        {:grafir/error :invalid-pg-args
                         :arg ak
                         :op op})))
      (when (some? pg-type)
        (types/validate-pg-type! pg-type))))
  args-spec)


(defn- normalize-pg-columns
  "Normalizes :pg/columns ({col pg-type} or {col {:pg/type t}}) into {col pg-type}."
  [pg-columns]
  (when-not (map? pg-columns)
    (throw (ex-info ":pg/columns must be a map of column keyword to PostgreSQL type"
                    {:grafir/error :invalid-pg-columns})))
  (into {}
        (map (fn [[col spec]]
               (types/validate-ident! col)
               (let [pt (if (map? spec) (or (:pg/type spec) (:pg-type spec)) spec)]
                 (types/validate-pg-type! pt)
                 [col pt])))
        pg-columns))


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


(defn- resolver-field?
  [fdef]
  (or (some? (:resolve fdef)) (some? (:batch-resolve fdef))))


(defn- raw-node-column-types
  "Extracts known column and field PostgreSQL types from a raw (uncompiled)
   node type definition in schema-opts :all-types."
  [node-raw pk pk-type]
  (let [raw-cols (reduce-kv
                   (fn [acc col spec]
                     (let [pt (if (map? spec) (or (:pg/type spec) (:pg-type spec)) spec)]
                       (cond-> acc (some? pt) (assoc col pt))))
                   {}
                   (:pg/columns node-raw))
        from-fields (reduce-kv
                      (fn [acc fk fdef]
                        (let [pt (:pg/type fdef)
                              col (or (:pg/column fdef) fk)]
                          (cond-> acc
                            (some? pt) (assoc fk pt col pt))))
                      raw-cols
                      (:fields node-raw))]
    (cond-> from-fields
      (some? pk-type) (assoc pk pk-type))))


(defn- validate-cursor-column-types!
  "Validates at schema compile time that a cursor-enabled :pg field has known
   PostgreSQL types for its primary key and every :pg/sorts column."
  [ctx-str type-name field-name field-def pg-sorts connection? all-types]
  (when (seq all-types)
    (let [target-name (schema/unwrap-type (:type field-def))
          target-raw (get all-types target-name)
          node-raw (if connection?
                     (let [edges-t (get-in target-raw [:fields :edges :type])
                           edge-raw (when edges-t (get all-types (schema/unwrap-type edges-t)))
                           node-t (get-in edge-raw [:fields :node :type])]
                       (when node-t (get all-types (schema/unwrap-type node-t))))
                     target-raw)]
      (when (map? node-raw)
        (let [pk (or (:pg/pk field-def) (:pg/pk node-raw) :id)
              pk-type (or (:pg/pk-type field-def) (:pg/pk-type node-raw))
              known-types (raw-node-column-types node-raw pk pk-type)]
          (when-not (contains? known-types pk)
            (throw (ex-info (str "Cursor pagination on " ctx-str
                                 " requires a known PostgreSQL type for primary key " (pr-str pk)
                                 " (declare :pg/pk-type on the node type or :pg/type on field " (pr-str pk) ")")
                            {:grafir/error :missing-cursor-column-type
                             :type type-name
                             :field field-name
                             :column pk})))
          (cond
            (map? pg-sorts)
            (doseq [[sk sspec] pg-sorts]
              (let [col (if (map? sspec) (or (:column sspec) sk) sspec)
                    explicit-pt (when (map? sspec) (:pg-type sspec))]
                (when-not (or (some? explicit-pt)
                              (contains? known-types col)
                              (contains? known-types sk))
                  (throw (ex-info (str "Cursor pagination on " ctx-str
                                       " requires a known PostgreSQL type for sort column " (pr-str col)
                                       " (declare :pg-type in :pg/sorts or :pg/type on the field)")
                                  {:grafir/error :missing-cursor-column-type
                                   :type type-name
                                   :field field-name
                                   :sort sk
                                   :column col})))))

            (or (set? pg-sorts) (sequential? pg-sorts))
            (doseq [sk pg-sorts]
              (when-not (contains? known-types sk)
                (throw (ex-info (str "Cursor pagination on " ctx-str
                                     " requires a known PostgreSQL type for sort column " (pr-str sk)
                                     " (declare :pg-type in :pg/sorts or :pg/type on the field)")
                                {:grafir/error :missing-cursor-column-type
                                 :type type-name
                                 :field field-name
                                 :sort sk
                                 :column sk}))))))))))


(defn- validate-type-auth-fields!
  "Rejects :auth rules on a :pg type (or its fields) whose auth/required-fields
   reference a physical :pg/column or undeclared column absent from both
   :fields and :pg/columns."
  [type-name type-def pg-columns policies]
  (let [fields (or (:fields type-def) {})
        pg-col-map (or pg-columns {})
        physical-col->field
        (into {}
              (keep (fn [[fk fdef]]
                      (let [col (or (get-in fdef [:adapter-meta :pg/column])
                                    (:pg/column fdef))]
                        (when (and (some? col)
                                   (not (contains? fields col))
                                   (not (contains? pg-col-map col)))
                          [col fk]))))
              fields)
        has-table? (some? (:pg/table type-def))
        check-rule!
        (fn [rule location]
          (when (some? rule)
            (doseq [req (sort-by name (auth/required-fields rule policies))]
              (cond
                (contains? physical-col->field req)
                (let [mapped-field (get physical-col->field req)]
                  (throw (ex-info (str ":auth rule on " location " references physical :pg/column "
                                       (pr-str req) " instead of field " (pr-str mapped-field)
                                       " (use " (pr-str mapped-field) " or declare " (pr-str req) " in :pg/columns)")
                                  {:grafir/error :unknown-auth-field
                                   :type type-name
                                   :column req
                                   :field mapped-field})))

                (and has-table?
                     (not (contains? fields req))
                     (not (contains? pg-col-map req)))
                (throw (ex-info (str ":auth rule on " location " references undeclared field "
                                     (pr-str req) " (declare it in :fields or :pg/columns on " (name type-name) ")")
                                {:grafir/error :unknown-auth-field
                                 :type type-name
                                 :column req}))))))]
    (check-rule! (:auth type-def) (name type-name))
    (doseq [[fk fdef] fields]
      (check-rule! (:auth fdef) (str (name type-name) "." (name fk))))))


;; ---------------------------------------------------------------------------
;; Type and connection helpers
;; ---------------------------------------------------------------------------

(defn- connection-node-type-def
  "Returns the node type of a Relay-style connection type (Connection.edges
   -> Edge.node), or nil."
  [conn-type-def all-types]
  (let [edges (get-in conn-type-def [:fields :edges])
        edge-def (when edges (get all-types (schema/unwrap-type (:type edges))))
        node (get-in edge-def [:fields :node])]
    (when node
      (get all-types (schema/unwrap-type (:type node))))))


(defn- require-node-type-def
  [field-def target-type-def all-types]
  (or (connection-node-type-def target-type-def all-types)
      (throw (ex-info (str ":pg/connection? field " (pr-str (:name field-def))
                           " must return a type with edges { node } over a :pg type")
                      {:grafir/error :invalid-connection-type
                       :field (:name field-def)}))))


(defn- relation-field?
  [fdef]
  (let [fmeta (:adapter-meta fdef)]
    (or (some? (:pg/fk fmeta))
        (some? (:pg/join fmeta))
        (some? (:pg/table fmeta)))))


(defn- column-field?
  [fdef]
  (not (or (relation-field? fdef) (resolver-field? fdef))))


(defn- type-column-info
  "Builds {:column-map {field col} :col-types {field-or-col pg-type}} from the
   whole type definition (every column field plus :pg/columns), independent
   of the current selection."
  [type-def]
  (let [tmeta (:adapter-meta type-def)
        pk (or (:pg/pk tmeta) :id)
        pk-type (:pg/pk-type tmeta)
        base (reduce-kv
               (fn [acc fk fdef]
                 (if (column-field? fdef)
                   (let [fmeta (:adapter-meta fdef)
                         col (or (:pg/column fmeta) fk)
                         pt (:pg/type fmeta)]
                     (cond-> (assoc-in acc [:column-map fk] col)
                       (some? pt) (update :col-types assoc fk pt col pt)))
                   acc))
               {:column-map {} :col-types {}}
               (:fields type-def))]
    (cond-> (update base :col-types merge (:pg/columns tmeta))
      (some? pk-type) (assoc-in [:col-types pk] pk-type))))


(defn- build-columns
  "Builds the :columns vector for a step from the selected fields, each
   selected field's :requires, and any internal helper keys (such as a
   belongs-to foreign key) declared as unexposed :pg/columns."
  [target-type-def selection]
  (let [type-fields (:fields target-type-def)
        tmeta (:adapter-meta target-type-def)
        pg-columns (:pg/columns tmeta)
        pk (or (:pg/pk tmeta) :id)
        seen (volatile! #{})
        cols (volatile! [])
        add-col! (fn [k]
                   (when-not (contains? @seen k)
                     (let [fdef (get type-fields k)]
                       (cond
                         (and fdef (column-field? fdef))
                         (let [fmeta (:adapter-meta fdef)]
                           (vswap! seen conj k)
                           (vswap! cols conj
                                   (cond-> {:field k
                                            :column (or (:pg/column fmeta) k)}
                                     (:pg/type fmeta) (assoc :pg-type (:pg/type fmeta))
                                     (some? (:auth fdef)) (assoc :auth (:auth fdef)
                                                                 :on-deny (:on-deny fdef)))))

                         (and (nil? fdef) (contains? pg-columns k))
                         (do
                           (vswap! seen conj k)
                           (vswap! cols conj {:field k
                                              :column k
                                              :pg-type (get pg-columns k)}))))))]
    (doseq [sf selection]
      (when-not (:meta-field? sf)
        (add-col! (:field-name sf))
        (doseq [r (sort-by name (:requires (get type-fields (:field-name sf))))]
          (add-col! r))))
    ;; Ensure at least one column (the pk) is always selected
    (when (empty? @cols)
      (if (contains? type-fields pk)
        (add-col! pk)
        (vswap! cols conj {:field pk :column pk})))
    @cols))


(defn- find-selection
  [selection field-name]
  (some #(when (and (= field-name (:field-name %)) (not (:meta-field? %))) %) selection))


(defn- connection-node-selection
  "Returns the node selection inside a connection selection (edges { node { ... } })."
  [selection]
  (some-> (find-selection selection :edges) :children (find-selection :node) :children))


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


;; ---------------------------------------------------------------------------
;; Planning
;; ---------------------------------------------------------------------------

(defn- pg-field-kind
  "Plans a :pg field: :root for a root field over a table (or a connection
   over a table type), :child for a nested relation (:pg/fk, :pg/join, or
   :pg/table), and nil for a plain value read from the parent record."
  [{:keys [level field-def target-type-def all-types]}]
  (let [fmeta (:adapter-meta field-def)
        node-def (if (:pg/connection? fmeta)
                   (connection-node-type-def target-type-def all-types)
                   target-type-def)
        table (or (:pg/table fmeta) (get-in node-def [:adapter-meta :pg/table]))]
    (cond
      (and (zero? (long level)) (some? table)) :root
      (and (pos? (long level)) (relation-field? field-def)) :child
      :else nil)))


(defn- pg-parent-key
  [{:keys [field-def parent-type-def]}]
  (or (get-in field-def [:adapter-meta :pg/parent-key])
      (get-in parent-type-def [:adapter-meta :pg/pk])
      :id))


(defn- parent-key-type
  [fmeta parent-type-def parent-key-field]
  (let [pmeta (:adapter-meta parent-type-def)
        parent-pk (or (:pg/pk pmeta) :id)]
    (or (:pg/parent-key-type fmeta)
        (when (= parent-key-field parent-pk) (:pg/pk-type pmeta))
        (get-in parent-type-def [:fields parent-key-field :adapter-meta :pg/type])
        (get-in pmeta [:pg/columns parent-key-field])
        (:pg/pk-type pmeta))))


(defn- compose-row-authz
  "Combines the row rule of the target type with the row rule of the field
   that reads it. A field rule narrows the type rule and never replaces it."
  [type-rule field-rule]
  (cond
    (nil? field-rule) type-rule
    (or (nil? type-rule) (= type-rule field-rule)) field-rule
    :else [:and type-rule field-rule]))


(defn- derive-step-ctx
  "Derives the flat :pg step keys from grafir's adapter-agnostic step-ctx
   (:field-def, :target-type-def, :parent-type-def, :selection). For a
   :pg/connection? field every table-level key (table, pk, row authz, column
   types, masked columns) comes from the connection's node type."
  [opts step-ctx]
  (if-not (contains? step-ctx :field-def)
    step-ctx
    (let [{:keys [field-def target-type-def parent-type-def selection kind
                  parent-key-field all-types args]} step-ctx
          fmeta (:adapter-meta field-def)
          connection? (true? (:pg/connection? fmeta))
          node-def (if connection?
                     (require-node-type-def field-def target-type-def all-types)
                     target-type-def)
          tmeta (:adapter-meta node-def)
          node-selection (if connection? (connection-node-selection selection) selection)
          {:keys [column-map col-types]} (type-column-info node-def)
          edges-max (get-in target-type-def [:fields :edges :max])
          field-max (if connection?
                      (min (long (or (:pg/page-max fmeta) (:field-max step-ctx) 100))
                           (long (or edges-max (:field-max step-ctx) 100)))
                      (:field-max step-ctx))
          child? (= :child kind)
          offset (:offset args)]
      (merge
        (cond-> {:table (or (:pg/table fmeta) (:pg/table tmeta))
                 :pk (or (:pg/pk tmeta) :id)
                 :pk-type (:pg/pk-type tmeta)
                 :columns (build-columns node-def node-selection)
                 :col-types col-types
                 :column-map column-map
                 :row-authz (compose-row-authz (:pg/row-authz tmeta) (:pg/row-authz fmeta))
                 :filters-spec (:pg/filters fmeta)
                 :sorts-spec (:pg/sorts fmeta)
                 :arg-specs (:pg/args fmeta)
                 :pagination (:pg/pagination fmeta)
                 :max-offset (or (:pg/max-offset fmeta) (:max-offset opts) pg-sql/default-max-offset)
                 :max-in-values (or (:pg/max-in-values fmeta) (:max-in-values opts)
                                    pg-sql-filter/default-max-in-values)
                 :max-ilike-length (or (:pg/max-ilike-length fmeta) (:max-ilike-length opts)
                                       pg-sql-filter/default-max-ilike-length)
                 :max-ilike-wildcards (or (:pg/max-ilike-wildcards fmeta) (:max-ilike-wildcards opts)
                                          pg-sql-filter/default-max-ilike-wildcards)}
          connection?
          (assoc :connection? true
                 :has-previous? (boolean (or (:cursor args) (:after args)
                                             (and (int? offset) (pos? (long offset))))))

          child?
          (assoc :fk (:pg/fk fmeta)
                 :join (:pg/join fmeta)
                 :parent-key-type (parent-key-type fmeta parent-type-def parent-key-field)))
        (dissoc step-ctx :field-max)
        {:field-max field-max}
        (when connection? {:cardinality :many})))))


(defn- plan-pg-step
  [opts step-ctx]
  (let [step-ctx (derive-step-ctx opts step-ctx)
        child? (or (= :child (:kind step-ctx))
                   (some? (:fk step-ctx))
                   (some? (:join step-ctx)))
        args (or (:args step-ctx) {})
        connection? (true? (:connection? step-ctx))
        sql-spec {:table (:table step-ctx)
                  :pk (or (:pk step-ctx) :id)
                  :pk-type (:pk-type step-ctx)
                  :columns (:columns step-ctx)
                  :row-authz (:row-authz step-ctx)
                  :ctx (:ctx step-ctx)
                  :policies (:policies step-ctx)
                  :args args
                  :arg-specs (:arg-specs step-ctx)
                  :filters-spec (:filters-spec step-ctx)
                  :filter (or (:filter step-ctx) (:filter args))
                  :sorts-spec (:sorts-spec step-ctx)
                  :sort (or (:sort step-ctx) (:sort args))
                  :cursor (or (:cursor step-ctx) (:cursor args) (:after args))
                  :limit (or (:limit step-ctx) (:limit args) (:first args))
                  :field-max (or (:field-max step-ctx) 100)
                  :offset (or (:offset step-ctx) (:offset args))
                  :pagination (:pagination step-ctx)
                  :max-offset (or (:max-offset step-ctx) (:max-offset opts))
                  :max-in-values (or (:max-in-values step-ctx) (:max-in-values opts))
                  :max-ilike-length (or (:max-ilike-length step-ctx) (:max-ilike-length opts))
                  :max-ilike-wildcards (or (:max-ilike-wildcards step-ctx) (:max-ilike-wildcards opts))
                  :cardinality (or (:cardinality step-ctx) :many)
                  :col-types (:col-types step-ctx)
                  :column-map (:column-map step-ctx)
                  :connection? connection?
                  :share-cursor-column? child?
                  :fk (:fk step-ctx)
                  :join (:join step-ctx)
                  :parent-key-type (:parent-key-type step-ctx)
                  :parent-keys (:parent-keys step-ctx)}
        {:keys [sql-vec sort-info page-size col-types shared-cursor-column?]}
        (if child?
          (pg-sql/compile-child-batch-select* sql-spec)
          (pg-sql/compile-root-select* sql-spec))
        pk (or (:pk step-ctx) :id)
        field-types (cond-> (extract-field-types (:columns step-ctx) (:col-types step-ctx))
                      connection?
                      (assoc pg-sql/cursor-value-key (:pg-type sort-info))

                      (and connection? (not shared-cursor-column?))
                      (assoc pg-sql/cursor-pk-key (or (:pk-type step-ctx) (get col-types pk))))
        cardinality (or (:cardinality step-ctx) :many)]
    (cond-> {:step/id (or (:step/id step-ctx) 0)
             :step/level (or (:step/level step-ctx) 0)
             :step/depends-on (vec (:step/depends-on step-ctx))
             :step/kind (if child? :pg/batch-select :pg/root-select)
             :step/adapter :pg
             :pg/sql sql-vec
             :pg/table (:table step-ctx)
             :pg/field-types field-types
             :pg/cardinality cardinality}
      connection? (assoc :pg/connection
                         (cond-> {:page-size page-size
                                  :has-previous? (true? (:has-previous? step-ctx))}
                           shared-cursor-column? (assoc :shared-cursor-column? true)))
      child? (assoc :pg/parent-key-field (or (:parent-key-field step-ctx) :id)
                    :pg/parent-key-type (:parent-key-type step-ctx)
                    :step/batch? true
                    :step/batch-parent-key (or (:parent-key-field step-ctx) :id)))))


;; ---------------------------------------------------------------------------
;; Plan-time validation of masked columns
;; ---------------------------------------------------------------------------

(defn- search-opt-in?
  [fdef]
  (true? (get-in fdef [:adapter-meta :pg/allow-filter-when-unauthorized?])))


(defn- blocked-names
  "Returns the field names and columns of type-def that a query may not
   filter, sort, or page over for ctx: every field with an :auth rule
   (:on-deny :mask or :error) whose rule does not statically fold to :allow.
   When honor-opt-in? is true, an :on-deny :error field that declares
   :pg/allow-filter-when-unauthorized? true is not blocked. Masked names
   reported without a type definition are always blocked."
  [type-def extra-masked ctx policies honor-opt-in?]
  (let [fields (:fields type-def)
        candidates (into (set extra-masked)
                         (keep (fn [[fk fdef]]
                                 (when (and (or (= :mask (:on-deny fdef))
                                                (some? (:auth fdef)))
                                            (not (and honor-opt-in?
                                                      (not= :mask (:on-deny fdef))
                                                      (search-opt-in? fdef))))
                                   fk)))
                         fields)]
    (reduce
      (fn [acc fk]
        (let [fdef (get fields fk)
              rule (:auth fdef)
              allowed? (and (some? fdef)
                            (or (nil? rule)
                                (= :allow (auth/simplify-rule rule ctx policies nil))))]
          (if allowed?
            acc
            (conj acc fk (or (get-in fdef [:adapter-meta :pg/column]) fk)))))
      #{}
      candidates)))


(defn- active-sort-target
  "Returns [sort-key column] for the sort the step will use."
  [sorts-spec sort-arg default-key]
  (let [by (or (:by (pg-sql-sort/normalize-sort-arg sort-arg)) default-key)
        [k spec] (pg-sql-sort/lookup-sort-spec sorts-spec by)]
    [(or k by) (or (:column spec) by)]))


(defn- validate-pg-plan-field
  [field-ir args auth-meta]
  (let [{:keys [ctx policies all-types masked-fields]} auth-meta
        fmeta (merge (select-keys field-ir [:pg/filters :pg/sorts :pg/default-sort :pg/pk :pg/args
                                            :pg/connection?])
                     (:adapter-meta field-ir))
        connection? (true? (:pg/connection? fmeta))
        target (:target-type field-ir)
        node-def (if (and connection? target)
                   (require-node-type-def field-ir target all-types)
                   target)
        extra-masked (concat masked-fields
                             (:pg/masked-fields auth-meta)
                             (:pg/masked-fields field-ir)
                             (when-not connection?
                               (get-in target [:adapter-meta :pg/masked-fields])))
        blocked (blocked-names node-def extra-masked ctx policies true)
        ;; Cursors and connection edges return the sort value itself.
        cursor-blocked (blocked-names node-def extra-masked ctx policies false)
        sort-blocked (if connection? cursor-blocked blocked)
        filters-spec (or (:pg/filters fmeta) {})
        sorts-spec (or (:pg/sorts fmeta) {})
        filter-arg (:filter args)
        sort-arg (:sort args)
        cursor-arg (or (:cursor args) (:after args))
        hit? (fn [names coll] (some #(contains? names %) coll))]
    ;; :filter arguments
    (when (map? filter-arg)
      (doseq [fk (keys filter-arg)]
        (let [fk (if (string? fk) (keyword fk) fk)
              fspec (get filters-spec fk)
              cols (if (some? fspec) (pg-sql-filter/filter-columns fk fspec) [fk])]
          (when (hit? blocked (cons fk cols))
            (throw (ex-info (str "Cannot filter on masked column: " (pr-str (first cols)))
                            {:grafir/error :masked-column-in-filter
                             :filter fk
                             :column (first cols)}))))))
    ;; :pg/args mapped arguments
    (doseq [[ak spec] (:pg/args fmeta)]
      (when (contains? args ak)
        (let [{:keys [column]} (pg-sql-filter/normalize-arg-spec ak spec)]
          (when (hit? blocked [column])
            (throw (ex-info (str "Cannot filter on masked column: " (pr-str column))
                            {:grafir/error :masked-column-in-filter
                             :filter ak
                             :column column}))))))
    ;; :sort arguments
    (when (some? sort-arg)
      (let [[sk col] (active-sort-target sorts-spec sort-arg nil)]
        (when (hit? sort-blocked [sk col])
          (throw (ex-info (str "Cannot sort on masked column: " (pr-str col))
                          {:grafir/error :masked-column-in-sort
                           :sort sk
                           :column col})))))
    ;; Cursor input, or cursors emitted by a connection, expose the sort value
    (when (or (some? cursor-arg) connection?)
      (let [default-key (or (:pg/default-sort fmeta)
                            (:pg/pk fmeta)
                            (get-in node-def [:adapter-meta :pg/pk])
                            :id)
            [sk col] (active-sort-target sorts-spec sort-arg default-key)]
        (when (hit? cursor-blocked [sk col])
          (throw (ex-info (str "Cannot use cursor pagination over masked column: " (pr-str col))
                          {:grafir/error :masked-column-in-cursor
                           :column col})))))
    :ok))


;; ---------------------------------------------------------------------------
;; Field reads (post-mutation raw rows)
;; ---------------------------------------------------------------------------

(defn- find-by-name
  [m names]
  (some (fn [[k v]]
          (when (and (or (keyword? k) (string? k))
                     (contains? names (name k)))
            [v]))
        m))


(defn- read-pg-field
  "Reads a field from a :pg record. Rows decoded by grafir-pg are read by
   field alias. Records returned by Clojure resolvers (for example a raw
   INSERT ... RETURNING * row) are also matched by :pg/column (including
   table-qualified keys such as :posts/view_count), and raw driver values
   (PGobject, java.sql.Array, Timestamp, Date) decode through the field's
   :pg/type. The value is then adapted to the field's GraphQL type."
  [field-def field-name parent-val]
  (when (map? parent-val)
    (let [fmeta (:adapter-meta field-def)
          pg-type (:pg/type fmeta)
          col (:pg/column fmeta)
          decoded? (types/decoded-row? parent-val)
          v (cond
              (contains? parent-val field-name) (get parent-val field-name)
              (and (some? col) (contains? parent-val col)) (get parent-val col)
              :else (first (find-by-name parent-val (cond-> #{(name field-name)}
                                                      (some? col) (conj (name col))))))]
      (if (nil? pg-type)
        v
        (types/adapt-output pg-type
                            (schema/unwrap-type (:type field-def))
                            (if (and (not decoded?) (types/raw-db-value? v))
                              (types/decode-value pg-type v)
                              v))))))


;; ---------------------------------------------------------------------------
;; Adapter record
;; ---------------------------------------------------------------------------

(defn- consistent-read-enabled?
  [opts exec-ctx]
  (true? (if (contains? exec-ctx :pg/consistent-read?)
           (:pg/consistent-read? exec-ctx)
           (:pg/consistent-read? opts))))


(defrecord PgAdapter
  [opts]

  adapter/PlanningAdapter

  (plan-field-kind
    [_ field-info]
    (pg-field-kind field-info))


  (plan-parent-key
    [_ field-info]
    (pg-parent-key field-info))


  adapter/FieldValueAdapter

  (read-field-value
    [_ {:keys [field-name field-def]} parent-val]
    (with-type-mappers opts
      (read-pg-field field-def field-name parent-val)))


  adapter/OperationAdapter

  (wrap-operation
    [_ exec-ctx op-info thunk]
    (let [ctx (merge opts exec-ctx)
          ds (or (:pg/datasource ctx) (:datasource ctx))]
      (if (and (consistent-read-enabled? opts exec-ctx)
               (nil? (:pg/tx ctx))
               (some? ds)
               (>= (long (or (:step-count op-info) 0)) 2))
        (pg-exec/with-consistent-read
          ds
          {:timeout-ms (or (:timeout-ms ctx) (:pg/timeout-ms ctx))}
          (fn [tx]
            (thunk {:pg/tx tx
                    pg-exec/owned-tx-key true})))
        (thunk nil))))


  adapter/DataSourceAdapter

  (compile-type
    [_ type-name type-def schema-opts]
    (with-type-mappers opts
      (let [policies (:policies schema-opts)
            table (:pg/table type-def)
            pg-schema (:pg/schema type-def)
            pk (or (:pg/pk type-def) :id)
            pk-type (:pg/pk-type type-def)
            row-authz (:pg/row-authz type-def)
            pg-columns (some-> (:pg/columns type-def) normalize-pg-columns)
            {:keys [masked-fields masked-columns]} (collect-masked-info (:fields type-def))]
        (when (some? pg-schema)
          (types/validate-ident! pg-schema))
        (when (some? table)
          (validate-table-spec! table))
        (types/validate-ident! pk)
        (when (some? pk-type)
          (types/validate-pg-type! pk-type))
        (validate-type-auth-fields! type-name type-def pg-columns policies)
        (when (some? row-authz)
          (auth/validate-rule row-authz policies)
          (pg-sql-authz/validate-sql-rule! row-authz policies)
          (let [{:keys [column-map col-types]}
                (type-column-info {:fields (:fields type-def)
                                   :adapter-meta {:pg/pk pk
                                                  :pg/pk-type pk-type
                                                  :pg/columns pg-columns}})]
            (doseq [c (sort-by name (pg-sql-authz/in-rule-columns row-authz policies))]
              (when-not (or (contains? col-types c)
                            (contains? col-types (get column-map c)))
                (throw (ex-info (str "[:in] row authorization over " (pr-str c) " on " (name type-name)
                                     " requires a known :pg/type (declare it on the field or in :pg/columns)")
                                {:grafir/error :non-sql-auth-predicate
                                 :type type-name
                                 :column c}))))))
        (cond-> {:pg/type-name type-name
                 :pg/pk pk
                 :pg/masked-fields masked-fields
                 :pg/masked-columns masked-columns}
          (some? table) (assoc :pg/table (if (and pg-schema (not (map? table)))
                                           {:schema pg-schema :table table}
                                           table))
          (some? pk-type) (assoc :pg/pk-type pk-type)
          (some? pg-columns) (assoc :pg/columns pg-columns)
          (some? row-authz) (assoc :pg/row-authz row-authz)))))


  (compile-field
    [_ type-name field-name field-def schema-opts]
    (with-type-mappers opts
      (let [policies (:policies schema-opts)
            field-type (:type field-def)
            on-deny (:on-deny field-def)
            ctx-str (str (name type-name) "." (name field-name))]
        (when (and (= :mask on-deny) (schema/non-null-type? field-type))
          (throw (ex-info (str "Cannot use :on-deny :mask on Non-Null field " ctx-str)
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
              pg-row-authz (:pg/row-authz field-def)
              pg-args (:pg/args field-def)
              pg-max-offset (:pg/max-offset field-def)
              allow-search (:pg/allow-filter-when-unauthorized? field-def)
              pg-limits (select-keys field-def input-limit-keys)
              connection? (:pg/connection? field-def)
              field-args (or (:args field-def) {})
              resolver? (resolver-field? field-def)]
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
          (when (some? pg-args)
            (validate-args-spec! type-name field-name pg-args field-args))
          (when (some? pg-pagination)
            (doseq [m (if (coll? pg-pagination) pg-pagination [pg-pagination])]
              (when-not (contains? #{:offset :cursor :both} m)
                (throw (ex-info (str "Unsupported :pg/pagination mode: " (pr-str m))
                                {:grafir/error :invalid-pagination-mode
                                 :mode m})))))
          (when (and (some? pg-max-offset) (not (and (int? pg-max-offset) (not (neg? pg-max-offset)))))
            (throw (ex-info (str "Invalid :pg/max-offset on " ctx-str ": must be a non-negative integer")
                            {:grafir/error :invalid-max-offset
                             :max-offset pg-max-offset})))
          (doseq [[k v] pg-limits]
            (validate-input-limit! k v ctx-str))
          (when (some? allow-search)
            (when-not (boolean? allow-search)
              (throw (ex-info (str "Invalid :pg/allow-filter-when-unauthorized? on " ctx-str ": must be a boolean")
                              {:grafir/error :invalid-search-opt-in
                               :type type-name
                               :field field-name})))
            (when (and allow-search (= :mask on-deny))
              (throw (ex-info (str ":pg/allow-filter-when-unauthorized? cannot be used on :on-deny :mask field "
                                   ctx-str)
                              {:grafir/error :invalid-search-opt-in
                               :type type-name
                               :field field-name}))))
          (when (and (some? connection?) (not (boolean? connection?)))
            (throw (ex-info (str "Invalid :pg/connection? on " ctx-str ": must be a boolean")
                            {:grafir/error :invalid-connection-type})))
          (when (and connection? (schema/list-type? field-type))
            (throw (ex-info (str ":pg/connection? field " ctx-str " must return a connection object, not a list")
                            {:grafir/error :invalid-connection-type})))
          (when (some? pg-row-authz)
            (auth/validate-rule pg-row-authz policies)
            (pg-sql-authz/validate-sql-rule! pg-row-authz policies))
          ;; A masked column compiles its rule into SQL CASE WHEN.
          (when (and (= :mask on-deny) (some? (:auth field-def)) (not resolver?))
            (pg-sql-authz/validate-sql-rule! (:auth field-def) policies))
          ;; Fail closed: every argument of a SQL-backed field must be
          ;; interpreted by grafir-pg, never silently ignored.
          (when-not resolver?
            (doseq [ak (sort-by name (keys field-args))]
              (when-not (or (contains? pg-sql/reserved-args ak)
                            (contains? pg-args ak))
                (throw (ex-info (str "Argument " (name ak) " on :pg field " ctx-str
                                     " is neither a pagination, filter, or sort argument nor mapped by :pg/args")
                                {:grafir/error :unmapped-pg-arg
                                 :type type-name
                                 :field field-name
                                 :arg ak}))))
            (when (and (contains? (pg-sql/pagination-modes pg-pagination) :cursor)
                       (or (true? connection?)
                           (some? pg-pagination)
                           (contains? field-args :cursor)
                           (contains? field-args :after)))
              (validate-cursor-column-types! ctx-str type-name field-name field-def
                                             pg-sorts (true? connection?) (:all-types schema-opts))))
          (cond-> {:pg/column (or pg-col field-name)}
            (some? pg-type) (assoc :pg/type pg-type)
            (some? pg-table) (assoc :pg/table pg-table)
            (some? pg-fk) (assoc :pg/fk pg-fk)
            (some? pg-parent-key) (assoc :pg/parent-key pg-parent-key)
            (some? pg-parent-key-type) (assoc :pg/parent-key-type pg-parent-key-type)
            (some? pg-join) (assoc :pg/join pg-join)
            (some? pg-filters) (assoc :pg/filters pg-filters)
            (some? pg-sorts) (assoc :pg/sorts pg-sorts)
            (some? pg-args) (assoc :pg/args pg-args)
            (some? pg-pagination) (assoc :pg/pagination pg-pagination)
            (some? pg-max-offset) (assoc :pg/max-offset pg-max-offset)
            (true? allow-search) (assoc :pg/allow-filter-when-unauthorized? true)
            (seq pg-limits) (merge pg-limits)
            (true? connection?) (assoc :pg/connection? true)
            (and (true? connection?) (int? (:max field-def))) (assoc :pg/page-max (:max field-def))
            (some? pg-row-authz) (assoc :pg/row-authz pg-row-authz))))))


  (validate-plan-field
    [_ field-ir args auth-meta]
    (with-type-mappers opts
      (validate-pg-plan-field field-ir args auth-meta)))


  (plan-step
    [_ step-ctx]
    (with-type-mappers opts
      (plan-pg-step opts step-ctx)))


  (execute-step
    [_ exec-ctx step parent-rows]
    (with-type-mappers opts
      (pg-exec/execute-step (merge opts exec-ctx) step parent-rows))))


(def ^:private adapter-limit-keys
  {:max-in-values :pg/max-in-values
   :max-ilike-length :pg/max-ilike-length
   :max-ilike-wildcards :pg/max-ilike-wildcards})


(defn make-adapter
  "Creates a PgAdapter instance implementing grafir.adapter/DataSourceAdapter.

   Options:
   - :pg/datasource        javax.sql.DataSource (or :datasource)
   - :pg/consistent-read?  run multi-step read operations in one REPEATABLE
                           READ READ ONLY snapshot (overridable per request
                           through :adapter-ctx)
   - :max-offset           default maximum :offset argument (10000)
   - :max-in-values        default maximum values in an :in filter or
                           :pg/args list (1000)
   - :max-ilike-length     default maximum :ilike / :ilike-any pattern
                           length (256)
   - :max-ilike-wildcards  default maximum % and _ wildcards in an :ilike /
                           :ilike-any pattern (10)
   - :type-mappers         custom PostgreSQL type encoders and decoders"
  ([]
   (make-adapter {}))
  ([opts]
   (let [opts (or opts {})]
     (types/validate-type-mappers! (:type-mappers opts))
     (when-let [mo (:max-offset opts)]
       (when-not (and (int? mo) (not (neg? mo)))
         (throw (ex-info ":max-offset must be a non-negative integer"
                         {:grafir/error :invalid-max-offset
                          :max-offset mo}))))
     (doseq [[k field-k] adapter-limit-keys
             :when (contains? opts k)]
       (validate-input-limit! field-k (get opts k) "adapter options"))
     (->PgAdapter opts))))
