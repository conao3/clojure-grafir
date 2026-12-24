(ns ^:no-doc grafir.pg.sql.filter
  "Compiles :filter arguments and :pg/args mapped arguments into parameterized
   predicates."
  (:require
    [clojure.string :as str]
    [grafir.error :as error]
    [grafir.pg.sql.authz :as authz]
    [grafir.pg.sql.value :as value]
    [grafir.pg.types :as types]))


(set! *warn-on-reflection* true)


(def supported-filter-ops
  "Set of supported schema-declared SQL filter operators."
  #{:= :!= :< :<= :> :>= :in :ilike :is-null :ilike-any})


(def supported-arg-ops
  "Set of supported :pg/args comparison operators."
  #{:= :!= :< :<= :> :>= :in :ilike})


(def default-max-in-values
  "Default upper bound on the number of values in an :in filter or argument."
  1000)


(def default-max-ilike-length
  "Default upper bound on the length of an :ilike or :ilike-any pattern."
  256)


(def default-max-ilike-wildcards
  "Default upper bound on the number of % and _ wildcards in an :ilike or
   :ilike-any pattern."
  10)


(defn- normalize-filter-entry
  [filter-key filter-spec]
  (cond
    (map? filter-spec)
    {:column (or (:column filter-spec) filter-key)
     :columns (when-let [cs (:columns filter-spec)] (vec cs))
     :op (:op filter-spec)
     :ops (when-let [ops (:ops filter-spec)] (set ops))
     :pg-type (:pg-type filter-spec)}

    (keyword? filter-spec)
    {:column filter-spec :op :=}

    :else
    (throw (ex-info (str "Invalid filter specification for " filter-key)
                    {:grafir/error :invalid-filter-spec
                     :filter filter-key}))))


(defn filter-columns
  "Returns the database columns a schema-declared filter entry reads."
  [filter-key filter-spec]
  (let [{:keys [column columns]} (normalize-filter-entry filter-key filter-spec)]
    (if (seq columns) columns [column])))


(defn- check-in-values!
  [vals max-in-values error-kw]
  (let [max-in-values (or max-in-values default-max-in-values)]
    (when (> (count vals) (long max-in-values))
      (throw (error/bad-user-input (str "Operator :in accepts at most " max-in-values " values, got " (count vals))
                                   error-kw {:op :in :max-in-values max-in-values})))))


(defn- trailing-backslashes
  ^long [^String s]
  (loop [i (dec (.length s))
         cnt 0]
    (if (and (>= i 0) (= \\ (.charAt s i)))
      (recur (unchecked-dec i) (unchecked-inc cnt))
      cnt)))


(defn- check-ilike-pattern!
  [^String pattern op max-ilike-length max-ilike-wildcards error-kw]
  (let [max-len (or max-ilike-length default-max-ilike-length)
        max-wild (or max-ilike-wildcards default-max-ilike-wildcards)
        wildcards (count (filter #(or (= \% %) (= \_ %)) pattern))]
    (when (> (.length pattern) (long max-len))
      (throw (error/bad-user-input (str "Operator " op " pattern exceeds the maximum length of " max-len)
                                   error-kw {:op op :max-ilike-length max-len})))
    (when (> wildcards (long max-wild))
      (throw (error/bad-user-input (str "Operator " op " pattern exceeds the maximum of " max-wild " wildcards")
                                   error-kw {:op op :max-ilike-wildcards max-wild})))
    (when (odd? (trailing-backslashes pattern))
      (throw (error/bad-user-input (str "Operator " op " pattern must not end with an unescaped backslash")
                                   error-kw {:op op})))))


(defn- compile-single-filter
  [table-alias col op val pg-type {:keys [columns col-types error-kw max-in-values
                                          max-ilike-length max-ilike-wildcards]
                                   :or {error-kw :invalid-filter}}]
  (when-not (contains? supported-filter-ops op)
    (throw (ex-info (str "Unsupported filter operator: " (pr-str op))
                    {:grafir/error :invalid-filter-op
                     :op op})))
  (let [col-sql (types/quote-qualified table-alias col)
        enc #(value/encode-user-value pg-type % error-kw)]
    (case op
      ;; A null operand never matches: NULL checks go through :is-null only.
      := (if (nil? val)
           authz/false-sql
           {:sql (str col-sql " = ?") :params [(enc val)]})
      :!= (if (nil? val)
            authz/false-sql
            {:sql (str col-sql " IS DISTINCT FROM ?") :params [(enc val)]})
      :in (do
            (when-not (sequential? val)
              (throw (error/bad-user-input (str "Filter operator :in expects a list, got: " (pr-str val))
                                           error-kw {:op :in})))
            (check-in-values! val max-in-values error-kw)
            (if (empty? val)
              authz/false-sql
              {:sql (str col-sql " IN (" (str/join ", " (repeat (count val) "?")) ")")
               :params (mapv enc val)}))
      :is-null (cond
                 (true? val) {:sql (str col-sql " IS NULL") :params []}
                 (false? val) {:sql (str col-sql " IS NOT NULL") :params []}
                 (nil? val) authz/true-sql
                 :else (throw (error/bad-user-input (str "Filter operator :is-null expects a boolean, got: " (pr-str val))
                                                    error-kw {:op :is-null})))
      :ilike-any (cond
                   (nil? val) authz/false-sql
                   (not (string? val))
                   (throw (error/bad-user-input (str "Filter operator :ilike-any expects a string, got: " (pr-str val))
                                                error-kw {:op :ilike-any}))
                   :else
                   (let [_ (check-ilike-pattern! val :ilike-any max-ilike-length max-ilike-wildcards error-kw)
                         cols (or (seq columns) [col])
                         parts (mapv #(str (types/quote-qualified table-alias %) " ILIKE ?") cols)]
                     {:sql (if (= 1 (count parts))
                             (first parts)
                             (str "(" (str/join " OR " parts) ")"))
                      :params (mapv (fn [c]
                                      (value/encode-user-value (or (get col-types c) :text) val error-kw))
                                    cols)}))
      :ilike (cond
               (nil? val) authz/false-sql
               (not (string? val))
               (throw (error/bad-user-input (str "Filter operator :ilike expects a string, got: " (pr-str val))
                                            error-kw {:op :ilike}))
               :else
               (do
                 (check-ilike-pattern! val :ilike max-ilike-length max-ilike-wildcards error-kw)
                 {:sql (str col-sql " ILIKE ?")
                  :params [(enc val)]}))
      (:< :<= :> :>=)
      (if (nil? val)
        authz/false-sql
        {:sql (str col-sql " " (get value/op->sql op) " ?")
         :params [(enc val)]}))))


(defn- normalize-input-key
  [k]
  (if (string? k) (keyword k) k))


(declare compile-filters*)


(defn compile-filters
  "Compiles user filter arguments against schema-declared :pg/filters into
   a vector of {:sql ... :params [...]} clauses in deterministic key order.
   limits ({:max-in-values :max-ilike-length :max-ilike-wildcards}, each
   defaulting to the default-max-* values) bound :in lists and :ilike /
   :ilike-any patterns."
  ([filters-spec filter-args table-alias col-types]
   (compile-filters filters-spec filter-args table-alias col-types nil))
  ([filters-spec filter-args table-alias col-types limits]
   (compile-filters* filters-spec filter-args table-alias col-types limits)))


(defn- compile-filters*
  [filters-spec filter-args table-alias col-types limits]
  (if (empty? filter-args)
    []
    (let [filter-args (into {} (map (fn [[k v]] [(normalize-input-key k) v])) filter-args)
          sorted-keys (sort-by name (keys filter-args))]
      (reduce
        (fn [clauses fk]
          (when-not (contains? filters-spec fk)
            (throw (error/bad-user-input (str "Undeclared filter argument: " (pr-str fk))
                                         :invalid-filter {:filter fk})))
          (let [{:keys [column columns op ops pg-type]} (normalize-filter-entry fk (get filters-spec fk))
                eff-pg-type (or pg-type (get col-types column))
                raw-val (get filter-args fk)
                fopts (merge (select-keys limits [:max-in-values :max-ilike-length :max-ilike-wildcards])
                             {:columns columns :col-types col-types})]
            (cond
              ;; Explicit single operator declared on the filter spec
              (some? op)
              (conj clauses (compile-single-filter table-alias column op raw-val eff-pg-type fopts))

              ;; Multiple operators allowed: value may be {:op-kw val, ...}
              (and (some? ops) (map? raw-val))
              (do
                (when (empty? raw-val)
                  (throw (error/bad-user-input "Filter operator map cannot be empty"
                                               :invalid-filter {:filter fk})))
                (reduce
                  (fn [acc op-kw]
                    (let [op-kw (normalize-input-key op-kw)]
                      (when-not (contains? ops op-kw)
                        (throw (error/bad-user-input (str "Filter operator " op-kw " not allowed on " fk)
                                                     :invalid-filter {:filter fk :op op-kw})))
                      (conj acc (compile-single-filter table-alias column op-kw
                                                       (value/map-get raw-val op-kw)
                                                       eff-pg-type fopts))))
                  clauses
                  (sort-by name (keys raw-val))))

              ;; Multiple operators allowed with direct scalar value defaults to :=
              (and (some? ops) (contains? ops :=))
              (conj clauses (compile-single-filter table-alias column := raw-val eff-pg-type fopts))

              :else
              (throw (error/bad-user-input (str "Invalid filter value for " fk)
                                           :invalid-filter {:filter fk})))))
        []
        sorted-keys))))


(defn normalize-arg-spec
  "Normalizes one :pg/args entry (a column keyword or
   {:column ... :pg-type ... :op ... :required? ...}) into a map."
  [arg-key spec]
  (cond
    (keyword? spec) {:column spec :op :=}
    (true? spec) {:column arg-key :op :=}
    (map? spec) (assoc spec
                       :column (or (:column spec) arg-key)
                       :op (or (:op spec) :=))
    :else (throw (ex-info (str "Invalid :pg/args entry for " (pr-str arg-key) ": " (pr-str spec))
                          {:grafir/error :invalid-pg-args
                           :arg arg-key}))))


(declare compile-arg-predicates*)


(defn compile-arg-predicates
  "Compiles schema-declared :pg/args mappings against the coerced field args
   into WHERE clauses in deterministic key order.

   An argument that was not provided omits its predicate (or matches nothing
   when the entry declares :required? true; a to-one root lookup with no
   provided argument at all also matches nothing). An argument explicitly provided
   as null matches nothing (FALSE), so an optional key argument never
   degrades into an unfiltered query."
  ([args-spec args table-alias column-map col-types]
   (compile-arg-predicates args-spec args table-alias column-map col-types nil))
  ([args-spec args table-alias column-map col-types limits]
   (compile-arg-predicates* args-spec args table-alias column-map col-types limits)))


(defn- compile-arg-predicates*
  [args-spec args table-alias column-map col-types limits]
  (reduce
    (fn [clauses ak]
      (let [{:keys [column op pg-type required?]} (normalize-arg-spec ak (get args-spec ak))
            db-col (authz/resolve-db-col column column-map)
            eff-pg-type (or pg-type (authz/column-pg-type col-types db-col column))
            present? (contains? args ak)
            v (get args ak)]
        (cond
          (not present?) (if required? (conj clauses authz/false-sql) clauses)
          (nil? v) (conj clauses authz/false-sql)
          :else (conj clauses (compile-single-filter table-alias db-col op v eff-pg-type
                                                     (assoc (select-keys limits [:max-in-values :max-ilike-length
                                                                                 :max-ilike-wildcards])
                                                            :error-kw :invalid-argument))))))
    []
    (sort-by name (keys args-spec))))
