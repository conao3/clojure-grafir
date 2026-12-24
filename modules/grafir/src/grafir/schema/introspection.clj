(ns grafir.schema.introspection
  "GraphQL introspection meta-type definitions and data builders for __schema,
   __type, and __typename, supporting GraphQL September 2025/2026 (including
   isOneOf on __Type) and production introspection authorization controls."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [grafir.auth :as auth]
    [grafir.error :as error]))


(def ^:private kind->gql-string
  {:scalar "SCALAR"
   :object "OBJECT"
   :interface "INTERFACE"
   :union "UNION"
   :enum "ENUM"
   :input-object "INPUT_OBJECT"
   :list "LIST"
   :non-null "NON_NULL"})


(def ^:private include-deprecated-arg
  {:includeDeprecated {:name :includeDeprecated
                       :type [:non-null :Boolean]
                       :description nil
                       :has-default? true
                       :default false
                       :deprecated? false
                       :deprecation-reason nil}})


(declare build-type-fields
         build-type-interfaces
         build-type-possible-types
         build-type-enum-values
         build-type-input-fields
         build-args)


(defn- resolve-named-tdef
  [parent-val]
  (when-let [tname (:name parent-val)]
    (when-let [types-map (:grafir/types-map (meta parent-val))]
      (get types-map (keyword tname)))))


(defn- intro-field
  ([nm type-expr]
   (intro-field nm type-expr {} nil))
  ([nm type-expr args]
   (intro-field nm type-expr args nil))
  ([nm type-expr args resolve-fn]
   (cond-> {:name nm
            :type type-expr
            :args args
            :description nil
            :deprecated? false
            :deprecation-reason nil}
     (some? resolve-fn) (assoc :resolve resolve-fn))))


(defn- intro-enum-vals
  [kws]
  (mapv (fn [k]
          {:name k
           :description nil
           :deprecated? false
           :deprecation-reason nil})
        kws))


