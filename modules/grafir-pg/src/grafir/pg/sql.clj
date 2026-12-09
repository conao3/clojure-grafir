(ns grafir.pg.sql
  "Offline parameterized PostgreSQL query compiler for grafir-pg.

   Compiles root queries, per-level LATERAL Top-N child batch queries (both
   direct FK and many-to-many join tables), schema-declared filters/sorts/cursor
   pagination, SQL row-level WHERE authorization, and silent CASE WHEN column
   masking into deterministic [sql & params] vectors with zero DB connection."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [grafir.auth :as auth]
    [grafir.pg.types :as types])
  (:import
    (java.nio.charset
      StandardCharsets)
    (java.time
      Instant
      OffsetDateTime)
    (java.util
      Base64
      UUID)))


(def supported-filter-ops
  "Set of supported schema-declared SQL filter operators."
  #{:= :!= :< :<= :> :>= :in :ilike})


(def ^:private op->sql
  {:= "="
   :!= "<>"
   :< "<"
   :<= "<="
   :> ">"
   :>= ">="
   :ilike "ILIKE"})


(defn- cursor-json-value
  [v]
  (cond
    (instance? UUID v) (str v)
    (instance? Instant v) (str v)
    (instance? OffsetDateTime v) (str v)
    (keyword? v) (name v)
    (instance? BigDecimal v) (str v)
    :else v))


(defn encode-cursor
  "Encodes a keyset pagination cursor map (e.g. {:v sort-val :pk pk-val}) into
   an opaque URL-safe Base64 string."
  [cursor-map]
  (when-not (map? cursor-map)
    (throw (ex-info (str "Cursor must be a map, got: " (pr-str cursor-map))
                    {:grafir/error :invalid-cursor
                     :cursor cursor-map})))
  (let [payload (into {} (map (fn [[k v]] [(name k) (cursor-json-value v)])) cursor-map)
        json-str (json/write-str payload)
        bytes (.getBytes json-str StandardCharsets/UTF_8)]
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bytes)))


(defn decode-cursor
  "Decodes a URL-safe Base64 cursor string back into a Clojure map with keyword keys.
   Throws ex-info on malformed cursor input."
  [cursor-str]
  (when-not (and (string? cursor-str) (seq cursor-str))
    (throw (ex-info "Invalid cursor: expected non-empty string"
                    {:grafir/error :invalid-cursor
                     :cursor cursor-str})))
  (try
    (let [bytes (.decode (Base64/getUrlDecoder) ^String cursor-str)
          s (String. bytes StandardCharsets/UTF_8)
          parsed (json/read-str s :key-fn keyword)]
      (when-not (map? parsed)
        (throw (ex-info "Invalid cursor payload: expected JSON object"
                        {:grafir/error :invalid-cursor})))
      parsed)
    (catch clojure.lang.ExceptionInfo e
      (throw e))
    (catch Exception e
      (throw (ex-info "Malformed pagination cursor"
                      {:grafir/error :invalid-cursor}
                      e)))))


(defn- ctx-key?
  [x]
  (and (keyword? x) (= "ctx" (namespace x))))


(defn- record-field-key?
  [x]
  (and (keyword? x) (not (ctx-key? x))))


(defn- read-ctx-value
  [ctx k]
  (if (contains? ctx k)
    (get ctx k)
    (get ctx (keyword (name k)))))


(defn- ctx-user-id
  [ctx]
  (if (contains? ctx :user-id)
    (:user-id ctx)
    (:ctx/user-id ctx)))


(defn- resolve-db-col
  [field-kw column-map]
  (or (get column-map field-kw) field-kw))


(defn- maybe-encode
  [pg-type v]
  (if (and pg-type (some? v))
    (types/encode-param pg-type v)
    v))


