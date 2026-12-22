(ns grafir.pg.sql
  "Offline parameterized PostgreSQL query compiler for grafir-pg.

   Compiles root queries, per-level LATERAL Top-N child batch queries (both
   direct FK and many-to-many join tables), schema-declared argument
   predicates, filters, sorts, cursor or offset pagination, connection page
   queries, SQL row-level WHERE authorization, and silent CASE WHEN column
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
      LocalDate
      OffsetDateTime)
    (java.util
      Base64
      UUID)))


(set! *warn-on-reflection* true)


(def supported-filter-ops
  "Set of supported schema-declared SQL filter operators."
  #{:= :!= :< :<= :> :>= :in :ilike :is-null :ilike-any})


(def supported-arg-ops
  "Set of supported :pg/args comparison operators."
  #{:= :!= :< :<= :> :>= :in :ilike})


(def reserved-args
  "GraphQL argument names that grafir-pg interprets as pagination, filter, and
   sort arguments on every :pg field."
  #{:filter :sort :cursor :after :limit :first :offset})


(def default-max-offset
  "Default upper bound on the :offset argument."
  10000)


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


(def ^:private op->sql
  {:= "="
   :!= "<>"
   :< "<"
   :<= "<="
   :> ">"
   :>= ">="
   :ilike "ILIKE"})


(defn bad-user-input
  "Returns a public ex-info for invalid client input (BAD_USER_INPUT)."
  [msg error-kw data]
  (ex-info msg (merge data {:grafir/error error-kw
                            :grafir/public? true
                            :extensions {:code "BAD_USER_INPUT"}})))


(defn- encode-user-value
  "Encodes a client-supplied value, turning encoding failures into a public
   BAD_USER_INPUT error tagged with error-kw."
  [pg-type v error-kw]
  (if (and pg-type (some? v))
    (try
      (types/encode-param pg-type v)
      (catch Exception e
        (throw (ex-info (str "Invalid value " (pr-str v) " for PostgreSQL type " (pr-str pg-type))
                        {:grafir/error error-kw
                         :grafir/public? true
                         :extensions {:code "BAD_USER_INPUT"}}
                        e))))
    v))


(defn- maybe-encode
  [pg-type v]
  (if (and pg-type (some? v))
    (types/encode-param pg-type v)
    v))


(defn- map-get
  [m k]
  (if (contains? m k) (get m k) (get m (name k))))


;; ---------------------------------------------------------------------------
;; Cursors
;; ---------------------------------------------------------------------------

(defn- cursor-json-value
  [v]
  (cond
    (instance? UUID v) (str v)
    (instance? Instant v) (str v)
    (instance? OffsetDateTime v) (str v)
    (instance? LocalDate v) (str v)
    (keyword? v) (name v)
    (instance? BigDecimal v) (.toPlainString ^BigDecimal v)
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
        ^String json-str (json/write-str payload)
        bytes (.getBytes json-str StandardCharsets/UTF_8)]
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bytes)))


(def default-max-cursor-length
  "Default upper bound on encoded Base64 cursor string length."
  4096)


(defn- cursor-scalar?
  [v]
  (and (some? v)
       (not (coll? v))
       (not (.isArray (class v)))))


(defn decode-cursor
  "Decodes a URL-safe Base64 cursor string back into a Clojure map with keyword keys.
   Throws a public BAD_USER_INPUT ex-info on malformed cursor input."
  [cursor-str]
  (when-not (and (string? cursor-str) (seq cursor-str))
    (throw (bad-user-input "Invalid cursor: expected non-empty string"
                           :invalid-cursor {})))
  (when (> (.length ^String cursor-str) default-max-cursor-length)
    (throw (bad-user-input (str "Invalid cursor: exceeds maximum length of " default-max-cursor-length)
                           :invalid-cursor {:max-cursor-length default-max-cursor-length})))
  (try
    (let [bytes (.decode (Base64/getUrlDecoder) ^String cursor-str)
          s (String. bytes StandardCharsets/UTF_8)
          parsed (json/read-str s :key-fn keyword)]
      (when-not (map? parsed)
        (throw (bad-user-input "Invalid cursor payload: expected JSON object"
                               :invalid-cursor {})))
      parsed)
    (catch clojure.lang.ExceptionInfo e
      (throw e))
    (catch Exception e
      (throw (ex-info "Malformed pagination cursor"
                      {:grafir/error :invalid-cursor
                       :grafir/public? true
                       :extensions {:code "BAD_USER_INPUT"}}
                      e)))))


;; ---------------------------------------------------------------------------
;; Authorization predicates
;; ---------------------------------------------------------------------------

(defn- ctx-key?
  [x]
  (and (keyword? x) (= "ctx" (namespace x))))


(defn- arg-key?
  [x]
  (and (keyword? x) (= "arg" (namespace x))))


(defn- arg-ref?
  [x]
  (or (arg-key? x)
      (and (vector? x)
           (= 2 (count x))
           (= :arg (first x))
           (keyword? (second x)))))


(defn- column-ref?
  "Returns true if x names a record field (a table column) in a grafir.auth
   predicate, mirroring grafir.auth operand classification."
  [x]
  (and (keyword? x) (not (ctx-key? x)) (not (arg-key? x))))


(defn- read-ctx-value
  [ctx k]
  (if (contains? ctx k)
    (get ctx k)
    (get ctx (keyword (name k)))))


(defn- read-arg-value
  [args x]
  (let [k (if (keyword? x) (keyword (name x)) (second x))]
    (if (contains? args k)
      (get args k)
      (get args (name k)))))


(defn- static-value
  [ctx args x]
  (cond
    (ctx-key? x) (read-ctx-value ctx x)
    (arg-ref? x) (read-arg-value args x)
    :else x))


(defn- principal-ref?
  [x]
  (or (ctx-key? x) (arg-ref? x)))


(defn- resolve-db-col
  [field-kw column-map]
  (or (get column-map field-kw) field-kw))


(defn- column-pg-type
  [col-types db-col field-kw]
  (or (get col-types db-col) (get col-types field-kw)))


(defn- deterministic-values
  [coll]
  (if (set? coll)
    (vec (sort-by (juxt (comp str type) str) coll))
    (vec coll)))


(defn- non-sql-rule!
  [node]
  (throw (ex-info (str "Authorization predicate cannot be compiled to SQL: " (pr-str node))
                  {:grafir/error :non-sql-auth-predicate
                   :rule node})))


(def ^:private false-sql {:sql "FALSE" :params []})
(def ^:private true-sql {:sql "TRUE" :params []})


(defn- compile-eq
  [left right {:keys [table-alias column-map col-types]} ctx args]
  (let [left-col? (column-ref? left)
        right-col? (column-ref? right)]
    (cond
      (and left-col? right-col?)
      {:sql (str (types/quote-qualified table-alias (resolve-db-col left column-map))
                 " = "
                 (types/quote-qualified table-alias (resolve-db-col right column-map)))
       :params []}

      (or left-col? right-col?)
      (let [[col other] (if left-col? [left right] [right left])
            db-col (resolve-db-col col column-map)
            pg-type (column-pg-type col-types db-col col)
            v (static-value ctx args other)]
        (cond
          ;; A :ctx/* or :arg/* operand that is nil fails closed (never IS NULL).
          (and (principal-ref? other) (nil? v)) false-sql
          ;; A literal nil is an intentional NULL check.
          (nil? v) {:sql (str (types/quote-qualified table-alias db-col) " IS NULL")
                    :params []}
          :else {:sql (str (types/quote-qualified table-alias db-col) " = ?")
                 :params [(if (arg-ref? other)
                            (encode-user-value pg-type v :invalid-argument)
                            (maybe-encode pg-type v))]}))

      :else
      (let [lv (static-value ctx args left)
            rv (static-value ctx args right)]
        (if (or (and (principal-ref? left) (nil? lv))
                (and (principal-ref? right) (nil? rv))
                (not= (if (uuid? lv) (str lv) lv) (if (uuid? rv) (str rv) rv)))
          false-sql
          true-sql)))))


(defn- array-elem-type
  [pg-type]
  (when (and (vector? pg-type) (= :array (first pg-type)))
    (second pg-type)))


(defn- compile-in
  [node lhs rhs {:keys [table-alias column-map col-types]} ctx args]
  (let [lhs-col? (column-ref? lhs)
        rhs-col? (column-ref? rhs)]
    (cond
      (and lhs-col? (not rhs-col?))
      (let [db-col (resolve-db-col lhs column-map)
            pg-type (column-pg-type col-types db-col lhs)
            coll (static-value ctx args rhs)]
        (cond
          (not (and (or (set? coll) (sequential? coll)) (seq coll))) false-sql
          (nil? pg-type)
          (throw (ex-info (str "[:in] authorization over column " (pr-str db-col)
                               " requires a known :pg/type")
                          {:grafir/error :non-sql-auth-predicate
                           :rule node}))
          :else
          (let [vals (deterministic-values coll)
                vals (if (arg-ref? rhs)
                       (mapv #(encode-user-value pg-type % :invalid-argument) vals)
                       vals)]
            {:sql (str (types/quote-qualified table-alias db-col)
                       " = ANY(?::" (types/pg-type-sql pg-type) "[])")
             :params [(types/pg-array pg-type vals)]})))

      (and rhs-col? (not lhs-col?))
      (let [db-col (resolve-db-col rhs column-map)
            elem-type (array-elem-type (column-pg-type col-types db-col rhs))
            v (static-value ctx args lhs)]
        (cond
          (nil? v) false-sql
          (nil? elem-type)
          (throw (ex-info (str "[:in <value> <column>] authorization requires an array :pg/type on "
                               (pr-str db-col))
                          {:grafir/error :non-sql-auth-predicate
                           :rule node}))
          :else
          {:sql (str "? = ANY(" (types/quote-qualified table-alias db-col) ")")
           :params [(if (arg-ref? lhs)
                      (encode-user-value elem-type v :invalid-argument)
                      (maybe-encode elem-type v))]}))

      (and lhs-col? rhs-col?)
      (non-sql-rule! node)

      :else
      (let [v (static-value ctx args lhs)
            coll (static-value ctx args rhs)]
        (if (and (some? v)
                 (or (set? coll) (sequential? coll))
                 (some #(= (if (uuid? v) (str v) v) (if (uuid? %) (str %) %)) coll))
          true-sql
          false-sql)))))


(defn compile-auth-pred
  "Compiles a grafir.auth predicate into a parameterized SQL boolean expression
   {:sql string :params vector}.

   Simplifies the predicate against ctx and the coerced field args using
   grafir.auth/simplify-rule first, so static :role, :authenticated, and
   :ctx-fn checks fold into TRUE/FALSE or short-circuit. A :ctx/* or :arg/*
   operand that is nil fails closed to FALSE; use [:is-null col] for NULL
   checks."
  ([rule ctx]
   (compile-auth-pred rule ctx nil))
  ([rule ctx {:keys [policies table-alias column-map col-types args] :as opts}]
   (let [simplified (auth/simplify-rule rule ctx policies args)]
     (letfn [(compile-node
               [node]
               (cond
                 (or (true? node) (= :allow node)) true-sql
                 (or (false? node) (= :deny node)) false-sql

                 (vector? node)
                 (let [[op & rargs] node]
                   (case op
                     :self
                     (let [field-kw (first rargs)
                           db-col (resolve-db-col field-kw column-map)
                           uid (auth/ctx-user-id ctx)]
                       (if (nil? uid)
                         false-sql
                         {:sql (str (types/quote-qualified table-alias db-col) " = ?")
                          :params [(maybe-encode (column-pg-type col-types db-col field-kw) uid)]}))

                     :is-null
                     {:sql (str (types/quote-qualified table-alias (resolve-db-col (first rargs) column-map))
                                " IS NULL")
                      :params []}

                     :=
                     (compile-eq (first rargs) (second rargs) opts ctx args)

                     :in
                     (compile-in node (first rargs) (second rargs) opts ctx args)

                     :and
                     (loop [remaining rargs
                            sqls []
                            params []]
                       (if (empty? remaining)
                         (case (count sqls)
                           0 true-sql
                           1 {:sql (first sqls) :params params}
                           {:sql (str "(" (str/join " AND " sqls) ")")
                            :params params})
                         (let [{:keys [sql] p :params} (compile-node (first remaining))]
                           (cond
                             (= "FALSE" sql) false-sql
                             (= "TRUE" sql) (recur (rest remaining) sqls params)
                             :else (recur (rest remaining)
                                          (conj sqls sql)
                                          (into params p))))))

                     :or
                     (loop [remaining rargs
                            sqls []
                            params []]
                       (if (empty? remaining)
                         (case (count sqls)
                           0 false-sql
                           1 {:sql (first sqls) :params params}
                           {:sql (str "(" (str/join " OR " sqls) ")")
                            :params params})
                         (let [{:keys [sql] p :params} (compile-node (first remaining))]
                           (cond
                             (= "TRUE" sql) true-sql
                             (= "FALSE" sql) (recur (rest remaining) sqls params)
                             :else (recur (rest remaining)
                                          (conj sqls sql)
                                          (into params p))))))

                     :not
                     (let [{:keys [sql params]} (compile-node (first rargs))]
                       (case sql
                         "TRUE" false-sql
                         "FALSE" true-sql
                         {:sql (str "(NOT (" sql "))") :params params}))

                     (non-sql-rule! node)))

                 :else
                 (throw (ex-info (str "Invalid authorization predicate: " (pr-str node))
                                 {:grafir/error :invalid-auth-rule
                                  :rule node}))))]
       (compile-node simplified)))))


(defn in-rule-columns
  "Returns the record columns used as the left operand of [:in col coll]
   predicates in rule (after resolving named policies). Those columns need a
   known PostgreSQL type for = ANY(?::type[])."
  [rule policies]
  (let [resolved (auth/resolve-rule rule policies)
        acc (volatile! #{})]
    (letfn [(walk
              [node]
              (when (vector? node)
                (let [[op & rargs] node]
                  (case op
                    :in (when (and (column-ref? (first rargs)) (not (column-ref? (second rargs))))
                          (vswap! acc conj (first rargs)))
                    (:and :or :not) (run! walk rargs)
                    nil))))]
      (walk resolved)
      @acc)))


(defn validate-sql-rule!
  "Validates at schema compile time that rule (after resolving named policies)
   only uses predicates grafir-pg can compile to SQL: :role, :authenticated,
   :ctx-fn (folded statically), :self, :=, :in (not between two columns),
   :is-null, and the :and / :or / :not combinators. Throws for :record-fn and
   any other predicate."
  [rule policies]
  (let [resolved (auth/resolve-rule rule policies)]
    (letfn [(walk
              [node]
              (cond
                (or (true? node) (false? node) (= :allow node) (= :deny node)) nil

                (vector? node)
                (let [[op & rargs] node]
                  (case op
                    (:role :authenticated :ctx-fn :self :is-null :=) nil
                    :in (when (every? column-ref? rargs)
                          (non-sql-rule! node))
                    (:and :or :not) (run! walk rargs)
                    (non-sql-rule! node)))

                :else (non-sql-rule! node)))]
      (walk resolved)
      rule)))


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
                (compile-auth-pred auth ctx (assoc auth-opts :table-alias table-alias :args nil))]
            {:sqls (conj sqls (str "CASE WHEN " pred-sql " THEN " col-sql " ELSE NULL END AS " out-ident))
             :params (into params pred-params)})
          {:sqls (conj sqls (str col-sql " AS " out-ident))
           :params params})))
    {:sqls [] :params []}
    columns))


;; ---------------------------------------------------------------------------
;; Filters and argument predicates
;; ---------------------------------------------------------------------------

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
      (throw (bad-user-input (str "Operator :in accepts at most " max-in-values " values, got " (count vals))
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
      (throw (bad-user-input (str "Operator " op " pattern exceeds the maximum length of " max-len)
                             error-kw {:op op :max-ilike-length max-len})))
    (when (> wildcards (long max-wild))
      (throw (bad-user-input (str "Operator " op " pattern exceeds the maximum of " max-wild " wildcards")
                             error-kw {:op op :max-ilike-wildcards max-wild})))
    (when (odd? (trailing-backslashes pattern))
      (throw (bad-user-input (str "Operator " op " pattern must not end with an unescaped backslash")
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
        enc #(encode-user-value pg-type % error-kw)]
    (case op
      := (if (nil? val)
           {:sql (str col-sql " IS NULL") :params []}
           {:sql (str col-sql " = ?") :params [(enc val)]})
      :!= (if (nil? val)
            {:sql (str col-sql " IS NOT NULL") :params []}
            {:sql (str col-sql " <> ?") :params [(enc val)]})
      :in (do
            (when-not (sequential? val)
              (throw (bad-user-input (str "Filter operator :in expects a list, got: " (pr-str val))
                                     error-kw {:op :in})))
            (check-in-values! val max-in-values error-kw)
            (if (empty? val)
              false-sql
              {:sql (str col-sql " IN (" (str/join ", " (repeat (count val) "?")) ")")
               :params (mapv enc val)}))
      :is-null (cond
                 (true? val) {:sql (str col-sql " IS NULL") :params []}
                 (false? val) {:sql (str col-sql " IS NOT NULL") :params []}
                 (nil? val) true-sql
                 :else (throw (bad-user-input (str "Filter operator :is-null expects a boolean, got: " (pr-str val))
                                              error-kw {:op :is-null})))
      :ilike-any (cond
                   (nil? val) false-sql
                   (not (string? val))
                   (throw (bad-user-input (str "Filter operator :ilike-any expects a string, got: " (pr-str val))
                                          error-kw {:op :ilike-any}))
                   :else
                   (let [_ (check-ilike-pattern! val :ilike-any max-ilike-length max-ilike-wildcards error-kw)
                         cols (or (seq columns) [col])
                         parts (mapv #(str (types/quote-qualified table-alias %) " ILIKE ?") cols)]
                     {:sql (if (= 1 (count parts))
                             (first parts)
                             (str "(" (str/join " OR " parts) ")"))
                      :params (mapv (fn [c]
                                      (encode-user-value (or (get col-types c) :text) val error-kw))
                                    cols)}))
      :ilike (cond
               (nil? val) false-sql
               (not (string? val))
               (throw (bad-user-input (str "Filter operator :ilike expects a string, got: " (pr-str val))
                                      error-kw {:op :ilike}))
               :else
               (do
                 (check-ilike-pattern! val :ilike max-ilike-length max-ilike-wildcards error-kw)
                 {:sql (str col-sql " ILIKE ?")
                  :params [(enc val)]}))
      (:< :<= :> :>=)
      (if (nil? val)
        false-sql
        {:sql (str col-sql " " (get op->sql op) " ?")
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
            (throw (bad-user-input (str "Undeclared filter argument: " (pr-str fk))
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
                  (throw (bad-user-input "Filter operator map cannot be empty"
                                         :invalid-filter {:filter fk})))
                (reduce
                  (fn [acc op-kw]
                    (let [op-kw (normalize-input-key op-kw)]
                      (when-not (contains? ops op-kw)
                        (throw (bad-user-input (str "Filter operator " op-kw " not allowed on " fk)
                                               :invalid-filter {:filter fk :op op-kw})))
                      (conj acc (compile-single-filter table-alias column op-kw
                                                       (map-get raw-val op-kw)
                                                       eff-pg-type fopts))))
                  clauses
                  (sort-by name (keys raw-val))))

              ;; Multiple operators allowed with direct scalar value defaults to :=
              (and (some? ops) (contains? ops :=))
              (conj clauses (compile-single-filter table-alias column := raw-val eff-pg-type fopts))

              :else
              (throw (bad-user-input (str "Invalid filter value for " fk)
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
            db-col (resolve-db-col column column-map)
            eff-pg-type (or pg-type (column-pg-type col-types db-col column))
            present? (contains? args ak)
            v (get args ak)]
        (cond
          (not present?) (if required? (conj clauses false-sql) clauses)
          (nil? v) (conj clauses false-sql)
          :else (conj clauses (compile-single-filter table-alias db-col op v eff-pg-type
                                                     (assoc (select-keys limits [:max-in-values :max-ilike-length
                                                                                 :max-ilike-wildcards])
                                                            :error-kw :invalid-argument))))))
    []
    (sort-by name (keys args-spec))))


;; ---------------------------------------------------------------------------
;; Sorting
;; ---------------------------------------------------------------------------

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


(defn- invalid-sort!
  [msg data]
  (throw (bad-user-input msg :invalid-sort data)))


(defn- normalize-sort-dir
  [dir]
  (let [s (cond
            (nil? dir) "asc"
            (keyword? dir) (name dir)
            (string? dir) dir
            :else nil)]
    (case (some-> s str/lower-case)
      "asc" :asc
      "desc" :desc
      (invalid-sort! (str "Invalid sort direction: " (pr-str dir)) {:dir dir}))))


(defn- normalize-sort-by
  [by]
  (cond
    (keyword? by) by
    (and (string? by) (seq by)) (keyword by)
    :else (invalid-sort! (str "Invalid sort field: " (pr-str by)) {:sort by})))


(defn normalize-sort-arg
  "Normalizes a GraphQL sort argument into {:by keyword :dir :asc|:desc}, or nil
   when absent. Accepts {:by f :dir d} maps (string or keyword keys), [f d]
   pairs, a one-element list of such maps, and bare field names. Field names
   may be strings (GraphQL enum values) or keywords, and directions are
   case-insensitive (ASC, desc, :asc). Throws BAD_USER_INPUT otherwise."
  [sort-arg]
  (cond
    (nil? sort-arg) nil
    (map? sort-arg) {:by (normalize-sort-by (map-get sort-arg :by))
                     :dir (normalize-sort-dir (map-get sort-arg :dir))}
    (and (sequential? sort-arg) (= 1 (count sort-arg)) (map? (first sort-arg)))
    (normalize-sort-arg (first sort-arg))
    (and (sequential? sort-arg) (<= 1 (count sort-arg) 2))
    {:by (normalize-sort-by (first sort-arg))
     :dir (normalize-sort-dir (second sort-arg))}
    (or (keyword? sort-arg) (string? sort-arg)) {:by (normalize-sort-by sort-arg) :dir :asc}
    :else (invalid-sort! (str "Invalid sort argument: " (pr-str sort-arg)) {:sort sort-arg})))


(defn lookup-sort-spec
  "Returns [allowlist-key spec] for a normalized sort field in sorts-spec,
   matching exactly first and then case-insensitively, or nil."
  [sorts-spec by]
  (let [allowed (normalize-sorts-spec sorts-spec)]
    (if-let [spec (get allowed by)]
      [by spec]
      (let [lname (str/lower-case (name by))]
        (first (filter (fn [[k _]] (= lname (str/lower-case (name k))))
                       (sort-by (comp name key) allowed)))))))


(defn resolve-sort
  "Validates and resolves the active sort specification {:by :column :dir :pg-type}
   against sorts-spec and pk."
  [sorts-spec sort-arg pk col-types]
  (if-let [{:keys [by dir]} (normalize-sort-arg sort-arg)]
    (let [[k spec] (lookup-sort-spec sorts-spec by)]
      (when-not spec
        (invalid-sort! (str "Sort column is not in allowlist: " (pr-str by)) {:sort by}))
      (let [col (:column spec)]
        {:by k
         :column col
         :dir dir
         :pg-type (or (:pg-type spec) (get col-types col))}))
    {:by pk
     :column pk
     :dir :asc
     :pg-type (get col-types pk)}))


(defn- compile-order-by
  [{:keys [column dir]} pk table-alias]
  (let [dir-sql (if (= :desc dir) "DESC" "ASC")]
    (if (= column pk)
      (str (types/quote-qualified table-alias pk) " " dir-sql)
      (str (types/quote-qualified table-alias column) " " dir-sql " NULLS LAST, "
           (types/quote-qualified table-alias pk) " ASC"))))


(defn- compile-cursor-predicate
  "Compiles the keyset predicate for rows after cursor under the ordering
   emitted by compile-order-by (sort column NULLS LAST, then pk ASC)."
  [cursor sort-info pk pk-type table-alias]
  (let [decoded (if (string? cursor) (decode-cursor cursor) cursor)
        _ (when-not (and (map? decoded) (some? (:pk decoded)))
            (throw (bad-user-input "Cursor must contain :pk" :invalid-cursor {})))
        raw-pk (:pk decoded)
        _ (when-not (cursor-scalar? raw-pk)
            (throw (bad-user-input "Cursor :pk must be a scalar value" :invalid-cursor {})))
        pk-col-sql (types/quote-qualified table-alias pk)
        pk-val (encode-user-value pk-type raw-pk :invalid-cursor)
        {:keys [column dir pg-type]} sort-info
        cmp (if (= :desc dir) "<" ">")]
    (if (= column pk)
      {:sql (str pk-col-sql " " cmp " ?")
       :params [pk-val]}
      (do
        (when-not (contains? decoded :v)
          (throw (bad-user-input "Cursor must contain :v for non-PK sort" :invalid-cursor {})))
        (let [sort-col-sql (types/quote-qualified table-alias column)
              raw-v (:v decoded)]
          (when (and (some? raw-v) (not (cursor-scalar? raw-v)))
            (throw (bad-user-input "Cursor :v must be a scalar value or null" :invalid-cursor {})))
          (if (nil? raw-v)
            ;; Inside the trailing NULL group only the pk tiebreaker advances.
            {:sql (str "(" sort-col-sql " IS NULL AND " pk-col-sql " > ?)")
             :params [pk-val]}
            (let [sort-val (encode-user-value pg-type raw-v :invalid-cursor)]
              {:sql (str "(" sort-col-sql " " cmp " ? OR (" sort-col-sql " = ? AND " pk-col-sql " > ?)"
                         " OR " sort-col-sql " IS NULL)")
               :params [sort-val sort-val pk-val]})))))))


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
          (throw (bad-user-input (str "Invalid limit argument: " (pr-str requested-limit))
                                 :invalid-limit {:limit requested-limit})))
        (min requested-limit cap)))))


(defn- validate-offset!
  [offset max-offset]
  (when (some? offset)
    (when-not (and (int? offset) (not (neg? offset)))
      (throw (bad-user-input (str "Invalid offset argument: " (pr-str offset))
                             :invalid-offset {:offset offset})))
    (let [max-offset (or max-offset default-max-offset)]
      (when (> (long offset) (long max-offset))
        (throw (bad-user-input (str "Offset " offset " exceeds the maximum of " max-offset)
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
      (throw (bad-user-input "Cursor pagination is not enabled for this field"
                             :pagination-mode-violation {:mode :cursor})))
    (when (and (some? offset) (not (contains? modes :offset)))
      (throw (bad-user-input "Offset pagination is not enabled for this field"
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
  (let [clauses (compile-arg-predicates arg-specs args table-alias column-map col-types limits)]
    (if (and root-one? (empty? clauses))
      [false-sql]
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
        sort-info (resolve-sort sorts-spec sort pk all-col-types)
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
        order-sql (compile-order-by sort-info pk table-alias)
        _ (check-pagination-mode! pagination cursor offset)
        eff-limit (compute-effective-limit limit field-max (if connection? :many cardinality))
        _ (validate-offset! offset max-offset)
        where-clauses (cond-> []
                        (some? row-authz)
                        (conj (compile-auth-pred row-authz ctx auth-opts))

                        (seq arg-specs)
                        (into (arg-clauses arg-specs args table-alias column-map all-col-types
                                           (and (not child?) (not connection?) (= :one cardinality))
                                           spec))

                        (seq filter)
                        (into (compile-filters filters-spec filter table-alias all-col-types spec))

                        (some? cursor)
                        (conj (compile-cursor-predicate cursor sort-info pk (or pk-type (get all-col-types pk)) table-alias)))]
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
