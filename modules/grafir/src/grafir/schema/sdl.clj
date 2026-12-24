(ns grafir.schema.sdl
  "GraphQL September 2026 SDL frontend.

   Parses standard GraphQL SDL text (including type system extensions, @oneOf,
   @specifiedBy, @deprecated, and directives on directives), merges Clojure
   bindings (resolvers, batch loaders, resolve-type, authorization rules,
   required helper fields, list cost limits, custom scalars, and adapter
   metadata), and compiles via `grafir.schema.core/compile-schema`."
  (:require
    [grafir.gql.coerce :as coerce]
    [grafir.gql.parser :as parser]
    [grafir.schema.core :as schema-core]))


;; ---------------------------------------------------------------------------
;; AST -> EDN Value & Directive Lowering
;; ---------------------------------------------------------------------------

(defn- ast-value->edn
  [node]
  (case (:kind node)
    :int (:value node)
    :float (:value node)
    :string (:value node)
    :boolean (:value node)
    :null nil
    :enum (keyword (:value node))
    :list (mapv ast-value->edn (:values node))
    :object (reduce (fn [acc {:keys [name value loc]}]
                      (let [k (keyword name)]
                        (when (contains? acc k)
                          (throw (ex-info (str "Duplicate input object field '" name "' in constant value")
                                          {:grafir/error :duplicate-object-field
                                           :field k
                                           :loc loc})))
                        (assoc acc k (ast-value->edn value))))
                    {}
                    (:fields node))
    (throw (ex-info (str "Unsupported AST value node in SDL: " (pr-str node))
                    {:grafir/error :invalid-sdl-value
                     :node node}))))


(defn- ast-directive->edn
  [dir-node]
  (let [dname (keyword (:name dir-node))
        args (reduce (fn [acc {:keys [name value loc]}]
                       (let [ak (keyword name)]
                         (when (contains? acc ak)
                           (throw (ex-info (str "Duplicate argument '" name "' on directive @" (:name dir-node))
                                           {:grafir/error :duplicate-directive-arg
                                            :directive dname
                                            :arg ak
                                            :loc loc})))
                         (assoc acc ak (ast-value->edn value))))
                     {}
                     (:arguments dir-node))]
    (cond-> {:name dname}
      (seq args) (assoc :args args))))


(defn- ast-directives->edn
  [dir-nodes]
  (mapv ast-directive->edn dir-nodes))


(defn- find-directive
  [dirs dir-kw]
  (some (fn [d]
          (when (= dir-kw (:name d))
            d))
        dirs))


(defn- extract-deprecation
  [dirs]
  (when-let [dep (find-directive dirs :deprecated)]
    (let [reason (get-in dep [:args :reason])]
      (when (and (some? reason) (not (string? reason)))
        (throw (ex-info (str "@deprecated reason must be a String, got " (pr-str reason))
                        {:grafir/error :invalid-directive-arg
                         :directive :deprecated
                         :reason reason})))
      (cond-> {:deprecated? true}
        (some? reason) (assoc :deprecation-reason reason)))))


(defn- extract-specified-by
  [dirs scalar-kw]
  (when-let [spec-dir (find-directive dirs :specifiedBy)]
    (let [url (get-in spec-dir [:args :url])]
      (when-not (string? url)
        (throw (ex-info (str "@specifiedBy on scalar " (name scalar-kw) " requires a String url argument")
                        {:grafir/error :invalid-directive-arg
                         :directive :specifiedBy
                         :scalar scalar-kw})))
      url)))


;; ---------------------------------------------------------------------------
;; AST -> EDN Field / Arg / Enum Lowering
;; ---------------------------------------------------------------------------

(defn- ast-input-value->edn
  [iv-node]
  (let [dirs (ast-directives->edn (:directives iv-node))
        dep (extract-deprecation dirs)
        has-default? (some? (:default-value iv-node))]
    (cond-> {:type (coerce/ast-type->edn (:type iv-node))}
      (some? (:description iv-node)) (assoc :description (:description iv-node))
      has-default? (assoc :default (ast-value->edn (:default-value iv-node)))
      dep (merge dep)
      (seq dirs) (assoc :directives dirs))))


