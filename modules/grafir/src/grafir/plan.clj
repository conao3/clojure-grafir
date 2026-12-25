(ns grafir.plan
  "Pure, deterministic, zero-I/O GraphQL query planner and Trusted Documents store.

   Compiles a GraphQL operation, variables, and execution context into an
   immutable EDN Plan IR containing steps, static authorization decisions,
   adapter query metadata (such as parameterized SQL), and a Lean-verified
   static cost upper bound."
  (:require
    [clojure.set :as set]
    [grafir.adapter :as adapter]
    [grafir.auth :as auth]
    [grafir.budget :as budget]
    [grafir.deadline :as deadline]
    [grafir.error :as error]
    [grafir.gql.coerce :as coerce]
    [grafir.gql.parser :as parser]
    [grafir.gql.validate :as validate]
    [grafir.kernel :as kernel]
    [grafir.schema.core :as schema]
    [grafir.schema.introspection :as introspection])
  (:import
    (java.nio.charset
      StandardCharsets)
    (java.security
      MessageDigest)))


(set! *warn-on-reflection* true)


;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn sha256-hex
  "Computes lowercase hexadecimal SHA-256 digest of string s."
  [^String s]
  (let [md (MessageDigest/getInstance "SHA-256")
        bytes (.digest md (.getBytes s StandardCharsets/UTF_8))
        sb (StringBuilder. (* 2 (alength bytes)))]
    (dotimes [i (alength bytes)]
      (.append sb (format "%02x" (bit-and 0xff (aget bytes i)))))
    (.toString sb)))


