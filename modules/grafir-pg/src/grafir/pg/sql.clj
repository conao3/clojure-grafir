(ns grafir.pg.sql
  "Offline parameterized PostgreSQL query compiler for grafir-pg.

   Compiles root queries, per-level LATERAL Top-N child batch queries (both
   direct FK and many-to-many join tables), schema-declared argument
   predicates, filters, sorts, cursor or offset pagination, connection page
   queries, SQL row-level WHERE authorization, and silent CASE WHEN column
   masking into deterministic [sql & params] vectors with zero DB connection."
  (:require
    [clojure.string :as str]
    [grafir.error :as error]
    [grafir.pg.sql.authz :as authz]
    [grafir.pg.sql.filter :as filter]
    [grafir.pg.sql.sort :as sort]
    [grafir.pg.types :as types]))


(set! *warn-on-reflection* true)


(def reserved-args
  "GraphQL argument names that grafir-pg interprets as pagination, filter, and
   sort arguments on every :pg field."
  #{:filter :sort :cursor :after :limit :first :offset})


(def default-max-offset
  "Default upper bound on the :offset argument."
  10000)


;; ---------------------------------------------------------------------------
;; Columns
;; ---------------------------------------------------------------------------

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
                (authz/compile-auth-pred auth ctx (assoc auth-opts :table-alias table-alias :args nil))]
            {:sqls (conj sqls (str "CASE WHEN " pred-sql " THEN " col-sql " ELSE NULL END AS " out-ident))
             :params (into params pred-params)})
          {:sqls (conj sqls (str col-sql " AS " out-ident))
           :params params})))
    {:sqls [] :params []}
    columns))


;; ---------------------------------------------------------------------------
;; Limits and pagination modes
;; ---------------------------------------------------------------------------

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
          (throw (error/bad-user-input (str "Invalid limit argument: " (pr-str requested-limit))
                                       :invalid-limit {:limit requested-limit})))
        (min requested-limit cap)))))


(defn- validate-offset!
  [offset max-offset]
  (when (some? offset)
    (when-not (and (int? offset) (not (neg? offset)))
      (throw (error/bad-user-input (str "Invalid offset argument: " (pr-str offset))
                                   :invalid-offset {:offset offset})))
    (let [max-offset (or max-offset default-max-offset)]
      (when (> (long offset) (long max-offset))
        (throw (error/bad-user-input (str "Offset " offset " exceeds the maximum of " max-offset)
                                     :offset-limit-exceeded {:offset offset :max-offset max-offset}))))
    offset))


(defn pagination-modes
  "Normalizes a :pg/pagination declaration (:cursor, :offset, :both, a
   collection of those, or nil for both) into a set of allowed modes."
  [pagination]
  (let [modes (cond
                (nil? pagination) #{:offset :cursor}
                (coll? pagination) (set pagination)
                :else #{pagination})]
    (if (contains? modes :both)
      (-> modes (disj :both) (conj :offset :cursor))
      modes)))


(defn- check-pagination-mode!
  [pagination cursor offset]
  (let [modes (pagination-modes pagination)]
    (when (and (some? cursor) (not (contains? modes :cursor)))
      (throw (error/bad-user-input "Cursor pagination is not enabled for this field"
                                   :pagination-mode-violation {:mode :cursor})))
    (when (and (some? offset) (not (contains? modes :offset)))
      (throw (error/bad-user-input "Offset pagination is not enabled for this field"
                                   :pagination-mode-violation {:mode :offset})))))


;; ---------------------------------------------------------------------------
;; Query assembly
;; ---------------------------------------------------------------------------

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
  [columns extra-column-map]
  (merge (reduce (fn [m raw-col]
                   (let [{:keys [field column]} (normalize-column-spec raw-col)]
                     (assoc m field column)))
                 {}
                 columns)
         extra-column-map))


(def cursor-value-key
  "Output alias of the sort-column helper value selected for connection cursors."
  :_grafir_cursor_v)


(def cursor-pk-key
  "Output alias of the primary-key helper value selected for connection cursors."
  :_grafir_cursor_pk)


(defn- arg-clauses
  "Compiles :pg/args predicates. A to-one root lookup whose :pg/args emitted no
   predicate at all (every mapped argument omitted) matches nothing, so it
   never returns an arbitrary first row."
  [arg-specs args table-alias column-map col-types root-one? limits]
  (let [clauses (filter/compile-arg-predicates arg-specs args table-alias column-map col-types limits)]
    (if (and root-one? (empty? clauses))
      [authz/false-sql]
      clauses)))


