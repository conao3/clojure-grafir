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
   - `[:= a b]`: equality. Fails closed when a `:ctx/*` or `:arg/*` operand
     evaluates to nil.
   - `[:in a coll]`: membership. Fails closed when `a` is nil or `coll` is nil,
     empty, or not a set or sequential collection.
   - `[:is-null f]`: record field `f` is nil (intentional NULL check).
   - `[:ctx-fn f]`: `(f ctx)`, evaluated statically before any data fetch.
   - `[:record-fn f]`: `(f ctx record)`, evaluated per record at runtime.
   - `[:and ...]`, `[:or ...]`, `[:not p]`, and named policy keywords.")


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


(defn- membership-collection?
  [x]
  (and (or (set? x) (sequential? x))
       (seq x)))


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


(defn ctx-user-id
  "Returns the authenticated principal of ctx (the first non-nil value of
   :user-id, :ctx/user-id, :sub, or :ctx/sub), or nil."
  [ctx]
  (when (map? ctx)
    (some #(let [v (get ctx %)] (when (some? v) v)) principal-keys)))


(defn authenticated?
  "Returns true if ctx carries a non-nil principal."
  [ctx]
  (some? (ctx-user-id ctx)))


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


(defn- static-value
  "Evaluates a static (non-record) operand against ctx and args."
  [ctx args x]
  (cond
    (ctx-key? x) (read-ctx-value ctx x)
    (arg-ref? x) (read-arg-value args x)
    :else x))


(defn- principal-operand?
  [x]
  (or (ctx-key? x) (arg-ref? x)))


(defn- runtime-value
  [ctx args record x]
  (cond
    (ctx-key? x) (read-ctx-value ctx x)
    (arg-ref? x) (read-arg-value args x)
    (keyword? x) (get record x)
    :else x))


(defn- eq-fails-closed?
  "Returns true when a :ctx/* or :arg/* operand of := evaluates to nil."
  [ctx args left right]
  (boolean
    (some (fn [x]
            (and (principal-operand? x)
                 (nil? (static-value ctx args x))))
          [left right])))


(defn- in-fails-closed?
  "Returns true when a statically known :in operand makes membership impossible."
  [ctx args lhs rhs]
  (or (and (static-operand? lhs) (nil? (static-value ctx args lhs)))
      (and (static-operand? rhs) (not (membership-collection? (static-value ctx args rhs))))))


(defn simplify-rule
  "Partially evaluates rule against ctx and the coerced field args (without a
   record). Returns :allow, :deny, or a simplified residual predicate."
  ([rule ctx]
   (simplify-rule rule ctx nil nil))
  ([rule ctx policies]
   (simplify-rule rule ctx policies nil))
  ([rule ctx policies args]
   (let [resolved (resolve-rule rule policies)]
     (cond
       (or (true? resolved) (= :allow resolved)) :allow
       (or (false? resolved) (= :deny resolved)) :deny

       (vector? resolved)
       (let [[op & rargs] resolved]
         (case op
           :role
           (if (has-role? ctx (first rargs)) :allow :deny)

           :authenticated
           (if (authenticated? ctx) :allow :deny)

           (:self :is-null)
           resolved

           :=
           (let [[left right] rargs]
             (cond
               (eq-fails-closed? ctx args left right) :deny
               (or (record-field-key? left) (record-field-key? right)) resolved
               :else (if (values-equal? (static-value ctx args left)
                                        (static-value ctx args right))
                       :allow
                       :deny)))

           :in
           (let [[lhs rhs] rargs]
             (cond
               (in-fails-closed? ctx args lhs rhs) :deny
               (or (record-field-key? lhs) (record-field-key? rhs)) resolved
               :else (if (member? (static-value ctx args rhs) (static-value ctx args lhs))
                       :allow
                       :deny)))

           :and
           (loop [remaining rargs
                  kept []]
             (if (empty? remaining)
               (case (count kept)
                 0 :allow
                 1 (first kept)
                 (into [:and] kept))
               (let [res (simplify-rule (first remaining) ctx policies args)]
                 (cond
                   (= :deny res) :deny
                   (= :allow res) (recur (rest remaining) kept)
                   :else (recur (rest remaining) (conj kept res))))))

           :or
           (loop [remaining rargs
                  kept []]
             (if (empty? remaining)
               (case (count kept)
                 0 :deny
                 1 (first kept)
                 (into [:or] kept))
               (let [res (simplify-rule (first remaining) ctx policies args)]
                 (cond
                   (= :allow res) :allow
                   (= :deny res) (recur (rest remaining) kept)
                   :else (recur (rest remaining) (conj kept res))))))

           :not
           (let [res (simplify-rule (first rargs) ctx policies args)]
             (case res
               :allow :deny
               :deny :allow
               [:not res]))

           :ctx-fn
           (if ((first rargs) ctx) :allow :deny)

           :record-fn
           resolved

           :fn
           (legacy-fn-rule! resolved)

           (invalid-rule! (str "Unknown authorization predicate operator: " (pr-str op)) resolved)))

       :else
       (invalid-rule! (str "Invalid authorization rule: " (pr-str resolved)) resolved)))))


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


(defn eval-record
  "Evaluates rule at runtime against ctx, record, and optional coerced field
   args, returning a boolean."
  ([rule ctx record]
   (eval-record rule ctx record nil nil))
  ([rule ctx record policies]
   (eval-record rule ctx record policies nil))
  ([rule ctx record policies args]
   (let [resolved (resolve-rule rule policies)]
     (cond
       (or (true? resolved) (= :allow resolved)) true
       (or (false? resolved) (= :deny resolved)) false

       (vector? resolved)
       (let [[op & rargs] resolved]
         (case op
           :role
           (has-role? ctx (first rargs))

           :authenticated
           (authenticated? ctx)

           :self
           (let [uid (ctx-user-id ctx)
                 v (get record (first rargs))]
             (and (some? uid)
                  (some? v)
                  (values-equal? v uid)))

           :is-null
           (nil? (get record (first rargs)))

           :=
           (let [[left right] rargs]
             (and (not (eq-fails-closed? ctx args left right))
                  (values-equal? (runtime-value ctx args record left)
                                 (runtime-value ctx args record right))))

           :in
           (let [[lhs rhs] rargs
                 lv (runtime-value ctx args record lhs)
                 rv (runtime-value ctx args record rhs)]
             (and (some? lv)
                  (boolean (membership-collection? rv))
                  (member? rv lv)))

           :and
           (every? #(eval-record % ctx record policies args) rargs)

           :or
           (boolean (some #(eval-record % ctx record policies args) rargs))

           :not
           (not (eval-record (first rargs) ctx record policies args))

           :ctx-fn
           (boolean ((first rargs) ctx))

           :record-fn
           (boolean ((first rargs) ctx record))

           :fn
           (legacy-fn-rule! resolved)

           (invalid-rule! (str "Unknown authorization predicate operator: " (pr-str op)) resolved)))

       :else
       (invalid-rule! (str "Invalid authorization rule: " (pr-str resolved)) resolved)))))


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