(def introspection-types
  "Standard GraphQL introspection meta-types (__Schema, __Type, __Field,
   __InputValue, __EnumValue, __Directive, __TypeKind, __DirectiveLocation)."
  {:__Schema
   {:name :__Schema
    :kind :object
    :built-in? true
    :description "A GraphQL Schema defines the capabilities of a GraphQL server."
    :interfaces []
    :fields {:description (intro-field :description :String)
             :types (intro-field :types [:non-null [:list [:non-null :__Type]]])
             :queryType (intro-field :queryType [:non-null :__Type])
             :mutationType (intro-field :mutationType :__Type)
             :subscriptionType (intro-field :subscriptionType :__Type)
             :directives (intro-field :directives [:non-null [:list [:non-null :__Directive]]])}}

   :__Type
   {:name :__Type
    :kind :object
    :built-in? true
    :description "The fundamental unit of any GraphQL Schema is the type."
    :interfaces []
    :fields {:kind (intro-field :kind [:non-null :__TypeKind])
             :name (intro-field :name :String)
             :description (intro-field :description :String {}
                                       (fn [_ _ parent-val]
                                         (if-let [tdef (resolve-named-tdef parent-val)]
                                           (:description tdef)
                                           (:description parent-val))))
             :specifiedByURL (intro-field :specifiedByURL :String {}
                                          (fn [_ _ parent-val]
                                            (if-let [tdef (resolve-named-tdef parent-val)]
                                              (when (= :scalar (:kind tdef))
                                                (:specified-by-url tdef))
                                              (:specifiedByURL parent-val))))
             :isOneOf (intro-field :isOneOf :Boolean {}
                                   (fn [_ _ parent-val]
                                     (if-let [tdef (resolve-named-tdef parent-val)]
                                       (when (= :input-object (:kind tdef))
                                         (boolean (:one-of? tdef)))
                                       (:isOneOf parent-val))))
             :fields (intro-field :fields [:list [:non-null :__Field]] include-deprecated-arg
                                  (fn [_ args parent-val]
                                    (if-let [tdef (resolve-named-tdef parent-val)]
                                      (build-type-fields
                                        (:grafir/types-map (meta parent-val))
                                        tdef
                                        {:include-deprecated? (boolean (:includeDeprecated args))})
                                      (:fields parent-val))))
             :interfaces (intro-field :interfaces [:list [:non-null :__Type]] {}
                                      (fn [_ _ parent-val]
                                        (if-let [tdef (resolve-named-tdef parent-val)]
                                          (build-type-interfaces
                                            (:grafir/types-map (meta parent-val))
                                            tdef)
                                          (:interfaces parent-val))))
             :possibleTypes (intro-field :possibleTypes [:list [:non-null :__Type]] {}
                                         (fn [_ _ parent-val]
                                           (if-let [tdef (resolve-named-tdef parent-val)]
                                             (build-type-possible-types
                                               (:grafir/types-map (meta parent-val))
                                               (keyword (:name parent-val))
                                               tdef)
                                             (:possibleTypes parent-val))))
             :enumValues (intro-field :enumValues [:list [:non-null :__EnumValue]] include-deprecated-arg
                                      (fn [_ args parent-val]
                                        (if-let [tdef (resolve-named-tdef parent-val)]
                                          (build-type-enum-values
                                            tdef
                                            {:include-deprecated? (boolean (:includeDeprecated args))})
                                          (:enumValues parent-val))))
             :inputFields (intro-field :inputFields [:list [:non-null :__InputValue]] include-deprecated-arg
                                       (fn [_ args parent-val]
                                         (if-let [tdef (resolve-named-tdef parent-val)]
                                           (build-type-input-fields
                                             (:grafir/types-map (meta parent-val))
                                             tdef
                                             {:include-deprecated? (boolean (:includeDeprecated args))})
                                           (:inputFields parent-val))))
             :ofType (intro-field :ofType :__Type)}}

   :__Field
   {:name :__Field
    :kind :object
    :built-in? true
    :description "Object and Interface types are described by a list of Fields."
    :interfaces []
    :fields {:name (intro-field :name [:non-null :String])
             :description (intro-field :description :String)
             :args (intro-field :args [:non-null [:list [:non-null :__InputValue]]] include-deprecated-arg
                                (fn [_ args parent-val]
                                  (if-let [fdef (:grafir/field-def (meta parent-val))]
                                    (build-args
                                      (:grafir/types-map (meta parent-val))
                                      (:args fdef)
                                      {:include-deprecated? (boolean (:includeDeprecated args))})
                                    (:args parent-val))))
             :type (intro-field :type [:non-null :__Type])
             :isDeprecated (intro-field :isDeprecated [:non-null :Boolean])
             :deprecationReason (intro-field :deprecationReason :String)}}

   :__InputValue
   {:name :__InputValue
    :kind :object
    :built-in? true
    :description "Arguments provided to Fields or Directives and the input fields of an InputObject."
    :interfaces []
    :fields {:name (intro-field :name [:non-null :String])
             :description (intro-field :description :String)
             :type (intro-field :type [:non-null :__Type])
             :defaultValue (intro-field :defaultValue :String)
             :isDeprecated (intro-field :isDeprecated [:non-null :Boolean])
             :deprecationReason (intro-field :deprecationReason :String)}}

   :__EnumValue
   {:name :__EnumValue
    :kind :object
    :built-in? true
    :description "One possible value for a given Enum."
    :interfaces []
    :fields {:name (intro-field :name [:non-null :String])
             :description (intro-field :description :String)
             :isDeprecated (intro-field :isDeprecated [:non-null :Boolean])
             :deprecationReason (intro-field :deprecationReason :String)}}

   :__Directive
   {:name :__Directive
    :kind :object
    :built-in? true
    :description "A Directive provides a way to describe alternate runtime execution and type validation behavior."
    :interfaces []
    :fields {:name (intro-field :name [:non-null :String])
             :description (intro-field :description :String)
             :isRepeatable (intro-field :isRepeatable [:non-null :Boolean])
             :locations (intro-field :locations [:non-null [:list [:non-null :__DirectiveLocation]]])
             :args (intro-field :args [:non-null [:list [:non-null :__InputValue]]] include-deprecated-arg
                                (fn [_ args parent-val]
                                  (if-let [ddef (:grafir/dir-def (meta parent-val))]
                                    (build-args
                                      (:grafir/types-map (meta parent-val))
                                      (:args ddef)
                                      {:include-deprecated? (boolean (:includeDeprecated args))})
                                    (:args parent-val))))}}

   :__TypeKind
   {:name :__TypeKind
    :kind :enum
    :built-in? true
    :description "An enum describing what kind of type a given __Type is."
    :values (intro-enum-vals [:SCALAR :OBJECT :INTERFACE :UNION :ENUM :INPUT_OBJECT :LIST :NON_NULL])}

   :__DirectiveLocation
   {:name :__DirectiveLocation
    :kind :enum
    :built-in? true
    :description "A Directive can be adjacent to many parts of the GraphQL language."
    :values (intro-enum-vals [:QUERY
                              :MUTATION
                              :SUBSCRIPTION
                              :FIELD
                              :FRAGMENT_DEFINITION
                              :FRAGMENT_SPREAD
                              :INLINE_FRAGMENT
                              :VARIABLE_DEFINITION
                              :SCHEMA
                              :SCALAR
                              :OBJECT
                              :FIELD_DEFINITION
                              :ARGUMENT_DEFINITION
                              :INTERFACE
                              :UNION
                              :ENUM
                              :ENUM_VALUE
                              :INPUT_OBJECT
                              :INPUT_FIELD_DEFINITION])}})


