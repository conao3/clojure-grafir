(ns grafir.schema.core
  "Native Clojure EDN GraphQL schema compiler and validator.

   Compiles native Clojure EDN schemas (objects, interfaces, unions, enums,
   input-objects with @oneOf, custom scalars, directives, Malli opt-in overlays,
   declarative authorization rules, list cost bounds, and data-source adapter
   hooks) into a normalized compiled schema map while keeping Clojure resolver
   functions intact."
  (:require
    [grafir.adapter :as adapter]
    [grafir.auth :as auth]
    [grafir.generics :as generics]
    [grafir.kernel :as kernel]
    [grafir.schema.malli :as schema-malli]))


(set! *warn-on-reflection* true)


(def ^:private graphql-name-re #"^[_A-Za-z][_0-9A-Za-z]*$")
(def ^:private reserved-enum-names #{"true" "false" "null"})


(def builtin-scalar-names
  "Set of built-in GraphQL scalar type keywords."
  #{:Int :Float :String :Boolean :ID})


(def ^:private builtin-scalars
  {:Int {:name :Int
         :kind :scalar
         :built-in? true
         :description "The Int scalar type represents non-fractional signed whole numeric values."}
   :Float {:name :Float
           :kind :scalar
           :built-in? true
           :description "The Float scalar type represents signed double-precision fractional values."}
   :String {:name :String
            :kind :scalar
            :built-in? true
            :description "The String scalar type represents textual data."}
   :Boolean {:name :Boolean
             :kind :scalar
             :built-in? true
             :description "The Boolean scalar type represents true or false."}
   :ID {:name :ID
        :kind :scalar
        :built-in? true
        :description "The ID scalar type represents a unique identifier."}})


(def builtin-directives
  "Standard GraphQL directives included in every compiled schema."
  {:include {:name :include
             :description "Directs the executor to include this field or fragment only when the if argument is true."
             :locations [:FIELD :FRAGMENT_SPREAD :INLINE_FRAGMENT]
             :repeatable? false
             :args {:if {:name :if
                         :type [:non-null :Boolean]
                         :description "Included when true."
                         :has-default? false
                         :deprecated? false
                         :deprecation-reason nil}}}
   :skip {:name :skip
          :description "Directs the executor to skip this field or fragment when the if argument is true."
          :locations [:FIELD :FRAGMENT_SPREAD :INLINE_FRAGMENT]
          :repeatable? false
          :args {:if {:name :if
                      :type [:non-null :Boolean]
                      :description "Skipped when true."
                      :has-default? false
                      :deprecated? false
                      :deprecation-reason nil}}}
   :deprecated {:name :deprecated
                :description "Marks an element of a GraphQL schema as no longer supported."
                :locations [:FIELD_DEFINITION :ARGUMENT_DEFINITION :INPUT_FIELD_DEFINITION :ENUM_VALUE]
                :repeatable? false
                :args {:reason {:name :reason
                                :type :String
                                :description "Explains why this element was deprecated."
                                :has-default? true
                                :default "No longer supported"
                                :deprecated? false
                                :deprecation-reason nil}}}
   :specifiedBy {:name :specifiedBy
                 :description "Exposes a URL that specifies the behavior of this scalar."
                 :locations [:SCALAR]
                 :repeatable? false
                 :args {:url {:name :url
                              :type [:non-null :String]
                              :description "The URL that specifies the behavior of this scalar."
                              :has-default? false
                              :deprecated? false
                              :deprecation-reason nil}}}
   :oneOf {:name :oneOf
           :description "Indicates exactly one field must be supplied and this field must not be null."
           :locations [:INPUT_OBJECT]
           :repeatable? false
           :args {}}})


(defn valid-graphql-name?
  "Returns true if s (keyword or string) is a valid GraphQL Name."
  [s]
  (let [n (cond
            (keyword? s) (name s)
            (string? s) s
            :else nil)]
    (and (string? n)
         (boolean (re-matches graphql-name-re n)))))


(defn- assert-user-name!
  [nm context]
  (when-not (valid-graphql-name? nm)
    (throw (ex-info (str "Invalid GraphQL name " (pr-str nm) " in " context)
                    {:grafir/error :invalid-graphql-name
                     :name nm
                     :context context})))
  (when (.startsWith ^String (name nm) "__")
    (throw (ex-info (str "User-defined GraphQL name cannot start with __: " (pr-str nm))
                    {:grafir/error :reserved-graphql-name
                     :name nm
                     :context context}))))


(defn non-null-type?
  "Returns true if type-expr is [:non-null T]."
  [type-expr]
  (and (vector? type-expr) (= :non-null (first type-expr))))


(defn list-type?
  "Returns true if type-expr is a list type ([:list T] or [:non-null [:list T]])."
  [type-expr]
  (cond
    (and (vector? type-expr) (= :list (first type-expr))) true
    (non-null-type? type-expr) (list-type? (second type-expr))
    :else false))


(defn unwrap-type
  "Returns the innermost named type keyword from a GraphQL type expression."
  [type-expr]
  (if (vector? type-expr)
    (recur (second type-expr))
    type-expr))


(defn- validate-type-expr!
  [type-expr context]
  (cond
    (keyword? type-expr)
    (do
      (when-not (valid-graphql-name? type-expr)
        (throw (ex-info (str "Invalid type name " (pr-str type-expr) " in " context)
                        {:grafir/error :invalid-type-expr
                         :type-expr type-expr
                         :context context})))
      type-expr)

    (vector? type-expr)
    (let [[wrapper inner & extra] type-expr]
      (when (seq extra)
        (throw (ex-info (str "Invalid type expression " (pr-str type-expr) " in " context)
                        {:grafir/error :invalid-type-expr
                         :type-expr type-expr
                         :context context})))
      (case wrapper
        :non-null
        (do
          (when (non-null-type? inner)
            (throw (ex-info (str "Nested :non-null type expression is invalid: " (pr-str type-expr))
                            {:grafir/error :invalid-type-expr
                             :type-expr type-expr
                             :context context})))
          (validate-type-expr! inner context)
          type-expr)

        :list
        (do
          (validate-type-expr! inner context)
          type-expr)

        (throw (ex-info (str "Unknown type wrapper " (pr-str wrapper) " in " context)
                        {:grafir/error :invalid-type-expr
                         :type-expr type-expr
                         :context context}))))

    :else
    (throw (ex-info (str "Invalid type expression " (pr-str type-expr) " in " context)
                    {:grafir/error :invalid-type-expr
                     :type-expr type-expr
                     :context context}))))


(defn- infer-type-kind
  [type-def]
  (or (:kind type-def)
      (cond
        (contains? type-def :values) :enum
        (contains? type-def :members) :union
        (contains? type-def :one-of?) :input-object
        (or (contains? type-def :parse-literal)
            (contains? type-def :parse-value)
            (contains? type-def :serialize)) :scalar
        :else :object)))


(defn- has-cycle?
  [adj]
  (kernel/has-cycle? adj))


(defn- validate-input-object-cycles!
  [types]
  (let [input-objs (vec (keep (fn [[k v]]
                                (when (= :input-object (:kind v)) k))
                              types))
        idx-map (into {} (map-indexed (fn [i k] [k i])) input-objs)
        adj (mapv (fn [io-name]
                    (let [fields (:fields (get types io-name))]
                      (vec
                        (keep (fn [[_ fdef]]
                                (let [t (:type fdef)]
                                  ;; GraphQL spec: cycle only through non-null non-list input-object fields
                                  (when (and (non-null-type? t)
                                             (keyword? (second t))
                                             (contains? idx-map (second t)))
                                    (get idx-map (second t)))))
                              fields))))
                  input-objs)]
    (when (has-cycle? adj)
      (throw (ex-info "Input object definitions contain a non-nullable cycle"
                      {:grafir/error :input-object-cycle
                       :input-objects input-objs})))))


(defn subtype?
  "Returns true if sub-type is a valid GraphQL subtype of sup-type in schema (or types map)."
  [schema-or-types sub-type sup-type]
  (let [types (if (contains? schema-or-types :types)
                (:types schema-or-types)
                schema-or-types)]
    (cond
      (= sub-type sup-type) true

      (non-null-type? sup-type)
      (and (non-null-type? sub-type)
           (subtype? types (second sub-type) (second sup-type)))

      (non-null-type? sub-type)
      (subtype? types (second sub-type) sup-type)

      (and (vector? sup-type) (= :list (first sup-type)))
      (and (vector? sub-type)
           (= :list (first sub-type))
           (subtype? types (second sub-type) (second sup-type)))

      (and (keyword? sub-type) (keyword? sup-type))
      (let [sub-def (get types sub-type)
            sup-def (get types sup-type)]
        (cond
          (= :interface (:kind sup-def))
          (contains? (set (:interfaces sub-def)) sup-type)

          (= :union (:kind sup-def))
          (contains? (set (:members sup-def)) sub-type)

          :else false))

      :else false)))


(defn field-exposed?
  "Returns true if a compiled field definition is visible to clients (not an
   internal helper field and not explicitly unexposed)."
  [field-def]
  (and (not (:internal? field-def))
       (not (false? (:exposed? field-def)))))


(defn- normalize-arg
  [arg-kw arg-def context malli-opts]
  (assert-user-name! arg-kw context)
  (let [t (validate-type-expr! (:type arg-def) context)
        has-default? (contains? arg-def :default)
        dep-reason (:deprecation-reason arg-def)
        deprecated? (boolean (or (:deprecated? arg-def) (some? dep-reason)))]
    (when (and (contains? arg-def :max)
               (not (and (int? (:max arg-def)) (pos? (:max arg-def)))))
      (throw (ex-info (str "Invalid :max on argument " arg-kw " in " context)
                      {:grafir/error :invalid-list-max
                       :arg arg-kw
                       :max (:max arg-def)
                       :context context})))
    (cond-> {:name arg-kw
             :type t
             :description (:description arg-def)
             :has-default? has-default?
             :deprecated? deprecated?
             :deprecation-reason (or dep-reason (when deprecated? "No longer supported"))}
      has-default? (assoc :default (:default arg-def))
      (contains? arg-def :max) (assoc :max (:max arg-def))
      (contains? arg-def :malli/schema)
      (assoc :malli/schema (:malli/schema arg-def)
             :malli/explain (try
                              (schema-malli/explainer (:malli/schema arg-def) malli-opts)
                              (catch Exception e
                                (throw (ex-info (str "Invalid :malli/schema on argument " context)
                                                {:grafir/error :invalid-malli-schema
                                                 :context context}
                                                e))))))))


(defn- normalize-enum-values
  [type-name raw-values]
  (when-not (and (sequential? raw-values) (seq raw-values))
    (throw (ex-info (str "Enum " type-name " must declare a non-empty :values collection")
                    {:grafir/error :invalid-enum
                     :type type-name})))
  (let [seen (atom #{})]
    (mapv (fn [entry]
            (let [m (cond
                      (map? entry) entry
                      (keyword? entry) {:name entry}
                      (string? entry) {:name (keyword entry)}
                      :else (throw (ex-info (str "Invalid enum value " (pr-str entry) " on " type-name)
                                            {:grafir/error :invalid-enum-value
                                             :type type-name
                                             :value entry})))
                  vname (cond
                          (keyword? (:name m)) (:name m)
                          (string? (:name m)) (keyword (:name m))
                          :else nil)]
              (when-not (and (some? vname)
                             (valid-graphql-name? vname)
                             (not (contains? reserved-enum-names (name vname))))
                (throw (ex-info (str "Invalid GraphQL enum value name " (pr-str (:name m)) " on " type-name)
                                {:grafir/error :invalid-enum-value
                                 :type type-name
                                 :value (:name m)})))
              (when (contains? @seen vname)
                (throw (ex-info (str "Duplicate enum value " vname " on " type-name)
                                {:grafir/error :duplicate-enum-value
                                 :type type-name
                                 :value vname})))
              (swap! seen conj vname)
              (let [dep-reason (:deprecation-reason m)
                    deprecated? (boolean (or (:deprecated? m) (some? dep-reason)))]
                {:name vname
                 :description (:description m)
                 :deprecated? deprecated?
                 :deprecation-reason (or dep-reason (when deprecated? "No longer supported"))})))
          raw-values)))


(defn- resolve-list-max
  [type-name field-name field-def args default-list-max]
  (let [explicit-max (:max field-def)
        arg-max (or (get-in args [:limit :max])
                    (get-in args [:first :max])
                    (some :max (vals args)))]
    (when (and (contains? field-def :max)
               (not (and (int? explicit-max) (pos? explicit-max))))
      (throw (ex-info (str "Invalid :max on field " type-name "." field-name ": must be a positive integer")
                      {:grafir/error :invalid-list-max
                       :type type-name
                       :field field-name
                       :max explicit-max})))
    (when (list-type? (:type field-def))
      (let [m (cond
                (contains? field-def :max) explicit-max
                (some? arg-max) arg-max
                :else default-list-max)]
        (when-not (and (int? m) (pos? m))
          (throw (ex-info (str "Invalid list :max on field " type-name "." field-name)
                          {:grafir/error :invalid-list-max
                           :type type-name
                           :field field-name
                           :max m})))
        m))))


(defn- normalize-field
  [type-name type-def field-kw field-def {:keys [policies auth-mode default-list-max adapters schema-opts
                                                 query-type mutation-type malli-opts]}]
  (let [ctx-str (str (name type-name) "." (name field-kw))]
    (assert-user-name! field-kw ctx-str)
    (let [t (validate-type-expr! (:type field-def) ctx-str)
          args (into {}
                     (map (fn [[ak av]]
                            [ak (normalize-arg ak av (str ctx-str "(" (name ak) ")") malli-opts)]))
                     (:args field-def))
          auth-rule (if (contains? field-def :auth)
                      (:auth field-def)
                      (:auth type-def))
          on-deny (or (:on-deny field-def) :error)]
      (when-not (contains? #{:error :mask} on-deny)
        (throw (ex-info (str "Invalid :on-deny mode " (pr-str on-deny) " on " ctx-str)
                        {:grafir/error :invalid-on-deny
                         :type type-name
                         :field field-kw
                         :on-deny on-deny})))
      (when (and (= :mask on-deny) (non-null-type? t))
        (throw (ex-info (str "Cannot use :on-deny :mask on Non-Null field " ctx-str)
                        {:grafir/error :mask-on-non-null
                         :type type-name
                         :field field-kw
                         :field-type t})))
      (when (some? auth-rule)
        (auth/validate-rule auth-rule policies))
      (when (and (nil? auth-rule)
                 (case auth-mode
                   :fail-closed (or (= mutation-type type-name)
                                    (true? (:protected? type-def)))
                   :strict (or (= mutation-type type-name)
                               (= query-type type-name)
                               (true? (:protected? type-def)))
                   false))
        (throw (ex-info (str (if (= :strict auth-mode) "Strict" "Fail-closed")
                             " authorization: field " ctx-str " requires explicit :auth rule")
                        {:grafir/error :missing-auth
                         :auth-mode auth-mode
                         :type type-name
                         :field field-kw})))
      (when (and (contains? field-def :deny-code)
                 (not (string? (:deny-code field-def))))
        (throw (ex-info (str "Invalid :deny-code on " ctx-str ": must be a string")
                        {:grafir/error :invalid-deny-code
                         :type type-name
                         :field field-kw})))
      (let [list-max (resolve-list-max type-name field-kw field-def args default-list-max)
            explicit-reqs (set (:requires field-def))
            auth-reqs (auth/required-fields auth-rule policies)
            requires (into explicit-reqs auth-reqs)
            dep-reason (:deprecation-reason field-def)
            deprecated? (boolean (or (:deprecated? field-def) (some? dep-reason)))
            adapter-key (if (contains? field-def :adapter)
                          (:adapter field-def)
                          (:adapter type-def))
            result-type (::generics/result (get-in schema-opts [:all-types (unwrap-type t)]))
            base-field (cond-> {:name field-kw
                                :type t
                                :args args
                                :description (:description field-def)
                                :deprecated? deprecated?
                                :deprecation-reason (or dep-reason (when deprecated? "No longer supported"))
                                :auth auth-rule
                                :on-deny on-deny
                                :requires requires}
                         (some? list-max) (assoc :max list-max)
                         (some? result-type) (assoc ::generics/result result-type)
                         (true? (:internal? field-def)) (assoc :internal? true)
                         (false? (:exposed? field-def)) (assoc :exposed? false)
                         (some? (or (:deny-code field-def) (:deny-code type-def)))
                         (assoc :deny-code (or (:deny-code field-def) (:deny-code type-def)))
                         (:resolve field-def) (assoc :resolve (:resolve field-def))
                         (:batch-resolve field-def) (assoc :batch-resolve (:batch-resolve field-def))
                         (:directives field-def) (assoc :directives (:directives field-def))
                         (some? adapter-key) (assoc :adapter adapter-key))
            adapter-meta (when (some? adapter-key)
                           (adapter/invoke-compile-field
                             adapters adapter-key type-name field-kw
                             (merge field-def base-field)
                             schema-opts))]
        (cond-> base-field
          (some? adapter-meta) (assoc :adapter-meta adapter-meta))))))


(defn- normalize-input-field
  [type-name one-of? field-kw field-def]
  (let [ctx-str (str (name type-name) "." (name field-kw))]
    (assert-user-name! field-kw ctx-str)
    (let [t (validate-type-expr! (:type field-def) ctx-str)
          has-default? (contains? field-def :default)
          dep-reason (:deprecation-reason field-def)
          deprecated? (boolean (or (:deprecated? field-def) (some? dep-reason)))]
      (when one-of?
        (when (non-null-type? t)
          (throw (ex-info (str "@oneOf input object field " ctx-str " must be nullable")
                          {:grafir/error :invalid-one-of-field
                           :type type-name
                           :field field-kw})))
        (when has-default?
          (throw (ex-info (str "@oneOf input object field " ctx-str " cannot have a default value")
                          {:grafir/error :invalid-one-of-field
                           :type type-name
                           :field field-kw}))))
      (cond-> {:name field-kw
               :type t
               :description (:description field-def)
               :has-default? has-default?
               :deprecated? deprecated?
               :deprecation-reason (or dep-reason (when deprecated? "No longer supported"))}
        has-default? (assoc :default (:default field-def))))))


(defn- normalize-scalar
  [scalar-kw scalar-def]
  (assert-user-name! scalar-kw (str "scalar " (name scalar-kw)))
  (doseq [k [:parse-literal :parse-value :serialize]]
    (when-not (fn? (get scalar-def k))
      (throw (ex-info (str "Custom scalar " scalar-kw " must provide function " k)
                      {:grafir/error :invalid-scalar
                       :scalar scalar-kw
                       :missing k}))))
  {:name scalar-kw
   :kind :scalar
   :built-in? false
   :description (:description scalar-def)
   :specified-by-url (:specified-by-url scalar-def)
   :parse-literal (:parse-literal scalar-def)
   :parse-value (:parse-value scalar-def)
   :serialize (:serialize scalar-def)
   :directives (:directives scalar-def)})


(defn- normalize-directive
  [dir-kw dir-def]
  (assert-user-name! dir-kw (str "directive @" (name dir-kw)))
  (let [locs (vec (:locations dir-def))]
    (when (empty? locs)
      (throw (ex-info (str "Directive @" (name dir-kw) " must specify at least one location")
                      {:grafir/error :invalid-directive
                       :directive dir-kw})))
    {:name dir-kw
     :description (:description dir-def)
     :locations locs
     :repeatable? (boolean (:repeatable? dir-def))
     :args (into {}
                 (map (fn [[ak av]]
                        [ak (normalize-arg ak av (str "@" (name dir-kw) "(" (name ak) ")") nil)]))
                 (:args dir-def))}))


(defn- validate-type-references!
  [types directives]
  (let [output-kinds #{:scalar :enum :object :interface :union}
        input-kinds #{:scalar :enum :input-object}
        check-ref! (fn [type-expr allowed-kinds context]
                     (let [base (unwrap-type type-expr)
                           target (get types base)]
                       (when-not target
                         (throw (ex-info (str "Unknown GraphQL type " base " referenced in " context)
                                         {:grafir/error :unknown-type
                                          :type base
                                          :context context})))
                       (when-not (contains? allowed-kinds (:kind target))
                         (throw (ex-info (str "Type " base " (" (:kind target) ") is not allowed in " context)
                                         {:grafir/error :invalid-type-kind
                                          :type base
                                          :kind (:kind target)
                                          :allowed allowed-kinds
                                          :context context})))))]
    (doseq [[type-name tdef] types]
      (case (:kind tdef)
        (:object :interface)
        (doseq [[fname fdef] (:fields tdef)]
          (check-ref! (:type fdef) output-kinds (str (name type-name) "." (name fname)))
          (doseq [[aname adef] (:args fdef)]
            (check-ref! (:type adef) input-kinds (str (name type-name) "." (name fname) "(" (name aname) ")"))))

        :input-object
        (doseq [[fname fdef] (:fields tdef)]
          (check-ref! (:type fdef) input-kinds (str (name type-name) "." (name fname))))

        :union
        (do
          (when (empty? (:members tdef))
            (throw (ex-info (str "Union " type-name " must declare at least one member type")
                            {:grafir/error :invalid-union
                             :type type-name})))
          (doseq [m (:members tdef)]
            (let [mdef (get types m)]
              (when-not mdef
                (throw (ex-info (str "Unknown union member type " m " on " type-name)
                                {:grafir/error :unknown-type
                                 :type m
                                 :union type-name})))
              (when-not (= :object (:kind mdef))
                (throw (ex-info (str "Union member " m " on " type-name " must be an :object type")
                                {:grafir/error :invalid-union-member
                                 :type type-name
                                 :member m
                                 :member-kind (:kind mdef)}))))))

        (:scalar :enum) nil))
    (doseq [[dname ddef] directives
            [aname adef] (:args ddef)]
      (check-ref! (:type adef) input-kinds (str "@" (name dname) "(" (name aname) ")")))))


(defn- validate-interfaces!
  [types]
  ;; Pass 1: Existence, kind, and direct self-reference checks
  (doseq [[type-name tdef] types
          :when (contains? #{:object :interface} (:kind tdef))
          iface-name (:interfaces tdef)]
    (when (= iface-name type-name)
      (throw (ex-info (str "Type " type-name " cannot implement itself")
                      {:grafir/error :invalid-interface-impl
                       :type type-name
                       :interface iface-name})))
    (let [iface-def (get types iface-name)]
      (when-not iface-def
        (throw (ex-info (str "Unknown interface " iface-name " implemented by " type-name)
                        {:grafir/error :unknown-type
                         :type iface-name
                         :implementor type-name})))
      (when-not (= :interface (:kind iface-def))
        (throw (ex-info (str "Type " iface-name " implemented by " type-name " is not an :interface")
                        {:grafir/error :invalid-interface-impl
                         :type type-name
                         :interface iface-name})))))
  ;; Pass 2: Multi-step interface inheritance cycles via Lean 4 kernel
  (let [ifaces (vec (keep (fn [[k v]] (when (= :interface (:kind v)) k)) types))
        idx-map (into {} (map-indexed (fn [i k] [k i])) ifaces)
        adj (mapv (fn [iface-name]
                    (vec (keep #(get idx-map %) (:interfaces (get types iface-name)))))
                  ifaces)]
    (when (and (seq adj) (has-cycle? adj))
      (throw (ex-info "Interface definitions contain an inheritance cycle"
                      {:grafir/error :interface-cycle
                       :interfaces ifaces}))))
  ;; Pass 3: Transitive interface declarations and field/argument contracts
  (doseq [[type-name tdef] types
          :when (contains? #{:object :interface} (:kind tdef))]
    (let [declared-ifaces (set (:interfaces tdef))]
      (doseq [iface-name (:interfaces tdef)
              :let [iface-def (get types iface-name)]]
        (doseq [ancestor-iface (:interfaces iface-def)]
          (when-not (contains? declared-ifaces ancestor-iface)
            (throw (ex-info (str "Type " type-name " implements " iface-name
                                 " and must also transitively declare interface " ancestor-iface)
                            {:grafir/error :missing-transitive-interface
                             :type type-name
                             :interface iface-name
                             :missing-interface ancestor-iface}))))
        (doseq [[fname iface-field] (:fields iface-def)]
          (let [impl-field (get-in tdef [:fields fname])]
            (when-not impl-field
              (throw (ex-info (str "Type " type-name " implements " iface-name
                                   " but is missing field " fname)
                              {:grafir/error :missing-interface-field
                               :type type-name
                               :interface iface-name
                               :field fname})))
            (when-not (subtype? types (:type impl-field) (:type iface-field))
              (throw (ex-info (str "Field " type-name "." fname " has type " (:type impl-field)
                                   " which is not a subtype of " iface-name "." fname
                                   " type " (:type iface-field))
                              {:grafir/error :incompatible-interface-field-type
                               :type type-name
                               :interface iface-name
                               :field fname
                               :actual (:type impl-field)
                               :expected (:type iface-field)})))
            ;; Interface arguments must match in type; extra args on impl must be nullable
            (doseq [[aname iface-arg] (:args iface-field)]
              (let [impl-arg (get-in impl-field [:args aname])]
                (when-not impl-arg
                  (throw (ex-info (str "Field " type-name "." fname " is missing argument " aname
                                       " required by interface " iface-name)
                                  {:grafir/error :missing-interface-arg
                                   :type type-name
                                   :interface iface-name
                                   :field fname
                                   :arg aname})))
                (when-not (= (:type impl-arg) (:type iface-arg))
                  (throw (ex-info (str "Argument " type-name "." fname "(" aname ")"
                                       " type " (:type impl-arg)
                                       " does not match interface " iface-name " type " (:type iface-arg))
                                  {:grafir/error :incompatible-interface-arg-type
                                   :type type-name
                                   :interface iface-name
                                   :field fname
                                   :arg aname})))))
            (doseq [[aname impl-arg] (:args impl-field)
                    :when (not (contains? (:args iface-field) aname))]
              (when (and (non-null-type? (:type impl-arg))
                         (not (:has-default? impl-arg)))
                (throw (ex-info (str "Extra argument " type-name "." fname "(" aname ")"
                                     " beyond interface " iface-name " must be nullable or have a default")
                                {:grafir/error :invalid-extra-interface-arg
                                 :type type-name
                                 :interface iface-name
                                 :field fname
                                 :arg aname}))))))))))


(defn- namespaced-adapter-keys
  "Returns the registered adapter keys k for which type-def carries a
   type-level key in namespace (name k), such as :mem/table for :mem."
  [adapters type-def]
  (let [nss (into #{} (keep #(when (keyword? %) (namespace %))) (keys type-def))]
    (into #{} (filter #(and (keyword? %) (contains? nss (name %)))) (keys adapters))))


(defn- referencing-adapter-keys
  "Returns a map from type keyword to the set of registered adapter keys bound
   to a field (directly or through its parent type) whose named type is that
   type. Malformed definitions are skipped here and rejected later."
  [adapters raw-types]
  (reduce-kv
    (fn [acc _ tdef]
      (if-not (and (map? tdef) (map? (:fields tdef)))
        acc
        (reduce-kv
          (fn [acc _ fdef]
            (let [ak (when (map? fdef)
                       (if (contains? fdef :adapter) (:adapter fdef) (:adapter tdef)))
                  target (when (map? fdef) (unwrap-type (:type fdef)))]
              (if (and (contains? adapters ak) (keyword? target))
                (update acc target (fnil conj #{}) ak)
                acc)))
          acc
          (:fields tdef))))
    {}
    raw-types))


(defn- inferred-type-adapters
  "Returns a map from object type keyword to the adapter key inferred for a
   type without an explicit :adapter. A type carrying type-level keys in the
   namespace of exactly one registered adapter is bound to it. Otherwise a type
   that is the named type of fields bound to exactly one adapter is bound to
   that adapter. Ambiguous types stay unbound."
  [adapters raw-types]
  (if (empty? adapters)
    {}
    (let [refs (referencing-adapter-keys adapters raw-types)]
      (into {}
            (keep (fn [[tk tdef]]
                    (when (and (map? tdef)
                               (not (contains? tdef :adapter))
                               (= :object (infer-type-kind tdef)))
                      (let [by-ns (namespaced-adapter-keys adapters tdef)
                            by-ref (get refs tk #{})
                            candidates (if (seq by-ns) by-ns by-ref)]
                        (when (= 1 (count candidates))
                          [tk (first candidates)])))))
            raw-types))))


(defn compile-schema
  "Compiles and validates a native Clojure EDN schema definition.
   Returns a normalized compiled schema map with resolver functions intact."
  [schema-def]
  (when-not (map? schema-def)
    (throw (ex-info "Schema definition must be a map"
                    {:grafir/error :invalid-schema})))
  (let [auth-mode (or (:auth-mode schema-def) :fail-closed)
        default-list-max (if (contains? schema-def :default-list-max)
                           (:default-list-max schema-def)
                           100)
        introspection? (if (contains? schema-def :introspection?)
                         (boolean (:introspection? schema-def))
                         true)
        introspection-auth (:introspection-auth schema-def)
        introspection-disabled-message (:introspection-disabled-message schema-def)
        enum-values (or (:enum-values schema-def) :string)
        policies (or (:policies schema-def) {})
        adapters (or (:adapters schema-def) {})
        malli-registry (:malli/registry schema-def)
        type-mappers (or (:type-mappers schema-def) {})
        query-type (or (:query-type schema-def) :Query)
        mutation-type (or (:mutation-type schema-def) :Mutation)]
    ;; Validate top-level options
    (when-not (contains? #{:fail-closed :strict :permissive :open} auth-mode)
      (throw (ex-info (str "Invalid :auth-mode: " (pr-str auth-mode))
                      {:grafir/error :invalid-auth-mode
                       :auth-mode auth-mode})))
    (when-not (contains? #{:string :keyword} enum-values)
      (throw (ex-info (str "Invalid :enum-values: expected :string or :keyword, got " (pr-str enum-values))
                      {:grafir/error :invalid-enum-values
                       :enum-values enum-values})))
    (when-not (and (int? default-list-max) (pos? default-list-max))
      (throw (ex-info (str "Invalid :default-list-max: must be a positive integer, got " (pr-str default-list-max))
                      {:grafir/error :invalid-list-max
                       :default-list-max default-list-max})))
    ;; Validate registered adapters
    (doseq [[ak av] adapters]
      (when-not (adapter/adapter? av)
        (throw (ex-info (str "Adapter " ak " does not satisfy grafir.adapter/DataSourceAdapter")
                        {:grafir/error :invalid-adapter
                         :adapter ak}))))
    ;; Validate all named policies and introspection-auth
    (doseq [[pk pv] policies]
      (auth/validate-rule pv policies)
      (when (contains? #{:allow :deny} pk)
        (throw (ex-info (str "Policy name cannot shadow reserved keyword " pk)
                        {:grafir/error :invalid-policy-name
                         :policy pk}))))
    (when (some? introspection-auth)
      (auth/validate-rule introspection-auth policies))

    ;; Step 1: Expand Malli objects and collect generated enum types
    (let [raw-types (or (:types schema-def) {})
          input-malli-type? (fn [tdef] (= :input-object (infer-type-kind tdef)))
          ref->gql-type (into {}
                              (keep (fn [[tk tdef]]
                                      (when-let [r (:malli/ref tdef)]
                                        (when-not (input-malli-type? tdef)
                                          [r tk]))))
                              raw-types)
          input-ref->gql-type (into {}
                                    (keep (fn [[tk tdef]]
                                            (when-let [r (:malli/ref tdef)]
                                              (when (input-malli-type? tdef)
                                                [r tk]))))
                                    raw-types)
          merge-generated-type
          (fn [acc gk gdef]
            (if-let [prev (get acc gk)]
              (if (= (normalize-enum-values gk (:values prev))
                     (normalize-enum-values gk (:values gdef)))
                acc
                (throw (ex-info (str "Malli-generated enum " gk " collides with an incompatible generated definition")
                                {:grafir/error :malli-type-collision
                                 :type gk
                                 :existing prev
                                 :generated gdef})))
              (assoc acc gk gdef)))
          {:keys [expanded-types generated-types]}
          (reduce-kv
            (fn [acc tk tdef]
              (if (contains? tdef :malli/ref)
                (let [malli-opts {:malli-registry malli-registry
                                  :type-mappers type-mappers
                                  :ref->gql-type ref->gql-type
                                  :input-ref->gql-type input-ref->gql-type}
                      {:keys [type-def generated-types]}
                      (if (input-malli-type? tdef)
                        (schema-malli/expand-input-object tk tdef malli-opts)
                        (schema-malli/expand-object tk tdef malli-opts))]
                  (-> acc
                      (assoc-in [:expanded-types tk] type-def)
                      (update :generated-types #(reduce-kv merge-generated-type % generated-types))))
                (assoc-in acc [:expanded-types tk] tdef)))
            {:expanded-types {}
             :generated-types {}}
            raw-types)
          _ (doseq [[gk gdef] generated-types]
              (when (or (contains? builtin-scalars gk)
                        (contains? (:scalars schema-def) gk))
                (throw (ex-info (str "Malli-generated enum " gk " collides with scalar " gk)
                                {:grafir/error :malli-type-collision
                                 :type gk})))
              (when-let [explicit (get expanded-types gk)]
                (when-not (and (= :enum (infer-type-kind explicit))
                               (= (normalize-enum-values gk (:values explicit))
                                  (normalize-enum-values gk (:values gdef))))
                  (throw (ex-info (str "Malli-generated enum " gk " collides with incompatible type " gk)
                                  {:grafir/error :malli-type-collision
                                   :type gk
                                   :existing explicit
                                   :generated gdef})))))
          all-raw-types (merge generated-types expanded-types)
          type-kinds (merge (zipmap builtin-scalar-names (repeat :scalar))
                            (zipmap (keys (:scalars schema-def)) (repeat :scalar))
                            (update-vals all-raw-types infer-type-kind))
          all-raw-types (generics/expand-types all-raw-types type-kinds (hash-set query-type mutation-type))
          inferred-adapters (inferred-type-adapters adapters all-raw-types)
          schema-opts {:auth-mode auth-mode
                       :default-list-max default-list-max
                       :policies policies
                       :adapters adapters
                       :all-types all-raw-types}
          field-ctx {:policies policies
                     :query-type query-type
                     :mutation-type mutation-type
                     :auth-mode auth-mode
                     :default-list-max default-list-max
                     :adapters adapters
                     :schema-opts schema-opts
                     :malli-opts {:malli-registry malli-registry
                                  :type-mappers type-mappers}}
          ;; Step 2: Compile custom scalars
          custom-scalars (into {}
                               (map (fn [[sk sdef]]
                                      [sk (normalize-scalar sk sdef)]))
                               (:scalars schema-def))
          ;; Also support scalars declared inside :types
          type-scalars (into {}
                             (keep (fn [[tk tdef]]
                                     (when (= :scalar (infer-type-kind tdef))
                                       [tk (normalize-scalar tk tdef)])))
                             all-raw-types)
          all-scalars (merge builtin-scalars custom-scalars type-scalars)
          ;; Step 3: Compile all non-scalar types
          compiled-non-scalars
          (into {}
                (keep
                  (fn [[tk tdef]]
                    (let [kind (infer-type-kind tdef)]
                      (when-not (= :scalar kind)
                        (assert-user-name! tk (str "type " (name tk)))
                        [tk
                         (case kind
                           :object
                           (let [fields (into {}
                                              (map (fn [[fk fdef]]
                                                     [fk (normalize-field tk tdef fk fdef field-ctx)]))
                                              (:fields tdef))
                                 adapter-key (if (contains? tdef :adapter)
                                               (:adapter tdef)
                                               (get inferred-adapters tk))
                                 base-type (cond-> {:name tk
                                                    :kind :object
                                                    :description (:description tdef)
                                                    :interfaces (vec (:interfaces tdef))
                                                    :protected? (boolean (:protected? tdef))
                                                    :fields fields}
                                             (:auth tdef) (assoc :auth (:auth tdef))
                                             (:directives tdef) (assoc :directives (:directives tdef))
                                             (some? adapter-key) (assoc :adapter adapter-key))
                                 adapter-meta (when (some? adapter-key)
                                                (adapter/invoke-compile-type
                                                  adapters adapter-key tk
                                                  (merge tdef base-type)
                                                  schema-opts))]
                             (cond-> base-type
                               (some? adapter-meta) (assoc :adapter-meta adapter-meta)))

                           :interface
                           (let [fields (into {}
                                              (map (fn [[fk fdef]]
                                                     [fk (normalize-field tk tdef fk fdef field-ctx)]))
                                              (:fields tdef))]
                             (cond-> {:name tk
                                      :kind :interface
                                      :description (:description tdef)
                                      :interfaces (vec (:interfaces tdef))
                                      :fields fields}
                               (:resolve-type tdef) (assoc :resolve-type (:resolve-type tdef))
                               (:directives tdef) (assoc :directives (:directives tdef))))

                           :union
                           (cond-> {:name tk
                                    :kind :union
                                    :description (:description tdef)
                                    :members (vec (:members tdef))}
                             (:resolve-type tdef) (assoc :resolve-type (:resolve-type tdef))
                             (:directives tdef) (assoc :directives (:directives tdef)))

                           :enum
                           (cond-> {:name tk
                                    :kind :enum
                                    :description (:description tdef)
                                    :values (normalize-enum-values tk (:values tdef))}
                             (:directives tdef) (assoc :directives (:directives tdef)))

                           :input-object
                           (let [one-of? (boolean (:one-of? tdef))
                                 fields (into {}
                                              (map (fn [[fk fdef]]
                                                     [fk (normalize-input-field tk one-of? fk fdef)]))
                                              (:fields tdef))]
                             (when (and one-of? (empty? fields))
                               (throw (ex-info (str "@oneOf input object " tk " must define at least one field")
                                               {:grafir/error :invalid-one-of
                                                :type tk})))
                             (cond-> {:name tk
                                      :kind :input-object
                                      :description (:description tdef)
                                      :one-of? one-of?
                                      :fields fields}
                               (:directives tdef) (assoc :directives (:directives tdef))
                               (:malli/ref tdef) (assoc :malli/ref (:malli/ref tdef))
                               (:malli/explain tdef) (assoc :malli/explain (:malli/explain tdef))))

                           (throw (ex-info (str "Unknown type kind " (pr-str kind) " for " tk)
                                           {:grafir/error :invalid-type-kind
                                            :type tk
                                            :kind kind})))]))))
                all-raw-types)
          all-types (merge all-scalars compiled-non-scalars)
          ;; Step 4: Compile custom directives merged with built-ins
          custom-directives (into {}
                                  (map (fn [[dk ddef]]
                                         [dk (normalize-directive dk ddef)]))
                                  (:directives schema-def))
          all-directives (merge builtin-directives custom-directives)]
      ;; Step 5: Cross-type validations
      (validate-type-references! all-types all-directives)
      (validate-interfaces! all-types)
      (validate-input-object-cycles! all-types)
      (let [has-query? (contains? all-types query-type)
            has-mutation? (contains? all-types mutation-type)]
        (when (and has-query? (not= :object (:kind (get all-types query-type))))
          (throw (ex-info (str "Query root type " query-type " must be an :object")
                          {:grafir/error :invalid-root-type
                           :type query-type})))
        (when (and has-mutation? (not= :object (:kind (get all-types mutation-type))))
          (throw (ex-info (str "Mutation root type " mutation-type " must be an :object")
                          {:grafir/error :invalid-root-type
                           :type mutation-type})))
        ;; Root Mutation fields run only through :resolve. A field without one
        ;; would answer null without performing any write.
        (when has-mutation?
          (doseq [[field-kw fdef] (sort-by (comp str key) (:fields (get all-types mutation-type)))]
            (when-not (fn? (:resolve fdef))
              (throw (ex-info (str "Unbound root field " (name mutation-type) "." (name field-kw)
                                   ": a root Mutation field requires a :resolve function")
                              {:grafir/error :unbound-root-field
                               :type mutation-type
                               :field field-kw})))))
        {:schema/version 1
         :description (:description schema-def)
         :query-type (when has-query? query-type)
         :mutation-type (when has-mutation? mutation-type)
         :types all-types
         :scalars all-scalars
         :directives all-directives
         :policies policies
         :adapters adapters
         :auth-mode auth-mode
         :default-list-max default-list-max
         :introspection? introspection?
         :introspection-auth introspection-auth
         :introspection-disabled-message introspection-disabled-message
         :enum-values enum-values}))))


(defn get-type
  "Looks up type-kw in a compiled schema."
  [compiled-schema type-kw]
  (get-in compiled-schema [:types type-kw]))


(defn get-field
  "Looks up field-kw on type-kw in a compiled schema."
  [compiled-schema type-kw field-kw]
  (get-in compiled-schema [:types type-kw :fields field-kw]))