(defn- ast-input-values->map
  [iv-nodes context]
  (reduce (fn [acc iv-node]
            (let [k (keyword (:name iv-node))]
              (when (contains? acc k)
                (throw (ex-info (str "Duplicate input value '" (:name iv-node) "' in " context)
                                {:grafir/error :duplicate-input-value
                                 :name k
                                 :context context
                                 :loc (:loc iv-node)})))
              (assoc acc k (ast-input-value->edn iv-node))))
          {}
          iv-nodes))


(defn- ast-field->edn
  [type-name field-node]
  (let [fname (:name field-node)
        dirs (ast-directives->edn (:directives field-node))
        dep (extract-deprecation dirs)
        args (ast-input-values->map (:arguments field-node) (str type-name "." fname))]
    (cond-> {:type (coerce/ast-type->edn (:type field-node))}
      (seq args) (assoc :args args)
      (some? (:description field-node)) (assoc :description (:description field-node))
      dep (merge dep)
      (seq dirs) (assoc :directives dirs))))


(defn- ast-fields->map
  [field-nodes type-name]
  (reduce (fn [acc field-node]
            (let [fk (keyword (:name field-node))]
              (when (contains? acc fk)
                (throw (ex-info (str "Duplicate field '" (:name field-node) "' on type " type-name)
                                {:grafir/error :duplicate-field
                                 :type (keyword type-name)
                                 :field fk
                                 :loc (:loc field-node)})))
              (assoc acc fk (ast-field->edn type-name field-node))))
          {}
          field-nodes))


(defn- ast-enum-value->edn
  [ev-node]
  (let [dirs (ast-directives->edn (:directives ev-node))
        dep (extract-deprecation dirs)]
    (cond-> {:name (keyword (:name ev-node))}
      (some? (:description ev-node)) (assoc :description (:description ev-node))
      dep (merge dep)
      (seq dirs) (assoc :directives dirs))))


