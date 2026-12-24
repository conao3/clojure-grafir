(ns grafir.auth
  "Declarative composable authorization predicates with compile-time validation,
   static partial evaluation, runtime record evaluation, and automatic required
   field extraction.

   Operands of :=, :in, and :is-null are classified as follows:

   - `:ctx/<k>` keywords read `<k>` (or `:ctx/<k>`) from the execution context.
   - `:arg/<k>` keywords and `[:arg :k]` vectors read the coerced GraphQL
     argument `:k` of the field being authorized.
   - Any other keyword reads a field of the record (parent object) at runtime.
   - Every other value is a literal. Use a set (or a vector that is not of the
     form `[:arg :k]`) for literal collections.

   Predicates:

   - `:allow` / `true`, `:deny` / `false`
   - `[:role r]`: the context carries role `r` in `:roles` or `:auth/roles`.
   - `[:authenticated]`: the context carries a non-nil principal.
   - `[:self f]`: record field `f` equals the context principal.
   - `[:= a b]`: equality. A literal `nil` operand is an intentional NULL
     check of the other operand.
   - `[:in a coll]`: membership in a set or sequential collection.
   - `[:is-null f]`: record field `f` is nil (intentional NULL check).
   - `[:ctx-fn f]`: `(f ctx)`, evaluated statically before any data fetch.
   - `[:record-fn f]`: `(f ctx record)`, evaluated per record at runtime.
   - `[:and ...]`, `[:or ...]`, `[:not p]`, and named policy keywords.

   Evaluation is three-valued, matching SQL: a predicate is `:allow`, `:deny`,
   or `:missing`. `:missing` is the fail-closed outcome of a comparison whose
   input is absent: `[:self f]` without a principal or with a nil record
   field, `[:= a b]` with a nil non-literal operand, and `[:in a coll]` with a
   `coll` that is nil or not a collection, or with a nil `a` and a non-empty
   `coll` (nothing is a member of an empty collection). `[:and ...]` and
   `[:or ...]` combine the three values like SQL `AND` and `OR`, and
   `[:not p]` keeps `:missing` as `:missing`, so negation never turns a
   fail-closed denial into a grant. A rule grants access only when it
   evaluates to `:allow`.

   A principal that is nil or a blank string counts as absent."
  (:require
    [clojure.string :as str]))


(def principal-keys
  "Context keys checked, in order, for the authenticated principal."
  [:user-id :ctx/user-id :sub :ctx/sub])


(defn- ctx-key?
  [x]
  (and (keyword? x) (= "ctx" (namespace x))))


(defn- arg-key?
  [x]
  (and (keyword? x) (= "arg" (namespace x))))


(defn- arg-ref?
  "Returns true if x references a coerced GraphQL argument (`:arg/k` or `[:arg :k]`)."
  [x]
  (or (arg-key? x)
      (and (vector? x)
           (= 2 (count x))
           (= :arg (first x))
           (keyword? (second x)))))


(defn- arg-ref-name
  [x]
  (if (keyword? x)
    (keyword (name x))
    (second x)))


(defn- record-field-key?
  [x]
  (and (keyword? x) (not (ctx-key? x)) (not (arg-key? x))))


(defn- static-operand?
  "Returns true if x can be evaluated without a record."
  [x]
  (not (record-field-key? x)))


(defn- read-ctx-value
  [ctx k]
  (if (contains? ctx k)
    (get ctx k)
    (get ctx (keyword (name k)))))


(defn- read-arg-value
  [args x]
  (let [k (arg-ref-name x)]
    (if (contains? args k)
      (get args k)
      (get args (name k)))))


(defn- normalize-value
  "Normalizes java.util.UUID values to their canonical string form so a UUID
   decoded from a database column compares equal to the same principal string."
  [x]
  (if (instance? java.util.UUID x)
    (str x)
    x))


(defn- values-equal?
  [a b]
  (= (normalize-value a) (normalize-value b)))