(defn all-types
  "Returns all types in compiled-schema merged with standard introspection meta-types."
  [compiled-schema]
  (merge introspection-types (:types compiled-schema)))


(defn format-default-value
  "Formats a Clojure default value into its GraphQL literal string representation."
  [v]
  (cond
    (nil? v) "null"
    (boolean? v) (if v "true" "false")
    (number? v) (str v)
    (string? v) (json/write-str v)
    (keyword? v) (name v)
    (sequential? v) (str "[" (str/join ", " (map format-default-value v)) "]")
    (map? v) (str "{"
                  (str/join ", "
                            (map (fn [[k val*]]
                                   (str (name k) ": " (format-default-value val*)))
                                 (sort-by (comp name key) v)))
                  "}")
    :else (pr-str v)))


(defn build-type-ref
  "Builds a shallow __Type reference map for a type expression (handling LIST
   and NON_NULL wrappers without recursing into named type fields). Carries
   types-map metadata so nested __Type fields can resolve lazily during execution."
  [types-map type-expr]
  (cond
    (and (vector? type-expr) (= :non-null (first type-expr)))
    (with-meta
      {:kind "NON_NULL"
       :name nil
       :ofType (build-type-ref types-map (second type-expr))}
      {:grafir/types-map types-map})

    (and (vector? type-expr) (= :list (first type-expr)))
    (with-meta
      {:kind "LIST"
       :name nil
       :ofType (build-type-ref types-map (second type-expr))}
      {:grafir/types-map types-map})

    (keyword? type-expr)
    (when-let [tdef (get types-map type-expr)]
      (with-meta
        {:kind (get kind->gql-string (:kind tdef))
         :name (name type-expr)
         :ofType nil}
        {:grafir/types-map types-map}))

    :else nil))


(defn build-input-value
  "Builds an __InputValue map from a compiled arg or input-object field definition."
  [types-map iv-def]
  {:name (name (:name iv-def))
   :description (:description iv-def)
   :type (build-type-ref types-map (:type iv-def))
   :defaultValue (when (:has-default? iv-def)
                   (format-default-value (:default iv-def)))
   :isDeprecated (boolean (:deprecated? iv-def))
   :deprecationReason (when (:deprecated? iv-def)
                        (:deprecation-reason iv-def))})


