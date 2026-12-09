(ns grafir.schema.introspection
  "GraphQL introspection meta-type definitions and data builders for __schema,
   __type, and __typename, supporting GraphQL September 2025/2026 (including
   isOneOf on __Type) and production introspection authorization controls."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [grafir.auth :as auth]))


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
                       :type :Boolean
                       :description nil
                       :has-default? true
                       :default false
                       :deprecated? false
                       :deprecation-reason nil}})


(defn- intro-field
  ([nm type-expr]
   (intro-field nm type-expr {}))
  ([nm type-expr args]
   {:name nm
    :type type-expr
    :args args
    :description nil
    :deprecated? false
    :deprecation-reason nil}))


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
             :description (intro-field :description :String)
             :specifiedByURL (intro-field :specifiedByURL :String)
             :isOneOf (intro-field :isOneOf :Boolean)
             :fields (intro-field :fields [:list [:non-null :__Field]] include-deprecated-arg)
             :interfaces (intro-field :interfaces [:list [:non-null :__Type]])
             :possibleTypes (intro-field :possibleTypes [:list [:non-null :__Type]])
             :enumValues (intro-field :enumValues [:list [:non-null :__EnumValue]] include-deprecated-arg)
             :inputFields (intro-field :inputFields [:list [:non-null :__InputValue]] include-deprecated-arg)
             :ofType (intro-field :ofType :__Type)}}

   :__Field
   {:name :__Field
    :kind :object
    :built-in? true
    :description "Object and Interface types are described by a list of Fields."
    :interfaces []
    :fields {:name (intro-field :name [:non-null :String])
             :description (intro-field :description :String)
             :args (intro-field :args [:non-null [:list [:non-null :__InputValue]]] include-deprecated-arg)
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
             :args (intro-field :args [:non-null [:list [:non-null :__InputValue]]] include-deprecated-arg)}}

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
   and NON_NULL wrappers without recursing into named type fields)."
  [types-map type-expr]
  (cond
    (and (vector? type-expr) (= :non-null (first type-expr)))
    {:kind "NON_NULL"
     :name nil
     :ofType (build-type-ref types-map (second type-expr))}

    (and (vector? type-expr) (= :list (first type-expr)))
    {:kind "LIST"
     :name nil
     :ofType (build-type-ref types-map (second type-expr))}

    (keyword? type-expr)
    (when-let [tdef (get types-map type-expr)]
      {:kind (get kind->gql-string (:kind tdef))
       :name (name type-expr)
       :ofType nil})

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
  ([types-map field-def {:keys [include-deprecated?] :or {include-deprecated? false}}]
   (let [args (->> (vals (:args field-def))
                   (filter #(or include-deprecated? (not (:deprecated? %))))
                   (sort-by (comp name :name))
                   (mapv #(build-input-value types-map %)))]
     {:name (name (:name field-def))
      :description (:description field-def)
      :args args
      :type (build-type-ref types-map (:type field-def))
      :isDeprecated (boolean (:deprecated? field-def))
      :deprecationReason (when (:deprecated? field-def)
                           (:deprecation-reason field-def))})))


(defn build-directive
  "Builds a __Directive map from a compiled directive definition."
  ([types-map dir-def]
   (build-directive types-map dir-def {}))
  ([types-map dir-def {:keys [include-deprecated?] :or {include-deprecated? false}}]
   (let [args (->> (vals (:args dir-def))
                   (filter #(or include-deprecated? (not (:deprecated? %))))
                   (sort-by (comp name :name))
                   (mapv #(build-input-value types-map %)))]
     {:name (name (:name dir-def))
      :description (:description dir-def)
      :isRepeatable (boolean (:repeatable? dir-def))
      :locations (mapv name (:locations dir-def))
      :args args})))


(defn- interface-implementors
  [types-map iface-kw]
  (->> (vals types-map)
       (filter (fn [tdef]
                 (and (= :object (:kind tdef))
                      (contains? (set (:interfaces tdef)) iface-kw))))
       (sort-by (comp name :name))
       (mapv #(build-type-ref types-map (:name %)))))


(defn build-type
  "Builds a full __Type introspection map for type-kw in compiled-schema."
  ([compiled-schema type-kw]
   (build-type compiled-schema type-kw {}))
  ([compiled-schema type-kw {:keys [include-deprecated?] :or {include-deprecated? false} :as opts}]
   (let [types-map (all-types compiled-schema)
         tk (if (string? type-kw) (keyword type-kw) type-kw)
         tdef (get types-map tk)]
     (when tdef
       (let [kind (:kind tdef)]
         {:kind (get kind->gql-string kind)
          :name (name tk)
          :description (:description tdef)
          :specifiedByURL (when (= :scalar kind)
                            (:specified-by-url tdef))
          :isOneOf (when (= :input-object kind)
                     (boolean (:one-of? tdef)))
          :fields (when (contains? #{:object :interface} kind)
                    (->> (vals (:fields tdef))
                         (filter #(or include-deprecated? (not (:deprecated? %))))
                         (sort-by (comp name :name))
                         (mapv #(build-field types-map % opts))))
          :interfaces (when (contains? #{:object :interface} kind)
                        (->> (:interfaces tdef)
                             (sort-by name)
                             (mapv #(build-type-ref types-map %))))
          :possibleTypes (case kind
                           :union (->> (:members tdef)
                                       (sort-by name)
                                       (mapv #(build-type-ref types-map %)))
                           :interface (interface-implementors types-map tk)
                           nil)
          :enumValues (when (= :enum kind)
                        (->> (:values tdef)
                             (filter #(or include-deprecated? (not (:deprecated? %))))
                             (mapv build-enum-value)))
          :inputFields (when (= :input-object kind)
                         (->> (vals (:fields tdef))
                              (filter #(or include-deprecated? (not (:deprecated? %))))
                              (sort-by (comp name :name))
                              (mapv #(build-input-value types-map %))))
          :ofType nil})))))


(defn check-introspection-access
  "Enforces :introspection? and :introspection-auth on compiled-schema for ctx.
   Returns true when allowed, or throws a public ex-info authorization error."
  [compiled-schema ctx]
  (when (false? (:introspection? compiled-schema))
    (throw (ex-info "GraphQL introspection is disabled"
                    {:grafir/error :introspection-disabled
                     :grafir/public? true
                     :extensions {:code "INTROSPECTION_DISABLED"}})))
  (when-let [rule (:introspection-auth compiled-schema)]
    (when-not (auth/eval-record rule ctx nil (:policies compiled-schema))
      (throw (ex-info "Unauthorized GraphQL introspection request"
                      {:grafir/error :introspection-unauthorized
                       :grafir/public? true
                       :extensions {:code "FORBIDDEN"}}))))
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
