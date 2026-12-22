(ns grafir.gql.sdl-printer
  "Deterministic GraphQL September 2026 SDL printer for compiled schemas."
  (:require
    [clojure.string :as str]
    [grafir.gql.coerce :as coerce]))


(set! *warn-on-reflection* true)


(def ^:private built-in-scalar-names
  #{"Int" "Float" "String" "Boolean" "ID"})


(def ^:private built-in-directive-names
  #{"include" "skip" "deprecated" "specifiedBy" "oneOf"})


(defn- escape-string-literal
  [^String s]
  (let [sb (StringBuilder. "\"")
        n (.length s)]
    (dotimes [i n]
      (let [c (.charAt s i)
            code (int c)]
        (case c
          \" (.append sb "\\\"")
          \\ (.append sb "\\\\")
          \backspace (.append sb "\\b")
          \formfeed (.append sb "\\f")
          \newline (.append sb "\\n")
          \return (.append sb "\\r")
          \tab (.append sb "\\t")
          (if (< code 0x0020)
            (.append sb (format "\\u%04x" code))
            (.append sb c)))))
    (.append sb \")
    (.toString sb)))


(defn- blank-gql-line?
  [^String s]
  (let [n (.length s)]
    (loop [i 0]
      (if (< i n)
        (let [c (.charAt s i)]
          (if (or (= c \space) (= c \tab))
            (recur (unchecked-inc i))
            false))
        true))))


(defn- block-string-safe?
  "Returns true when s can be printed as a GraphQL block string and parsed back
   via BlockStringValue(rawValue) identically without loss of leading/trailing
   blank lines, common indentation, blank-line whitespace, CR, or control chars."
  [^String s]
  (let [n (.length s)]
    (and (pos? n)
         (loop [i 0]
           (if (< i n)
             (let [c (.charAt s i)
                   code (int c)]
               (if (or (>= code 0x0020) (= c \newline) (= c \tab))
                 (recur (unchecked-inc i))
                 false))
             true))
         (let [lines (str/split s #"\n" -1)
               cnt (count lines)]
           (and (not (blank-gql-line? (nth lines 0)))
                (not (blank-gql-line? (nth lines (dec cnt))))
                (every? (fn [^String l]
                          (if (blank-gql-line? l)
                            (.isEmpty l)
                            true))
                        lines)
                (boolean
                  (some (fn [^String l]
                          (and (not (.isEmpty l))
                               (let [c0 (.charAt l 0)]
                                 (and (not= c0 \space) (not= c0 \tab)))))
                        lines)))))))


(defn- format-block-string
  [^String s indent]
  (if-not (block-string-safe? s)
    (str indent (escape-string-literal s))
    (let [escaped (str/replace s "\"\"\"" "\\\"\"\"")
          lines (str/split escaped #"\n" -1)]
      (if (and (= (count lines) 1)
               (not (str/ends-with? escaped "\""))
               (not (str/ends-with? escaped "\\")))
        (str indent "\"\"\"" escaped "\"\"\"")
        (let [body (str/join "\n" (map (fn [^String l]
                                         (if (.isEmpty l)
                                           ""
                                           (str indent l)))
                                       lines))]
          (str indent "\"\"\"\n" body "\n" indent "\"\"\""))))))


(defn- format-description
  [desc indent]
  (when (string? desc)
    (str (format-block-string desc indent) "\n")))


(defn print-type
  "Formats a Grafir EDN type expression (or parser Type AST node) as GraphQL SDL."
  [type-expr]
  (let [t (coerce/ast-type->edn type-expr)]
    (cond
      (keyword? t) (name t)
      (vector? t)
      (let [[tag inner] t]
        (case tag
          :non-null (str (print-type inner) "!")
          :list (str "[" (print-type inner) "]")
          (throw (ex-info (str "Unknown type wrapper: " tag) {:type type-expr}))))
      :else
      (throw (ex-info (str "Invalid type expression: " (pr-str type-expr)) {:type type-expr})))))


(declare print-value)


(defn print-ast-value
  "Formats a GraphQL constant Value AST node as GraphQL SDL."
  [ast-node]
  (case (:kind ast-node)
    :int (or (:raw ast-node) (str (:value ast-node)))
    :float (or (:raw ast-node) (str (:value ast-node)))
    :string (escape-string-literal (:value ast-node))
    :boolean (if (:value ast-node) "true" "false")
    :null "null"
    :enum (:value ast-node)
    :list (str "[" (str/join ", " (map print-ast-value (:values ast-node))) "]")
    :object (str "{"
                 (str/join ", "
                           (map (fn [{:keys [name value]}]
                                  (str name ": " (print-ast-value value)))
                                (:fields ast-node)))
                 "}")
    (throw (ex-info (str "Cannot print AST value node: " (pr-str ast-node)) {:ast ast-node}))))


(defn print-value
  "Formats a Clojure constant value (or AST value node) for SDL defaults and directive arguments.
   When type-expr is supplied and names an enum type in schema, string/keyword values print as enum literals."
  ([v]
   (print-value v nil nil))
  ([v schema type-expr]
   (cond
     (and (map? v) (:kind v))
     (print-ast-value v)

     (nil? v) "null"
     (boolean? v) (if v "true" "false")
     (integer? v) (str v)
     (float? v) (str v)
     (decimal? v) (str v)
     (string? v)
     (let [inner (when type-expr
                   (let [t (coerce/ast-type->edn type-expr)]
                     (if (and (vector? t) (= :non-null (first t)))
                       (second t)
                       t)))
           tdef (when (and schema (keyword? inner))
                  (or (get-in schema [:types inner])
                      (get-in schema [:types (name inner)])))]
       (if (= :enum (:kind tdef))
         v
         (escape-string-literal v)))

     (keyword? v) (name v)

     (sequential? v)
     (let [inner (when type-expr
                   (let [t (coerce/ast-type->edn type-expr)
                         unwrapped (if (and (vector? t) (= :non-null (first t))) (second t) t)]
                     (when (and (vector? unwrapped) (= :list (first unwrapped)))
                       (second unwrapped))))]
       (str "[" (str/join ", " (map #(print-value % schema inner) v)) "]"))

     (map? v)
     (let [inner (when type-expr
                   (let [t (coerce/ast-type->edn type-expr)]
                     (if (and (vector? t) (= :non-null (first t))) (second t) t)))
           tdef (when (and schema (keyword? inner))
                  (or (get-in schema [:types inner])
                      (get-in schema [:types (name inner)])))
           field-types (when (= :input-object (:kind tdef))
                         (let [fs (:fields tdef)]
                           (cond
                             (map? fs) (reduce-kv (fn [m k fd] (assoc m (name k) (:type fd))) {} fs)
                             (sequential? fs) (reduce (fn [m fd] (assoc m (name (:name fd)) (:type fd))) {} fs)
                             :else nil)))
           entries (sort-by (comp name key) v)]
       (str "{"
            (str/join ", "
                      (map (fn [[k val]]
                             (let [fname (name k)]
                               (str fname ": " (print-value val schema (get field-types fname)))))
                           entries))
            "}"))

     :else
     (escape-string-literal (str v)))))


(defn- format-directive-application
  [d]
  (let [dname (cond
                (map? d) (name (:name d))
                (keyword? d) (name d)
                (string? d) d
                :else (str d))
        args (when (map? d)
               (or (:args d) (:arguments d)))]
    (str "@" dname
         (when (seq args)
           (let [arg-strs (cond
                            (map? args)
                            (map (fn [[k v]]
                                   (str (name k) ": " (print-value v)))
                                 (sort-by (comp name key) args))

                            (sequential? args)
                            (map (fn [{:keys [name value]}]
                                   (str (clojure.core/name name) ": " (print-value value)))
                                 args))]
             (str "(" (str/join ", " arg-strs) ")"))))))


(defn- has-directive?
  [directives target-name]
  (boolean
    (some (fn [d]
            (let [dname (cond
                          (map? d) (name (:name d))
                          (keyword? d) (name d)
                          (string? d) d)]
              (= target-name dname)))
          directives)))


(defn- format-directives
  [directives]
  (when (seq directives)
    (str " " (str/join " " (map format-directive-application directives)))))


(defn- with-deprecated-directive
  [item]
  (let [dirs (vec (:directives item))
        dep (:deprecated item)
        reason (or (:deprecation-reason item)
                   (when (string? dep) dep))]
    (if (and (or dep reason)
             (not (has-directive? dirs "deprecated")))
      (conj dirs (if reason
                   {:name "deprecated" :args {:reason reason}}
                   {:name "deprecated"}))
      dirs)))


(defn- normalize-named-entries
  "Normalizes a map or sequence of named definitions into a deterministic vector of [name-str def-map]."
  [entries]
  (cond
    (map? entries)
    (->> entries
         (map (fn [[k v]] [(name k) (if (map? v) v {:name (name k)})]))
         (sort-by first)
         vec)

    (sequential? entries)
    (->> entries
         (map (fn [item]
                (if (map? item)
                  [(name (:name item)) item]
                  [(name item) {:name (name item)}])))
         vec)

    :else []))


(defn- exposed-field?
  [[field-name field-def]]
  (and (not (str/starts-with? field-name "__"))
       (not (:internal? field-def))
       (not (false? (:exposed? field-def)))))


(defn- format-input-value
  [schema [arg-name arg-def] indent]
  (let [dirs (with-deprecated-directive arg-def)
        has-def? (if (contains? arg-def :has-default?)
                   (and (true? (:has-default? arg-def))
                        (contains? arg-def :default))
                   (or (contains? arg-def :default)
                       (and (contains? arg-def :default-value)
                            (some? (:default-value arg-def)))))
        def-val (if (contains? arg-def :default)
                  (:default arg-def)
                  (:default-value arg-def))]
    (str (format-description (:description arg-def) indent)
         indent arg-name ": " (print-type (:type arg-def))
         (when has-def?
           (str " = " (print-value def-val schema (:type arg-def))))
         (format-directives dirs))))


(defn- format-arguments
  [schema args indent]
  (let [entries (normalize-named-entries args)]
    (when (seq entries)
      (let [any-desc? (some (comp :description second) entries)]
        (if (and (not any-desc?) (<= (count entries) 3))
          (str "("
               (str/join ", " (map #(format-input-value schema % "") entries))
               ")")
          (str "(\n"
               (str/join "\n" (map #(format-input-value schema % (str indent "  ")) entries))
               "\n" indent ")"))))))


(defn- format-field
  [schema [field-name field-def]]
  (let [dirs (with-deprecated-directive field-def)
        args (or (:args field-def) (:arguments field-def))]
    (str (format-description (:description field-def) "  ")
         "  " field-name
         (format-arguments schema args "  ")
         ": " (print-type (:type field-def))
         (format-directives dirs))))


(defn- infer-type-kind
  [type-def]
  (or (:kind type-def)
      (cond
        (:fields type-def) :object
        (:values type-def) :enum
        (:types type-def) :union
        (or (:parse-literal type-def) (:parse-value type-def) (:serialize type-def)) :scalar
        :else :object)))


(defn- format-scalar
  [type-name type-def]
  (let [url (or (:specified-by-url type-def) (:specified-by type-def))
        dirs (cond-> (vec (:directives type-def))
               (and (string? url)
                    (not (has-directive? (:directives type-def) "specifiedBy")))
               (conj {:name "specifiedBy" :args {:url url}}))]
    (str (format-description (:description type-def) "")
         "scalar " type-name
         (format-directives dirs))))


(defn- format-object-or-interface
  [schema kw type-name type-def]
  (let [ifaces (map name (:interfaces type-def))
        fields (filter exposed-field? (normalize-named-entries (:fields type-def)))]
    (str (format-description (:description type-def) "")
         kw " " type-name
         (when (seq ifaces)
           (str " implements " (str/join " & " ifaces)))
         (format-directives (:directives type-def))
         (when (seq fields)
           (str " {\n"
                (str/join "\n" (map #(format-field schema %) fields))
                "\n}")))))


(defn- format-union
  [type-name type-def]
  (let [members (map name (or (:types type-def) (:members type-def)))]
    (str (format-description (:description type-def) "")
         "union " type-name
         (format-directives (:directives type-def))
         (when (seq members)
           (str " = " (str/join " | " members))))))


(defn- format-enum
  [type-name type-def]
  (let [vals (normalize-named-entries (:values type-def))]
    (str (format-description (:description type-def) "")
         "enum " type-name
         (format-directives (:directives type-def))
         (when (seq vals)
           (str " {\n"
                (str/join "\n"
                          (map (fn [[vname vdef]]
                                 (let [dirs (with-deprecated-directive vdef)]
                                   (str (format-description (:description vdef) "  ")
                                        "  " vname
                                        (format-directives dirs))))
                               vals))
                "\n}")))))


(defn- format-input-object
  [schema type-name type-def]
  (let [dirs (cond-> (vec (:directives type-def))
               (and (:one-of? type-def)
                    (not (has-directive? (:directives type-def) "oneOf")))
               (conj {:name "oneOf"}))
        fields (filter exposed-field? (normalize-named-entries (:fields type-def)))]
    (str (format-description (:description type-def) "")
         "input " type-name
         (format-directives dirs)
         (when (seq fields)
           (str " {\n"
                (str/join "\n" (map #(format-input-value schema % "  ") fields))
                "\n}")))))


(defn- format-directive-definition
  [schema [dir-name dir-def]]
  (let [args (or (:args dir-def) (:arguments dir-def))
        locs (map name (:locations dir-def))]
    (str (format-description (:description dir-def) "")
         "directive @" dir-name
         (format-arguments schema args "")
         (when (:repeatable? dir-def) " repeatable")
         (format-directives (:directives dir-def))
         " on " (str/join " | " locs))))


(defn- format-schema-block
  [schema]
  (let [query-type (some-> (or (get-in schema [:schema :query]) (:query-type schema)) name)
        mutation-type (some-> (or (get-in schema [:schema :mutation]) (:mutation-type schema)) name)
        desc (or (get-in schema [:schema :description]) (:description schema))
        dirs (or (get-in schema [:schema :directives]) (:schema-directives schema))
        custom-roots? (or (and query-type (not= query-type "Query"))
                          (and mutation-type (not= mutation-type "Mutation")))]
    (when (or custom-roots? desc (seq dirs))
      (let [ops (cond-> []
                  query-type (conj (str "  query: " query-type))
                  mutation-type (conj (str "  mutation: " mutation-type)))]
        (when (seq ops)
          (str (format-description desc "")
               "schema" (format-directives dirs) " {\n"
               (str/join "\n" ops)
               "\n}"))))))


(defn- collect-all-types
  [schema]
  (let [from-types (into {}
                         (map (fn [[k v]] [(name k) v]))
                         (:types schema))
        from-scalars (into {}
                           (map (fn [[k v]] [(name k) (assoc v :kind :scalar)]))
                           (:scalars schema))]
    (merge from-scalars from-types)))


(defn print-schema
  "Prints a compiled Grafir schema map as a deterministic, valid GraphQL September 2026 SDL string.
   Omits built-in scalars, built-in directives, introspection types (__*), and unexposed internal fields."
  [compiled-schema]
  (let [schema-block (format-schema-block compiled-schema)
        directives (->> (normalize-named-entries (:directives compiled-schema))
                        (remove (fn [[dname _]] (contains? built-in-directive-names dname)))
                        (sort-by first)
                        (map #(format-directive-definition compiled-schema %)))
        all-types (collect-all-types compiled-schema)
        type-blocks (->> all-types
                         (remove (fn [[tname _]]
                                   (or (str/starts-with? tname "__")
                                       (contains? built-in-scalar-names tname))))
                         (sort-by first)
                         (map (fn [[tname tdef]]
                                (case (infer-type-kind tdef)
                                  :scalar (format-scalar tname tdef)
                                  :object (format-object-or-interface compiled-schema "type" tname tdef)
                                  :interface (format-object-or-interface compiled-schema "interface" tname tdef)
                                  :union (format-union tname tdef)
                                  :enum (format-enum tname tdef)
                                  :input-object (format-input-object compiled-schema tname tdef)
                                  (format-object-or-interface compiled-schema "type" tname tdef)))))
        sections (concat (when schema-block [schema-block])
                         directives
                         type-blocks)]
    (if (seq sections)
      (str (str/join "\n\n" sections) "\n")
      "")))