(defn- build-args
  [types-map args-map {:keys [include-deprecated?] :or {include-deprecated? false}}]
  (->> (vals args-map)
       (filter #(or include-deprecated? (not (:deprecated? %))))
       (sort-by (comp name :name))
       (mapv #(build-input-value types-map %))))


(defn build-enum-value
  "Builds an __EnumValue map from a compiled enum value definition."
  [ev-def]
  {:name (name (:name ev-def))
   :description (:description ev-def)
   :isDeprecated (boolean (:deprecated? ev-def))
   :deprecationReason (when (:deprecated? ev-def)
                        (:deprecation-reason ev-def))})


(defn build-field
  "Builds a __Field map from a compiled field definition."
  ([types-map field-def]
   (build-field types-map field-def {}))
  ([types-map field-def opts]
   (with-meta
     {:name (name (:name field-def))
      :description (:description field-def)
      :args (build-args types-map (:args field-def) opts)
      :type (build-type-ref types-map (:type field-def))
      :isDeprecated (boolean (:deprecated? field-def))
      :deprecationReason (when (:deprecated? field-def)
                           (:deprecation-reason field-def))}
     {:grafir/types-map types-map
      :grafir/field-def field-def})))


(defn build-directive
  "Builds a __Directive map from a compiled directive definition."
  ([types-map dir-def]
   (build-directive types-map dir-def {}))
  ([types-map dir-def opts]
   (with-meta
     {:name (name (:name dir-def))
      :description (:description dir-def)
      :isRepeatable (boolean (:repeatable? dir-def))
      :locations (mapv name (:locations dir-def))
      :args (build-args types-map (:args dir-def) opts)}
     {:grafir/types-map types-map
      :grafir/dir-def dir-def})))


(defn- interface-implementors
  [types-map iface-kw]
  (->> (vals types-map)
       (filter (fn [tdef]
                 (and (= :object (:kind tdef))
                      (contains? (set (:interfaces tdef)) iface-kw))))
       (sort-by (comp name :name))
       (mapv #(build-type-ref types-map (:name %)))))


(defn- build-type-fields
  [types-map tdef {:keys [include-deprecated?] :or {include-deprecated? false} :as opts}]
  (when (contains? #{:object :interface} (:kind tdef))
    (->> (vals (:fields tdef))
         (filter #(and (not (:internal? %))
                       (not (false? (:exposed? %)))))
         (filter #(or include-deprecated? (not (:deprecated? %))))
         (sort-by (comp name :name))
         (mapv #(build-field types-map % opts)))))


(defn- build-type-interfaces
  [types-map tdef]
  (when (contains? #{:object :interface} (:kind tdef))
    (->> (:interfaces tdef)
         (sort-by name)
         (mapv #(build-type-ref types-map %)))))


(defn- build-type-possible-types
  [types-map tk tdef]
  (case (:kind tdef)
    :union (->> (:members tdef)
                (sort-by name)
                (mapv #(build-type-ref types-map %)))
    :interface (interface-implementors types-map tk)
    nil))


(defn- build-type-enum-values
  [tdef {:keys [include-deprecated?] :or {include-deprecated? false}}]
  (when (= :enum (:kind tdef))
    (->> (:values tdef)
         (filter #(or include-deprecated? (not (:deprecated? %))))
         (mapv build-enum-value))))


(defn- build-type-input-fields
  [types-map tdef {:keys [include-deprecated?] :or {include-deprecated? false}}]
  (when (= :input-object (:kind tdef))
    (->> (vals (:fields tdef))
         (filter #(or include-deprecated? (not (:deprecated? %))))
         (sort-by (comp name :name))
         (mapv #(build-input-value types-map %)))))


(defn build-type
  "Builds a full __Type introspection map for type-kw in compiled-schema."
  ([compiled-schema type-kw]
   (build-type compiled-schema type-kw {}))
  ([compiled-schema type-kw opts]
   (let [types-map (all-types compiled-schema)
         tk (if (string? type-kw) (keyword type-kw) type-kw)
         tdef (get types-map tk)]
     (when tdef
       (let [kind (:kind tdef)]
         (with-meta
           {:kind (get kind->gql-string kind)
            :name (name tk)
            :description (:description tdef)
            :specifiedByURL (when (= :scalar kind)
                              (:specified-by-url tdef))
            :isOneOf (when (= :input-object kind)
                       (boolean (:one-of? tdef)))
            :fields (build-type-fields types-map tdef opts)
            :interfaces (build-type-interfaces types-map tdef)
            :possibleTypes (build-type-possible-types types-map tk tdef)
            :enumValues (build-type-enum-values tdef opts)
            :inputFields (build-type-input-fields types-map tdef opts)
            :ofType nil}
           {:grafir/types-map types-map}))))))


(defn check-introspection-access
  "Enforces :introspection? and :introspection-auth on compiled-schema for ctx.
   Returns true when allowed, or throws a public ex-info authorization error."
  [compiled-schema ctx]
  (when (false? (:introspection? compiled-schema))
    (throw (error/public-error nil "GraphQL introspection is disabled"
                               {:code "INTROSPECTION_DISABLED"
                                :data {:grafir/error :introspection-disabled}})))
  (when-let [rule (:introspection-auth compiled-schema)]
    (when-not (auth/eval-record rule ctx nil (:policies compiled-schema))
      (throw (error/public-error nil "Unauthorized GraphQL introspection request"
                                 {:code "FORBIDDEN"
                                  :data {:grafir/error :introspection-unauthorized}}))))
  true)


(defn introspect-schema
  "Builds the __schema introspection result for compiled-schema after verifying
   introspection access against ctx."
  ([compiled-schema ctx]
   (introspect-schema compiled-schema ctx {}))
  ([compiled-schema ctx opts]
   (check-introspection-access compiled-schema ctx)
   (let [types-map (all-types compiled-schema)
         type-list (->> (keys types-map)
                        (sort-by name)
                        (mapv #(build-type compiled-schema % opts)))
         directives (->> (vals (:directives compiled-schema))
                         (sort-by (comp name :name))
                         (mapv #(build-directive types-map % opts)))
         query-kw (:query-type compiled-schema)
         mutation-kw (:mutation-type compiled-schema)]
     {:description (:description compiled-schema)
      :types type-list
      :queryType (when query-kw (build-type-ref types-map query-kw))
      :mutationType (when mutation-kw (build-type-ref types-map mutation-kw))
      :subscriptionType nil
      :directives directives})))


(defn introspect-type
  "Builds the __type(name: ...) introspection result for compiled-schema after
   verifying introspection access against ctx. Returns nil if the type does not exist."
  ([compiled-schema ctx type-name]
   (introspect-type compiled-schema ctx type-name {}))
  ([compiled-schema ctx type-name opts]
   (check-introspection-access compiled-schema ctx)
   (when (some? type-name)
     (build-type compiled-schema type-name opts))))


(defn introspect-typename
  "Returns the GraphQL __typename string for a concrete object type keyword."
  [type-kw]
  (when (some? type-kw)
    (name type-kw)))
