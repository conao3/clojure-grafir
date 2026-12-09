(ns grafir.auth
  "Declarative composable authorization predicates with compile-time validation,
   static partial evaluation, runtime record evaluation, and automatic required
   field extraction.")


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


(defn- ctx-user-id
  [ctx]
  (if (contains? ctx :user-id)
    (:user-id ctx)
    (:ctx/user-id ctx)))


(defn- fn-arities
  "Inspects a Clojure function's JVM invoke methods and returns a map
   {:arities #{...} :variadic? bool}."
  [f]
  (let [methods (.getDeclaredMethods (class f))
        arities (into #{}
                      (keep (fn [^java.lang.reflect.Method m]
                              (when (= "invoke" (.getName m))
                                (alength (.getParameterTypes m)))))
                      methods)
        variadic? (boolean (some (fn [^java.lang.reflect.Method m]
                                   (= "doInvoke" (.getName m)))
                                 methods))]
    {:arities arities
     :variadic? variadic?}))


(defn- static-1-arity-fn?
  "Returns true if f accepts 1 argument and does not accept 2 arguments."
  [f]
  (let [{:keys [arities variadic?]} (fn-arities f)]
    (and (contains? arities 1)
         (not (contains? arities 2))
         (not variadic?))))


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
            (throw (ex-info (str "Invalid :role authorization predicate: " (pr-str rule))
                            {:grafir/error :invalid-auth-rule
                             :rule rule})))
          rule)

        :self
        (do
          (when-not (and (= 1 (count args)) (record-field-key? (first args)))
            (throw (ex-info (str "Invalid :self authorization predicate: " (pr-str rule))
                            {:grafir/error :invalid-auth-rule
                             :rule rule})))
          rule)

        :=
        (do
          (when-not (= 2 (count args))
            (throw (ex-info (str "Invalid := authorization predicate: " (pr-str rule))
                            {:grafir/error :invalid-auth-rule
                             :rule rule})))
          rule)

        (:and :or)
        (do
          (when (empty? args)
            (throw (ex-info (str "Authorization combinator " op " requires at least one predicate")
                            {:grafir/error :invalid-auth-rule
                             :rule rule})))
          (doseq [pred args]
            (validate-rule* pred policies seen))
          rule)

        :not
        (do
          (when-not (= 1 (count args))
            (throw (ex-info (str "Invalid :not authorization predicate: " (pr-str rule))
                            {:grafir/error :invalid-auth-rule
                             :rule rule})))
          (validate-rule* (first args) policies seen)
          rule)

        :fn
        (do
          (when-not (and (= 1 (count args)) (fn? (first args)))
            (throw (ex-info (str "Invalid :fn authorization predicate: " (pr-str rule))
                            {:grafir/error :invalid-auth-rule
                             :rule rule})))
          rule)

        (throw (ex-info (str "Unknown authorization predicate operator: " (pr-str op))
                        {:grafir/error :invalid-auth-rule
                         :rule rule}))))

    :else
    (throw (ex-info (str "Invalid authorization rule: " (pr-str rule))
                    {:grafir/error :invalid-auth-rule
                     :rule rule}))))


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


(defn simplify-rule
  "Partially evaluates rule against ctx (without a record).
   Returns :allow, :deny, or a simplified residual predicate."
  ([rule ctx]
   (simplify-rule rule ctx nil))
  ([rule ctx policies]
   (let [resolved (resolve-rule rule policies)]
     (cond
       (or (true? resolved) (= :allow resolved)) :allow
       (or (false? resolved) (= :deny resolved)) :deny

       (vector? resolved)
       (let [[op & args] resolved]
         (case op
           :role
           (if (has-role? ctx (first args)) :allow :deny)

           :self
           resolved

           :=
           (let [[left right] args]
             (if (or (record-field-key? left) (record-field-key? right))
               resolved
               (let [lv (if (ctx-key? left) (read-ctx-value ctx left) left)
                     rv (if (ctx-key? right) (read-ctx-value ctx right) right)]
                 (if (= lv rv) :allow :deny))))

           :and
           (loop [remaining args
                  kept []]
             (if (empty? remaining)
               (case (count kept)
                 0 :allow
                 1 (first kept)
                 (into [:and] kept))
               (let [res (simplify-rule (first remaining) ctx policies)]
                 (cond
                   (= :deny res) :deny
                   (= :allow res) (recur (rest remaining) kept)
                   :else (recur (rest remaining) (conj kept res))))))

           :or
           (loop [remaining args
                  kept []]
             (if (empty? remaining)
               (case (count kept)
                 0 :deny
                 1 (first kept)
                 (into [:or] kept))
               (let [res (simplify-rule (first remaining) ctx policies)]
                 (cond
                   (= :allow res) :allow
                   (= :deny res) (recur (rest remaining) kept)
                   :else (recur (rest remaining) (conj kept res))))))

           :not
           (let [res (simplify-rule (first args) ctx policies)]
             (case res
               :allow :deny
               :deny :allow
               [:not res]))

           :fn
           (let [f (first args)]
             (if (static-1-arity-fn? f)
               (if (f ctx) :allow :deny)
               resolved))

           (throw (ex-info (str "Unknown authorization predicate operator: " (pr-str op))
                           {:grafir/error :invalid-auth-rule
                            :rule resolved}))))

       :else
       (throw (ex-info (str "Invalid authorization rule: " (pr-str resolved))
                       {:grafir/error :invalid-auth-rule
                        :rule resolved}))))))


(defn static-eval
  "Partially evaluates rule against ctx before any data fetch.
   Returns :allow, :deny, or :dynamic."
  ([rule ctx]
   (static-eval rule ctx nil))
  ([rule ctx policies]
   (let [simplified (simplify-rule rule ctx policies)]
     (case simplified
       :allow :allow
       :deny :deny
       :dynamic))))


(defn eval-record
  "Evaluates rule at runtime against ctx and record, returning a boolean."
  ([rule ctx record]
   (eval-record rule ctx record nil))
  ([rule ctx record policies]
   (let [resolved (resolve-rule rule policies)]
     (cond
       (or (true? resolved) (= :allow resolved)) true
       (or (false? resolved) (= :deny resolved)) false

       (vector? resolved)
       (let [[op & args] resolved]
         (case op
           :role
           (has-role? ctx (first args))

           :self
           (let [uid (ctx-user-id ctx)
                 field-kw (first args)]
             (and (some? uid)
                  (= (get record field-kw) uid)))

           :=
           (let [[left right] args
                 eval-operand (fn [x]
                                (cond
                                  (ctx-key? x) (read-ctx-value ctx x)
                                  (keyword? x) (get record x)
                                  :else x))]
             (= (eval-operand left) (eval-operand right)))

           :and
           (every? #(eval-record % ctx record policies) args)

           :or
           (boolean (some #(eval-record % ctx record policies) args))

           :not
           (not (eval-record (first args) ctx record policies))

           :fn
           (let [f (first args)]
             (boolean (if (static-1-arity-fn? f)
                        (f ctx)
                        (f ctx record))))

           (throw (ex-info (str "Unknown authorization predicate operator: " (pr-str op))
                           {:grafir/error :invalid-auth-rule
                            :rule resolved}))))

       :else
       (throw (ex-info (str "Invalid authorization rule: " (pr-str resolved))
                       {:grafir/error :invalid-auth-rule
                        :rule resolved}))))))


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
             :self #{(first args)}
             := (into #{} (filter record-field-key?) args)
             (:and :or) (reduce into #{} (map #(required-fields % policies) args))
             :not (required-fields (first args) policies)
             (:role :fn) #{}
             #{}))

         :else #{})))))