(defn compile-auth-pred
  "Compiles a grafir.auth predicate into a parameterized SQL boolean expression
   {:sql string :params vector}.

   Simplifies the predicate against ctx using grafir.auth/simplify-rule first so
   static :role checks fold into TRUE/FALSE or short-circuit."
  ([rule ctx]
   (compile-auth-pred rule ctx nil))
  ([rule ctx {:keys [policies table-alias column-map col-types]}]
   (let [simplified (auth/simplify-rule rule ctx policies)]
     (letfn [(compile-node
               [node]
               (cond
                 (or (true? node) (= :allow node))
                 {:sql "TRUE" :params []}

                 (or (false? node) (= :deny node))
                 {:sql "FALSE" :params []}

                 (vector? node)
                 (let [[op & args] node]
                   (case op
                     :self
                     (let [field-kw (first args)
                           db-col (resolve-db-col field-kw column-map)
                           uid (ctx-user-id ctx)
                           pg-type (or (get col-types db-col) (get col-types field-kw))]
                       (if (nil? uid)
                         {:sql "FALSE" :params []}
                         {:sql (str (types/quote-qualified table-alias db-col) " = ?")
                          :params [(maybe-encode pg-type uid)]}))

                     :=
                     (let [[left right] args
                           left-col? (record-field-key? left)
                           right-col? (record-field-key? right)]
                       (cond
                         (and left-col? right-col?)
                         (let [lc (resolve-db-col left column-map)
                               rc (resolve-db-col right column-map)]
                           {:sql (str (types/quote-qualified table-alias lc)
                                      " = "
                                      (types/quote-qualified table-alias rc))
                            :params []})

                         left-col?
                         (let [lc (resolve-db-col left column-map)
                               rv (if (ctx-key? right) (read-ctx-value ctx right) right)
                               pg-type (or (get col-types lc) (get col-types left))]
                           (if (nil? rv)
                             {:sql (str (types/quote-qualified table-alias lc) " IS NULL")
                              :params []}
                             {:sql (str (types/quote-qualified table-alias lc) " = ?")
                              :params [(maybe-encode pg-type rv)]}))

                         right-col?
                         (let [rc (resolve-db-col right column-map)
                               lv (if (ctx-key? left) (read-ctx-value ctx left) left)
                               pg-type (or (get col-types rc) (get col-types right))]
                           (if (nil? lv)
                             {:sql (str (types/quote-qualified table-alias rc) " IS NULL")
                              :params []}
                             {:sql (str (types/quote-qualified table-alias rc) " = ?")
                              :params [(maybe-encode pg-type lv)]}))

                         :else
                         (let [lv (if (ctx-key? left) (read-ctx-value ctx left) left)
                               rv (if (ctx-key? right) (read-ctx-value ctx right) right)]
                           {:sql (if (= lv rv) "TRUE" "FALSE") :params []})))

                     :and
                     (loop [remaining args
                            sqls []
                            params []]
                       (if (empty? remaining)
                         (case (count sqls)
                           0 {:sql "TRUE" :params []}
                           1 {:sql (first sqls) :params params}
                           {:sql (str "(" (str/join " AND " sqls) ")")
                            :params params})
                         (let [{:keys [sql] p :params} (compile-node (first remaining))]
                           (cond
                             (= "FALSE" sql) {:sql "FALSE" :params []}
                             (= "TRUE" sql) (recur (rest remaining) sqls params)
                             :else (recur (rest remaining)
                                          (conj sqls sql)
                                          (into params p))))))

                     :or
                     (loop [remaining args
                            sqls []
                            params []]
                       (if (empty? remaining)
                         (case (count sqls)
                           0 {:sql "FALSE" :params []}
                           1 {:sql (first sqls) :params params}
                           {:sql (str "(" (str/join " OR " sqls) ")")
                            :params params})
                         (let [{:keys [sql] p :params} (compile-node (first remaining))]
                           (cond
                             (= "TRUE" sql) {:sql "TRUE" :params []}
                             (= "FALSE" sql) (recur (rest remaining) sqls params)
                             :else (recur (rest remaining)
                                          (conj sqls sql)
                                          (into params p))))))

                     :not
                     (let [{:keys [sql params]} (compile-node (first args))]
                       (case sql
                         "TRUE" {:sql "FALSE" :params []}
                         "FALSE" {:sql "TRUE" :params []}
                         {:sql (str "(NOT (" sql "))") :params params}))

                     (throw (ex-info (str "Authorization predicate cannot be compiled to SQL: " (pr-str node))
                                     {:grafir/error :non-sql-auth-predicate
                                      :rule node}))))

                 :else
                 (throw (ex-info (str "Invalid authorization predicate: " (pr-str node))
                                 {:grafir/error :invalid-auth-rule
                                  :rule node}))))]
       (compile-node simplified)))))