(defn- collection?
  [x]
  (or (set? x) (sequential? x)))


(defn- member?
  [coll v]
  (let [nv (normalize-value v)]
    (boolean (some #(= nv (normalize-value %)) coll))))


(defn- has-role?
  [ctx role-kw]
  (let [r1 (:roles ctx)
        r2 (:auth/roles ctx)
        in-coll? (fn [c]
                   (cond
                     (set? c) (contains? c role-kw)
                     (sequential? c) (boolean (some #(= % role-kw) c))
                     :else false))]
    (boolean (or (in-coll? r1) (in-coll? r2)))))


(defn- present-principal
  [v]
  (when (and (some? v)
             (not (and (string? v) (str/blank? v))))
    v))


(defn ctx-user-id
  "Returns the authenticated principal of ctx (the first value of :user-id,
   :ctx/user-id, :sub, or :ctx/sub that is neither nil nor a blank string),
   or nil."
  [ctx]
  (when (map? ctx)
    (some #(present-principal (get ctx %)) principal-keys)))


(defn authenticated?
  "Returns true if ctx carries a principal."
  [ctx]
  (some? (ctx-user-id ctx)))


(defn- literal-operand?
  "Returns true if x is a literal (neither a keyword reference nor [:arg :k])."
  [x]
  (not (or (keyword? x) (arg-ref? x))))


(defn- invalid-rule!
  [msg rule]
  (throw (ex-info msg {:grafir/error :invalid-auth-rule
                       :rule rule})))


(defn- legacy-fn-rule!
  [rule]
  (throw (ex-info (str "The [:fn f] authorization predicate is no longer supported: "
                       "use [:ctx-fn f] for a static (f ctx) predicate or "
                       "[:record-fn f] for a per-record (f ctx record) predicate")
                  {:grafir/error :legacy-fn-auth-rule
                   :rule rule})))


(defn- validate-rule*
  [rule policies seen]
  (cond
    (or (true? rule) (false? rule) (= :allow rule) (= :deny rule))
    rule

    (keyword? rule)
    (do
      (when (contains? seen rule)
        (throw (ex-info (str "Cyclic authorization policy reference: " rule)
                        {:grafir/error :cyclic-auth-policy
                         :policy rule
                         :cycle (conj seen rule)})))
      (when-not (and (map? policies) (contains? policies rule))
        (throw (ex-info (str "Unknown authorization policy: " rule)
                        {:grafir/error :unknown-auth-policy
                         :policy rule})))
      (validate-rule* (get policies rule) policies (conj seen rule))
      rule)

    (vector? rule)
    (let [[op & args] rule]
      (case op
        :role
        (do
          (when-not (and (= 1 (count args)) (keyword? (first args)))
            (invalid-rule! (str "Invalid :role authorization predicate: " (pr-str rule)) rule))
          rule)

        :authenticated
        (do
          (when (seq args)
            (invalid-rule! (str "Invalid :authenticated authorization predicate: " (pr-str rule)) rule))
          rule)

        :self
        (do
          (when-not (and (= 1 (count args)) (record-field-key? (first args)))
            (invalid-rule! (str "Invalid :self authorization predicate: " (pr-str rule)) rule))
          rule)

        :is-null
        (do
          (when-not (and (= 1 (count args)) (record-field-key? (first args)))
            (invalid-rule! (str "Invalid :is-null authorization predicate: " (pr-str rule)) rule))
          rule)

        :=
        (do
          (when-not (= 2 (count args))
            (invalid-rule! (str "Invalid := authorization predicate: " (pr-str rule)) rule))
          rule)

        :in
        (do
          (when-not (= 2 (count args))
            (invalid-rule! (str "Invalid :in authorization predicate: " (pr-str rule)) rule))
          (let [coll (second args)]
            (when (and (literal-operand? coll)
                       (not (and (collection? coll) (seq coll))))
              (invalid-rule! (str "The right operand of :in must be a context, argument, or record "
                                  "reference, or a non-empty literal set or vector: " (pr-str rule))
                             rule)))
          rule)

        (:and :or)
        (do
          (when (empty? args)
            (invalid-rule! (str "Authorization combinator " op " requires at least one predicate") rule))
          (doseq [pred args]
            (validate-rule* pred policies seen))
          rule)

        :not
        (do
          (when-not (= 1 (count args))
            (invalid-rule! (str "Invalid :not authorization predicate: " (pr-str rule)) rule))
          (validate-rule* (first args) policies seen)
          rule)

        (:ctx-fn :record-fn)
        (do
          (when-not (and (= 1 (count args)) (fn? (first args)))
            (invalid-rule! (str "Invalid " op " authorization predicate: " (pr-str rule)) rule))
          rule)

        :fn
        (legacy-fn-rule! rule)

        (invalid-rule! (str "Unknown authorization predicate operator: " (pr-str op)) rule)))

    :else
    (invalid-rule! (str "Invalid authorization rule: " (pr-str rule)) rule)))


(defn validate-rule
  "Validates an authorization rule at schema compile time.
   Optionally takes a policies map to resolve and validate named policy keywords.
   Returns the rule on success or throws ex-info on invalid syntax or cycles."
  ([rule]
   (validate-rule rule nil))
  ([rule policies]
   (validate-rule* rule policies #{})))


(defn resolve-rule
  "Resolves named policy keywords in rule using policies map.
   Detects unknown policies and cycles."
  ([rule]
   (resolve-rule rule nil))
  ([rule policies]
   (letfn [(walk
             [r seen]
             (cond
               (or (true? r) (false? r) (= :allow r) (= :deny r))
               r

               (keyword? r)
               (do
                 (when (contains? seen r)
                   (throw (ex-info (str "Cyclic authorization policy reference: " r)
                                   {:grafir/error :cyclic-auth-policy
                                    :policy r})))
                 (when-not (and (map? policies) (contains? policies r))
                   (throw (ex-info (str "Unknown authorization policy: " r)
                                   {:grafir/error :unknown-auth-policy
                                    :policy r})))
                 (walk (get policies r) (conj seen r)))

               (vector? r)
               (let [[op & args] r]
                 (case op
                   (:and :or) (into [op] (map #(walk % seen) args))
                   :not [:not (walk (first args) seen)]
                   r))

               :else r))]
     (walk rule #{}))))


(defn- runtime-value
  [ctx args record x]
  (cond
    (ctx-key? x) (read-ctx-value ctx x)
    (arg-ref? x) (read-arg-value args x)
    (keyword? x) (get record x)
    :else x))


(def ^:private missing-rule
  "Residual predicate standing for a comparison that failed closed."
  [:missing])


(defn- missing-rule?
  [x]
  (= missing-rule x))


(defn- bool3
  [x]
  (if x :allow :deny))


(defn- eq3
  "Three-valued equality of two evaluated operands. A literal nil operand
   (left or right) is an intentional NULL check of the other one."
  [left lv right rv]
  (cond
    (and (literal-operand? left) (nil? left)) (bool3 (nil? rv))
    (and (literal-operand? right) (nil? right)) (bool3 (nil? lv))
    (or (nil? lv) (nil? rv)) :missing
    :else (bool3 (values-equal? lv rv))))


(defn- in3
  "Three-valued membership of evaluated value v in evaluated coll. As in SQL
   `v = ANY(coll)`, nothing is a member of an empty collection, not even nil."
  [v coll]
  (cond
    (not (collection? coll)) :missing
    (empty? coll) :deny
    (nil? v) :missing
    :else (bool3 (member? coll v))))


(defn- self3
  [ctx v]
  (let [uid (ctx-user-id ctx)]
    (if (or (nil? uid) (nil? v))
      :missing
      (bool3 (values-equal? v uid)))))


(defn- not3
  [x]
  (case x
    :allow :deny
    :deny :allow
    :missing))


(defn- and3
  [xs]
  (cond
    (some #(= :deny %) xs) :deny
    (some #(= :missing %) xs) :missing
    :else :allow))


(defn- or3
  [xs]
  (cond
    (some #(= :allow %) xs) :allow
    (some #(= :missing %) xs) :missing
    :else :deny))


(defn- simplify3
  "Partially evaluates a resolved rule. Returns :allow, :deny, :missing, or a
   residual predicate in which a failed-closed comparison is [:missing]."
  [resolved ctx args]
  (cond
    (or (true? resolved) (= :allow resolved)) :allow
    (or (false? resolved) (= :deny resolved)) :deny

    (vector? resolved)
    (let [[op & rargs] resolved]
      (case op
        :missing :missing

        :role
        (bool3 (has-role? ctx (first rargs)))

        :authenticated
        (bool3 (authenticated? ctx))

        :self
        (if (nil? (ctx-user-id ctx)) :missing resolved)

        :is-null
        resolved

        :=
        (let [[left right] rargs
              left-static? (static-operand? left)
              right-static? (static-operand? right)
              lv (when left-static? (runtime-value ctx args nil left))
              rv (when right-static? (runtime-value ctx args nil right))]
          (cond
            (and left-static? right-static?) (eq3 left lv right rv)
            (and left-static? (nil? lv) (not (literal-operand? left))) :missing
            (and right-static? (nil? rv) (not (literal-operand? right))) :missing
            :else resolved))

        :in
        (let [[lhs rhs] rargs
              lhs-static? (static-operand? lhs)
              rhs-static? (static-operand? rhs)
              lv (when lhs-static? (runtime-value ctx args nil lhs))
              rv (when rhs-static? (runtime-value ctx args nil rhs))]
          (cond
            (and lhs-static? rhs-static?) (in3 lv rv)
            (and rhs-static? (not (collection? rv))) :missing
            (and rhs-static? (empty? rv)) :deny
            :else resolved))

        (:and :or)
        (let [and? (= :and op)
              absorbing (if and? :deny :allow)
              neutral (if and? :allow :deny)
              results (mapv #(simplify3 % ctx args) rargs)]
          (if (some #(= absorbing %) results)
            absorbing
            (let [kept (into [] (comp (remove #(= neutral %))
                                      (map #(if (= :missing %) missing-rule %))
                                      (distinct))
                             results)]
              (cond
                (empty? kept) neutral
                (every? missing-rule? kept) :missing
                (= 1 (count kept)) (first kept)
                :else (into [op] kept)))))

        :not
        (let [res (simplify3 (first rargs) ctx args)]
          (if (keyword? res)
            (not3 res)
            [:not res]))

        :ctx-fn
        (bool3 ((first rargs) ctx))

        :record-fn
        resolved

        :fn
        (legacy-fn-rule! resolved)

        (invalid-rule! (str "Unknown authorization predicate operator: " (pr-str op)) resolved)))

    :else
    (invalid-rule! (str "Invalid authorization rule: " (pr-str resolved)) resolved)))


(defn- prune-missing
  "Folds [:missing] out of the part of a residual predicate that no [:not]
   encloses, where a failed-closed comparison is a plain denial."
  [rule]
  (cond
    (missing-rule? rule) :deny

    (and (vector? rule) (= :and (first rule)))
    (let [parts (mapv prune-missing (rest rule))]
      (if (some #(= :deny %) parts)
        :deny
        (into [:and] parts)))

    (and (vector? rule) (= :or (first rule)))
    (let [parts (into [] (remove #(= :deny %)) (map prune-missing (rest rule)))]
      (case (count parts)
        0 :deny
        1 (first parts)
        (into [:or] parts)))

    :else rule))


(defn simplify-rule
  "Partially evaluates rule against ctx and the coerced field args (without a
   record). Returns :allow, :deny, or a simplified residual predicate.

   Inside a residual [:not ...], a comparison that already failed closed is
   kept as [:missing], which evaluates to neither a grant nor a negatable
   denial."
  ([rule ctx]
   (simplify-rule rule ctx nil nil))
  ([rule ctx policies]
   (simplify-rule rule ctx policies nil))
  ([rule ctx policies args]
   (let [res (simplify3 (resolve-rule rule policies) ctx args)]
     (if (= :missing res)
       :deny
       (prune-missing res)))))


(defn static-eval
  "Partially evaluates rule against ctx (and optional coerced field args)
   before any data fetch. Returns :allow, :deny, or :dynamic."
  ([rule ctx]
   (static-eval rule ctx nil nil))
  ([rule ctx policies]
   (static-eval rule ctx policies nil))
  ([rule ctx policies args]
   (let [simplified (simplify-rule rule ctx policies args)]
     (case simplified
       :allow :allow
       :deny :deny
       :dynamic))))


(defn- eval3
  [resolved ctx record args]
  (cond
    (or (true? resolved) (= :allow resolved)) :allow
    (or (false? resolved) (= :deny resolved)) :deny

    (vector? resolved)
    (let [[op & rargs] resolved]
      (case op
        :missing :missing

        :role
        (bool3 (has-role? ctx (first rargs)))

        :authenticated
        (bool3 (authenticated? ctx))

        :self
        (self3 ctx (get record (first rargs)))

        :is-null
        (bool3 (nil? (get record (first rargs))))

        :=
        (let [[left right] rargs]
          (eq3 left (runtime-value ctx args record left)
               right (runtime-value ctx args record right)))

        :in
        (let [[lhs rhs] rargs]
          (in3 (runtime-value ctx args record lhs)
               (runtime-value ctx args record rhs)))

        :and
        (and3 (map #(eval3 % ctx record args) rargs))

        :or
        (or3 (map #(eval3 % ctx record args) rargs))

        :not
        (not3 (eval3 (first rargs) ctx record args))

        :ctx-fn
        (bool3 ((first rargs) ctx))

        :record-fn
        (bool3 ((first rargs) ctx record))

        :fn
        (legacy-fn-rule! resolved)

        (invalid-rule! (str "Unknown authorization predicate operator: " (pr-str op)) resolved)))

    :else
    (invalid-rule! (str "Invalid authorization rule: " (pr-str resolved)) resolved)))


(defn eval-record-outcome
  "Evaluates rule at runtime against ctx, record, and optional coerced field
   args, returning :allow, :deny, or :missing (a comparison failed closed)."
  ([rule ctx record]
   (eval-record-outcome rule ctx record nil nil))
  ([rule ctx record policies]
   (eval-record-outcome rule ctx record policies nil))
  ([rule ctx record policies args]
   (eval3 (resolve-rule rule policies) ctx record args)))


(defn eval-record
  "Evaluates rule at runtime against ctx, record, and optional coerced field
   args, returning true only when the rule evaluates to :allow."
  ([rule ctx record]
   (eval-record rule ctx record nil nil))
  ([rule ctx record policies]
   (eval-record rule ctx record policies nil))
  ([rule ctx record policies args]
   (= :allow (eval-record-outcome rule ctx record policies args))))


(defn required-fields
  "Returns the set of record field keywords required to evaluate rule."
  ([rule]
   (required-fields rule nil))
  ([rule policies]
   (if (nil? rule)
     #{}
     (let [resolved (resolve-rule rule policies)]
       (cond
         (or (true? resolved) (false? resolved) (= :allow resolved) (= :deny resolved))
         #{}

         (vector? resolved)
         (let [[op & args] resolved]
           (case op
             (:self :is-null) #{(first args)}
             (:= :in) (into #{} (filter record-field-key?) args)
             (:and :or) (reduce into #{} (map #(required-fields % policies) args))
             :not (required-fields (first args) policies)
             #{}))

         :else #{})))))