(defn- ast-enum-values->vec
  [ev-nodes type-name]
  (let [seen (volatile! #{})]
    (mapv (fn [ev-node]
            (let [vk (keyword (:name ev-node))]
              (when (contains? @seen vk)
                (throw (ex-info (str "Duplicate enum value '" (:name ev-node) "' on enum " type-name)
                                {:grafir/error :duplicate-enum-value
                                 :type (keyword type-name)
                                 :value vk
                                 :loc (:loc ev-node)})))
              (vswap! seen conj vk)
              (ast-enum-value->edn ev-node)))
          ev-nodes)))


(defn- collect-unique-keywords
  [names err-kind err-label type-name loc]
  (let [seen (volatile! #{})]
    (mapv (fn [n]
            (let [k (keyword n)]
              (when (contains? @seen k)
                (throw (ex-info (str "Duplicate " err-label " '" n "' on " type-name)
                                {:grafir/error err-kind
                                 :type (keyword type-name)
                                 :name k
                                 :loc loc})))
              (vswap! seen conj k)
              k))
          names)))


;; ---------------------------------------------------------------------------
;; Pass 1: Collect Base Type System Definitions
;; ---------------------------------------------------------------------------

(defn- apply-operation-types
  [schema-meta op-types]
  (reduce (fn [acc {:keys [operation type loc]}]
            (case operation
              :subscription
              (throw (ex-info "Subscriptions are not supported in Grafir"
                              {:grafir/error :unsupported-operation
                               :operation :subscription
                               :type (keyword type)
                               :loc loc}))

              :query
              (do
                (when (contains? acc :query-type)
                  (throw (ex-info "Duplicate 'query' root operation type in schema"
                                  {:grafir/error :duplicate-operation-type
                                   :operation :query
                                   :loc loc})))
                (assoc acc :query-type (keyword type)))

              :mutation
              (do
                (when (contains? acc :mutation-type)
                  (throw (ex-info "Duplicate 'mutation' root operation type in schema"
                                  {:grafir/error :duplicate-operation-type
                                   :operation :mutation
                                   :loc loc})))
                (assoc acc :mutation-type (keyword type)))

              (throw (ex-info (str "Unsupported operation type: " (pr-str operation))
                              {:grafir/error :unsupported-operation
                               :operation operation
                               :loc loc}))))
          schema-meta
          op-types))


(defn- assert-unique-type-name!
  [state tk loc]
  (when (or (contains? (:types state) tk)
            (contains? (:scalars state) tk))
    (throw (ex-info (str "Duplicate type definition: " (name tk))
                    {:grafir/error :duplicate-type
                     :type tk
                     :loc loc}))))


(def ^:private extension-kinds
  #{:schema-extension
    :scalar-type-extension
    :object-type-extension
    :interface-type-extension
    :union-type-extension
    :enum-type-extension
    :input-object-type-extension})


(defn- collect-definitions
  [definitions]
  (reduce
    (fn [state def-node]
      (let [kind (:kind def-node)]
        (if (contains? extension-kinds kind)
          (update state :extensions conj def-node)
          (case kind
            :schema-definition
            (do
              (when (:has-schema-def? state)
                (throw (ex-info "Duplicate schema definition"
                                {:grafir/error :duplicate-schema-definition
                                 :loc (:loc def-node)})))
              (let [dirs (ast-directives->edn (:directives def-node))
                    meta' (-> (:schema-meta state)
                              (apply-operation-types (:operation-types def-node))
                              (cond->
                                (some? (:description def-node))
                                (assoc :description (:description def-node))

                                (seq dirs)
                                (update :schema-directives (fnil into []) dirs)))]
                (assoc state
                       :has-schema-def? true
                       :schema-meta meta')))

            :scalar-type-definition
            (let [tk (keyword (:name def-node))
                  dirs (ast-directives->edn (:directives def-node))
                  spec-url (extract-specified-by dirs tk)]
              (assert-unique-type-name! state tk (:loc def-node))
              (assoc-in state [:scalars tk]
                        (cond-> {}
                          (some? (:description def-node)) (assoc :description (:description def-node))
                          (some? spec-url) (assoc :specified-by-url spec-url)
                          (seq dirs) (assoc :directives dirs))))

            :object-type-definition
            (let [tname (:name def-node)
                  tk (keyword tname)
                  ifaces (collect-unique-keywords (:interfaces def-node)
                                                  :duplicate-interface "interface" tname (:loc def-node))
                  dirs (ast-directives->edn (:directives def-node))
                  fields (ast-fields->map (:fields def-node) tname)]
              (assert-unique-type-name! state tk (:loc def-node))
              (assoc-in state [:types tk]
                        (cond-> {:kind :object
                                 :fields fields}
                          (some? (:description def-node)) (assoc :description (:description def-node))
                          (seq ifaces) (assoc :interfaces ifaces)
                          (seq dirs) (assoc :directives dirs))))

            :interface-type-definition
            (let [tname (:name def-node)
                  tk (keyword tname)
                  ifaces (collect-unique-keywords (:interfaces def-node)
                                                  :duplicate-interface "interface" tname (:loc def-node))
                  dirs (ast-directives->edn (:directives def-node))
                  fields (ast-fields->map (:fields def-node) tname)]
              (assert-unique-type-name! state tk (:loc def-node))
              (assoc-in state [:types tk]
                        (cond-> {:kind :interface
                                 :fields fields}
                          (some? (:description def-node)) (assoc :description (:description def-node))
                          (seq ifaces) (assoc :interfaces ifaces)
                          (seq dirs) (assoc :directives dirs))))

            :union-type-definition
            (let [tname (:name def-node)
                  tk (keyword tname)
                  dirs (ast-directives->edn (:directives def-node))
                  members (collect-unique-keywords (:types def-node)
                                                   :duplicate-union-member "union member" tname (:loc def-node))]
              (assert-unique-type-name! state tk (:loc def-node))
              (assoc-in state [:types tk]
                        (cond-> {:kind :union
                                 :members members}
                          (some? (:description def-node)) (assoc :description (:description def-node))
                          (seq dirs) (assoc :directives dirs))))

            :enum-type-definition
            (let [tname (:name def-node)
                  tk (keyword tname)
                  dirs (ast-directives->edn (:directives def-node))
                  vals (ast-enum-values->vec (:values def-node) tname)]
              (assert-unique-type-name! state tk (:loc def-node))
              (assoc-in state [:types tk]
                        (cond-> {:kind :enum
                                 :values vals}
                          (some? (:description def-node)) (assoc :description (:description def-node))
                          (seq dirs) (assoc :directives dirs))))

            :input-object-type-definition
            (let [tname (:name def-node)
                  tk (keyword tname)
                  dirs (ast-directives->edn (:directives def-node))
                  one-of? (boolean (find-directive dirs :oneOf))
                  fields (ast-input-values->map (:fields def-node) (str "input " tname))]
              (assert-unique-type-name! state tk (:loc def-node))
              (assoc-in state [:types tk]
                        (cond-> {:kind :input-object
                                 :fields fields}
                          (some? (:description def-node)) (assoc :description (:description def-node))
                          one-of? (assoc :one-of? true)
                          (seq dirs) (assoc :directives dirs))))

            :directive-definition
            (let [dname (:name def-node)
                  dk (keyword dname)
                  dirs (ast-directives->edn (:directives def-node))
                  args (ast-input-values->map (:arguments def-node) (str "@" dname))
                  locs (mapv keyword (:locations def-node))]
              (when (contains? (:directives state) dk)
                (throw (ex-info (str "Duplicate directive definition: @" dname)
                                {:grafir/error :duplicate-directive
                                 :directive dk
                                 :loc (:loc def-node)})))
              (assoc-in state [:directives dk]
                        (cond-> {:locations locs
                                 :repeatable? (boolean (:repeatable? def-node))
                                 :args args}
                          (some? (:description def-node)) (assoc :description (:description def-node))
                          (seq dirs) (assoc :directives dirs))))

            (throw (ex-info (str "Unsupported SDL definition kind: " (pr-str kind))
                            {:grafir/error :unsupported-sdl-definition
                             :kind kind
                             :loc (:loc def-node)}))))))
    {:has-schema-def? false
     :schema-meta {}
     :scalars {}
     :types {}
     :directives {}
     :extensions []}
    definitions))


;; ---------------------------------------------------------------------------
;; Pass 2: Apply Type System Extensions
;; ---------------------------------------------------------------------------

(defn- merge-unique-fields
  [existing new-fields type-kw loc]
  (reduce-kv (fn [acc fk fdef]
               (when (contains? acc fk)
                 (throw (ex-info (str "Duplicate field '" (name fk) "' in extension of " (name type-kw))
                                 {:grafir/error :duplicate-field
                                  :type type-kw
                                  :field fk
                                  :loc loc})))
               (assoc acc fk fdef))
             (or existing {})
             new-fields))


(defn- append-unique-keywords
  [existing additions err-kind err-label type-kw loc]
  (let [base (vec existing)
        seen (volatile! (set base))]
    (reduce (fn [acc k]
              (when (contains? @seen k)
                (throw (ex-info (str "Duplicate " err-label " '" (name k) "' in extension of " (name type-kw))
                                {:grafir/error err-kind
                                 :type type-kw
                                 :name k
                                 :loc loc})))
              (vswap! seen conj k)
              (conj acc k))
            base
            additions)))


(defn- append-directives
  [existing new-dirs]
  (let [merged (into (vec existing) new-dirs)]
    (when (seq merged)
      merged)))


(defn- assert-extended-type!
  [state tk expected-kind loc]
  (let [tdef (get-in state [:types tk])]
    (when-not tdef
      (throw (ex-info (str "Cannot extend unknown type " (name tk))
                      {:grafir/error :unknown-extended-type
                       :type tk
                       :expected-kind expected-kind
                       :loc loc})))
    (when (not= expected-kind (:kind tdef))
      (throw (ex-info (str "Cannot extend " (name (:kind tdef)) " type " (name tk)
                           " as " (name expected-kind))
                      {:grafir/error :mismatched-extension-kind
                       :type tk
                       :actual-kind (:kind tdef)
                       :expected-kind expected-kind
                       :loc loc})))
    tdef))


(defn- apply-extensions
  [state]
  (reduce
    (fn [acc ext-node]
      (let [loc (:loc ext-node)]
        (case (:kind ext-node)
          :schema-extension
          (let [dirs (ast-directives->edn (:directives ext-node))]
            (update acc :schema-meta
                    (fn [m]
                      (cond-> (apply-operation-types m (:operation-types ext-node))
                        (seq dirs) (update :schema-directives (fnil into []) dirs)))))

          :scalar-type-extension
          (let [tk (keyword (:name ext-node))
                sdef (get-in acc [:scalars tk])]
            (when-not sdef
              (throw (ex-info (str "Cannot extend unknown scalar " (name tk))
                              {:grafir/error :unknown-extended-type
                               :type tk
                               :expected-kind :scalar
                               :loc loc})))
            (let [dirs (append-directives (:directives sdef) (ast-directives->edn (:directives ext-node)))
                  spec-url (or (extract-specified-by dirs tk) (:specified-by-url sdef))]
              (assoc-in acc [:scalars tk]
                        (cond-> sdef
                          (some? spec-url) (assoc :specified-by-url spec-url)
                          (seq dirs) (assoc :directives dirs)))))

          (:object-type-extension :interface-type-extension)
          (let [expected-kind (if (= :object-type-extension (:kind ext-node)) :object :interface)
                tname (:name ext-node)
                tk (keyword tname)
                tdef (assert-extended-type! acc tk expected-kind loc)
                new-ifaces (collect-unique-keywords (:interfaces ext-node)
                                                    :duplicate-interface "interface" tname loc)
                ifaces (append-unique-keywords (:interfaces tdef) new-ifaces
                                               :duplicate-interface "interface" tk loc)
                dirs (append-directives (:directives tdef) (ast-directives->edn (:directives ext-node)))
                new-fields (ast-fields->map (:fields ext-node) tname)
                fields (merge-unique-fields (:fields tdef) new-fields tk loc)]
            (assoc-in acc [:types tk]
                      (cond-> (assoc tdef :fields fields)
                        (seq ifaces) (assoc :interfaces ifaces)
                        (seq dirs) (assoc :directives dirs))))

          :union-type-extension
          (let [tname (:name ext-node)
                tk (keyword tname)
                tdef (assert-extended-type! acc tk :union loc)
                new-members (collect-unique-keywords (:types ext-node)
                                                     :duplicate-union-member "union member" tname loc)
                members (append-unique-keywords (:members tdef) new-members
                                                :duplicate-union-member "union member" tk loc)
                dirs (append-directives (:directives tdef) (ast-directives->edn (:directives ext-node)))]
            (assoc-in acc [:types tk]
                      (cond-> (assoc tdef :members members)
                        (seq dirs) (assoc :directives dirs))))

          :enum-type-extension
          (let [tname (:name ext-node)
                tk (keyword tname)
                tdef (assert-extended-type! acc tk :enum loc)
                new-vals (ast-enum-values->vec (:values ext-node) tname)
                existing-names (set (map :name (:values tdef)))
                _ (doseq [ev new-vals]
                    (when (contains? existing-names (:name ev))
                      (throw (ex-info (str "Duplicate enum value '" (name (:name ev))
                                           "' in extension of enum " tname)
                                      {:grafir/error :duplicate-enum-value
                                       :type tk
                                       :value (:name ev)
                                       :loc loc}))))
                vals (into (vec (:values tdef)) new-vals)
                dirs (append-directives (:directives tdef) (ast-directives->edn (:directives ext-node)))]
            (assoc-in acc [:types tk]
                      (cond-> (assoc tdef :values vals)
                        (seq dirs) (assoc :directives dirs))))

          :input-object-type-extension
          (let [tname (:name ext-node)
                tk (keyword tname)
                tdef (assert-extended-type! acc tk :input-object loc)
                dirs (append-directives (:directives tdef) (ast-directives->edn (:directives ext-node)))
                one-of? (boolean (or (:one-of? tdef) (find-directive dirs :oneOf)))
                new-fields (ast-input-values->map (:fields ext-node) (str "extend input " tname))
                fields (merge-unique-fields (:fields tdef) new-fields tk loc)]
            (assoc-in acc [:types tk]
                      (cond-> (assoc tdef :fields fields)
                        one-of? (assoc :one-of? true)
                        (seq dirs) (assoc :directives dirs)))))))
    state
    (:extensions state)))


;; ---------------------------------------------------------------------------
;; Bindings Merge
;; ---------------------------------------------------------------------------

(defn- assert-binding-type!
  [schema-def type-kw binding-key]
  (let [tdef (get-in schema-def [:types type-kw])]
    (when-not tdef
      (throw (ex-info (str "Unknown type " type-kw " in " binding-key " bindings")
                      {:grafir/error :unknown-binding-target
                       :binding binding-key
                       :type type-kw})))
    tdef))


(defn- assert-binding-field!
  [schema-def type-kw field-kw binding-key]
  (let [tdef (assert-binding-type! schema-def type-kw binding-key)]
    (when-not (contains? (:fields tdef) field-kw)
      (throw (ex-info (str "Unknown field " (name type-kw) "." (name field-kw)
                           " in " binding-key " bindings")
                      {:grafir/error :unknown-binding-target
                       :binding binding-key
                       :type type-kw
                       :field field-kw})))
    tdef))


(defn- merge-field-bindings
  [schema-def binding-map binding-key update-fn]
  (reduce-kv
    (fn [sd raw-tk field-map]
      (let [tk (keyword raw-tk)]
        (when-not (map? field-map)
          (throw (ex-info (str "Expected field map for type " tk " in " binding-key " bindings")
                          {:grafir/error :invalid-binding
                           :binding binding-key
                           :type tk})))
        (reduce-kv
          (fn [sd' raw-fk val]
            (let [fk (keyword raw-fk)]
              (assert-binding-field! sd' tk fk binding-key)
              (update-in sd' [:types tk :fields fk] update-fn val)))
          sd
          field-map)))
    schema-def
    binding-map))


(defn- merge-auth-spec
  [fdef auth-spec]
  (if (map? auth-spec)
    (merge fdef auth-spec)
    (assoc fdef :auth auth-spec)))


(defn- merge-requires
  [fdef reqs]
  (let [existing (vec (:requires fdef))
        extra (mapv keyword reqs)]
    (assoc fdef :requires (vec (distinct (into existing extra))))))


(defn- apply-bindings
  [schema-def bindings]
  (when (and (some? bindings) (not (map? bindings)))
    (throw (ex-info "SDL bindings must be a map or nil"
                    {:grafir/error :invalid-bindings})))
  (let [b (or bindings {})
        ;; 1. Custom scalars
        sd (reduce-kv
             (fn [acc raw-sk sdef]
               (let [sk (keyword raw-sk)
                     existing (get-in acc [:scalars sk])]
                 (assoc-in acc [:scalars sk] (merge existing sdef))))
             schema-def
             (:scalars b))
        ;; 2. Field resolvers
        sd (merge-field-bindings sd (:resolvers b) :resolvers #(assoc %1 :resolve %2))
        ;; 3. Batch resolvers
        sd (merge-field-bindings sd (:batch-resolvers b) :batch-resolvers #(assoc %1 :batch-resolve %2))
        ;; 4. Abstract type :resolve-type
        sd (reduce-kv
             (fn [acc raw-tk f]
               (let [tk (keyword raw-tk)
                     tdef (assert-binding-type! acc tk :resolve-type)]
                 (when-not (contains? #{:interface :union} (:kind tdef))
                   (throw (ex-info (str ":resolve-type target " tk " must be an :interface or :union")
                                   {:grafir/error :invalid-binding
                                    :binding :resolve-type
                                    :type tk
                                    :kind (:kind tdef)})))
                 (assoc-in acc [:types tk :resolve-type] f)))
             sd
             (:resolve-type b))
        ;; 5. Field auth & on-deny
        sd (merge-field-bindings sd (:auth b) :auth merge-auth-spec)
        ;; 6. Field :requires
        sd (merge-field-bindings sd (:requires b) :requires merge-requires)
        ;; 7. Field :list-max
        sd (merge-field-bindings sd (:list-max b) :list-max #(assoc %1 :max %2))
        ;; 8. Adapter metadata (:types and :fields)
        adapter-meta (:adapter-meta b)
        sd (reduce-kv
             (fn [acc raw-tk meta-map]
               (let [tk (keyword raw-tk)]
                 (assert-binding-type! acc tk :adapter-meta)
                 (update-in acc [:types tk] merge meta-map)))
             sd
             (:types adapter-meta))
        sd (merge-field-bindings sd (:fields adapter-meta) :adapter-meta merge)]
    ;; 9. Top-level compiler options
    (cond-> sd
      (contains? b :adapters) (assoc :adapters (:adapters b))
      (contains? b :policies) (assoc :policies (:policies b))
      (contains? b :auth-mode) (assoc :auth-mode (:auth-mode b))
      (contains? b :default-list-max) (assoc :default-list-max (:default-list-max b))
      (contains? b :introspection?) (assoc :introspection? (:introspection? b))
      (contains? b :introspection-disabled-message) (assoc :introspection-disabled-message (:introspection-disabled-message b))
      (contains? b :enum-values) (assoc :enum-values (:enum-values b))
      (contains? b :introspection-auth) (assoc :introspection-auth (:introspection-auth b)))))


;; ---------------------------------------------------------------------------
;; Root Binding Validation & Metadata Preservation
;; ---------------------------------------------------------------------------

(defn- validate-root-bindings!
  [compiled]
  (doseq [root-type (keep identity [(:query-type compiled) (:mutation-type compiled)])
          :let [tdef (get-in compiled [:types root-type])]
          [field-kw fdef] (:fields tdef)]
    (when-not (or (ifn? (:resolve fdef))
                  (ifn? (:batch-resolve fdef))
                  (some? (:adapter fdef)))
      (throw (ex-info (str "Unbound root field " (name root-type) "." (name field-kw)
                           ": provide :resolve, :batch-resolve, or :adapter, or pass {:default-resolve? true}")
                      {:grafir/error :unbound-root-field
                       :type root-type
                       :field field-kw})))))


(defn- strip-absent-default
  [item]
  (if (and (false? (:has-default? item))
           (contains? item :default))
    (dissoc item :default)
    item))


(defn- strip-absent-defaults-map
  [m]
  (reduce-kv (fn [acc k v]
               (assoc acc k (strip-absent-default v)))
             m
             m))


(defn- normalize-compiled-defaults
  [compiled]
  (-> compiled
      (update :types
              (fn [types]
                (reduce-kv
                  (fn [acc tk tdef]
                    (assoc acc tk
                           (case (:kind tdef)
                             (:object :interface)
                             (update tdef :fields
                                     (fn [fields]
                                       (reduce-kv
                                         (fn [facc fk fdef]
                                           (assoc facc fk
                                                  (if (seq (:args fdef))
                                                    (update fdef :args strip-absent-defaults-map)
                                                    fdef)))
                                         fields
                                         fields)))

                             :input-object
                             (update tdef :fields strip-absent-defaults-map)

                             tdef)))
                  types
                  types)))
      (update :directives
              (fn [dirs]
                (reduce-kv
                  (fn [acc dk ddef]
                    (assoc acc dk
                           (if (seq (:args ddef))
                             (update ddef :args strip-absent-defaults-map)
                             ddef)))
                  dirs
                  dirs)))))


(defn- preserve-sdl-metadata
  [compiled schema-def]
  (let [custom-dirs (:directives schema-def)
        compiled' (-> compiled
                      normalize-compiled-defaults
                      (#(reduce-kv
                          (fn [acc dk ddef]
                            (if (seq (:directives ddef))
                              (assoc-in acc [:directives dk :directives] (:directives ddef))
                              acc))
                          %
                          custom-dirs)))]
    (cond-> compiled'
      (seq (:schema-directives schema-def))
      (assoc :schema-directives (:schema-directives schema-def)))))


;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn- default-resolve-mutations
  "Binds every root Mutation field without a :resolve function to a resolver
   that returns nil, the explicit default resolution of :default-resolve?."
  [schema-def]
  (let [mutation-type (or (:mutation-type schema-def) :Mutation)]
    (if (map? (get-in schema-def [:types mutation-type :fields]))
      (update-in schema-def [:types mutation-type :fields]
                 (fn [fields]
                   ;; Updating in place keeps the declared field order.
                   (reduce-kv (fn [acc fk fdef]
                                (if (fn? (:resolve fdef))
                                  acc
                                  (assoc-in acc [fk :resolve] (constantly nil))))
                              fields
                              fields)))
      schema-def)))


(defn sdl->schema-def
  "Parses GraphQL September 2026 SDL text (including type system extensions)
   and merges optional Clojure `bindings` into an EDN schema definition map
   ready for `grafir.schema.core/compile-schema`."
  ([sdl-source]
   (sdl->schema-def sdl-source nil))
  ([sdl-source bindings]
   (when-not (string? sdl-source)
     (throw (ex-info "SDL source must be a string"
                     {:grafir/error :invalid-sdl-source})))
   (let [ast (parser/parse-type-system sdl-source)
         state (-> (:definitions ast)
                   collect-definitions
                   apply-extensions)
         smeta (:schema-meta state)
         base-def (cond-> {:types (:types state)}
                    (seq (:scalars state)) (assoc :scalars (:scalars state))
                    (seq (:directives state)) (assoc :directives (:directives state))
                    (some? (:description smeta)) (assoc :description (:description smeta))
                    (some? (:query-type smeta)) (assoc :query-type (:query-type smeta))
                    (some? (:mutation-type smeta)) (assoc :mutation-type (:mutation-type smeta))
                    (seq (:schema-directives smeta)) (assoc :schema-directives (:schema-directives smeta)))]
     (cond-> (apply-bindings base-def bindings)
       (true? (:default-resolve? bindings)) default-resolve-mutations))))


(defn compile-sdl
  "Parses GraphQL SDL text, merges optional Clojure `bindings`, and compiles
   the schema via `grafir.schema.core/compile-schema`.

   Rejects unbound executable fields on Query/Mutation root types unless each
   root field has a `:resolve`, `:batch-resolve`, or `:adapter` binding, or
   `{:default-resolve? true}` is supplied in `bindings`. A root Mutation field
   always needs a `:resolve` function; `:default-resolve? true` binds the
   missing ones to a resolver that returns nil."
  ([sdl-source]
   (compile-sdl sdl-source nil))
  ([sdl-source bindings]
   (let [schema-def (sdl->schema-def sdl-source bindings)
         compiled (-> (schema-core/compile-schema schema-def)
                      (preserve-sdl-metadata schema-def))]
     (when-not (true? (:default-resolve? bindings))
       (validate-root-bindings! compiled))
     compiled)))