(defn- document-operations
  [doc]
  (filterv #(= :operation-definition (:kind %)) (:definitions doc)))


(defn- document-fragments
  [doc]
  (into {}
        (keep (fn [d]
                (when (= :fragment-definition (:kind d))
                  [(:name d) d])))
        (:definitions doc)))


(defn- select-operation
  [doc operation-name]
  (let [ops (or (:trusted/operations doc) (document-operations doc))]
    (cond
      (empty? ops)
      (throw (ex-info "Document contains no executable operations"
                      {:grafir/error-kind :operation-selection
                       :grafir/public? true}))

      (nil? operation-name)
      (if (= 1 (count ops))
        (first ops)
        (throw (ex-info "Must provide operation name if query contains multiple operations"
                        {:grafir/error-kind :operation-selection
                         :grafir/public? true})))

      :else
      (or (first (filter #(= operation-name (:name %)) ops))
          (throw (ex-info (str "Unknown operation named '" operation-name "'")
                          {:grafir/error-kind :operation-selection
                           :grafir/public? true
                           :operation-name operation-name}))))))


(defn- lookup-field-def
  [compiled-schema all-types parent-type-kw field-name]
  (cond
    (= field-name "__typename")
    {:name :__typename
     :type [:non-null :String]
     :args {}
     :meta-field? true}

    (and (= field-name "__schema")
         (= parent-type-kw (:query-type compiled-schema)))
    {:name :__schema
     :type [:non-null :__Schema]
     :args {}
     :meta-field? true}

    (and (= field-name "__type")
         (= parent-type-kw (:query-type compiled-schema)))
    {:name :__type
     :type :__Type
     :args {:name {:name :name
                   :type [:non-null :String]
                   :has-default? false}}
     :meta-field? true}

    :else
    (get-in all-types [parent-type-kw :fields (keyword field-name)])))


(defn- coerce-directive-if
  [compiled-schema dir coerced-vars]
  (when-let [if-arg (first (filter #(= "if" (:name %)) (:arguments dir)))]
    (coerce/coerce-literal compiled-schema [:non-null :Boolean] (:value if-arg) coerced-vars)))


(defn- should-include-node?
  [compiled-schema node coerced-vars]
  (let [dirs (:directives node)
        skip-dir (first (filter #(= "skip" (:name %)) dirs))
        include-dir (first (filter #(= "include" (:name %)) dirs))]
    (and (not (and skip-dir (true? (coerce-directive-if compiled-schema skip-dir coerced-vars))))
         (or (nil? include-dir) (true? (coerce-directive-if compiled-schema include-dir coerced-vars))))))


(defn- coerce-field-args
  "Coerces a field's AST arguments, applying declared defaults (normalized to
   the coerced representation) and running each argument's compiled
   :malli/explain domain validator on provided values."
  [coerce-schema field-def ast-args coerced-vars]
  (let [arg-defs (:args field-def)
        ast-by-name (into {} (map (juxt :name :value)) ast-args)
        default-of (fn [arg-def]
                     (coerce/normalize-default coerce-schema (:type arg-def) (:default arg-def)))]
    (reduce-kv
      (fn [acc arg-kw arg-def]
        (let [aname (name arg-kw)]
          (if-let [val-node (get ast-by-name aname)]
            (if (and (= :variable (:kind val-node))
                     (not (contains? coerced-vars (:name val-node))))
              (if (:has-default? arg-def)
                (assoc acc arg-kw (default-of arg-def))
                acc)
              (assoc acc arg-kw
                     (coerce/check-domain!
                       (:malli/explain arg-def)
                       (coerce/coerce-literal coerce-schema (:type arg-def) val-node coerced-vars [aname])
                       (str "argument " aname)
                       [aname])))
            (if (:has-default? arg-def)
              (assoc acc arg-kw (default-of arg-def))
              acc))))
      {}
      arg-defs)))


(defn- type-matches-condition?
  "Returns true if concrete object type-kw matches condition-kw (same type,
   implements interface, or is a member of union)."
  [all-types type-kw condition-kw]
  (or (nil? condition-kw)
      (= type-kw condition-kw)
      (let [cond-def (get all-types condition-kw)
            tdef (get all-types type-kw)]
        (case (:kind cond-def)
          :interface (contains? (set (:interfaces tdef)) condition-kw)
          :union (contains? (set (:members cond-def)) type-kw)
          false))))


(defn- type-conditions-overlap?
  "Returns true if at least one concrete object type in all-types matches
   parent-type-kw and every condition in conds."
  [all-types parent-type-kw conds]
  (boolean
    (some (fn [[tk tdef]]
            (and (= :object (:kind tdef))
                 (type-matches-condition? all-types tk parent-type-kw)
                 (every? #(type-matches-condition? all-types tk %) conds)))
          all-types)))


(defn- collect-selections
  "Collects and merges selections from sel-set against parent-type-kw,
   evaluating @skip / @include and flattening fragment spreads."
  ([compiled-schema all-types fragments parent-type-kw sel-set coerced-vars]
   (collect-selections compiled-schema all-types fragments parent-type-kw sel-set coerced-vars nil nil nil))
  ([compiled-schema all-types fragments parent-type-kw sel-set coerced-vars deadline-ns]
   (collect-selections compiled-schema all-types fragments parent-type-kw sel-set coerced-vars deadline-ns nil nil))
  ([compiled-schema all-types fragments parent-type-kw sel-set coerced-vars deadline-ns alias-counter max-aliases]
   (let [parent-def (get all-types parent-type-kw)
         parent-concrete? (= :object (:kind parent-def))
         seen-frags (volatile! #{})]
     (letfn [(walk
               [acc ss type-conds visited]
               (deadline/check! deadline-ns)
               (if-not ss
                 acc
                 (reduce
                   (fn [acc sel]
                     (deadline/check! deadline-ns)
                     (if-not (should-include-node? compiled-schema sel coerced-vars)
                       acc
                       (case (:kind sel)
                         :field
                         (do
                           (when (and (:alias sel) alias-counter max-aliases)
                             (let [cnt (vswap! alias-counter inc)]
                               (when (> (long cnt) (long max-aliases))
                                 (throw (ex-info (str "Alias count exceeds maximum allowed limit of " max-aliases)
                                                 {:grafir/error-kind :limit
                                                  :grafir/limit-kind :max-aliases
                                                  :grafir/public? true
                                                  :limit max-aliases
                                                  :actual cnt
                                                  :locations (if-let [loc (:loc sel)] [loc] [])})))))
                           (let [rname (or (:alias sel) (:name sel))
                                 rkey (keyword rname)
                                 eff-type (or (peek type-conds) parent-type-kw)
                                 fdef (lookup-field-def compiled-schema all-types eff-type (:name sel))]
                             (if-not fdef
                               acc
                               (let [conds (when (and (not parent-concrete?) (seq type-conds))
                                             type-conds)
                                     entry {:response-key rkey
                                            :response-name rname
                                            :field-name (keyword (:name sel))
                                            :parent-type eff-type
                                            :type-condition (when conds (peek conds))
                                            :type-conditions conds
                                            :field-def fdef
                                            :locations (if-let [loc (:loc sel)] [loc] [])
                                            :arguments (:arguments sel)
                                            :args (coerce-field-args compiled-schema fdef (:arguments sel) coerced-vars)
                                            :selection-sets (if (:selection-set sel)
                                                              [(:selection-set sel)]
                                                              [])}
                                     ;; Merge key: for concrete parent, merge by response-key;
                                     ;; for abstract parent, merge by [response-key type-conditions]
                                     mkey (if parent-concrete?
                                            rkey
                                            [rkey conds])]
                                 (if-let [idx (get (:index acc) mkey)]
                                   (-> acc
                                       (update-in [:items idx :selection-sets] into (:selection-sets entry))
                                       (update-in [:items idx :locations] into (:locations entry)))
                                   (-> acc
                                       (update :items conj entry)
                                       (assoc-in [:index mkey] (count (:items acc)))))))))

                         :inline-fragment
                         (let [tc (some-> (:type-condition sel) keyword)
                               next-conds (if tc
                                            (if (some #(= % tc) type-conds)
                                              type-conds
                                              (conj type-conds tc))
                                            type-conds)]
                           (cond
                             (and parent-concrete? tc (not (type-matches-condition? all-types parent-type-kw tc)))
                             acc

                             (and (not parent-concrete?) tc (not (type-conditions-overlap? all-types parent-type-kw next-conds)))
                             acc

                             :else
                             (walk acc (:selection-set sel) next-conds visited)))

                         :fragment-spread
                         (let [fname (:name sel)]
                           (if (contains? visited fname)
                             acc
                             (if-let [frag (get fragments fname)]
                               (let [tc (keyword (:type-condition frag))
                                     next-conds (if (some #(= % tc) type-conds)
                                                  type-conds
                                                  (conj type-conds tc))
                                     cache-key [fname next-conds]]
                                 (cond
                                   (and parent-concrete? (not (type-matches-condition? all-types parent-type-kw tc)))
                                   acc

                                   (and (not parent-concrete?) (not (type-conditions-overlap? all-types parent-type-kw next-conds)))
                                   acc

                                   (contains? @seen-frags cache-key)
                                   acc

                                   :else
                                   (do
                                     (vswap! seen-frags conj cache-key)
                                     (walk acc (:selection-set frag) next-conds (conj visited fname)))))
                               acc)))

                         acc)))
                   acc
                   (:selections ss))))]
       (:items (walk {:items [] :index {}} sel-set [] #{}))))))


;; ---------------------------------------------------------------------------
;; Adapter Helpers
;; ---------------------------------------------------------------------------

(defn- adapter-field-info
  [all-types parent-type-kw field-name field-def level]
  {:level level
   :parent-type parent-type-kw
   :field-name field-name
   :field-def field-def
   :parent-type-def (get all-types parent-type-kw)
   :target-type-def (get all-types (schema/unwrap-type (:type field-def)))
   :all-types all-types})


(defn- adapter-step-kind
  "Determines whether a field selection should be planned as an adapter step:
   returns :root, :child, or nil (plain value / Clojure resolver)."
  [compiled-schema field-info]
  (let [field-def (:field-def field-info)]
    (when-let [adapter-key (:adapter field-def)]
      (when-let [adp (adapter/get-adapter compiled-schema adapter-key)]
        (when (and (not (:resolve field-def))
                   (not (:batch-resolve field-def)))
          (adapter/field-step-kind adp field-info))))))


(defn- masked-fields
  [type-def]
  (into #{}
        (keep (fn [[fk fdef]]
                (when (= :mask (:on-deny fdef)) fk)))
        (:fields type-def)))


(defn- introspection-list-max
  "Upper bound on every introspection list (types, fields, arguments, enum
   values, interfaces, possible types, directives, and directive locations),
   derived from the compiled schema so introspection results always respect
   the static cost bound."
  [compiled-schema all-types]
  (let [count-args (fn [defs] (reduce max 0 (map (comp count :args) defs)))]
    (max (count all-types)
         (count (:directives compiled-schema))
         (count-args (vals (:directives compiled-schema)))
         (reduce max 0
                 (map (fn [tdef]
                        (max (count (:fields tdef))
                             (count (:values tdef))
                             (count (:interfaces tdef))
                             (count-args (vals (:fields tdef)))))
                      (vals all-types))))))


(defn- effective-list-max
  [compiled-schema field-def coerced-args]
  (if (schema/list-type? (:type field-def))
    (let [declared (or (:max field-def) (:default-list-max compiled-schema) 100)
          arg-limit (or (:limit coerced-args) (:first coerced-args))]
      (if (and (integer? arg-limit) (pos? (long arg-limit)))
        (min (long declared) (long arg-limit))
        (long declared)))
    1))


;; ---------------------------------------------------------------------------
;; Abstract Selections
;; ---------------------------------------------------------------------------

(defn- possible-concrete-types
  "Returns, in name order, the object types that can occur at a selection of
   the type parent-type-kw under the fragment type conditions conds."
  [all-types parent-type-kw conds]
  (->> all-types
       (keep (fn [[tk tdef]]
               (when (and (= :object (:kind tdef))
                          (type-matches-condition? all-types tk parent-type-kw)
                          (every? #(type-matches-condition? all-types tk %) conds))
                 tk)))
       (sort-by str)
       vec))


(def ^:private documentation-field-keys
  [:description :deprecated? :deprecation-reason :directives])


(defn- plan-equivalent-field?
  "Returns true if two field definitions plan and execute identically:
   everything except documentation matches, including :auth, :on-deny,
   :requires, :adapter, resolvers, arguments, and the declared type."
  [a b]
  (= (apply dissoc a documentation-field-keys)
     (apply dissoc b documentation-field-keys)))


(defn- specialize-selections
  "Rewrites selections whose field was looked up on an interface or union so
   each one plans against the object types that can occur there.

   A selection whose field definition is plan-equivalent on every possible
   object type stays as is. Otherwise it becomes one selection per object
   type, conditioned on that type and carrying that type's own field
   definition (:auth, :on-deny, :requires, :adapter, resolvers, arguments,
   and type), so the plan emits each object type's step and authorization
   decision. Selections of one response key that land on the same object type
   merge."
  [pstate parent-type-kw merged-sels]
  (let [{:keys [schema all-types coerced-vars]} pstate
        parent-concrete? (= :object (:kind (get all-types parent-type-kw)))
        specialize
        (fn [sel]
          (let [abstract-fdef (:field-def sel)]
            (if (or (:meta-field? abstract-fdef)
                    (= :object (:kind (get all-types (:parent-type sel)))))
              [sel]
              (let [candidates (into []
                                     (keep (fn [tk]
                                             (when-let [fdef (get-in all-types [tk :fields (:field-name sel)])]
                                               [tk fdef])))
                                     (possible-concrete-types all-types parent-type-kw
                                                              (:type-conditions sel)))]
                (if (every? #(plan-equivalent-field? abstract-fdef (second %)) candidates)
                  [sel]
                  (mapv (fn [[tk fdef]]
                          (cond-> (assoc sel
                                         :parent-type tk
                                         :field-def fdef
                                         :args (coerce-field-args schema fdef (:arguments sel) coerced-vars))
                            (not parent-concrete?)
                            (assoc :type-condition tk
                                   :type-conditions [tk])))
                        candidates))))))
        {:keys [items]}
        (reduce
          (fn [acc sel]
            (let [mkey (when (and (not parent-concrete?)
                                  (= :object (:kind (get all-types (:parent-type sel)))))
                         [(:response-key sel) (:parent-type sel)])]
              (if-let [idx (when mkey (get (:index acc) mkey))]
                (-> acc
                    (update-in [:items idx :selection-sets] into (:selection-sets sel))
                    (update-in [:items idx :locations] into (:locations sel)))
                (cond-> (update acc :items conj sel)
                  mkey (assoc-in [:index mkey] (count (:items acc)))))))
          {:items [] :index {}}
          (mapcat specialize merged-sels))]
    items))


;; ---------------------------------------------------------------------------
;; Recursive Planner
;; ---------------------------------------------------------------------------

(defn- eval-field-static-auth
  [compiled-schema field-def ctx args]
  (let [policies (:policies compiled-schema)
        fname (:name field-def)]
    (cond
      (or (= fname :__schema) (= fname :__type))
      (cond
        (false? (:introspection? compiled-schema))
        {:decision :deny :rule :introspection-disabled :on-deny :error}

        (some? (:introspection-auth compiled-schema))
        (let [rule (:introspection-auth compiled-schema)
              res (auth/static-eval rule ctx policies args)]
          {:decision res :rule rule :on-deny :error})

        :else
        {:decision :allow :rule nil :on-deny :error})

      (some? (:auth field-def))
      (let [rule (:auth field-def)
            res (auth/static-eval rule ctx policies args)]
        {:decision res :rule rule :on-deny (or (:on-deny field-def) :error)})

      :else
      {:decision :allow :rule nil :on-deny (or (:on-deny field-def) :error)})))


(defn- list-depth
  "Returns the number of list wrappers in type-expr."
  [type-expr]
  (cond
    (schema/non-null-type? type-expr) (recur (second type-expr))
    (and (vector? type-expr) (= :list (first type-expr))) (inc (long (list-depth (second type-expr))))
    :else 0))


(defn- cost-node-for
  "Builds the CostNode for a field. A list field gets one item wrapper node per
   list nesting level (self cost 1), so the bound counts every shaped list item
   node in addition to the item's own children."
  [field-type factor child-costs]
  (let [depth (long (list-depth field-type))]
    (if (zero? depth)
      {:self-cost 1 :max-factor 1 :children child-costs}
      (loop [d depth
             inner {:self-cost 1 :max-factor 1 :children child-costs}]
        (if (= 1 d)
          {:self-cost 1 :max-factor factor :children [inner]}
          (recur (dec d) {:self-cost 1 :max-factor factor :children [inner]}))))))


(defn- plan-selection-set
  "Recursively plans a selection set, returning:
   {:shape-fields [...] :cost-children [...] :max-depth n :required-parent-keys #{...}}"
  [pstate parent-type-kw merged-sels level parent-step-id path-prefix]
  (let [{:keys [schema all-types fragments ctx steps auth-predicates root-denied? next-step-id]} pstate
        merged-sels (specialize-selections pstate parent-type-kw merged-sels)
        mutation-root? (and (zero? (long level))
                            (= :mutation (:op-type pstate)))
        results (volatile! [])
        cost-children (volatile! [])
        max-depth (volatile! level)
        req-parent-keys (volatile! #{})
        concrete-parent? (= :object (:kind (get all-types parent-type-kw)))
        ;; Object types a selection applies to, so a field selected on one
        ;; object type never counts as selected on another.
        selection-types (fn [sel]
                          (if concrete-parent?
                            #{parent-type-kw}
                            (set (possible-concrete-types all-types parent-type-kw
                                                          (:type-conditions sel)))))
        required-names (into #{} (mapcat (comp :requires :field-def)) merged-sels)
        ;; Required field name -> object types that already fetch it
        covered-types (volatile!
                        (reduce (fn [acc {:keys [field-name] :as sel}]
                                  (if (contains? required-names field-name)
                                    (update acc field-name (fnil into #{}) (selection-types sel))
                                    acc))
                                {}
                                merged-sels))
        extra-requires (volatile! {})]

    ;; Collect :requires from all selected fields, keyed by the type that
    ;; declares the selected field (an object type for specialized selections).
    (doseq [{:keys [field-def parent-type type-condition type-conditions] :as sel} merged-sels
            :when (seq (:requires field-def))
            :let [sel-types (selection-types sel)]
            rk (:requires field-def)]
      (when-not (set/subset? sel-types (get @covered-types rk #{}))
        (vswap! covered-types update rk (fnil into #{}) sel-types)
        (vswap! extra-requires assoc [parent-type rk type-conditions]
                {:type-condition type-condition
                 :type-conditions type-conditions})))

    (doseq [{:keys [response-key response-name field-name parent-type type-condition type-conditions field-def args selection-sets locations]} merged-sels]
      (deadline/check! (:deadline-ns pstate))
      (let [field-path (conj path-prefix response-name)
            field-type (:type field-def)
            named-type (schema/unwrap-type field-type)
            target-type-def (get all-types named-type)
            parent-type-def (get all-types parent-type)
            non-null? (schema/non-null-type? field-type)
            list? (schema/list-type? field-type)
            {:keys [decision rule on-deny]} (eval-field-static-auth schema field-def ctx args)
            field-depth (inc (long level))]
        (when (> field-depth (long @max-depth))
          (vreset! max-depth field-depth))
        (when (some? rule)
          (vswap! auth-predicates conj {:path field-path
                                        :type parent-type
                                        :field field-name
                                        :rule rule
                                        :on-deny on-deny
                                        :static decision}))
        ;; Root static denial that empties the whole response: any denied root
        ;; Mutation field (no side effects may run), or a denied Non-Null root
        ;; Query field (null bubbles to the root data).
        (when (and (zero? (long level))
                   (= :deny decision)
                   (or mutation-root?
                       (and non-null? (= :error on-deny))))
          (vreset! root-denied? true))
        (when (and (zero? (long level)) (= :deny decision))
          (vreset! (:root-partial? pstate) true))

        (let [static-denied? (= :deny decision)
              field-info (adapter-field-info all-types parent-type field-name field-def level)
              adapter-kind (when-not static-denied?
                             (adapter-step-kind schema field-info))
              ;; Validate adapter field at plan time (e.g. masked column in filter/sort/cursor)
              _ (when adapter-kind
                  (let [field-ir (assoc field-def
                                        :target-type target-type-def
                                        :parent-type-def parent-type-def)
                        auth-meta {:masked-fields (masked-fields target-type-def)
                                   :ctx ctx
                                   :policies (:policies schema)
                                   :all-types all-types}]
                    (adapter/invoke-validate-plan-field schema (:adapter field-def) field-ir args auth-meta)))
              ;; Allocate step id before recursing so child steps can depend on us
              emit-step? (and (not static-denied?)
                              (or (some? adapter-kind)
                                  (some? (:batch-resolve field-def))
                                  (some? (:resolve field-def))
                                  mutation-root?
                                  (contains? #{:__schema :__type} field-name)))
              step-id (when emit-step?
                        (let [id @next-step-id]
                          (vswap! next-step-id inc)
                          id))
              step-placeholder-idx (when emit-step?
                                     (let [idx (count @steps)]
                                       (vswap! steps conj nil)
                                       idx))
              ;; Plan sub-selections if composite
              sub-plan (when (and (seq selection-sets)
                                  (not static-denied?)
                                  (contains? #{:object :interface :union} (:kind target-type-def)))
                         (let [combined-ss {:kind :selection-set
                                            :selections (vec (mapcat :selections selection-sets))}
                               sub-sels (collect-selections schema all-types fragments named-type combined-ss
                                                            (:coerced-vars pstate) (:deadline-ns pstate)
                                                            (:alias-counter pstate) (:max-aliases pstate))]
                           (plan-selection-set pstate named-type sub-sels field-depth
                                               (or step-id parent-step-id) field-path)))
              ;; Inject any parent keys required by child adapter steps into sub-plan's shape fields
              injected-keys (if sub-plan
                              (let [existing-sub (into #{} (map :field-name) (:shape-fields sub-plan))]
                                (vec (sort (remove existing-sub (:required-parent-keys sub-plan)))))
                              [])
              sub-shape-fields (if sub-plan
                                 (let [needed-keys injected-keys
                                       injected (mapv (fn [pk]
                                                        (let [pk-fdef (get-in target-type-def [:fields pk])]
                                                          {:response-key pk
                                                           :response-name (name pk)
                                                           :field-name pk
                                                           :type (or (:type pk-fdef) :ID)
                                                           :non-null? (boolean (when pk-fdef (schema/non-null-type? (:type pk-fdef))))
                                                           :list? false
                                                           :internal? true
                                                           :static-auth :allow
                                                           :args {}}))
                                                      needed-keys)]
                                   (into (:shape-fields sub-plan) injected))
                                 [])]

          (when (and sub-plan (> (long (:max-depth sub-plan)) (long @max-depth)))
            (vreset! max-depth (:max-depth sub-plan)))

          ;; Record required parent key if this is a child adapter step
          (when (= :child adapter-kind)
            (vswap! req-parent-keys conj
                    (adapter/field-parent-key (adapter/get-adapter schema (:adapter field-def)) field-info)))

          ;; Populate planned step
          (when emit-step?
            (let [deps (if (some? parent-step-id) [parent-step-id] [])
                  step-map
                  (cond
                    (some? adapter-kind)
                    (let [adapter-key (:adapter field-def)
                          parent-key-field (when (= :child adapter-kind)
                                             (adapter/field-parent-key
                                               (adapter/get-adapter schema adapter-key) field-info))
                          step-ctx (cond-> {:step/id step-id
                                            :step/level level
                                            :step/depends-on deps
                                            :kind adapter-kind
                                            :parent-type parent-type
                                            :field field-name
                                            :field-def field-def
                                            :parent-type-def parent-type-def
                                            :target-type-def target-type-def
                                            :all-types all-types
                                            :selection sub-shape-fields
                                            :ctx ctx
                                            :policies (:policies schema)
                                            :args args
                                            :field-max (or (:max field-def) (:default-list-max schema) 100)
                                            :cardinality (if list? :many :one)}
                                     (= :child adapter-kind)
                                     (assoc :parent-key-field parent-key-field))
                          adapter-step (adapter/invoke-plan-step schema adapter-key step-ctx)]
                      (merge (cond-> {:step/parent-type parent-type
                                      :step/field field-name
                                      :step/response-key response-key
                                      :step/args args
                                      :step/path field-path
                                      :step/adapter adapter-key
                                      :step/batch? (= :child adapter-kind)}
                               (= :child adapter-kind)
                               (assoc :step/batch-parent-key parent-key-field))
                             adapter-step))

                    (contains? #{:__schema :__type} field-name)
                    {:step/id step-id
                     :step/level level
                     :step/depends-on deps
                     :step/kind :introspection
                     :step/parent-type parent-type
                     :step/field field-name
                     :step/response-key response-key
                     :step/args args
                     :step/path field-path}

                    (and (zero? (long level)) (= :mutation (:op-type pstate)))
                    {:step/id step-id
                     :step/level level
                     :step/depends-on deps
                     :step/kind :mutation
                     :step/parent-type parent-type
                     :step/field field-name
                     :step/response-key response-key
                     :step/args args
                     :step/path field-path}

                    (some? (:batch-resolve field-def))
                    {:step/id step-id
                     :step/level level
                     :step/depends-on deps
                     :step/kind :batch-resolve
                     :step/parent-type parent-type
                     :step/field field-name
                     :step/response-key response-key
                     :step/args args
                     :step/path field-path}

                    :else
                    {:step/id step-id
                     :step/level level
                     :step/depends-on deps
                     :step/kind :resolve
                     :step/parent-type parent-type
                     :step/field field-name
                     :step/response-key response-key
                     :step/args args
                     :step/path field-path})]
              (vswap! steps assoc step-placeholder-idx
                      (cond-> step-map
                        (and (or (:step/batch? step-map) (= :batch-resolve (:step/kind step-map)))
                             (= :object (:kind (get all-types parent-type))))
                        (assoc :step/concrete-parent? true)))))

          ;; Build shape field & cost node
          (let [factor (if (.startsWith ^String (name parent-type) "__")
                         (max (long (effective-list-max schema field-def args))
                              (long @(:introspection-list-max pstate)))
                         (effective-list-max schema field-def args))
                static-auth (cond
                              (not static-denied?) :allow
                              (= :mask on-deny) :mask
                              :else :deny)
                shape-node (cond-> {:response-key response-key
                                    :response-name response-name
                                    :field-name field-name
                                    :parent-type parent-type
                                    :type field-type
                                    :non-null? non-null?
                                    :list? list?
                                    :internal? false
                                    :static-auth static-auth
                                    :args args}
                             (some? type-condition) (assoc :type-condition type-condition)
                             (seq type-conditions) (assoc :type-conditions type-conditions)
                             (some? step-id) (assoc :step/id step-id)
                             (:meta-field? field-def) (assoc :meta-field? true)
                             list? (assoc :list-max factor)
                             (seq sub-shape-fields) (assoc :children sub-shape-fields))
                child-costs (if sub-plan
                              (into (:cost-children sub-plan)
                                    (map (fn [_] {:self-cost 1 :max-factor 1 :children []}))
                                    injected-keys)
                              [])
                cost-node (cost-node-for field-type factor child-costs)]
            (vswap! results conj (if (seq locations)
                                   (vary-meta shape-node assoc :grafir/locations locations)
                                   shape-node))
            (vswap! cost-children conj cost-node)))))

    ;; Append internal :requires fields for dynamic auth predicates
    (doseq [[[req-type rk] {:keys [type-condition type-conditions]}]
            (sort-by (fn [[[t k conds]]] [(str k) (str t) (str conds)]) @extra-requires)]
      (when-let [rfdef (get-in all-types [req-type :fields rk])]
        (vswap! results conj (cond-> {:response-key rk
                                      :response-name (name rk)
                                      :field-name rk
                                      :parent-type req-type
                                      :type (:type rfdef)
                                      :non-null? (schema/non-null-type? (:type rfdef))
                                      :list? (schema/list-type? (:type rfdef))
                                      :internal? true
                                      :static-auth :allow
                                      :args {}}
                               (some? type-condition) (assoc :type-condition type-condition)
                               (seq type-conditions) (assoc :type-conditions type-conditions)))
        (vswap! cost-children conj {:self-cost 1 :max-factor 1 :children []})))

    {:shape-fields @results
     :cost-children @cost-children
     :max-depth @max-depth
     :required-parent-keys @req-parent-keys}))


;; ---------------------------------------------------------------------------
;; Public Planner API
;; ---------------------------------------------------------------------------

(defn check-cost!
  "Enforces the same execution budget for fresh and precompiled plans."
  [bound max-cost]
  (when (and (some? max-cost) (> bound max-cost))
    (throw (error/public-error :cost-limit (str "Query cost " bound " exceeds maximum allowed cost of " max-cost)
                               {:code "COST_LIMIT_EXCEEDED"
                                :extensions {:costBound bound
                                             :maxCost max-cost}
                                :data {:cost-bound bound
                                       :max-cost max-cost}}))))


(defn explain
  "Pure, deterministic, zero-I/O query planner.
   Accepts a query string, a parsed document AST, or a trusted-store entry map.

   Options:
   - :variables      raw variables map
   - :operation-name string operation name
   - :ctx            execution context map for static auth partial evaluation
   - :limits         DoS limits map {:max-doc-bytes :max-tokens :max-parse-depth
                     :max-depth :max-aliases :max-errors}
   - :max-cost       optional maximum allowed static cost bound
   - :budget         limits for :response-nodes, :depth and :step-calls"
  ([compiled-schema query-or-ast]
   (explain compiled-schema query-or-ast nil))
  ([compiled-schema query-or-ast opts]
   (let [{:keys [variables operation-name ctx limits max-cost deadline-ns timeout-ms]} opts
         eff-deadline (or deadline-ns
                          (when (some? timeout-ms)
                            (+ (System/nanoTime) (* (long timeout-ms) 1000000))))
         _ (deadline/check! eff-deadline)
         trusted? (and (map? query-or-ast) (contains? query-or-ast :trusted/id))
         ;; A trusted-store entry carries its pre-parsed AST plus the operation
         ;; list and fragment index computed once at registration.
         doc (cond
               (and trusted? (contains? query-or-ast :trusted/operations))
               (assoc (:ast query-or-ast) :trusted/operations (:trusted/operations query-or-ast))

               trusted? (:ast query-or-ast)
               (string? query-or-ast) (parser/parse-document query-or-ast limits)
               (map? query-or-ast) query-or-ast
               :else (throw (ex-info "Query must be a GraphQL string or parsed AST"
                                     {:grafir/error-kind :syntax
                                      :grafir/public? true})))
         _ (when-not trusted?
             (let [val-opts (cond-> (or limits {})
                              eff-deadline (assoc :deadline-ns eff-deadline))
                   val-errors (validate/validate-document compiled-schema doc val-opts)]
               (when (seq val-errors)
                 (throw (error/validation-error val-errors)))))
         _ (deadline/check! eff-deadline)
         op (select-operation doc operation-name)
         op-type (:operation op)
         root-type-kw (case op-type
                        :query (:query-type compiled-schema)
                        :mutation (:mutation-type compiled-schema)
                        (throw (ex-info (str "Unsupported operation type: " (name op-type))
                                        {:grafir/error-kind :validation
                                         :grafir/public? true})))
         coerced-vars (coerce/coerce-variable-values compiled-schema (:variable-definitions op) variables)
         all-types (introspection/all-types compiled-schema)
         fragments (if (and trusted? (contains? query-or-ast :trusted/fragments))
                     (:trusted/fragments query-or-ast)
                     (document-fragments doc))
         alias-counter (volatile! 0)
         eff-max-aliases (if (contains? limits :max-aliases)
                           (:max-aliases limits)
                           (if trusted? 4096 (:max-aliases validate/default-opts)))
         root-sels (collect-selections compiled-schema all-types fragments root-type-kw
                                       (:selection-set op) coerced-vars eff-deadline
                                       alias-counter eff-max-aliases)
         pstate {:schema compiled-schema
                 :all-types all-types
                 :fragments fragments
                 :ctx (or ctx {})
                 :coerced-vars coerced-vars
                 :op-type op-type
                 :deadline-ns eff-deadline
                 :alias-counter alias-counter
                 :max-aliases eff-max-aliases
                 :steps (volatile! [])
                 :auth-predicates (volatile! [])
                 :root-denied? (volatile! false)
                 :root-partial? (volatile! false)
                 :introspection-list-max (delay (introspection-list-max compiled-schema all-types))
                 :next-step-id (volatile! 0)}
         planned (plan-selection-set pstate root-type-kw root-sels 0 nil [])
         cost-tree {:self-cost 1
                    :max-factor 1
                    :children (:cost-children planned)}
         bound (kernel/cost-bound cost-tree)]
     (check-cost! bound max-cost)
     (let [denied? @(:root-denied? pstate)
           final-steps (if denied?
                         []
                         (vec (remove nil? @(:steps pstate))))
           result (with-meta
                    {:plan/version 1
                     :plan/operation {:type op-type
                                      :name (:name op)}
                     :plan/cost-bound bound
                     :plan/depth (:max-depth planned)
                     :plan/auth {:status (cond
                                           denied? :denied
                                           @(:root-partial? pstate) :partial
                                           :else :allowed)
                                 :predicates @(:auth-predicates pstate)}
                     :plan/steps final-steps
                     :plan/shape {:root root-type-kw
                                  :fields (:shape-fields planned)}}
                    {:grafir/ctx (or ctx {})
                     :grafir/source (if trusted?
                                      query-or-ast
                                      {:trusted/id :prevalidated :ast doc})
                     :grafir/plan-opts {:variables variables
                                        :operation-name operation-name
                                        :limits limits
                                        :max-cost max-cost
                                        :budget (:budget opts)}})]
       (when (some? (:budget opts))
         (budget/enforce! [result] (:budget opts)))
       result))))


;; ---------------------------------------------------------------------------
;; Trusted Documents Store (REQ-61p79)
;; ---------------------------------------------------------------------------

(defn- trusted-id-string
  "Returns the string form of a registered document ID. A keyword keeps its
   namespace: :ns/op registers as \"ns/op\"."
  [doc-id]
  (if (keyword? doc-id)
    (subs (str doc-id) 1)
    (str doc-id)))


(defn- register-trusted-key
  [entries k entry]
  (if-let [existing (get entries k)]
    (if (= (:source existing) (:source entry))
      entries
      (throw (ex-info (str "Duplicate trusted document ID " (pr-str k))
                      {:grafir/error :duplicate-trusted-document-id
                       :document-id k
                       :document-ids [(:trusted/id existing) (:trusted/id entry)]})))
    (assoc entries k entry)))


(defn trusted-store
  "Creates an immutable Trusted Documents store for compiled-schema from a map
   of {doc-id query-string}. Pre-parses, validates, and indexes every document
   by its registered doc-id, the string form of that ID (a keyword keeps its
   namespace, so :ns/op is also \"ns/op\"), and its SHA-256 hex digest.

   Two documents with different sources that resolve to the same key fail
   with {:grafir/error :duplicate-trusted-document-id}.

   opts:
   - :limits  pre-plan limits used to parse and validate every document
              (see grafir.plan/explain)

   Each entry caches only request-independent structure: the parsed AST, its
   operation list, and its fragment index. explain and execute reuse them
   without parsing or validating again, and bind ctx and variables per
   request, so no principal-specific decision or value is cached.

   Throws ex-info if any registered document has syntax or validation errors."
  ([compiled-schema docs-map]
   (trusted-store compiled-schema docs-map nil))
  ([compiled-schema docs-map opts]
   (let [limits (:limits opts)
         entries (reduce
                   (fn [acc [doc-id query-str]]
                     (let [ast (parser/parse-document query-str limits)
                           errs (validate/validate-document compiled-schema ast (or limits {}))]
                       (when (seq errs)
                         (throw (ex-info (str "Invalid trusted document " (pr-str doc-id))
                                         {:grafir/error-kind :validation
                                          :document-id doc-id
                                          :errors errs})))
                       (let [digest (sha256-hex query-str)
                             id-str (trusted-id-string doc-id)
                             entry {:trusted/id id-str
                                    :trusted/hash digest
                                    :source query-str
                                    :ast ast
                                    :trusted/operations (document-operations ast)
                                    :trusted/fragments (document-fragments ast)}]
                         (-> acc
                             (register-trusted-key doc-id entry)
                             (register-trusted-key id-str entry)
                             (register-trusted-key digest entry)))))
                   {}
                   (sort-by (comp trusted-id-string key) docs-map))]
     (cond-> {:trusted/store? true
              :schema compiled-schema
              :entries entries}
       (some? limits) (assoc :limits limits)))))


(defn find-trusted
  "Returns the registered document for an ID or SHA-256 hex hash, or nil."
  [store id-or-hash]
  (get-in store [:entries id-or-hash]))


(defn resolve-trusted
  "Looks up a registered document by ID or SHA-256 hex hash in store.
   Throws a public ex-info {:grafir/error-kind :untrusted-document} if not found."
  [store id-or-hash]
  (if-let [entry (get-in store [:entries id-or-hash])]
    entry
    (throw (error/public-error :untrusted-document (str "Untrusted GraphQL document: " (pr-str id-or-hash))
                               {:data {:document-id id-or-hash}}))))
