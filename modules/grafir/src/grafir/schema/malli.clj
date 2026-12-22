(ns grafir.schema.malli
  "Malli schema overlay for GraphQL object types.

   Objects declare :malli/ref and control field visibility via :expose (allowlist,
   implicitly including Malli keys configured in :fields), :exclude (denylist),
   Malli field metadata {:grafir/exclude true}, or omitting both to expose all
   non-excluded Malli keys. Standard Malli types map deterministically, custom
   :type-mappers are supported, and unmapped or unmappable exposed constructs
   fail at compile time."
  (:require
    [clojure.string :as str]
    [malli.core :as m]
    [malli.error :as me]
    [malli.registry :as mr]))


(def ^:private graphql-name-re #"^[_A-Za-z][_0-9A-Za-z]*$")
(def ^:private reserved-enum-names #{"true" "false" "null"})


(defn- valid-enum-value-name?
  [v]
  (let [s (cond
            (keyword? v) (name v)
            (string? v) v
            :else nil)]
    (and (string? s)
         (boolean (re-matches graphql-name-re s))
         (not (contains? reserved-enum-names s)))))


(defn- pascal-case
  [s]
  (->> (str/split (name s) #"[-_]+")
       (remove str/blank?)
       (map (fn [part]
              (str (str/upper-case (subs part 0 1))
                   (subs part 1))))
       (apply str)))


(defn- int32?
  [x]
  (and (int? x)
       (<= Integer/MIN_VALUE x Integer/MAX_VALUE)))


(def ^:private builtin-gql-malli-schemas
  {:gql/int32 (m/-simple-schema {:type :gql/int32
                                 :pred int32?})
   :gql/id (m/-simple-schema {:type :gql/id
                              :pred #(or (string? %) (int? %))})})


(defn- build-registry
  [user-registry type-mappers]
  (let [defaults (m/default-schemas)
        custom-mapper-schemas
        (into {}
              (keep (fn [[k _]]
                      (when (and (keyword? k)
                                 (not (contains? defaults k))
                                 (not (contains? builtin-gql-malli-schemas k)))
                        [k (m/-simple-schema {:type k :pred any?})])))
              type-mappers)
        base-reg (mr/composite-registry
                   defaults
                   builtin-gql-malli-schemas
                   custom-mapper-schemas)]
    (cond
      (nil? user-registry)
      base-reg

      (mr/registry? user-registry)
      (mr/composite-registry base-reg user-registry)

      (map? user-registry)
      (mr/composite-registry base-reg (mr/simple-registry user-registry))

      :else
      (throw (ex-info "Invalid :malli/registry: expected a map or Malli Registry"
                      {:grafir/error :invalid-malli-registry
                       :registry user-registry})))))


(defn- lookup-ref-schema
  [registry user-registry ref-key]
  (let [raw (cond
              (and (map? user-registry) (contains? user-registry ref-key))
              (get user-registry ref-key)

              :else
              (mr/schema registry ref-key))]
    (when-not raw
      (throw (ex-info (str "Malli schema reference not found: " ref-key)
                      {:grafir/error :malli-ref-not-found
                       :ref ref-key})))
    (m/schema raw {:registry registry})))


(defn- apply-custom-mapper
  [mapper schema opts]
  (if (fn? mapper)
    (mapper schema opts)
    mapper))


(defn- unwrap-non-null
  [gql-type]
  (if (and (vector? gql-type) (= :non-null (first gql-type)))
    (second gql-type)
    gql-type))


(defn- non-null-type?
  [gql-type]
  (and (vector? gql-type) (= :non-null (first gql-type))))


(defn- wrap-non-null
  [gql-type]
  (if (and (vector? gql-type) (= :non-null (first gql-type)))
    gql-type
    [:non-null gql-type]))


(defn- map-malli-schema
  "Maps a Malli schema to {:type gql-type :generated-types {...}}.
   When nullable? is true, does not wrap the result in [:non-null ...]."
  [schema {:keys [type-mappers ref->gql-type type-name field-name nullable?] :as opts}]
  (let [raw-t (m/type schema)
        schema-form (m/form schema)
        t (if (and (= :malli.core/schema raw-t) (keyword? schema-form))
            schema-form
            raw-t)
        props (m/properties schema)
        mapper (get type-mappers t)]
    (cond
      ;; 1. Explicit custom type mapper on this Malli type
      (some? mapper)
      (let [mapped (apply-custom-mapper mapper schema opts)]
        {:type (if nullable? (unwrap-non-null mapped) (wrap-non-null mapped))
         :generated-types {}})

      ;; 2. [:maybe T] -> nullable T
      (= :maybe t)
      (let [child (first (m/children schema))]
        (map-malli-schema child (assoc opts :nullable? true)))

      ;; 3. Built-in deterministic scalar mappings
      (or (= :string t) (= :re t))
      {:type (if nullable? :String [:non-null :String])
       :generated-types {}}

      (= :boolean t)
      {:type (if nullable? :Boolean [:non-null :Boolean])
       :generated-types {}}

      (= :double t)
      {:type (if nullable? :Float [:non-null :Float])
       :generated-types {}}

      (= :gql/int32 t)
      {:type (if nullable? :Int [:non-null :Int])
       :generated-types {}}

      (= :gql/id t)
      {:type (if nullable? :ID [:non-null :ID])
       :generated-types {}}

      ;; 3b. Direct registry ref to another GraphQL object type or alias schema
      (= :malli.core/schema raw-t)
      (if-let [target-type (get ref->gql-type schema-form)]
        {:type (if nullable? target-type [:non-null target-type])
         :generated-types {}}
        (let [derefed (m/deref schema)]
          (if (and derefed (not= derefed schema))
            (map-malli-schema derefed opts)
            (throw (ex-info (str "Unmappable Malli type " (pr-str t)
                                 " on " type-name "." field-name
                                 " (register a custom :type-mappers entry or use a supported GraphQL type)")
                            {:grafir/error :unmappable-malli-type
                             :type type-name
                             :field field-name
                             :malli-type t
                             :schema-form schema-form})))))

      ;; 4. [:vector T] / [:sequential T] -> [:list mapped-T]
      (or (= :vector t) (= :sequential t))
      (let [elem-schema (first (m/children schema))
            elem-res (map-malli-schema elem-schema (assoc opts :nullable? false))
            list-type [:list (:type elem-res)]]
        {:type (if nullable? list-type [:non-null list-type])
         :generated-types (:generated-types elem-res)})

      ;; 5. [:enum ...] -> GraphQL enum type
      (= :enum t)
      (let [vals* (m/children schema)]
        (when (empty? vals*)
          (throw (ex-info (str "Malli :enum must have at least one value on " type-name "." field-name)
                          {:grafir/error :invalid-malli-enum
                           :type type-name
                           :field field-name})))
        (doseq [v vals*]
          (when-not (valid-enum-value-name? v)
            (throw (ex-info (str "Invalid GraphQL enum value in Malli :enum: " (pr-str v))
                            {:grafir/error :invalid-malli-enum
                             :type type-name
                             :field field-name
                             :value v}))))
        (let [enum-name (or (:gql/enum-name props)
                            (keyword (str (name type-name) (pascal-case field-name))))
              enum-vals (mapv (fn [v]
                                (if (keyword? v) v (keyword v)))
                              vals*)]
          {:type (if nullable? enum-name [:non-null enum-name])
           :generated-types {enum-name {:kind :enum
                                        :values enum-vals}}}))

      ;; 6. [:ref K] -> custom mapper, built-in gql type, or named GraphQL type
      (= :ref t)
      (let [ref-key (first (m/children schema))
            ref-mapper (get type-mappers ref-key)]
        (cond
          (some? ref-mapper)
          (let [mapped (apply-custom-mapper ref-mapper schema opts)]
            {:type (if nullable? (unwrap-non-null mapped) (wrap-non-null mapped))
             :generated-types {}})

          (= :gql/int32 ref-key)
          {:type (if nullable? :Int [:non-null :Int])
           :generated-types {}}

          (= :gql/id ref-key)
          {:type (if nullable? :ID [:non-null :ID])
           :generated-types {}}

          :else
          (let [target-type (or (get ref->gql-type ref-key)
                                ref-key)]
            {:type (if nullable? target-type [:non-null target-type])
             :generated-types {}})))

      ;; 7. [:and Base & preds] -> unwrap Base
      (= :and t)
      (let [base (first (m/children schema))]
        (when-not base
          (throw (ex-info (str "Empty Malli :and schema on " type-name "." field-name)
                          {:grafir/error :unmappable-malli-type
                           :type type-name
                           :field field-name
                           :malli-type t})))
        (map-malli-schema base opts))

      ;; 8. Reject everything else (:map-of, :multi, :fn, unmapped :int, etc.)
      :else
      (throw (ex-info (str "Unmappable Malli type " (pr-str t)
                           " on " type-name "." field-name
                           " (register a custom :type-mappers entry or use a supported GraphQL type)")
                      {:grafir/error :unmappable-malli-type
                       :type type-name
                       :field field-name
                       :malli-type t
                       :schema-form (m/form schema)})))))


(defn- safe-deref
  [schema]
  (try
    (let [derefed (m/deref schema)]
      (when (and derefed (not= derefed schema))
        derefed))
    (catch Exception _
      nil)))


(defn- schema-excluded-by-meta?
  ([schema]
   (schema-excluded-by-meta? schema #{}))
  ([schema visited]
   (when (some? schema)
     (or (true? (:grafir/exclude (m/properties schema)))
         (case (m/type schema)
           (:maybe :and)
           (recur (first (m/children schema)) visited)

           :ref
           (let [ref-key (first (m/children schema))
                 visit-key [:ref ref-key]]
             (when-not (contains? visited visit-key)
               (when-let [derefed (safe-deref schema)]
                 (recur derefed (conj visited visit-key)))))

           :malli.core/schema
           (let [visit-key [:schema (m/form schema)]]
             (when-not (contains? visited visit-key)
               (when-let [derefed (safe-deref schema)]
                 (recur derefed (conj visited visit-key)))))

           false)))))


(defn- entry-excluded-by-meta?
  [{:keys [props schema]}]
  (boolean
    (or (true? (:grafir/exclude props))
        (schema-excluded-by-meta? schema))))


(defn- select-exposed-entries
  "Validates :expose / :exclude on a Malli-backed type definition and returns
   {:ref-key :resolved-schema :entries :exposed-keys :explicit-fields}, where
   exposed-keys is the ordered, deduplicated vector of Malli keys to expose."
  [type-name type-def {:keys [malli-registry type-mappers]} kind-label]
  (let [ref-key (:malli/ref type-def)
        has-expose? (contains? type-def :expose)
        has-exclude? (contains? type-def :exclude)
        expose (:expose type-def)
        exclude (:exclude type-def)]
    (when (and has-expose? has-exclude?)
      (throw (ex-info (str "Malli " kind-label " " type-name
                           " cannot specify both :expose and :exclude")
                      {:grafir/error :conflicting-malli-expose-exclude
                       :type type-name
                       :expose expose
                       :exclude exclude})))
    (when (and has-expose?
               (not (and (vector? expose) (seq expose) (every? keyword? expose))))
      (throw (ex-info (str "Malli " kind-label " " type-name
                           " :expose must be a non-empty vector of field keywords")
                      {:grafir/error :invalid-malli-expose
                       :type type-name
                       :expose expose})))
    (when (and has-exclude?
               (not (and (vector? exclude) (every? keyword? exclude))))
      (throw (ex-info (str "Malli " kind-label " " type-name
                           " :exclude must be a vector of field keywords")
                      {:grafir/error :invalid-malli-exclude
                       :type type-name
                       :exclude exclude})))
    (let [registry (build-registry malli-registry type-mappers)
          raw-schema (lookup-ref-schema registry malli-registry ref-key)
          resolved-schema (if (= :ref (m/type raw-schema))
                            (m/deref-all raw-schema)
                            raw-schema)]
      (when-not (= :map (m/type resolved-schema))
        (throw (ex-info (str "Malli schema " ref-key " referenced by " type-name " must be a :map")
                        {:grafir/error :malli-not-a-map
                         :type type-name
                         :ref ref-key
                         :malli-type (m/type resolved-schema)})))
      (let [children (m/children resolved-schema)
            entry-order (mapv first children)
            entries (into {}
                          (map (fn [[k props child-schema]]
                                 [k {:props props :schema child-schema}]))
                          children)
            meta-excluded-set (into #{}
                                    (keep (fn [[k entry]]
                                            (when (entry-excluded-by-meta? entry) k)))
                                    entries)
            exclude-set (if has-exclude? (set exclude) #{})
            all-excluded-set (into meta-excluded-set exclude-set)
            explicit-fields (:fields type-def {})]
        ;; Validate keys listed in :expose exist and are not excluded via Malli metadata
        (when has-expose?
          (doseq [field-kw expose]
            (when-not (contains? entries field-kw)
              (throw (ex-info (str "Exposed field " field-kw
                                   " not found in Malli schema " ref-key
                                   " for type " type-name)
                              {:grafir/error :malli-field-not-found
                               :type type-name
                               :field field-kw
                               :ref ref-key})))
            (when (contains? meta-excluded-set field-kw)
              (throw (ex-info (str "Cannot expose Malli field " field-kw
                                   " on " type-name
                                   " because it is marked {:grafir/exclude true}")
                              {:grafir/error :malli-excluded-field
                               :type type-name
                               :field field-kw
                               :ref ref-key})))))
        ;; Validate keys listed in :exclude exist in the Malli schema
        (when has-exclude?
          (doseq [field-kw exclude]
            (when-not (contains? entries field-kw)
              (throw (ex-info (str "Excluded field " field-kw
                                   " not found in Malli schema " ref-key
                                   " for type " type-name)
                              {:grafir/error :malli-field-not-found
                               :type type-name
                               :field field-kw
                               :ref ref-key})))))
        ;; Reject configuring excluded Malli fields in :fields
        (doseq [k (keys explicit-fields)]
          (when (contains? all-excluded-set k)
            (throw (ex-info (str "Cannot configure excluded Malli field " k
                                 " on " type-name)
                            {:grafir/error :malli-excluded-field
                             :type type-name
                             :field k
                             :ref ref-key}))))
        {:ref-key ref-key
         :registry registry
         :resolved-schema resolved-schema
         :entries entries
         :explicit-fields explicit-fields
         :exposed-keys (if has-expose?
                         (let [base-set (set expose)
                               extra-malli-keys (filterv (fn [k]
                                                           (and (contains? explicit-fields k)
                                                                (not (contains? base-set k))))
                                                         entry-order)]
                           (into (vec (distinct expose)) extra-malli-keys))
                         (filterv #(not (contains? all-excluded-set %)) entry-order))}))))


(defn- merge-generated-types
  [existing-map new-map]
  (reduce-kv
    (fn [acc k new-def]
      (if-let [prev (get acc k)]
        (if (= prev new-def)
          acc
          (throw (ex-info (str "Malli-generated enum " k " collides with an incompatible generated definition")
                          {:grafir/error :malli-type-collision
                           :type k
                           :existing prev
                           :generated new-def})))
        (assoc acc k new-def)))
    existing-map
    new-map))


(defn- map-exposed-fields
  [type-name entries exposed-keys {:keys [type-mappers ref->gql-type]}]
  (reduce
    (fn [acc field-kw]
      (let [entry (get entries field-kw)
            optional? (boolean (:optional (:props entry)))
            {:keys [type generated-types]}
            (map-malli-schema (:schema entry)
                              {:type-mappers type-mappers
                               :ref->gql-type ref->gql-type
                               :type-name type-name
                               :field-name field-kw
                               :nullable? optional?})]
        (-> acc
            (assoc-in [:mapped-fields field-kw] {:type type})
            (update :generated-types merge-generated-types generated-types))))
    {:mapped-fields {}
     :generated-types {}}
    exposed-keys))


(defn expand-object
  "Expands a GraphQL object type definition carrying :malli/ref.
   Supports :expose (allowlist; Malli fields present in :fields are exposed
   without repeating them in :expose), :exclude (denylist), Malli entry or
   schema property {:grafir/exclude true}, or omitting both :expose and :exclude
   to expose all non-excluded Malli map keys.
   Returns {:type-def <expanded-type-def> :generated-types {<enum-kw> <enum-def>}}."
  [type-name type-def opts]
  (let [{:keys [ref-key entries explicit-fields exposed-keys]}
        (select-exposed-entries type-name type-def opts "object")
        {:keys [mapped-fields generated-types]}
        (map-exposed-fields type-name entries exposed-keys opts)
        mapped-fields (into {}
                            (map (fn [[k f]] [k (merge f (get explicit-fields k))]))
                            mapped-fields)
        ;; Keep explicit GraphQL-only/computed fields that are not in the Malli map
        extra-fields (into {}
                           (remove (fn [[k _]] (contains? entries k)))
                           explicit-fields)
        final-fields (merge mapped-fields extra-fields)]
    (when (empty? final-fields)
      (throw (ex-info (str "Malli object " type-name
                           " has no exposed fields after applying exclusions")
                      {:grafir/error :empty-malli-object
                       :type type-name
                       :ref ref-key})))
    {:type-def (-> type-def
                   (assoc :kind :object
                          :fields final-fields)
                   (dissoc :malli/ref :expose :exclude))
     :generated-types generated-types}))


;; ---------------------------------------------------------------------------
;; Input Objects and Domain Validation
;; ---------------------------------------------------------------------------

(def ^:private validatable-leaf-types
  "Malli leaf schema types whose valid values have the same representation as
   coerced GraphQL input values, so Malli can validate them after coercion."
  #{:string :boolean :double :float :int :gql/int32 :gql/id :re
    'string? 'boolean? 'double? 'int? 'integer? 'pos-int? 'neg-int? 'nat-int?})


(defn- validatable-schema?
  "Returns true when schema (after unwrapping :maybe, :and, :vector,
   :sequential, and non-input registry references) bottoms out in a leaf type
   with the coerced GraphQL representation. Enums, nested input objects, and
   custom-mapped types (such as :uuid or :inst) are validated by GraphQL
   coercion and their own input type instead."
  [schema input-refs]
  (loop [schema schema
         depth 0]
    (when (and schema (< depth 32))
      (let [t (m/type schema)]
        (case t
          (:maybe :and :vector :sequential)
          (recur (first (m/children schema)) (inc depth))

          :ref
          (let [k (first (m/children schema))]
            (when-not (contains? input-refs k)
              (recur (safe-deref schema) (inc depth))))

          :malli.core/schema
          (let [form (m/form schema)]
            (if (keyword? form)
              (cond
                (contains? input-refs form) false
                (contains? validatable-leaf-types form) true
                :else (recur (safe-deref schema) (inc depth)))
              (recur (safe-deref schema) (inc depth))))

          (contains? validatable-leaf-types t))))))


(defn- humanize-problems
  [explanation]
  (mapv (fn [err]
          {:path (mapv (fn [seg] (if (keyword? seg) (name seg) seg)) (:in err))
           :message (str (:message err))})
        (:errors (me/with-error-messages explanation))))


(defn explainer
  "Compiles a Malli schema into a function (fn [value]) returning nil when
   value is valid, or a vector of {:path [...] :message str} problems with
   humanized messages."
  ([schema]
   (let [explain (m/explainer schema)]
     (fn [value]
       (when-let [explanation (explain value)]
         (humanize-problems explanation)))))
  ([schema-form {:keys [malli-registry type-mappers]}]
   (explainer (m/schema schema-form {:registry (build-registry malli-registry type-mappers)}))))


(defn expand-input-object
  "Expands a GraphQL input object type definition carrying :malli/ref.
   Exposure follows the same rules as expand-object (:expose, :exclude,
   {:grafir/exclude true}, or every non-excluded key). Optional Malli keys
   become nullable input fields, registry references to other Malli-backed
   input types become nested input objects, and :one-of? true declares
   @oneOf.

   The expanded definition carries :malli/explain, a function validating the
   coerced input map against the Malli schema restricted to the exposed keys
   (fields whose values GraphQL coercion already constrains, such as enums,
   nested input objects, and custom-mapped types, are not re-validated here).
   Returns {:type-def <expanded-type-def> :generated-types {<enum-kw> <enum-def>}}."
  [type-name type-def {:keys [input-ref->gql-type] :as opts}]
  (let [{:keys [ref-key entries explicit-fields exposed-keys]}
        (select-exposed-entries type-name type-def opts "input object")
        input-refs (set (keys input-ref->gql-type))
        {:keys [mapped-fields generated-types]}
        (map-exposed-fields type-name entries exposed-keys
                            (assoc opts :ref->gql-type input-ref->gql-type))
        one-of? (true? (:one-of? type-def))
        mapped-fields (into {}
                            (map (fn [[k f]]
                                   (let [f (if one-of?
                                             (update f :type unwrap-non-null)
                                             f)]
                                     [k (merge f (get explicit-fields k))])))
                            mapped-fields)
        extra-fields (into {}
                           (remove (fn [[k _]] (contains? entries k)))
                           explicit-fields)
        final-fields (merge mapped-fields extra-fields)
        validated-keys (filterv #(validatable-schema? (:schema (get entries %)) input-refs)
                                exposed-keys)
        ;; Every key whose final GraphQL field is nullable may be omitted or
        ;; null after coercion (optional Malli keys, [:maybe T] values, @oneOf
        ;; members, and nullable :fields overrides), so it is optional here.
        optional-keys (into #{}
                            (remove #(non-null-type? (get-in final-fields [% :type])))
                            exposed-keys)
        validation-schema (m/schema
                            (into [:map]
                                  (map (fn [k]
                                         (let [{:keys [props schema]} (get entries k)
                                               props (cond-> (or props {})
                                                       (contains? optional-keys k) (assoc :optional true))]
                                           (if (seq props)
                                             [k props schema]
                                             [k schema]))))
                                  validated-keys))
        explain-fn (explainer validation-schema)
        validated-set (set validated-keys)]
    (when (empty? final-fields)
      (throw (ex-info (str "Malli input object " type-name
                           " has no exposed fields after applying exclusions")
                      {:grafir/error :empty-malli-object
                       :type type-name
                       :ref ref-key})))
    {:type-def (-> type-def
                   (assoc :kind :input-object
                          :fields final-fields
                          :malli/explain
                          (fn [value]
                            ;; An explicit null on a nullable field means the key
                            ;; is absent for domain validation; keys not covered
                            ;; by the restricted schema are left out.
                            (explain-fn
                              (into {}
                                    (filter (fn [[k v]]
                                              (and (contains? validated-set k)
                                                   (not (and (nil? v) (contains? optional-keys k))))))
                                    value))))
                   (dissoc :expose :exclude))
     :generated-types generated-types}))
