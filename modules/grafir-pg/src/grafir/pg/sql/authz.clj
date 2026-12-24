(ns ^:no-doc grafir.pg.sql.authz
  "Compiles authorization rules into three-valued SQL predicates that agree
   with grafir.auth/eval-record-outcome: TRUE allows, FALSE denies, and NULL
   (a missing principal or column value) also denies under any negation."
  (:require
    [clojure.string :as str]
    [grafir.auth :as auth]
    [grafir.pg.sql.value :as value]
    [grafir.pg.types :as types]))


(set! *warn-on-reflection* true)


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


(defn resolve-db-col
  [field-kw column-map]
  (or (get column-map field-kw) field-kw))


(defn column-pg-type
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


(def false-sql {:sql "FALSE" :params []})
(def true-sql {:sql "TRUE" :params []})


(def ^:private null-sql
  "SQL unknown: the value of a comparison that failed closed. WHERE and CASE
   WHEN treat it as not true, and NOT keeps it unknown."
  {:sql "NULL::boolean" :params []})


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
          (and (principal-ref? other) (nil? v)) null-sql
          ;; A literal nil is an intentional NULL check.
          (nil? v) {:sql (str (types/quote-qualified table-alias db-col) " IS NULL")
                    :params []}
          :else {:sql (str (types/quote-qualified table-alias db-col) " = ?")
                 :params [(if (arg-ref? other)
                            (value/encode-user-value pg-type v :invalid-argument)
                            (value/maybe-encode pg-type v))]}))

      :else
      (let [lv (static-value ctx args left)
            rv (static-value ctx args right)]
        (cond
          (and (not (principal-ref? left)) (nil? left)) (if (nil? rv) true-sql false-sql)
          (and (not (principal-ref? right)) (nil? right)) (if (nil? lv) true-sql false-sql)
          (or (nil? lv) (nil? rv)) null-sql
          (= (if (uuid? lv) (str lv) lv) (if (uuid? rv) (str rv) rv)) true-sql
          :else false-sql)))))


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
          (not (or (set? coll) (sequential? coll))) null-sql
          (empty? coll) false-sql
          (nil? pg-type)
          (throw (ex-info (str "[:in] authorization over column " (pr-str db-col)
                               " requires a known :pg/type")
                          {:grafir/error :non-sql-auth-predicate
                           :rule node}))
          :else
          (let [vals (deterministic-values coll)
                vals (if (arg-ref? rhs)
                       (mapv #(value/encode-user-value pg-type % :invalid-argument) vals)
                       vals)]
            {:sql (str (types/quote-qualified table-alias db-col)
                       " = ANY(?::" (types/pg-type-sql pg-type) "[])")
             :params [(types/pg-array pg-type vals)]})))

      (and rhs-col? (not lhs-col?))
      (let [db-col (resolve-db-col rhs column-map)
            elem-type (array-elem-type (column-pg-type col-types db-col rhs))
            v (static-value ctx args lhs)]
        (cond
          ;; NULL = ANY(col): FALSE for an empty array, unknown otherwise.
          (nil? v) {:sql (str "(CASE WHEN cardinality(" (types/quote-qualified table-alias db-col)
                              ") = 0 THEN FALSE ELSE NULL::boolean END)")
                    :params []}
          (nil? elem-type)
          (throw (ex-info (str "[:in <value> <column>] authorization requires an array :pg/type on "
                               (pr-str db-col))
                          {:grafir/error :non-sql-auth-predicate
                           :rule node}))
          :else
          {:sql (str "? = ANY(" (types/quote-qualified table-alias db-col) ")")
           :params [(if (arg-ref? lhs)
                      (value/encode-user-value elem-type v :invalid-argument)
                      (value/maybe-encode elem-type v))]}))

      (and lhs-col? rhs-col?)
      (non-sql-rule! node)

      :else
      (let [v (static-value ctx args lhs)
            coll (static-value ctx args rhs)]
        (cond
          (not (or (set? coll) (sequential? coll))) null-sql
          (empty? coll) false-sql
          (nil? v) null-sql
          (some #(= (if (uuid? v) (str v) v) (if (uuid? %) (str %) %)) coll) true-sql
          :else false-sql)))))


(defn compile-auth-pred
  "Compiles a grafir.auth predicate into a parameterized SQL boolean expression
   {:sql string :params vector}.

   Simplifies the predicate against ctx and the coerced field args using
   grafir.auth/simplify-rule first, so static :role, :authenticated, and
   :ctx-fn checks fold into TRUE/FALSE or short-circuit.

   The SQL keeps grafir.auth's three-valued evaluation: a comparison that
   fails closed (a nil :ctx/* or :arg/* operand, a missing principal, or a
   NULL column) is SQL unknown rather than FALSE, so [:not p] over it stays
   unknown and never grants access. Use [:is-null col] for NULL checks."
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
                     :missing
                     null-sql

                     :self
                     (let [field-kw (first rargs)
                           db-col (resolve-db-col field-kw column-map)
                           uid (auth/ctx-user-id ctx)]
                       (if (nil? uid)
                         null-sql
                         {:sql (str (types/quote-qualified table-alias db-col) " = ?")
                          :params [(value/maybe-encode (column-pg-type col-types db-col field-kw) uid)]}))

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
                         "NULL::boolean" null-sql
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
                    (:role :authenticated :ctx-fn :self :is-null := :missing) nil
                    :in (when (every? column-ref? rargs)
                          (non-sql-rule! node))
                    (:and :or :not) (run! walk rargs)
                    (non-sql-rule! node)))

                :else (non-sql-rule! node)))]
      (walk resolved)
      rule)))
