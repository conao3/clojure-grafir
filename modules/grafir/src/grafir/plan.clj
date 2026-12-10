(ns grafir.plan
  "Pure, deterministic, zero-I/O GraphQL query planner and Trusted Documents store.

   Compiles a GraphQL operation, variables, and execution context into an
   immutable EDN Plan IR containing steps, static authorization decisions,
   adapter query metadata (such as parameterized SQL), and a Lean-verified
   static cost upper bound."
  (:require
    [grafir.adapter :as adapter]
    [grafir.auth :as auth]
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


(defn- select-operation
  [doc operation-name]
  (let [ops (filterv #(= :operation-definition (:kind %)) (:definitions doc))]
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


(defn- normalize-schema-for-coerce
  "Removes nil :default keys from input-object fields where :has-default? is
   false so grafir.gql.coerce does not inject omitted optional fields as nil."
  [compiled-schema]
  (update compiled-schema :types
          (fn [types]
            (reduce-kv
              (fn [acc tk tdef]
                (if (= :input-object (:kind tdef))
                  (assoc acc tk
                         (update tdef :fields
                                 (fn [fields]
                                   (reduce-kv
                                     (fn [facc fk fdef]
                                       (assoc facc fk
                                              (if (false? (:has-default? fdef))
                                                (dissoc fdef :default)
                                                fdef)))
                                     {}
                                     fields))))
                  (assoc acc tk tdef)))
              {}
              types))))


(defn- coerce-field-args
  [coerce-schema field-def ast-args coerced-vars]
  (let [arg-defs (:args field-def)
        ast-by-name (into {} (map (juxt :name :value)) ast-args)]
    (reduce-kv
      (fn [acc arg-kw arg-def]
        (let [aname (name arg-kw)]
          (if-let [val-node (get ast-by-name aname)]
            (if (and (= :variable (:kind val-node))
                     (not (contains? coerced-vars (:name val-node))))
              (if (:has-default? arg-def)
                (assoc acc arg-kw (:default arg-def))
                acc)
              (assoc acc arg-kw
                     (coerce/coerce-literal coerce-schema (:type arg-def) val-node coerced-vars)))
            (if (:has-default? arg-def)
              (assoc acc arg-kw (:default arg-def))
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


(defn- check-deadline!
  [deadline-ns]
  (when (Thread/interrupted)
    (throw (ex-info "Execution cancelled"
                    {:grafir/error-kind :cancelled
                     :grafir/public? true
                     :extensions {:code "CANCELLED"}})))
  (when (and deadline-ns (> (System/nanoTime) (long deadline-ns)))
    (throw (ex-info "Execution timed out"
                    {:grafir/error-kind :timeout
                     :grafir/public? true
                     :extensions {:code "TIMEOUT"}}))))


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
   (collect-selections compiled-schema all-types fragments parent-type-kw sel-set coerced-vars nil))
  ([compiled-schema all-types fragments parent-type-kw sel-set coerced-vars deadline-ns]
   (let [parent-def (get all-types parent-type-kw)
         parent-concrete? (= :object (:kind parent-def))
         seen-frags (volatile! #{})]
     (letfn [(walk
               [acc ss type-conds visited]
               (check-deadline! deadline-ns)
               (if-not ss
                 acc
                 (reduce
                   (fn [acc sel]
                     (check-deadline! deadline-ns)
                     (if-not (should-include-node? compiled-schema sel coerced-vars)
                       acc
                       (case (:kind sel)
                         :field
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
                                 (update-in acc [:items idx :selection-sets] into (:selection-sets entry))
                                 (-> acc
                                     (update :items conj entry)
                                     (assoc-in [:index mkey] (count (:items acc))))))))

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
;; Adapter Helpers (matched to grafir-pg)
;; ---------------------------------------------------------------------------

(defn- adapter-step-kind
  "Determines whether a field selection should be planned as an adapter step:
   returns :root, :child, or nil (plain column / Clojure resolver)."
  [compiled-schema all-types _parent-type-kw field-def level]
  (when-let [adapter-key (:adapter field-def)]
    (when (and (adapter/get-adapter compiled-schema adapter-key)
               (not (:resolve field-def))
               (not (:batch-resolve field-def)))
      (let [target-type-kw (schema/unwrap-type (:type field-def))
            target-type-def (get all-types target-type-kw)
            fmeta (:adapter-meta field-def)
            tmeta (:adapter-meta target-type-def)
            table (or (:pg/table fmeta) (:pg/table tmeta))
            has-relation? (or (some? (:pg/fk fmeta))
                              (some? (:pg/join fmeta))
                              (some? (:pg/table fmeta)))]
        (cond
          (and (zero? (long level)) (some? table))
          :root

          (and (pos? (long level))
               (or has-relation?
                   (and (= :object (:kind target-type-def)) (some? table))))
          :child

          :else nil)))))


(defn- collect-col-types
  [target-type-def]
  (let [pk (or (get-in target-type-def [:adapter-meta :pg/pk]) :id)
        pk-type (get-in target-type-def [:adapter-meta :pg/pk-type])
        from-fields (reduce-kv
                      (fn [acc fk fdef]
                        (if-let [pt (get-in fdef [:adapter-meta :pg/type])]
                          (let [col (or (get-in fdef [:adapter-meta :pg/column]) fk)]
                            (assoc acc fk pt col pt))
                          acc))
                      {}
                      (:fields target-type-def))]
    (cond-> from-fields
      (some? pk-type) (assoc pk pk-type))))


(defn- build-adapter-columns
  "Builds the :columns vector for an adapter step (grafir-pg compatible)
   from the selected child fields on target-type-def."
  [target-type-def child-shape-fields]
  (let [type-fields (:fields target-type-def)
        pk (or (get-in target-type-def [:adapter-meta :pg/pk]) :id)
        seen (volatile! #{})
        cols (volatile! [])
        add-col! (fn [fkw]
                   (when-not (contains? @seen fkw)
                     (when-let [fdef (get type-fields fkw)]
                       ;; Only include scalar/enum or direct column fields (not child relation steps)
                       (when-not (or (get-in fdef [:adapter-meta :pg/fk])
                                     (get-in fdef [:adapter-meta :pg/join])
                                     (:resolve fdef)
                                     (:batch-resolve fdef))
                         (vswap! seen conj fkw)
                         (let [fmeta (:adapter-meta fdef)
                               col-spec (cond-> {:field fkw
                                                 :column (or (:pg/column fmeta) fkw)}
                                          (:pg/type fmeta) (assoc :pg-type (:pg/type fmeta))
                                          (some? (:auth fdef)) (assoc :auth (:auth fdef)
                                                                      :on-deny (:on-deny fdef)))]
                           (vswap! cols conj col-spec))))))]
    (doseq [sf child-shape-fields]
      (when-not (:meta-field? sf)
        (add-col! (:field-name sf))))
    ;; Ensure at least one column (the pk) is always selected
    (when (empty? @cols)
      (if (contains? type-fields pk)
        (add-col! pk)
        (vswap! cols conj {:field pk :column pk})))
    @cols))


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
;; Recursive Planner
;; ---------------------------------------------------------------------------

(defn- eval-field-static-auth
  [compiled-schema field-def ctx]
  (let [policies (:policies compiled-schema)
        fname (:name field-def)]
    (cond
      (or (= fname :__schema) (= fname :__type))
      (cond
        (false? (:introspection? compiled-schema))
        {:decision :deny :rule :introspection-disabled :on-deny :error}

        (some? (:introspection-auth compiled-schema))
        (let [rule (:introspection-auth compiled-schema)
              res (auth/static-eval rule ctx policies)]
          {:decision res :rule rule :on-deny :error})

        :else
        {:decision :allow :rule nil :on-deny :error})

      (some? (:auth field-def))
      (let [rule (:auth field-def)
            res (auth/static-eval rule ctx policies)]
        {:decision res :rule rule :on-deny (or (:on-deny field-def) :error)})

      :else
      {:decision :allow :rule nil :on-deny (or (:on-deny field-def) :error)})))


(defn- plan-selection-set
  "Recursively plans a selection set, returning:
   {:shape-fields [...] :cost-children [...] :max-depth n :required-parent-keys #{...}}"
  [pstate parent-type-kw merged-sels level parent-step-id path-prefix]
  (let [{:keys [schema all-types fragments ctx steps auth-predicates root-denied? next-step-id]} pstate
        parent-type-def (get all-types parent-type-kw)
        results (volatile! [])
        cost-children (volatile! [])
        max-depth (volatile! level)
        req-parent-keys (volatile! #{})
        ;; Collect explicit + required fields on this object
        explicit-field-names (into #{} (map :field-name) merged-sels)
        extra-requires (volatile! #{})]

    ;; Collect :requires from all selected fields on this parent
    (doseq [{:keys [field-def]} merged-sels]
      (doseq [rk (:requires field-def)]
        (when-not (contains? explicit-field-names rk)
          (vswap! extra-requires conj rk))))

    (doseq [{:keys [response-key response-name field-name parent-type type-condition type-conditions field-def args selection-sets]} merged-sels]
      (check-deadline! (:deadline-ns pstate))
      (let [field-path (conj path-prefix response-name)
            field-type (:type field-def)
            named-type (schema/unwrap-type field-type)
            target-type-def (get all-types named-type)
            non-null? (schema/non-null-type? field-type)
            list? (schema/list-type? field-type)
            {:keys [decision rule on-deny]} (eval-field-static-auth schema field-def ctx)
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
        ;; Check root static denial
        (when (and (zero? (long level))
                   (= :deny decision)
                   (= :error on-deny))
          (vreset! root-denied? true))

        (let [static-denied? (= :deny decision)
              adapter-kind (when-not static-denied?
                             (adapter-step-kind schema all-types parent-type field-def level))
              ;; Validate adapter field at plan time (e.g. masked column in filter/sort/cursor)
              _ (when (and adapter-kind (:adapter field-def))
                  (let [tmeta (:adapter-meta target-type-def)
                        field-ir (assoc field-def
                                        :target-type target-type-def
                                        :pg/pk (:pg/pk tmeta))
                        auth-meta {:masked-fields (:pg/masked-fields tmeta)
                                   :masked-columns (:pg/masked-columns tmeta)}]
                    (adapter/invoke-validate-plan-field schema (:adapter field-def) field-ir args auth-meta)))
              ;; Allocate step id before recursing so child steps can depend on us
              emit-step? (and (not static-denied?)
                              (or (some? adapter-kind)
                                  (some? (:batch-resolve field-def))
                                  (some? (:resolve field-def))
                                  (and (zero? (long level))
                                       (= :Mutation parent-type))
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
                               sub-sels (collect-selections (:coerce-schema pstate) all-types fragments named-type combined-ss (:coerced-vars pstate) (:deadline-ns pstate))]
                           (plan-selection-set pstate named-type sub-sels field-depth
                                               (or step-id parent-step-id) field-path)))
              ;; Inject any parent keys required by child adapter steps into sub-plan's shape fields
              sub-shape-fields (if sub-plan
                                 (let [existing-sub (into #{} (map :field-name) (:shape-fields sub-plan))
                                       needed-keys (remove existing-sub (:required-parent-keys sub-plan))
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
            (let [fmeta (:adapter-meta field-def)
                  pk-field (or (:pg/parent-key fmeta)
                               (get-in parent-type-def [:adapter-meta :pg/pk])
                               :id)]
              (vswap! req-parent-keys conj pk-field)))

          ;; Populate planned step
          (when emit-step?
            (let [deps (if (some? parent-step-id) [parent-step-id] [])
                  step-map
                  (cond
                    (some? adapter-kind)
                    (let [fmeta (:adapter-meta field-def)
                          tmeta (:adapter-meta target-type-def)
                          table (or (:pg/table fmeta) (:pg/table tmeta))
                          pk (or (:pg/pk tmeta) :id)
                          pk-type (:pg/pk-type tmeta)
                          parent-key-field (or (:pg/parent-key fmeta)
                                               (get-in parent-type-def [:adapter-meta :pg/pk])
                                               :id)
                          parent-key-type (or (:pg/parent-key-type fmeta)
                                              (get-in parent-type-def [:adapter-meta :pg/pk-type])
                                              (get-in parent-type-def [:fields parent-key-field :adapter-meta :pg/type]))
                          columns (build-adapter-columns target-type-def sub-shape-fields)
                          col-types (collect-col-types target-type-def)
                          row-authz (or (:pg/row-authz fmeta) (:pg/row-authz tmeta))
                          step-ctx (cond-> {:step/id step-id
                                            :step/level level
                                            :step/depends-on deps
                                            :kind adapter-kind
                                            :table table
                                            :pk pk
                                            :pk-type pk-type
                                            :columns columns
                                            :col-types col-types
                                            :row-authz row-authz
                                            :ctx ctx
                                            :policies (:policies schema)
                                            :filters-spec (:pg/filters fmeta)
                                            :sorts-spec (:pg/sorts fmeta)
                                            :args args
                                            :field-max (or (:max field-def) (:default-list-max schema) 100)
                                            :cardinality (if list? :many :one)}
                                     (= :child adapter-kind)
                                     (assoc :fk (:pg/fk fmeta)
                                            :join (:pg/join fmeta)
                                            :parent-key-field parent-key-field
                                            :parent-key-type parent-key-type))
                          adapter-step (adapter/invoke-plan-step schema (:adapter field-def) step-ctx)]
                      (merge {:step/parent-type parent-type
                              :step/field field-name
                              :step/response-key response-key
                              :step/args args
                              :step/path field-path}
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
              (vswap! steps assoc step-placeholder-idx step-map)))

          ;; Build shape field & cost node
          (let [static-auth (cond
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
                             (seq sub-shape-fields) (assoc :children sub-shape-fields))
                factor (effective-list-max schema field-def args)
                cost-node {:self-cost 1
                           :max-factor factor
                           :children (if sub-plan (:cost-children sub-plan) [])}]
            (vswap! results conj shape-node)
            (vswap! cost-children conj cost-node)))))

    ;; Append internal :requires fields for dynamic auth predicates
    (doseq [rk (sort @extra-requires)]
      (when-let [rfdef (get-in parent-type-def [:fields rk])]
        (vswap! results conj {:response-key rk
                              :response-name (name rk)
                              :field-name rk
                              :parent-type parent-type-kw
                              :type (:type rfdef)
                              :non-null? (schema/non-null-type? (:type rfdef))
                              :list? (schema/list-type? (:type rfdef))
                              :internal? true
                              :static-auth :allow
                              :args {}})
        (vswap! cost-children conj {:self-cost 1 :max-factor 1 :children []})))

    {:shape-fields @results
     :cost-children @cost-children
     :max-depth @max-depth
     :required-parent-keys @req-parent-keys}))


;; ---------------------------------------------------------------------------
;; Public Planner API
;; ---------------------------------------------------------------------------

(defn explain
  "Pure, deterministic, zero-I/O query planner.
   Accepts a query string, a parsed document AST, or a trusted-store entry map.

   Options:
   - :variables      raw variables map
   - :operation-name string operation name
   - :ctx            execution context map for static auth partial evaluation
   - :limits         DoS limits map {:max-doc-bytes :max-tokens :max-depth :max-aliases :max-errors}
   - :max-cost       optional maximum allowed static cost bound"
  ([compiled-schema query-or-ast]
   (explain compiled-schema query-or-ast nil))
  ([compiled-schema query-or-ast opts]
   (let [{:keys [variables operation-name ctx limits max-cost deadline-ns timeout-ms]} opts
         eff-deadline (or deadline-ns
                          (when (some? timeout-ms)
                            (+ (System/nanoTime) (* (long timeout-ms) 1000000))))
         _ (check-deadline! eff-deadline)
         trusted? (and (map? query-or-ast) (contains? query-or-ast :trusted/id))
         doc (cond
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
                 (throw (ex-info "GraphQL document validation failed"
                                 {:grafir/error-kind :validation
                                  :grafir/public? true
                                  :errors val-errors})))))
         _ (check-deadline! eff-deadline)
         op (select-operation doc operation-name)
         op-type (:operation op)
         root-type-kw (case op-type
                        :query (:query-type compiled-schema)
                        :mutation (:mutation-type compiled-schema)
                        (throw (ex-info (str "Unsupported operation type: " (name op-type))
                                        {:grafir/error-kind :validation
                                         :grafir/public? true})))
         cschema (normalize-schema-for-coerce compiled-schema)
         coerced-vars (coerce/coerce-variable-values cschema (:variable-definitions op) variables)
         all-types (introspection/all-types compiled-schema)
         fragments (into {}
                         (keep (fn [d]
                                 (when (= :fragment-definition (:kind d))
                                   [(:name d) d])))
                         (:definitions doc))
         root-sels (collect-selections cschema all-types fragments root-type-kw (:selection-set op) coerced-vars eff-deadline)
         pstate {:schema compiled-schema
                 :coerce-schema cschema
                 :all-types all-types
                 :fragments fragments
                 :ctx (or ctx {})
                 :coerced-vars coerced-vars
                 :op-type op-type
                 :deadline-ns eff-deadline
                 :steps (volatile! [])
                 :auth-predicates (volatile! [])
                 :root-denied? (volatile! false)
                 :next-step-id (volatile! 0)}
         planned (plan-selection-set pstate root-type-kw root-sels 0 nil [])
         cost-tree {:self-cost 1
                    :max-factor 1
                    :children (:cost-children planned)}
         bound (kernel/cost-bound cost-tree)]
     (when (and (some? max-cost) (> (long bound) (long max-cost)))
       (throw (ex-info (str "Query cost " bound " exceeds maximum allowed cost of " max-cost)
                       {:grafir/error-kind :cost-limit
                        :grafir/public? true
                        :cost-bound bound
                        :max-cost max-cost
                        :extensions {:code "COST_LIMIT_EXCEEDED"
                                     :costBound bound
                                     :maxCost max-cost}})))
     (let [denied? @(:root-denied? pstate)
           final-steps (if denied?
                         []
                         (vec (remove nil? @(:steps pstate))))]
       {:plan/version 1
        :plan/operation {:type op-type
                         :name (:name op)}
        :plan/cost-bound bound
        :plan/depth (:max-depth planned)
        :plan/auth {:status (if denied? :denied :allowed)
                    :predicates @(:auth-predicates pstate)}
        :plan/steps final-steps
        :plan/shape {:root root-type-kw
                     :fields (:shape-fields planned)}}))))


;; ---------------------------------------------------------------------------
;; Trusted Documents Store (REQ-61p79)
;; ---------------------------------------------------------------------------

(defn trusted-store
  "Creates an immutable Trusted Documents store for compiled-schema from a map
   of {doc-id query-string}. Pre-parses, validates, and indexes every document
   by both its registered doc-id and its SHA-256 hex digest.

   Throws ex-info if any registered document has syntax or validation errors."
  [compiled-schema docs-map]
  (let [entries (reduce-kv
                  (fn [acc doc-id query-str]
                    (let [ast (parser/parse-document query-str)
                          errs (validate/validate-document compiled-schema ast)]
                      (when (seq errs)
                        (throw (ex-info (str "Invalid trusted document " (pr-str doc-id))
                                        {:grafir/error-kind :validation
                                         :document-id doc-id
                                         :errors errs})))
                      (let [digest (sha256-hex query-str)
                            id-str (if (keyword? doc-id) (name doc-id) (str doc-id))
                            ops (filterv #(= :operation-definition (:kind %)) (:definitions ast))
                            single-static-plan (when (and (= 1 (count ops))
                                                          (empty? (:variable-definitions (first ops))))
                                                 (try
                                                   (explain compiled-schema {:trusted/id id-str :ast ast} {})
                                                   (catch Exception _ nil)))
                            entry {:trusted/id id-str
                                   :trusted/hash digest
                                   :source query-str
                                   :ast ast
                                   :static-plan single-static-plan}]
                        (cond-> (assoc acc
                                       doc-id entry
                                       id-str entry
                                       digest entry)
                          (keyword? doc-id) (assoc (name doc-id) entry)))))
                  {}
                  docs-map)]
    {:trusted/store? true
     :schema compiled-schema
     :entries entries}))


(defn resolve-trusted
  "Looks up a registered document by ID or SHA-256 hex hash in store.
   Throws a public ex-info {:grafir/error-kind :untrusted-document} if not found."
  [store id-or-hash]
  (if-let [entry (get-in store [:entries id-or-hash])]
    entry
    (throw (ex-info (str "Untrusted GraphQL document: " (pr-str id-or-hash))
                    {:grafir/error-kind :untrusted-document
                     :grafir/public? true
                     :document-id id-or-hash
                     :extensions {:code "UNTRUSTED_DOCUMENT"}}))))