(defn- prepare-query
  "Shared assembly for root and child queries. Returns the SELECT list, WHERE
   clauses (beyond any relation link), ORDER BY, and LIMIT/OFFSET params."
  [{:keys [pk pk-type columns row-authz ctx policies args arg-specs child?
           filters-spec filter sorts-spec sort cursor pagination max-offset
           limit field-max offset cardinality col-types column-map connection? share-cursor-column?] :as spec}
   table-alias]
  (let [all-col-types (build-col-types columns pk pk-type col-types)
        column-map (build-column-map columns column-map)
        auth-opts {:policies policies
                   :table-alias table-alias
                   :column-map column-map
                   :col-types all-col-types
                   :args args}
        {select-sqls :sqls select-params :params}
        (compile-select-columns columns table-alias ctx auth-opts)
        sort-info (sort/resolve-sort sorts-spec sort pk all-col-types)
        shared-cursor-column? (and connection? share-cursor-column?
                                   (= pk (:column sort-info))
                                   (= (get all-col-types pk) (:pg-type sort-info)))
        select-sqls (cond-> select-sqls
                      connection?
                      (conj (str (types/quote-qualified table-alias (:column sort-info))
                                 " AS " (types/quote-ident cursor-value-key)))

                      (and connection? (not shared-cursor-column?))
                      (conj (str (types/quote-qualified table-alias pk)
                                 " AS " (types/quote-ident cursor-pk-key))))
        order-sql (sort/compile-order-by sort-info pk table-alias)
        _ (check-pagination-mode! pagination cursor offset)
        eff-limit (compute-effective-limit limit field-max (if connection? :many cardinality))
        _ (validate-offset! offset max-offset)
        where-clauses (cond-> []
                        (some? row-authz)
                        (conj (authz/compile-auth-pred row-authz ctx auth-opts))

                        (seq arg-specs)
                        (into (arg-clauses arg-specs args table-alias column-map all-col-types
                                           (and (not child?) (not connection?) (= :one cardinality))
                                           spec))

                        (seq filter)
                        (into (filter/compile-filters filters-spec filter table-alias all-col-types spec))

                        (some? cursor)
                        (conj (sort/compile-cursor-predicate cursor sort-info pk (or pk-type (get all-col-types pk)) table-alias)))]
    {:select-sqls select-sqls
     :select-params select-params
     :where-sqls (mapv :sql where-clauses)
     :where-params (into [] (mapcat :params) where-clauses)
     :order-sql order-sql
     :sort-info sort-info
     :shared-cursor-column? shared-cursor-column?
     :fetch-limit (if connection? (inc (long eff-limit)) eff-limit)
     :page-size eff-limit
     :col-types all-col-types}))


(defn compile-root-select*
  "Like compile-root-select, but returns {:sql-vec [sql & params] :sort-info
   ... :page-size n :col-types ...} for planners that need the resolved sort
   and page size (for example connection cursors)."
  [{:keys [table offset] :as spec}]
  (let [pk (or (:pk spec) :id)
        table-alias :_t
        {:keys [select-sqls select-params where-sqls where-params order-sql fetch-limit] :as q}
        (prepare-query (assoc spec :pk pk) table-alias)
        sql (str "SELECT " (str/join ", " select-sqls)
                 " FROM " (types/quote-table table) " AS " (types/quote-ident table-alias)
                 (when (seq where-sqls)
                   (str " WHERE " (str/join " AND " where-sqls)))
                 " ORDER BY " order-sql
                 " LIMIT ?"
                 (when (some? offset) " OFFSET ?"))
        params (cond-> (into (vec select-params) where-params)
                 true (conj fetch-limit)
                 (some? offset) (conj offset))]
    (assoc (select-keys q [:sort-info :page-size :col-types])
           :sql-vec (into [sql] params))))


(defn compile-root-select
  "Compiles a root PostgreSQL SELECT query into a parameterized [sql & params]
   vector. Operates 100% offline with zero database connection."
  [spec]
  (:sql-vec (compile-root-select* spec)))


(defn compile-child-batch-select*
  "Like compile-child-batch-select, but returns query metadata alongside
   :sql-vec. A planner may set :share-cursor-column? and use the reported
   :shared-cursor-column? to read both cursor components from one alias."
  [{:keys [table fk join parent-key-type parent-keys offset] :as spec}]
  (when-not (or fk join)
    (throw (ex-info "Child batch query requires either :fk or :join"
                    {:grafir/error :missing-relation-spec})))
  (when-not parent-key-type
    (throw (ex-info "Child batch query requires :parent-key-type"
                    {:grafir/error :missing-parent-key-type})))
  (let [pk (or (:pk spec) :id)
        table-alias :_t
        join-alias :_j
        key-type-sql (types/pg-type-sql parent-key-type)
        {:keys [select-sqls select-params where-sqls where-params order-sql fetch-limit] :as q}
        (prepare-query (assoc spec :pk pk :child? true) table-alias)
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
        link-sql (if join
                   (str (types/quote-qualified join-alias (:parent-col join)) " = \"_p\".\"_k\"")
                   (str (types/quote-qualified table-alias fk) " = \"_p\".\"_k\""))
        keys-param (if (some? parent-keys)
                     (types/pg-array parent-key-type parent-keys)
                     :$parent-keys)
        sql (str "SELECT \"_p\".\"_k\" AS \"_grafir_parent_key\", \"_c\".*"
                 " FROM unnest(?::" key-type-sql "[]) WITH ORDINALITY AS \"_p\"(\"_k\", \"_ord\")"
                 " CROSS JOIN LATERAL ("
                 "SELECT " (str/join ", " select-sqls)
                 " FROM " from-sql
                 " WHERE " (str/join " AND " (into [link-sql] where-sqls))
                 " ORDER BY " order-sql
                 " LIMIT ?"
                 (when (some? offset) " OFFSET ?")
                 ") AS \"_c\""
                 " ORDER BY \"_p\".\"_ord\"")
        params (cond-> [keys-param]
                 true (into select-params)
                 true (into where-params)
                 true (conj fetch-limit)
                 (some? offset) (conj offset))]
    (assoc (select-keys q [:sort-info :page-size :col-types :shared-cursor-column?])
           :sql-vec (into [sql] params))))


(defn compile-child-batch-select
  "Compiles a per-level child batch PostgreSQL query with per-parent Top-N
   using unnest(?::<type>[]) WITH ORDINALITY CROSS JOIN LATERAL.

   Supports direct FK relations (:fk) and many-to-many join-table traversals
   (:join {:through ... :parent-col ... :child-col ... :child-pk ...}).
   Operates 100% offline with zero database connection."
  [spec]
  (:sql-vec (compile-child-batch-select* spec)))
