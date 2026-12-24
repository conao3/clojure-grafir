(ns grafir.gql.coerce
  "GraphQL September 2026 strict input value coercion (literals and runtime
   variable maps), @oneOf input objects, custom scalar contracts, and scalar
   output serialization.")


(set! *warn-on-reflection* true)


(def ^:private int32-min -2147483648)
(def ^:private int32-max 2147483647)


(def built-in-scalars
  "Set of built-in GraphQL scalar type names as keywords."
  #{:Int :Float :String :Boolean :ID})


(defn- coercion-error
  ([message path]
   (coercion-error message path nil nil))
  ([message path loc]
   (coercion-error message path loc nil))
  ([message path loc cause]
   (let [data (cond-> {:grafir/error-kind :coercion
                       :path (vec path)
                       :extensions (cond-> {:code "BAD_USER_INPUT"}
                                     (seq path) (assoc :argumentPath (vec path)))}
                loc (assoc :locations [loc]))]
     (if cause
       (ex-info message data cause)
       (ex-info message data)))))


(defn check-domain!
  "Runs a compiled domain validator (explain-fn returns nil when valid or a
   vector of {:path [...] :message str} problems) on a coerced value. On
   failure throws a public BAD_USER_INPUT coercion error whose argumentPath is
   path and whose extensions carry the humanized :problems (each problem path
   is prefixed with path). Returns value when valid."
  [explain-fn value label path]
  (if-let [problems (when (and (ifn? explain-fn) (some? value))
                      (seq (explain-fn value)))]
    (let [path (vec path)
          problems (mapv (fn [p] (update p :path #(into path %))) problems)]
      (throw (ex-info (str "Invalid value for " label ": "
                           (apply str (interpose "; "
                                                 (map (fn [{p :path msg :message}]
                                                        (if (seq p)
                                                          (str (apply str (interpose "." p)) " " msg)
                                                          msg))
                                                      problems))))
                      {:grafir/error-kind :coercion
                       :grafir/public? true
                       :path path
                       :extensions (cond-> {:code "BAD_USER_INPUT"
                                            :problems problems}
                                     (seq path) (assoc :argumentPath path))})))
    value))


(defn ast-type->edn
  "Converts a parser Type AST node to a Grafir EDN type expression.
   Passes already-normalized EDN type expressions through unchanged."
  [t]
  (cond
    (keyword? t) t
    (string? t) (keyword t)
    (vector? t) (let [[tag inner] t]
                  [tag (ast-type->edn inner)])
    (map? t) (case (:kind t)
               :named-type (keyword (:name t))
               :list-type [:list (ast-type->edn (:type t))]
               :non-null-type [:non-null (ast-type->edn (:type t))]
               (throw (coercion-error (str "Unknown AST type node: " (pr-str t)) [] (:loc t))))
    :else
    (throw (coercion-error (str "Invalid type expression: " (pr-str t)) []))))


(defn- non-null-type?
  [type-expr]
  (and (vector? type-expr) (= :non-null (first type-expr))))


(defn- list-type?
  [type-expr]
  (and (vector? type-expr) (= :list (first type-expr))))


(defn- lookup-type
  [schema type-kw]
  (let [type-str (name type-kw)]
    (or (get-in schema [:types type-kw])
        (get-in schema [:types type-str])
        (when-let [scalar-def (or (get-in schema [:scalars type-kw])
                                  (get-in schema [:scalars type-str]))]
          (assoc scalar-def :kind :scalar :name type-kw)))))


(defn- enum-value-set
  [type-def]
  (let [vals (:values type-def)]
    (cond
      (map? vals) (into #{} (map name) (keys vals))
      (coll? vals) (into #{}
                         (map (fn [v]
                                (cond
                                  (map? v) (name (:name v))
                                  (keyword? v) (name v)
                                  (string? v) v
                                  :else (str v))))
                         vals)
      :else #{})))


(defn- enum-result
  "Returns the coerced representation of enum value name s: a keyword when the
   schema declares :enum-values :keyword, otherwise the string (default)."
  [schema s]
  (if (= :keyword (:enum-values schema))
    (keyword s)
    s))


(defn- one-of-input?
  [type-def]
  (boolean
    (or (:one-of? type-def)
        (some (fn [d]
                (let [dname (cond
                              (map? d) (:name d)
                              (keyword? d) (name d)
                              (string? d) d)]
                  (= "oneOf" (when dname (name dname)))))
              (:directives type-def)))))


(defn- input-fields-map
  "Normalizes an input object's :fields into a map of string-field-name -> {:key kw :def field-def}."
  [type-def]
  (let [fields (:fields type-def)]
    (cond
      (map? fields)
      (reduce-kv (fn [acc k v]
                   (let [s (name k)
                         kw (keyword s)]
                     (assoc acc s {:key kw :def v})))
                 {}
                 fields)

      (sequential? fields)
      (reduce (fn [acc f]
                (let [s (name (:name f))
                      kw (keyword s)]
                  (assoc acc s {:key kw :def f})))
              {}
              fields)

      :else {})))


(defn- has-default?
  [field-def]
  (if (contains? field-def :has-default?)
    (boolean (:has-default? field-def))
    (or (contains? field-def :default)
        (and (contains? field-def :default-value)
             (some? (:default-value field-def))))))


(defn- valid-int32?
  [v]
  (and (integer? v)
       (>= v int32-min)
       (<= v int32-max)))


(defn- integral-value
  "The integer a runtime variable value denotes, or nil. Serializations such as
   JSON do not distinguish 1 from 1.0, so GraphQL interprets a number with an
   empty fractional part as an integer input value."
  [v]
  (cond
    (integer? v) v
    (or (decimal? v)
        (and (float? v) (Double/isFinite (double v))))
    (let [n (bigint v)]
      (when (== n v) n))
    :else nil))


(defn- valid-finite-number?
  [v]
  (and (number? v)
       (Double/isFinite (double v))))


(defn- invoke-custom-scalar-fn
  [f arg scalar-name phase path loc]
  (when-not (ifn? f)
    (throw (coercion-error (str "Custom scalar " (name scalar-name) " does not define " phase)
                           path loc)))
  (try
    (let [res (f arg)]
      (when (= res :grafir/invalid)
        (throw (coercion-error (str "Invalid value for custom scalar " (name scalar-name))
                               path loc)))
      res)
    (catch clojure.lang.ExceptionInfo e
      (if (= :coercion (:grafir/error-kind (ex-data e)))
        (throw e)
        (throw (coercion-error (str "Invalid value for custom scalar " (name scalar-name)
                                    ": " (.getMessage e))
                               path loc e))))
    (catch Exception e
      (throw (coercion-error (str "Invalid value for custom scalar " (name scalar-name)
                                  ": " (.getMessage e))
                             path loc e)))))


;; ---------------------------------------------------------------------------
;; Literal AST Coercion
;; ---------------------------------------------------------------------------

(declare coerce-literal*
         coerce-input-value*)


(declare normalize-default)


(defn- resolve-field-default
  [schema field-type field-def path]
  (cond
    (contains? field-def :default)
    (normalize-default schema field-type (:default field-def))

    (and (contains? field-def :default-value)
         (some? (:default-value field-def)))
    (let [dv (:default-value field-def)]
      (if (and (map? dv) (:kind dv))
        (coerce-literal* schema field-type dv {} path)
        dv))

    :else nil))


(defn- coerce-builtin-literal
  [scalar-kw ast-node path]
  (let [kind (:kind ast-node)
        loc (:loc ast-node)]
    (case scalar-kw
      :Int
      (if (and (= kind :int) (valid-int32? (:value ast-node)))
        (long (:value ast-node))
        (throw (coercion-error (str "Expected 32-bit Int literal, got " (name kind)
                                    (when (= kind :int) (str " (" (:raw ast-node) ")")))
                               path loc)))

      :Float
      (if (and (or (= kind :float) (= kind :int))
               (valid-finite-number? (:value ast-node)))
        (double (:value ast-node))
        (throw (coercion-error (str "Expected finite Float literal, got " (name kind))
                               path loc)))

      :String
      (if (= kind :string)
        (:value ast-node)
        (throw (coercion-error (str "Expected String literal, got " (name kind))
                               path loc)))

      :Boolean
      (if (= kind :boolean)
        (:value ast-node)
        (throw (coercion-error (str "Expected Boolean literal, got " (name kind))
                               path loc)))

      :ID
      (case kind
        :string (:value ast-node)
        :int (or (:raw ast-node) (str (:value ast-node)))
        (throw (coercion-error (str "Expected ID literal (String or Int), got " (name kind))
                               path loc))))))


(declare coerce-input-object-literal*)


(defn- coerce-input-object-literal
  [schema type-kw type-def ast-node variable-values path]
  (check-domain! (:malli/explain type-def)
                 (coerce-input-object-literal* schema type-kw type-def ast-node variable-values path)
                 (str "input " (name type-kw))
                 path))


(defn- coerce-input-object-literal*
  [schema type-kw type-def ast-node variable-values path]
  (let [loc (:loc ast-node)]
    (when (not= (:kind ast-node) :object)
      (throw (coercion-error (str "Expected input object " (name type-kw) ", got " (name (:kind ast-node)))
                             path loc)))
    (let [schema-fields (input-fields-map type-def)
          one-of? (one-of-input? type-def)
          ;; Collect AST fields and reject duplicates & unknown fields
          provided (reduce (fn [acc {:keys [name value] :as field-node}]
                             (when (contains? acc name)
                               (throw (coercion-error (str "Duplicate input field '" name "' on " (clojure.core/name type-kw))
                                                      (conj path name) (:loc field-node))))
                             (when-not (contains? schema-fields name)
                               (throw (coercion-error (str "Unknown input field '" name "' on " (clojure.core/name type-kw))
                                                      (conj path name) (:loc field-node))))
                             (assoc acc name value))
                           {}
                           (:fields ast-node))]
      (when one-of?
        ;; For @oneOf, count fields that are actually provided (absent variable counts as not provided)
        (let [present-entries (filter (fn [[_ v-node]]
                                        (if (= (:kind v-node) :variable)
                                          (contains? variable-values (:name v-node))
                                          true))
                                      provided)]
          (when (not= (count present-entries) 1)
            (throw (coercion-error
                     (str "@oneOf input object " (name type-kw) " must specify exactly one field, got "
                          (count present-entries))
                     path loc)))))
      (reduce-kv
        (fn [acc field-name {:keys [key def]}]
          (let [field-type (ast-type->edn (:type def))
                field-path (conj path field-name)]
            (if-let [val-node (get provided field-name)]
              (if (and (= (:kind val-node) :variable)
                       (not (contains? variable-values (:name val-node))))
                ;; Variable not provided: treat field as omitted
                (cond
                  (has-default? def)
                  (assoc acc key (resolve-field-default schema field-type def field-path))

                  (non-null-type? field-type)
                  (throw (coercion-error (str "Missing required field '" field-name "' on " (name type-kw))
                                         field-path (:loc val-node)))

                  :else acc)
                (let [coerced (coerce-literal* schema field-type val-node variable-values field-path)]
                  (when (and one-of? (nil? coerced))
                    (throw (coercion-error
                             (str "@oneOf input object " (name type-kw) " field '" field-name "' must be non-null")
                             field-path (:loc val-node))))
                  (assoc acc key coerced)))
              ;; Field omitted from object literal
              (cond
                (has-default? def)
                (assoc acc key (resolve-field-default schema field-type def field-path))

                (non-null-type? field-type)
                (throw (coercion-error (str "Missing required field '" field-name "' on " (name type-kw))
                                       field-path loc))

                :else acc))))
        {}
        schema-fields))))


(defn- check-coerced-variable-value
  "Validates non-null constraints on an already-coerced variable value against
   type-expr without re-running custom scalar :parse-value or domain validators."
  [schema type-expr value path loc]
  (let [type-expr (ast-type->edn type-expr)]
    (cond
      (non-null-type? type-expr)
      (if (nil? value)
        (throw (coercion-error "Expected non-null value, got null" path loc))
        (check-coerced-variable-value schema (second type-expr) value path loc))

      (nil? value)
      nil

      (list-type? type-expr)
      (let [inner-type (second type-expr)]
        (if (sequential? value)
          (vec (map-indexed (fn [idx item]
                              (check-coerced-variable-value schema inner-type item (conj path idx) loc))
                            value))
          [(check-coerced-variable-value schema inner-type value (conj path 0) loc)]))

      :else
      (let [type-def (when-not (contains? built-in-scalars type-expr)
                       (lookup-type schema type-expr))]
        (if (and type-def (= :input-object (:kind type-def)) (map? value))
          (do
            (doseq [[field-name {:keys [key def]}] (input-fields-map type-def)]
              (let [field-type (ast-type->edn (:type def))
                    field-path (conj path field-name)
                    has-key? (or (contains? value key) (contains? value field-name))
                    fv (cond
                         (contains? value key) (get value key)
                         (contains? value field-name) (get value field-name)
                         :else nil)]
                (if has-key?
                  (check-coerced-variable-value schema field-type fv field-path loc)
                  (when (and (non-null-type? field-type) (not (has-default? def)))
                    (throw (coercion-error (str "Missing required field '" field-name "' on " (name type-expr))
                                           field-path loc))))))
            value)
          value)))))


(defn- coerce-literal*
  [schema type-expr ast-node variable-values path]
  (let [type-expr (ast-type->edn type-expr)
        loc (:loc ast-node)]
    (cond
      ;; Variable reference inside literal
      (= (:kind ast-node) :variable)
      (let [var-name (:name ast-node)]
        (if (contains? variable-values var-name)
          (let [v (get variable-values var-name)]
            (if (nil? v)
              (if (non-null-type? type-expr)
                (throw (coercion-error (str "Variable '$" var-name "' is null for non-null type")
                                       path loc))
                nil)
              (check-coerced-variable-value schema type-expr v path loc)))
          (if (non-null-type? type-expr)
            (throw (coercion-error (str "Variable '$" var-name "' is missing for non-null type")
                                   path loc))
            nil)))

      ;; Non-Null wrapper
      (non-null-type? type-expr)
      (if (= (:kind ast-node) :null)
        (throw (coercion-error "Expected non-null value, got null" path loc))
        (coerce-literal* schema (second type-expr) ast-node variable-values path))

      ;; Nullable null literal
      (= (:kind ast-node) :null)
      nil

      ;; List wrapper (with single-item-to-list coercion)
      (list-type? type-expr)
      (let [inner-type (second type-expr)]
        (if (= (:kind ast-node) :list)
          (vec (map-indexed (fn [idx item-node]
                              (coerce-literal* schema inner-type item-node variable-values (conj path idx)))
                            (:values ast-node)))
          [(coerce-literal* schema inner-type ast-node variable-values (conj path 0))]))

      ;; Built-in scalars
      (contains? built-in-scalars type-expr)
      (coerce-builtin-literal type-expr ast-node path)

      ;; Named schema types (custom scalar, enum, input object)
      :else
      (let [type-def (lookup-type schema type-expr)]
        (when-not type-def
          (throw (coercion-error (str "Unknown input type: " (name type-expr)) path loc)))
        (case (:kind type-def)
          :scalar
          (invoke-custom-scalar-fn (:parse-literal type-def) ast-node type-expr :parse-literal path loc)

          :enum
          (if (= (:kind ast-node) :enum)
            (let [valid-vals (enum-value-set type-def)
                  v (:value ast-node)]
              (if (contains? valid-vals v)
                (enum-result schema v)
                (throw (coercion-error (str "Invalid enum value '" v "' for enum " (name type-expr))
                                       path loc))))
            (throw (coercion-error (str "Expected enum literal for " (name type-expr) ", got " (name (:kind ast-node)))
                                   path loc)))

          :input-object
          (coerce-input-object-literal schema type-expr type-def ast-node variable-values path)

          (throw (coercion-error (str "Type " (name type-expr) " is not a valid input type") path loc)))))))


(defn coerce-literal
  "Coerces a GraphQL AST value node against type-expr in schema.
   Optional variable-values is a map of variable-name-string -> coerced value."
  ([schema type-expr ast-node]
   (coerce-literal* schema type-expr ast-node {} []))
  ([schema type-expr ast-node variable-values]
   (coerce-literal* schema type-expr ast-node (or variable-values {}) []))
  ([schema type-expr ast-node variable-values path]
   (coerce-literal* schema type-expr ast-node (or variable-values {}) (vec path))))


;; ---------------------------------------------------------------------------
;; Runtime Input Value Coercion
;; ---------------------------------------------------------------------------

(defn- coerce-builtin-value
  [scalar-kw value path]
  (case scalar-kw
    :Int
    (let [n (integral-value value)]
      (if (valid-int32? n)
        (long n)
        (throw (coercion-error (str "Expected 32-bit Int value, got " (pr-str value)) path))))

    :Float
    (if (valid-finite-number? value)
      (double value)
      (throw (coercion-error (str "Expected finite Float value, got " (pr-str value)) path)))

    :String
    (if (string? value)
      value
      (throw (coercion-error (str "Expected String value, got " (pr-str value)) path)))

    :Boolean
    (if (boolean? value)
      value
      (throw (coercion-error (str "Expected Boolean value, got " (pr-str value)) path)))

    :ID
    (cond
      (string? value) value
      (some? (integral-value value)) (str (integral-value value))
      :else (throw (coercion-error (str "Expected ID value (String or Int), got " (pr-str value)) path)))))


(declare coerce-input-object-value*)


(defn- coerce-input-object-value
  [schema type-kw type-def value path]
  (check-domain! (:malli/explain type-def)
                 (coerce-input-object-value* schema type-kw type-def value path)
                 (str "input " (name type-kw))
                 path))


(defn- coerce-input-object-value*
  [schema type-kw type-def value path]
  (when-not (map? value)
    (throw (coercion-error (str "Expected input object map for " (name type-kw) ", got " (pr-str value))
                           path)))
  (let [schema-fields (input-fields-map type-def)
        one-of? (one-of-input? type-def)
        ;; Normalize input map keys to strings and reject unknown fields
        provided (reduce-kv (fn [acc k v]
                              (let [s (if (keyword? k) (name k) (str k))]
                                (when-not (contains? schema-fields s)
                                  (throw (coercion-error (str "Unknown input field '" s "' on " (name type-kw))
                                                         (conj path s))))
                                (assoc acc s v)))
                            {}
                            value)]
    (when one-of?
      (when (not= (count provided) 1)
        (throw (coercion-error
                 (str "@oneOf input object " (name type-kw) " must specify exactly one field, got "
                      (count provided))
                 path))))
    (reduce-kv
      (fn [acc field-name {:keys [key def]}]
        (let [field-type (ast-type->edn (:type def))
              field-path (conj path field-name)]
          (if (contains? provided field-name)
            (let [raw-v (get provided field-name)
                  coerced (coerce-input-value* schema field-type raw-v field-path)]
              (when (and one-of? (nil? coerced))
                (throw (coercion-error
                         (str "@oneOf input object " (name type-kw) " field '" field-name "' must be non-null")
                         field-path)))
              (assoc acc key coerced))
            (cond
              (has-default? def)
              (assoc acc key (resolve-field-default schema field-type def field-path))

              (non-null-type? field-type)
              (throw (coercion-error (str "Missing required field '" field-name "' on " (name type-kw))
                                     field-path))

              :else acc))))
      {}
      schema-fields)))


(defn- coerce-input-value*
  [schema type-expr value path]
  (let [type-expr (ast-type->edn type-expr)]
    (cond
      (non-null-type? type-expr)
      (if (nil? value)
        (throw (coercion-error "Expected non-null value, got nil" path))
        (coerce-input-value* schema (second type-expr) value path))

      (nil? value)
      nil

      (list-type? type-expr)
      (let [inner-type (second type-expr)]
        (if (sequential? value)
          (vec (map-indexed (fn [idx item]
                              (coerce-input-value* schema inner-type item (conj path idx)))
                            value))
          [(coerce-input-value* schema inner-type value (conj path 0))]))

      (contains? built-in-scalars type-expr)
      (coerce-builtin-value type-expr value path)

      :else
      (let [type-def (lookup-type schema type-expr)]
        (when-not type-def
          (throw (coercion-error (str "Unknown input type: " (name type-expr)) path)))
        (case (:kind type-def)
          :scalar
          (invoke-custom-scalar-fn (:parse-value type-def) value type-expr :parse-value path nil)

          :enum
          (if (or (string? value) (keyword? value))
            (let [v (name value)
                  valid-vals (enum-value-set type-def)]
              (if (contains? valid-vals v)
                (enum-result schema v)
                (throw (coercion-error (str "Invalid enum value '" v "' for enum " (name type-expr))
                                       path))))
            (throw (coercion-error (str "Expected enum value for " (name type-expr) ", got " (pr-str value))
                                   path)))

          :input-object
          (coerce-input-object-value schema type-expr type-def value path)

          (throw (coercion-error (str "Type " (name type-expr) " is not a valid input type") path)))))))


(defn coerce-input-value
  "Coerces a runtime Clojure/JSON value against type-expr in schema."
  ([schema type-expr value]
   (coerce-input-value* schema type-expr value []))
  ([schema type-expr value path]
   (coerce-input-value* schema type-expr value (vec path))))


(defn- coerce-provided-variable
  [schema type-expr value path loc]
  (try
    (coerce-input-value* schema type-expr value path)
    (catch clojure.lang.ExceptionInfo e
      (let [data (ex-data e)]
        (if (and loc (= :coercion (:grafir/error-kind data)) (empty? (:locations data)))
          (throw (ex-info (ex-message e) (assoc data :locations [loc]) e))
          (throw e))))))


(defn coerce-variable-values
  "Coerces a raw variable map against an operation's variable-definitions AST.
   Returns a map keyed by variable name string."
  [schema variable-definitions raw-variables]
  (when (and (some? raw-variables) (not (map? raw-variables)))
    (throw (coercion-error "GraphQL variables must be a map" [])))
  (let [raw (or raw-variables {})]
    (reduce (fn [acc {:keys [name type default-value loc]}]
              (let [type-expr (ast-type->edn type)
                    var-kw (keyword name)
                    has-str? (contains? raw name)
                    has-kw? (contains? raw var-kw)
                    provided? (or has-str? has-kw?)]
                (if provided?
                  (let [v (if has-str? (get raw name) (get raw var-kw))]
                    (if (nil? v)
                      (if (non-null-type? type-expr)
                        (throw (coercion-error (str "Variable '$" name "' cannot be null")
                                               [name] loc))
                        (assoc acc name nil))
                      (assoc acc name (coerce-provided-variable schema type-expr v [name] loc))))
                  (cond
                    (some? default-value)
                    (assoc acc name (coerce-literal* schema type-expr default-value {} [name]))

                    (non-null-type? type-expr)
                    (throw (coercion-error (str "Variable '$" name "' of required type was not provided")
                                           [name] loc))

                    :else acc))))
            {}
            variable-definitions)))


;; ---------------------------------------------------------------------------
;; Declared Default Normalization
;; ---------------------------------------------------------------------------

(defn normalize-default
  "Normalizes a schema-declared :default value of type type-expr so it matches
   the representation of coerced client input: enum values (declared as
   keywords or strings) follow the schema's :enum-values mode, list defaults
   are vectors, and input object defaults use keyword keys with nested field
   defaults applied. Built-in and custom scalar values pass through unchanged,
   so custom scalar parse functions never run on declared defaults."
  [schema type-expr value]
  (let [type-expr (ast-type->edn type-expr)]
    (cond
      (nil? value) nil
      (non-null-type? type-expr) (normalize-default schema (second type-expr) value)

      (list-type? type-expr)
      (if (sequential? value)
        (mapv #(normalize-default schema (second type-expr) %) value)
        [(normalize-default schema (second type-expr) value)])

      (contains? built-in-scalars type-expr) value

      :else
      (let [type-def (lookup-type schema type-expr)]
        (case (:kind type-def)
          :enum (if (or (keyword? value) (string? value))
                  (enum-result schema (name value))
                  value)
          :input-object
          (if (map? value)
            (let [provided (into {} (map (fn [[k v]] [(name k) v])) value)]
              (reduce-kv
                (fn [acc field-name {:keys [key def]}]
                  (let [field-type (ast-type->edn (:type def))]
                    (cond
                      (contains? provided field-name)
                      (assoc acc key (normalize-default schema field-type (get provided field-name)))

                      (and (has-default? def) (contains? def :default))
                      (assoc acc key (normalize-default schema field-type (:default def)))

                      :else acc)))
                {}
                (input-fields-map type-def)))
            value)
          value)))))


;; ---------------------------------------------------------------------------
;; Scalar Output Serialization
;; ---------------------------------------------------------------------------

(defn- serialize-builtin-scalar
  [scalar-kw value]
  (case scalar-kw
    :Int
    (if (valid-int32? value)
      (long value)
      (throw (coercion-error (str "Cannot serialize " (pr-str value) " as 32-bit Int") [])))

    :Float
    (if (valid-finite-number? value)
      (double value)
      (throw (coercion-error (str "Cannot serialize " (pr-str value) " as finite Float") [])))

    :String
    (if (string? value)
      value
      (throw (coercion-error (str "Cannot serialize " (pr-str value) " as String") [])))

    :Boolean
    (if (boolean? value)
      value
      (throw (coercion-error (str "Cannot serialize " (pr-str value) " as Boolean") [])))

    :ID
    (cond
      (string? value) value
      (integer? value) (str value)
      (uuid? value) (str value)
      :else (throw (coercion-error (str "Cannot serialize " (pr-str value) " as ID") [])))))


(defn serialize-scalar
  "Serializes an output value for a built-in or custom scalar.
   2-arity: (serialize-scalar scalar-def-or-kw value)
   3-arity: (serialize-scalar schema scalar-name value)"
  ([scalar-def value]
   (if (nil? value)
     nil
     (cond
       (or (keyword? scalar-def) (string? scalar-def))
       (let [kw (keyword scalar-def)]
         (if (contains? built-in-scalars kw)
           (serialize-builtin-scalar kw value)
           (throw (coercion-error (str "Unknown built-in scalar: " (name kw)) []))))

       (map? scalar-def)
       (let [sname (or (:name scalar-def) :CustomScalar)]
         (if (contains? built-in-scalars (keyword sname))
           (serialize-builtin-scalar (keyword sname) value)
           (invoke-custom-scalar-fn (:serialize scalar-def) value sname :serialize [] nil)))

       :else
       (throw (coercion-error (str "Invalid scalar definition: " (pr-str scalar-def)) [])))))
  ([schema scalar-name value]
   (if (nil? value)
     nil
     (let [kw (keyword scalar-name)]
       (if (contains? built-in-scalars kw)
         (serialize-builtin-scalar kw value)
         (let [sdef (lookup-type schema kw)]
           (when-not (and sdef (= (:kind sdef) :scalar))
             (throw (coercion-error (str "Unknown scalar: " (name kw)) [])))
           (serialize-scalar (assoc sdef :name kw) value)))))))