(defn- normalize-column-spec
  [col-spec]
  (cond
    (keyword? col-spec)
    {:field col-spec :column col-spec}

    (string? col-spec)
    {:field (keyword col-spec) :column (keyword col-spec)}

    (map? col-spec)
    (let [field (or (:field col-spec) (:name col-spec) (:column col-spec))
          column (or (:column col-spec) field)]
      (assoc col-spec :field field :column column))

    :else
    (throw (ex-info (str "Invalid column specification: " (pr-str col-spec))
                    {:grafir/error :invalid-column-spec
                     :column col-spec}))))


(defn- compile-select-columns
  [columns table-alias ctx auth-opts]
  (when (empty? columns)
    (throw (ex-info "SELECT query requires at least one column"
                    {:grafir/error :empty-columns})))
  (reduce
    (fn [{:keys [sqls params]} raw-col]
      (let [{:keys [field column auth on-deny]} (normalize-column-spec raw-col)
            col-sql (types/quote-qualified table-alias column)
            out-ident (types/quote-ident field)]
        (if (and (= :mask on-deny) (some? auth))
          (let [{pred-sql :sql pred-params :params}
                (compile-auth-pred auth ctx (assoc auth-opts :table-alias table-alias))]
            {:sqls (conj sqls (str "CASE WHEN " pred-sql " THEN " col-sql " ELSE NULL END AS " out-ident))
             :params (into params pred-params)})
          {:sqls (conj sqls (str col-sql " AS " out-ident))
           :params params})))
    {:sqls [] :params []}
    columns))


(defn- normalize-filter-entry
  [filter-key filter-spec]
  (cond
    (map? filter-spec)
    {:column (or (:column filter-spec) filter-key)
     :op (:op filter-spec)
     :ops (when-let [ops (:ops filter-spec)] (set ops))
     :pg-type (:pg-type filter-spec)}

    (keyword? filter-spec)
    {:column filter-spec :op :=}

    :else
    (throw (ex-info (str "Invalid filter specification for " filter-key)
                    {:grafir/error :invalid-filter-spec
                     :filter filter-key}))))


(defn- compile-single-filter
  [table-alias col op val pg-type]
  (when-not (contains? supported-filter-ops op)
    (throw (ex-info (str "Unsupported filter operator: " (pr-str op))
                    {:grafir/error :invalid-filter-op
                     :op op})))
  (let [col-sql (types/quote-qualified table-alias col)]
    (case op
      := (if (nil? val)
           {:sql (str col-sql " IS NULL") :params []}
           {:sql (str col-sql " = ?") :params [(maybe-encode pg-type val)]})
      :!= (if (nil? val)
            {:sql (str col-sql " IS NOT NULL") :params []}
            {:sql (str col-sql " <> ?") :params [(maybe-encode pg-type val)]})
      :in (do
            (when-not (sequential? val)
              (throw (ex-info (str "Filter operator :in expects a sequence, got: " (pr-str val))
                              {:grafir/error :invalid-filter-value
                               :op :in})))
            (if (empty? val)
              {:sql "FALSE" :params []}
              {:sql (str col-sql " IN (" (str/join ", " (repeat (count val) "?")) ")")
               :params (mapv #(maybe-encode pg-type %) val)}))
      (:< :<= :> :>= :ilike)
      {:sql (str col-sql " " (get op->sql op) " ?")
       :params [(maybe-encode pg-type val)]})))


(defn compile-filters
  "Compiles user filter arguments against schema-declared :pg/filters into
   a vector of {:sql ... :params [...]} clauses in deterministic key order."
  [filters-spec filter-args table-alias col-types]
  (if (empty? filter-args)
    []
    (let [sorted-keys (sort-by name (keys filter-args))]
      (reduce
        (fn [clauses fk]
          (when-not (contains? filters-spec fk)
            (throw (ex-info (str "Undeclared filter argument: " (pr-str fk))
                            {:grafir/error :undeclared-filter
                             :filter fk})))
          (let [{:keys [column op ops pg-type]} (normalize-filter-entry fk (get filters-spec fk))
                eff-pg-type (or pg-type (get col-types column))
                raw-val (get filter-args fk)]
            (cond
              ;; Explicit single operator declared on the filter spec
              (some? op)
              (conj clauses (compile-single-filter table-alias column op raw-val eff-pg-type))

              ;; Multiple operators allowed: value may be {:op-kw val, ...}
              (and (some? ops) (map? raw-val))
              (reduce
                (fn [acc op-kw]
                  (when-not (contains? ops op-kw)
                    (throw (ex-info (str "Filter operator " op-kw " not allowed on " fk)
                                    {:grafir/error :undeclared-filter-op
                                     :filter fk
                                     :op op-kw})))
                  (conj acc (compile-single-filter table-alias column op-kw (get raw-val op-kw) eff-pg-type)))
                clauses
                (sort-by name (keys raw-val)))

              ;; Multiple operators allowed with direct scalar value defaults to :=
              (and (some? ops) (contains? ops :=))
              (conj clauses (compile-single-filter table-alias column := raw-val eff-pg-type))

              :else
              (throw (ex-info (str "Invalid filter value for " fk)
                              {:grafir/error :invalid-filter-value
                               :filter fk})))))
        []
        sorted-keys))))


(defn- normalize-sorts-spec
  [sorts-spec]
  (cond
    (nil? sorts-spec) {}
    (map? sorts-spec)
    (into {}
          (map (fn [[k v]]
                 [k (if (map? v)
                      (assoc v :column (or (:column v) k))
                      {:column v})]))
          sorts-spec)
    (or (set? sorts-spec) (sequential? sorts-spec))
    (into {} (map (fn [k] [k {:column k}])) sorts-spec)
    :else
    (throw (ex-info (str "Invalid :pg/sorts specification: " (pr-str sorts-spec))
                    {:grafir/error :invalid-sort-spec}))))


(defn resolve-sort
  "Validates and resolves the active sort specification {:column :dir :pg-type}
   against sorts-spec and pk."
  [sorts-spec sort-arg pk col-types]
  (let [allowed (normalize-sorts-spec sorts-spec)]
    (if (nil? sort-arg)
      {:by pk
       :column pk
       :dir :asc
       :pg-type (get col-types pk)}
      (let [{:keys [by dir]} (cond
                               (map? sort-arg) {:by (:by sort-arg)
                                                :dir (or (:dir sort-arg) :asc)}
                               (vector? sort-arg) {:by (first sort-arg)
                                                   :dir (or (second sort-arg) :asc)}
                               (keyword? sort-arg) {:by sort-arg :dir :asc}
                               :else (throw (ex-info (str "Invalid sort argument: " (pr-str sort-arg))
                                                     {:grafir/error :invalid-sort
                                                      :sort sort-arg})))
            spec (get allowed by)]
        (when-not spec
          (throw (ex-info (str "Sort column is not in allowlist: " (pr-str by))
                          {:grafir/error :invalid-sort
                           :sort by})))
        (when-not (contains? #{:asc :desc} dir)
          (throw (ex-info (str "Invalid sort direction: " (pr-str dir))
                          {:grafir/error :invalid-sort
                           :dir dir})))
        (let [col (:column spec)]
          {:by by
           :column col
           :dir dir
           :pg-type (or (:pg-type spec) (get col-types col))})))))


(defn- compile-order-by
  [{:keys [column dir]} pk table-alias]
  (let [dir-sql (if (= :desc dir) "DESC" "ASC")
        primary (str (types/quote-qualified table-alias column) " " dir-sql)]
    (if (= column pk)
      primary
      (str primary ", " (types/quote-qualified table-alias pk) " ASC"))))


(defn- compile-cursor-predicate
  [cursor sort-info pk pk-type table-alias]
  (let [decoded (if (string? cursor) (decode-cursor cursor) cursor)
        _ (when-not (and (map? decoded) (contains? decoded :pk))
            (throw (ex-info "Cursor must contain :pk"
                            {:grafir/error :invalid-cursor})))
        pk-col-sql (types/quote-qualified table-alias pk)
        pk-val (maybe-encode pk-type (:pk decoded))
        {:keys [column dir pg-type]} sort-info
        cmp (if (= :desc dir) "<" ">")]
    (if (= column pk)
      {:sql (str pk-col-sql " " cmp " ?")
       :params [pk-val]}
      (do
        (when-not (contains? decoded :v)
          (throw (ex-info "Cursor must contain :v for non-PK sort"
                          {:grafir/error :invalid-cursor})))
        (let [sort-col-sql (types/quote-qualified table-alias column)
              sort-val (maybe-encode pg-type (:v decoded))]
          {:sql (str "(" sort-col-sql " " cmp " ? OR (" sort-col-sql " = ? AND " pk-col-sql " > ?))")
           :params [sort-val sort-val pk-val]})))))


(defn- compute-effective-limit
  [requested-limit field-max cardinality]
  (let [cap (if (= :one cardinality) 1 (or field-max 100))]
    (when-not (and (int? cap) (pos? cap))
      (throw (ex-info (str "Invalid field-max: " (pr-str cap))
                      {:grafir/error :invalid-limit
                       :field-max cap})))
    (if (nil? requested-limit)
      cap
      (do
        (when-not (and (int? requested-limit) (not (neg? requested-limit)))
          (throw (ex-info (str "Invalid limit argument: " (pr-str requested-limit))
                          {:grafir/error :invalid-limit
                           :limit requested-limit})))
        (min requested-limit cap)))))


(defn- validate-offset!
  [offset]
  (when (some? offset)
    (when-not (and (int? offset) (not (neg? offset)))
      (throw (ex-info (str "Invalid offset argument: " (pr-str offset))
                      {:grafir/error :invalid-offset
                       :offset offset})))
    offset))


(defn- build-col-types
  [columns pk pk-type extra-col-types]
  (let [from-cols (reduce (fn [m raw-col]
                            (let [{:keys [field column pg-type]} (normalize-column-spec raw-col)]
                              (cond-> m
                                pg-type (assoc column pg-type field pg-type))))
                          {}
                          columns)]
    (cond-> (merge from-cols extra-col-types)
      (and pk pk-type) (assoc pk pk-type))))


(defn- build-column-map
  [columns]
  (reduce (fn [m raw-col]
            (let [{:keys [field column]} (normalize-column-spec raw-col)]
              (assoc m field column)))
          {}
          columns))


(defn compile-root-select
  "Compiles a root PostgreSQL SELECT query into a parameterized [sql & params]
   vector. Operates 100% offline with zero database connection."
  [{:keys [table pk pk-type columns row-authz ctx policies
           filters-spec filter sorts-spec sort cursor
           limit field-max offset cardinality col-types]}]
  (let [pk (or pk :id)
        table-alias :_t
        all-col-types (build-col-types columns pk pk-type col-types)
        column-map (build-column-map columns)
        auth-opts {:policies policies
                   :table-alias table-alias
                   :column-map column-map
                   :col-types all-col-types}
        {select-sqls :sqls select-params :params}
        (compile-select-columns columns table-alias ctx auth-opts)
        sort-info (resolve-sort sorts-spec sort pk all-col-types)
        order-sql (compile-order-by sort-info pk table-alias)
        eff-limit (compute-effective-limit limit field-max cardinality)
        _ (validate-offset! offset)
        where-clauses (cond-> []
                        (some? row-authz)
                        (conj (compile-auth-pred row-authz ctx auth-opts))

                        (seq filter)
                        (into (compile-filters filters-spec filter table-alias all-col-types))

                        (some? cursor)
                        (conj (compile-cursor-predicate cursor sort-info pk (or pk-type (get all-col-types pk)) table-alias)))
        where-sqls (mapv :sql where-clauses)
        where-params (into [] (mapcat :params) where-clauses)
        sql (str "SELECT " (str/join ", " select-sqls)
                 " FROM " (types/quote-table table) " AS " (types/quote-ident table-alias)
                 (when (seq where-sqls)
                   (str " WHERE " (str/join " AND " where-sqls)))
                 " ORDER BY " order-sql
                 " LIMIT ?"
                 (when (some? offset) " OFFSET ?"))
        params (cond-> (into (vec select-params) where-params)
                 true (conj eff-limit)
                 (some? offset) (conj offset))]
    (into [sql] params)))


(defn compile-child-batch-select
  "Compiles a per-level child batch PostgreSQL query with per-parent Top-N
   using unnest(?::<type>[]) WITH ORDINALITY CROSS JOIN LATERAL.

   Supports direct FK relations (:fk) and many-to-many join-table traversals
   (:join {:through ... :parent-col ... :child-col ... :child-pk ...}).
   Operates 100% offline with zero database connection."
  [{:keys [table pk pk-type columns fk join parent-key-type parent-keys
           row-authz ctx policies filters-spec filter sorts-spec sort cursor
           limit field-max offset cardinality col-types]}]
  (when-not (or fk join)
    (throw (ex-info "Child batch query requires either :fk or :join"
                    {:grafir/error :missing-relation-spec})))
  (when-not parent-key-type
    (throw (ex-info "Child batch query requires :parent-key-type"
                    {:grafir/error :missing-parent-key-type})))
  (let [pk (or pk :id)
        table-alias :_t
        join-alias :_j
        key-type-sql (types/pg-type-sql parent-key-type)
        all-col-types (build-col-types columns pk pk-type col-types)
        column-map (build-column-map columns)
        auth-opts {:policies policies
                   :table-alias table-alias
                   :column-map column-map
                   :col-types all-col-types}
        {select-sqls :sqls select-params :params}
        (compile-select-columns columns table-alias ctx auth-opts)
        sort-info (resolve-sort sorts-spec sort pk all-col-types)
        order-sql (compile-order-by sort-info pk table-alias)
        eff-limit (compute-effective-limit limit field-max cardinality)
        _ (validate-offset! offset)
        from-sql (if join
                   (let [{:keys [through parent-col child-col child-pk]} join
                         _ (when-not (and through parent-col child-col)
                             (throw (ex-info "Many-to-many :join requires :through, :parent-col, and :child-col"
                                             {:grafir/error :invalid-join-spec
                                              :join join})))
                         target-pk (or child-pk pk)]
                     (str (types/quote-table through) " AS " (types/quote-ident join-alias)
                          " INNER JOIN " (types/quote-table table) " AS " (types/quote-ident table-alias)
                          " ON " (types/quote-qualified table-alias target-pk)
                          " = " (types/quote-qualified join-alias child-col)))
                   (str (types/quote-table table) " AS " (types/quote-ident table-alias)))
        link-clause (if join
                      {:sql (str (types/quote-qualified join-alias (:parent-col join)) " = \"_p\".\"_k\"")
                       :params []}
                      {:sql (str (types/quote-qualified table-alias fk) " = \"_p\".\"_k\"")
                       :params []})
        where-clauses (cond-> [link-clause]
                        (some? row-authz)
                        (conj (compile-auth-pred row-authz ctx auth-opts))

                        (seq filter)
                        (into (compile-filters filters-spec filter table-alias all-col-types))

                        (some? cursor)
                        (conj (compile-cursor-predicate cursor sort-info pk (or pk-type (get all-col-types pk)) table-alias)))
        where-sqls (mapv :sql where-clauses)
        where-params (into [] (mapcat :params) where-clauses)
        keys-param (if (some? parent-keys)
                     (types/pg-array parent-key-type parent-keys)
                     :$parent-keys)
        sql (str "SELECT \"_p\".\"_k\" AS \"_grafir_parent_key\", \"_c\".*"
                 " FROM unnest(?::" key-type-sql "[]) WITH ORDINALITY AS \"_p\"(\"_k\", \"_ord\")"
                 " CROSS JOIN LATERAL ("
                 "SELECT " (str/join ", " select-sqls)
                 " FROM " from-sql
                 " WHERE " (str/join " AND " where-sqls)
                 " ORDER BY " order-sql
                 " LIMIT ?"
                 (when (some? offset) " OFFSET ?")
                 ") AS \"_c\""
                 " ORDER BY \"_p\".\"_ord\"")
        params (cond-> [keys-param]
                 true (into select-params)
                 true (into where-params)
                 true (conj eff-limit)
                 (some? offset) (conj offset))]
    (into [sql] params)))
