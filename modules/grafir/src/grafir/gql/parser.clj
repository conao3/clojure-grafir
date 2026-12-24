(ns grafir.gql.parser
  "GraphQL September 2026 recursive-descent parser for Executable Documents
   and Type System Documents / Extensions (SDL)."
  (:require
    [grafir.gql.lexer :as lexer]))


(set! *warn-on-reflection* true)


(def ^:private operation-types
  {"query" :query
   "mutation" :mutation
   "subscription" :subscription})


(def ^:private valid-directive-locations
  #{"QUERY"
    "MUTATION"
    "SUBSCRIPTION"
    "FIELD"
    "FRAGMENT_DEFINITION"
    "FRAGMENT_SPREAD"
    "INLINE_FRAGMENT"
    "VARIABLE_DEFINITION"
    "SCHEMA"
    "SCALAR"
    "OBJECT"
    "FIELD_DEFINITION"
    "ARGUMENT_DEFINITION"
    "INTERFACE"
    "UNION"
    "ENUM"
    "ENUM_VALUE"
    "INPUT_OBJECT"
    "INPUT_FIELD_DEFINITION"
    "DIRECTIVE_DEFINITION"})


(def default-opts
  "Default parser limits."
  {:max-parse-depth 128})


(defn- make-state
  [tokens opts]
  (let [max-depth (get opts :max-parse-depth (:max-parse-depth default-opts))]
    (when-not (pos-int? max-depth)
      (throw (ex-info (str "Invalid :max-parse-depth limit: " (pr-str max-depth))
                      {:grafir/error-kind :invalid-option
                       :limit :max-parse-depth})))
    {:tokens tokens
     :pos (volatile! 0)
     :depth (volatile! 0)
     :max-depth max-depth}))


(defn- enter-depth!
  [state loc]
  (let [d (vswap! (:depth state) inc)
        max-d (long (:max-depth state))]
    (when (> (long d) max-d)
      (throw (ex-info (str "Document nesting depth " d " exceeds maximum allowed parse depth of " max-d)
                      {:grafir/error-kind :limit
                       :grafir/limit-kind :max-parse-depth
                       :limit max-d
                       :actual d
                       :locations [loc]})))))


(defn- exit-depth!
  [state]
  (vswap! (:depth state) dec))


(defn- peek-tok
  ([state]
   (nth (:tokens state) @(:pos state)))
  ([state offset]
   (let [tokens (:tokens state)
         idx (+ (long @(:pos state)) (long offset))]
     (if (< idx (count tokens))
       (nth tokens idx)
       (peek tokens)))))


(defn- advance!
  [state]
  (let [tok (peek-tok state)]
    (when (not= (:kind tok) :eof)
      (vswap! (:pos state) inc))
    tok))


(defn- syntax-error
  [message loc]
  (ex-info message
           {:grafir/error-kind :syntax
            :locations [loc]}))


(defn- token-desc
  [tok]
  (case (:kind tok)
    :eof "EOF"
    :punctuator (str "'" (:value tok) "'")
    :name (str "Name '" (:value tok) "'")
    :int (str "Int '" (:value tok) "'")
    :float (str "Float '" (:value tok) "'")
    :string "String"
    (str (:kind tok))))


(defn- punct?
  [tok value]
  (and (= (:kind tok) :punctuator)
       (= (:value tok) value)))


(defn- keyword-tok?
  [tok value]
  (and (= (:kind tok) :name)
       (= (:value tok) value)))


(defn- expect-punct!
  [state value]
  (let [tok (peek-tok state)]
    (if (punct? tok value)
      (advance! state)
      (throw (syntax-error (str "Expected '" value "', found " (token-desc tok))
                           (:loc tok))))))


(defn- skip-punct!
  [state value]
  (when (punct? (peek-tok state) value)
    (advance! state)
    true))


(defn- expect-keyword!
  [state value]
  (let [tok (peek-tok state)]
    (if (keyword-tok? tok value)
      (advance! state)
      (throw (syntax-error (str "Expected '" value "', found " (token-desc tok))
                           (:loc tok))))))


(defn- skip-keyword!
  [state value]
  (when (keyword-tok? (peek-tok state) value)
    (advance! state)
    true))


(defn- expect-name!
  [state]
  (let [tok (peek-tok state)]
    (if (= (:kind tok) :name)
      (advance! state)
      (throw (syntax-error (str "Expected Name, found " (token-desc tok))
                           (:loc tok))))))


(defn- parse-int-number
  [^String raw]
  (try
    (Long/parseLong raw)
    (catch NumberFormatException _
      (BigInteger. raw))))


(defn- parse-description
  [state]
  (let [tok (peek-tok state)]
    (when (= (:kind tok) :string)
      (advance! state)
      tok)))


(declare parse-value-node
         parse-selection-set
         parse-directives)


;; ---------------------------------------------------------------------------
;; Values & Arguments
;; ---------------------------------------------------------------------------

(defn- parse-list-value
  [state const?]
  (let [start-tok (expect-punct! state "[")]
    (enter-depth! state (:loc start-tok))
    (try
      (let [values (loop [acc (transient [])]
                     (if (punct? (peek-tok state) "]")
                       (persistent! acc)
                       (recur (conj! acc (parse-value-node state const?)))))]
        (expect-punct! state "]")
        {:kind :list
         :values values
         :loc (:loc start-tok)})
      (finally
        (exit-depth! state)))))


(defn- parse-object-value
  [state const?]
  (let [start-tok (expect-punct! state "{")]
    (enter-depth! state (:loc start-tok))
    (try
      (let [fields (loop [acc (transient [])]
                     (if (punct? (peek-tok state) "}")
                       (persistent! acc)
                       (let [name-tok (expect-name! state)
                             _ (expect-punct! state ":")
                             val-node (parse-value-node state const?)]
                         (recur (conj! acc {:kind :object-field
                                            :name (:value name-tok)
                                            :value val-node
                                            :loc (:loc name-tok)})))))]
        (expect-punct! state "}")
        {:kind :object
         :fields fields
         :loc (:loc start-tok)})
      (finally
        (exit-depth! state)))))


(defn- parse-value-node
  [state const?]
  (let [tok (peek-tok state)]
    (case (:kind tok)
      :punctuator
      (case (:value tok)
        "[" (parse-list-value state const?)
        "{" (parse-object-value state const?)
        "$" (if const?
              (throw (syntax-error "Variables are not allowed in constant values" (:loc tok)))
              (let [start-tok (advance! state)
                    name-tok (expect-name! state)]
                {:kind :variable
                 :name (:value name-tok)
                 :loc (:loc start-tok)}))
        (throw (syntax-error (str "Unexpected " (token-desc tok) " in value") (:loc tok))))

      :int
      (do
        (advance! state)
        {:kind :int
         :value (parse-int-number (:value tok))
         :raw (:value tok)
         :loc (:loc tok)})

      :float
      (do
        (advance! state)
        {:kind :float
         :value (Double/parseDouble ^String (:value tok))
         :raw (:value tok)
         :loc (:loc tok)})

      :string
      (do
        (advance! state)
        {:kind :string
         :value (:value tok)
         :block? (boolean (:block? tok))
         :loc (:loc tok)})

      :name
      (do
        (advance! state)
        (case (:value tok)
          "true" {:kind :boolean :value true :loc (:loc tok)}
          "false" {:kind :boolean :value false :loc (:loc tok)}
          "null" {:kind :null :value nil :loc (:loc tok)}
          {:kind :enum :value (:value tok) :loc (:loc tok)}))

      (throw (syntax-error (str "Expected value, found " (token-desc tok)) (:loc tok))))))


(defn- parse-arguments
  [state const?]
  (if-not (punct? (peek-tok state) "(")
    []
    (do
      (advance! state)
      (when (punct? (peek-tok state) ")")
        (throw (syntax-error "Argument list cannot be empty" (:loc (peek-tok state)))))
      (let [args (loop [acc (transient [])]
                   (if (punct? (peek-tok state) ")")
                     (persistent! acc)
                     (let [name-tok (expect-name! state)
                           _ (expect-punct! state ":")
                           val-node (parse-value-node state const?)]
                       (recur (conj! acc {:kind :argument
                                          :name (:value name-tok)
                                          :value val-node
                                          :loc (:loc name-tok)})))))]
        (expect-punct! state ")")
        args))))


(defn- parse-directives
  [state const?]
  (if-not (punct? (peek-tok state) "@")
    []
    (loop [acc (transient [])]
      (if-not (punct? (peek-tok state) "@")
        (persistent! acc)
        (let [start-tok (advance! state)
              name-tok (expect-name! state)
              args (parse-arguments state const?)]
          (recur (conj! acc {:kind :directive
                             :name (:value name-tok)
                             :arguments args
                             :loc (:loc start-tok)})))))))


;; ---------------------------------------------------------------------------
;; Type References
;; ---------------------------------------------------------------------------

(defn- parse-type-ref
  [state]
  (let [tok (peek-tok state)
        base-type (if (punct? tok "[")
                    (let [start-tok (advance! state)]
                      (enter-depth! state (:loc start-tok))
                      (try
                        (let [inner (parse-type-ref state)
                              _ (expect-punct! state "]")]
                          {:kind :list-type
                           :type inner
                           :loc (:loc start-tok)})
                        (finally
                          (exit-depth! state))))
                    (let [name-tok (expect-name! state)]
                      {:kind :named-type
                       :name (:value name-tok)
                       :loc (:loc name-tok)}))]
    (if (skip-punct! state "!")
      {:kind :non-null-type
       :type base-type
       :loc (:loc base-type)}
      base-type)))


;; ---------------------------------------------------------------------------
;; Executable Definitions
;; ---------------------------------------------------------------------------

(defn- parse-fragment-name
  [state]
  (let [tok (expect-name! state)]
    (when (= (:value tok) "on")
      (throw (syntax-error "Fragment name cannot be 'on'" (:loc tok))))
    tok))


(defn- parse-fragment-or-inline
  [state]
  (let [start-tok (expect-punct! state "...")
        tok (peek-tok state)]
    (if (and (= (:kind tok) :name) (not= (:value tok) "on"))
      (let [name-tok (advance! state)
            dirs (parse-directives state false)]
        {:kind :fragment-spread
         :name (:value name-tok)
         :directives dirs
         :loc (:loc start-tok)})
      (let [type-cond (when (skip-keyword! state "on")
                        (:value (expect-name! state)))
            dirs (parse-directives state false)
            sel-set (parse-selection-set state)]
        {:kind :inline-fragment
         :type-condition type-cond
         :directives dirs
         :selection-set sel-set
         :loc (:loc start-tok)}))))


(defn- parse-field
  [state]
  (let [first-tok (expect-name! state)
        [alias-name field-name] (if (skip-punct! state ":")
                                  [(:value first-tok) (:value (expect-name! state))]
                                  [nil (:value first-tok)])
        args (parse-arguments state false)
        dirs (parse-directives state false)
        sel-set (when (punct? (peek-tok state) "{")
                  (parse-selection-set state))]
    {:kind :field
     :alias alias-name
     :name field-name
     :arguments args
     :directives dirs
     :selection-set sel-set
     :loc (:loc first-tok)}))


(defn- parse-selection-set
  [state]
  ;; GraphQL September 2026 allows empty selection sets `{}`.
  (let [start-tok (expect-punct! state "{")]
    (enter-depth! state (:loc start-tok))
    (try
      (let [selections (loop [acc (transient [])]
                         (if (punct? (peek-tok state) "}")
                           (persistent! acc)
                           (let [tok (peek-tok state)]
                             (cond
                               (punct? tok "...")
                               (recur (conj! acc (parse-fragment-or-inline state)))

                               (= (:kind tok) :name)
                               (recur (conj! acc (parse-field state)))

                               :else
                               (throw (syntax-error (str "Expected selection, found " (token-desc tok))
                                                    (:loc tok)))))))]
        (expect-punct! state "}")
        {:kind :selection-set
         :selections selections
         :loc (:loc start-tok)})
      (finally
        (exit-depth! state)))))


(defn- parse-variable-definitions
  [state]
  (if-not (punct? (peek-tok state) "(")
    []
    (do
      (advance! state)
      (when (punct? (peek-tok state) ")")
        (throw (syntax-error "Variable definitions list cannot be empty" (:loc (peek-tok state)))))
      (let [var-defs (loop [acc (transient [])]
                       (if (punct? (peek-tok state) ")")
                         (persistent! acc)
                         ;; September 2025+ spec allows descriptions on variable definitions.
                         (let [desc-tok (parse-description state)
                               dollar-tok (expect-punct! state "$")
                               name-tok (expect-name! state)
                               _ (expect-punct! state ":")
                               type-node (parse-type-ref state)
                               default-val (when (skip-punct! state "=")
                                             (parse-value-node state true))
                               dirs (parse-directives state true)]
                           (recur (conj! acc {:kind :variable-definition
                                              :name (:value name-tok)
                                              :description (:value desc-tok)
                                              :type type-node
                                              :default-value default-val
                                              :directives dirs
                                              :loc (:loc (or desc-tok dollar-tok))})))))]
        (expect-punct! state ")")
        var-defs))))


(defn- parse-operation-definition
  [state desc-tok]
  (let [tok (peek-tok state)]
    (if (punct? tok "{")
      (do
        (when desc-tok
          (throw (syntax-error "Shorthand query operation cannot have a description" (:loc desc-tok))))
        (let [sel-set (parse-selection-set state)]
          {:kind :operation-definition
           :operation :query
           :name nil
           :shorthand? true
           :description nil
           :variable-definitions []
           :directives []
           :selection-set sel-set
           :loc (:loc sel-set)}))
      (let [op-tok (advance! state)
            op-kw (get operation-types (:value op-tok))
            name-tok (when (= (:kind (peek-tok state)) :name)
                       (advance! state))
            var-defs (parse-variable-definitions state)
            dirs (parse-directives state false)
            sel-set (parse-selection-set state)]
        {:kind :operation-definition
         :operation op-kw
         :name (:value name-tok)
         :shorthand? false
         :description (:value desc-tok)
         :variable-definitions var-defs
         :directives dirs
         :selection-set sel-set
         :loc (:loc (or desc-tok op-tok))}))))


(defn- parse-fragment-definition
  [state desc-tok]
  (let [kw-tok (expect-keyword! state "fragment")
        name-tok (parse-fragment-name state)
        _ (expect-keyword! state "on")
        type-tok (expect-name! state)
        dirs (parse-directives state false)
        sel-set (parse-selection-set state)]
    {:kind :fragment-definition
     :name (:value name-tok)
     :description (:value desc-tok)
     :type-condition (:value type-tok)
     :directives dirs
     :selection-set sel-set
     :loc (:loc (or desc-tok kw-tok))}))


;; ---------------------------------------------------------------------------
;; Type System Definitions & Extensions (SDL)
;; ---------------------------------------------------------------------------

(defn- parse-input-value-definition
  [state]
  (let [desc-tok (parse-description state)
        name-tok (expect-name! state)
        _ (expect-punct! state ":")
        type-node (parse-type-ref state)
        default-val (when (skip-punct! state "=")
                      (parse-value-node state true))
        dirs (parse-directives state true)]
    {:kind :input-value-definition
     :name (:value name-tok)
     :description (:value desc-tok)
     :type type-node
     :default-value default-val
     :directives dirs
     :loc (:loc (or desc-tok name-tok))}))


(defn- parse-arguments-definition
  [state]
  (if-not (punct? (peek-tok state) "(")
    []
    (do
      (advance! state)
      (when (punct? (peek-tok state) ")")
        (throw (syntax-error "Arguments definition cannot be empty" (:loc (peek-tok state)))))
      (let [args (loop [acc (transient [])]
                   (if (punct? (peek-tok state) ")")
                     (persistent! acc)
                     (recur (conj! acc (parse-input-value-definition state)))))]
        (expect-punct! state ")")
        args))))


(defn- parse-fields-definition
  [state]
  (if-not (punct? (peek-tok state) "{")
    []
    (do
      (advance! state)
      (when (punct? (peek-tok state) "}")
        (throw (syntax-error "Fields definition cannot be empty" (:loc (peek-tok state)))))
      (let [fields (loop [acc (transient [])]
                     (if (punct? (peek-tok state) "}")
                       (persistent! acc)
                       (let [desc-tok (parse-description state)
                             name-tok (expect-name! state)
                             args (parse-arguments-definition state)
                             _ (expect-punct! state ":")
                             type-node (parse-type-ref state)
                             dirs (parse-directives state true)]
                         (recur (conj! acc {:kind :field-definition
                                            :name (:value name-tok)
                                            :description (:value desc-tok)
                                            :arguments args
                                            :type type-node
                                            :directives dirs
                                            :loc (:loc (or desc-tok name-tok))})))))]
        (expect-punct! state "}")
        fields))))


(defn- parse-implements-interfaces
  [state]
  (if-not (skip-keyword! state "implements")
    []
    (do
      (skip-punct! state "&")
      (loop [acc (transient [(:value (expect-name! state))])]
        (if (skip-punct! state "&")
          (recur (conj! acc (:value (expect-name! state))))
          (persistent! acc))))))


(defn- parse-operation-type-definitions
  [state]
  (expect-punct! state "{")
  (when (punct? (peek-tok state) "}")
    (throw (syntax-error "Schema operation types cannot be empty" (:loc (peek-tok state)))))
  (let [ops (loop [acc (transient [])]
              (if (punct? (peek-tok state) "}")
                (persistent! acc)
                (let [op-tok (expect-name! state)
                      op-kw (get operation-types (:value op-tok))]
                  (when-not op-kw
                    (throw (syntax-error (str "Expected operation type (query, mutation, subscription), found '"
                                              (:value op-tok) "'")
                                         (:loc op-tok))))
                  (expect-punct! state ":")
                  (let [type-tok (expect-name! state)]
                    (recur (conj! acc {:kind :operation-type-definition
                                       :operation op-kw
                                       :type (:value type-tok)
                                       :loc (:loc op-tok)}))))))]
    (expect-punct! state "}")
    ops))


(defn- parse-schema-definition
  [state desc-tok]
  (let [kw-tok (expect-keyword! state "schema")
        dirs (parse-directives state true)
        ops (parse-operation-type-definitions state)]
    {:kind :schema-definition
     :description (:value desc-tok)
     :directives dirs
     :operation-types ops
     :loc (:loc (or desc-tok kw-tok))}))


(defn- parse-scalar-type-definition
  [state desc-tok]
  (let [kw-tok (expect-keyword! state "scalar")
        name-tok (expect-name! state)
        dirs (parse-directives state true)]
    {:kind :scalar-type-definition
     :name (:value name-tok)
     :description (:value desc-tok)
     :directives dirs
     :loc (:loc (or desc-tok kw-tok))}))


(defn- parse-object-type-definition
  [state desc-tok]
  (let [kw-tok (expect-keyword! state "type")
        name-tok (expect-name! state)
        ifaces (parse-implements-interfaces state)
        dirs (parse-directives state true)
        fields (parse-fields-definition state)]
    {:kind :object-type-definition
     :name (:value name-tok)
     :description (:value desc-tok)
     :interfaces ifaces
     :directives dirs
     :fields fields
     :loc (:loc (or desc-tok kw-tok))}))


(defn- parse-interface-type-definition
  [state desc-tok]
  (let [kw-tok (expect-keyword! state "interface")
        name-tok (expect-name! state)
        ifaces (parse-implements-interfaces state)
        dirs (parse-directives state true)
        fields (parse-fields-definition state)]
    {:kind :interface-type-definition
     :name (:value name-tok)
     :description (:value desc-tok)
     :interfaces ifaces
     :directives dirs
     :fields fields
     :loc (:loc (or desc-tok kw-tok))}))


(defn- parse-union-member-types
  [state]
  (if-not (skip-punct! state "=")
    []
    (do
      (skip-punct! state "|")
      (loop [acc (transient [(:value (expect-name! state))])]
        (if (skip-punct! state "|")
          (recur (conj! acc (:value (expect-name! state))))
          (persistent! acc))))))


(defn- parse-union-type-definition
  [state desc-tok]
  (let [kw-tok (expect-keyword! state "union")
        name-tok (expect-name! state)
        dirs (parse-directives state true)
        types (parse-union-member-types state)]
    {:kind :union-type-definition
     :name (:value name-tok)
     :description (:value desc-tok)
     :directives dirs
     :types types
     :loc (:loc (or desc-tok kw-tok))}))


(defn- parse-enum-values-definition
  [state]
  (if-not (punct? (peek-tok state) "{")
    []
    (do
      (advance! state)
      (when (punct? (peek-tok state) "}")
        (throw (syntax-error "Enum values definition cannot be empty" (:loc (peek-tok state)))))
      (let [vals (loop [acc (transient [])]
                   (if (punct? (peek-tok state) "}")
                     (persistent! acc)
                     (let [desc-tok (parse-description state)
                           name-tok (expect-name! state)
                           vname (:value name-tok)]
                       (when (#{"true" "false" "null"} vname)
                         (throw (syntax-error (str "Invalid enum value name: '" vname "'") (:loc name-tok))))
                       (let [dirs (parse-directives state true)]
                         (recur (conj! acc {:kind :enum-value-definition
                                            :name vname
                                            :description (:value desc-tok)
                                            :directives dirs
                                            :loc (:loc (or desc-tok name-tok))}))))))]
        (expect-punct! state "}")
        vals))))


(defn- parse-enum-type-definition
  [state desc-tok]
  (let [kw-tok (expect-keyword! state "enum")
        name-tok (expect-name! state)
        dirs (parse-directives state true)
        vals (parse-enum-values-definition state)]
    {:kind :enum-type-definition
     :name (:value name-tok)
     :description (:value desc-tok)
     :directives dirs
     :values vals
     :loc (:loc (or desc-tok kw-tok))}))


(defn- parse-input-fields-definition
  [state]
  (if-not (punct? (peek-tok state) "{")
    []
    (do
      (advance! state)
      (when (punct? (peek-tok state) "}")
        (throw (syntax-error "Input fields definition cannot be empty" (:loc (peek-tok state)))))
      (let [fields (loop [acc (transient [])]
                     (if (punct? (peek-tok state) "}")
                       (persistent! acc)
                       (recur (conj! acc (parse-input-value-definition state)))))]
        (expect-punct! state "}")
        fields))))


(defn- parse-input-object-type-definition
  [state desc-tok]
  (let [kw-tok (expect-keyword! state "input")
        name-tok (expect-name! state)
        dirs (parse-directives state true)
        fields (parse-input-fields-definition state)]
    {:kind :input-object-type-definition
     :name (:value name-tok)
     :description (:value desc-tok)
     :directives dirs
     :fields fields
     :loc (:loc (or desc-tok kw-tok))}))


(defn- parse-directive-location
  [state]
  (let [tok (expect-name! state)
        loc-name (:value tok)]
    (when-not (contains? valid-directive-locations loc-name)
      (throw (syntax-error (str "Invalid directive location: '" loc-name "'") (:loc tok))))
    loc-name))


(defn- parse-directive-definition
  [state desc-tok]
  ;; GraphQL September 2026:
  ;; DirectiveDefinition : Description? directive @ Name ArgumentsDefinition? repeatable? Directives[Const]? on DirectiveLocations
  (let [kw-tok (expect-keyword! state "directive")
        _ (expect-punct! state "@")
        name-tok (expect-name! state)
        args (parse-arguments-definition state)
        repeatable? (boolean (skip-keyword! state "repeatable"))
        dirs (parse-directives state true)
        _ (expect-keyword! state "on")
        _ (skip-punct! state "|")
        locs (loop [acc (transient [(parse-directive-location state)])]
               (if (skip-punct! state "|")
                 (recur (conj! acc (parse-directive-location state)))
                 (persistent! acc)))]
    {:kind :directive-definition
     :name (:value name-tok)
     :description (:value desc-tok)
     :arguments args
     :repeatable? repeatable?
     :directives dirs
     :locations locs
     :loc (:loc (or desc-tok kw-tok))}))


(defn- parse-type-system-extension
  [state]
  (let [ext-tok (expect-keyword! state "extend")
        next-tok (peek-tok state)]
    (when-not (= (:kind next-tok) :name)
      (throw (syntax-error (str "Unexpected " (token-desc next-tok) " after 'extend'") (:loc next-tok))))
    (case (:value next-tok)
      "schema"
      (let [_ (advance! state)
            dirs (parse-directives state true)
            ops (if (punct? (peek-tok state) "{")
                  (parse-operation-type-definitions state)
                  [])]
        (when (and (empty? dirs) (empty? ops))
          (throw (syntax-error "Schema extension must specify directives or operation types" (:loc ext-tok))))
        {:kind :schema-extension
         :directives dirs
         :operation-types ops
         :loc (:loc ext-tok)})

      "scalar"
      (let [_ (advance! state)
            name-tok (expect-name! state)
            dirs (parse-directives state true)]
        (when (empty? dirs)
          (throw (syntax-error "Scalar extension must specify at least one directive" (:loc ext-tok))))
        {:kind :scalar-type-extension
         :name (:value name-tok)
         :directives dirs
         :loc (:loc ext-tok)})

      "type"
      (let [_ (advance! state)
            name-tok (expect-name! state)
            ifaces (parse-implements-interfaces state)
            dirs (parse-directives state true)
            fields (parse-fields-definition state)]
        (when (and (empty? ifaces) (empty? dirs) (empty? fields))
          (throw (syntax-error "Object type extension must specify interfaces, directives, or fields"
                               (:loc ext-tok))))
        {:kind :object-type-extension
         :name (:value name-tok)
         :interfaces ifaces
         :directives dirs
         :fields fields
         :loc (:loc ext-tok)})

      "interface"
      (let [_ (advance! state)
            name-tok (expect-name! state)
            ifaces (parse-implements-interfaces state)
            dirs (parse-directives state true)
            fields (parse-fields-definition state)]
        (when (and (empty? ifaces) (empty? dirs) (empty? fields))
          (throw (syntax-error "Interface type extension must specify interfaces, directives, or fields"
                               (:loc ext-tok))))
        {:kind :interface-type-extension
         :name (:value name-tok)
         :interfaces ifaces
         :directives dirs
         :fields fields
         :loc (:loc ext-tok)})

      "union"
      (let [_ (advance! state)
            name-tok (expect-name! state)
            dirs (parse-directives state true)
            types (parse-union-member-types state)]
        (when (and (empty? dirs) (empty? types))
          (throw (syntax-error "Union type extension must specify directives or member types"
                               (:loc ext-tok))))
        {:kind :union-type-extension
         :name (:value name-tok)
         :directives dirs
         :types types
         :loc (:loc ext-tok)})

      "enum"
      (let [_ (advance! state)
            name-tok (expect-name! state)
            dirs (parse-directives state true)
            vals (parse-enum-values-definition state)]
        (when (and (empty? dirs) (empty? vals))
          (throw (syntax-error "Enum type extension must specify directives or values"
                               (:loc ext-tok))))
        {:kind :enum-type-extension
         :name (:value name-tok)
         :directives dirs
         :values vals
         :loc (:loc ext-tok)})

      "input"
      (let [_ (advance! state)
            name-tok (expect-name! state)
            dirs (parse-directives state true)
            fields (parse-input-fields-definition state)]
        (when (and (empty? dirs) (empty? fields))
          (throw (syntax-error "Input object type extension must specify directives or fields"
                               (:loc ext-tok))))
        {:kind :input-object-type-extension
         :name (:value name-tok)
         :directives dirs
         :fields fields
         :loc (:loc ext-tok)})

      (throw (syntax-error (str "Unexpected '" (:value next-tok) "' after 'extend'") (:loc next-tok))))))


;; ---------------------------------------------------------------------------
;; Top-level Definition Dispatch
;; ---------------------------------------------------------------------------

(defn- parse-definition
  [state allow-executable?]
  (let [desc-tok (parse-description state)
        tok (peek-tok state)]
    (cond
      (punct? tok "{")
      (if allow-executable?
        (parse-operation-definition state desc-tok)
        (throw (syntax-error "Executable operations are not allowed in a type system document"
                             (:loc tok))))

      (= (:kind tok) :name)
      (case (:value tok)
        ("query" "mutation" "subscription")
        (if allow-executable?
          (parse-operation-definition state desc-tok)
          (throw (syntax-error "Executable operations are not allowed in a type system document"
                               (:loc (or desc-tok tok)))))

        "fragment"
        (if allow-executable?
          (parse-fragment-definition state desc-tok)
          (throw (syntax-error "Fragment definitions are not allowed in a type system document"
                               (:loc (or desc-tok tok)))))

        "schema" (parse-schema-definition state desc-tok)
        "scalar" (parse-scalar-type-definition state desc-tok)
        "type" (parse-object-type-definition state desc-tok)
        "interface" (parse-interface-type-definition state desc-tok)
        "union" (parse-union-type-definition state desc-tok)
        "enum" (parse-enum-type-definition state desc-tok)
        "input" (parse-input-object-type-definition state desc-tok)
        "directive" (parse-directive-definition state desc-tok)

        "extend"
        (do
          (when desc-tok
            (throw (syntax-error "Type system extensions cannot have a description" (:loc desc-tok))))
          (parse-type-system-extension state))

        (throw (syntax-error (str "Unexpected " (token-desc tok)) (:loc tok))))

      :else
      (throw (syntax-error (str "Unexpected " (token-desc tok)) (:loc tok))))))


(defn- parse-doc-internal
  [source opts allow-executable?]
  (let [tokens (lexer/tokenize source opts)
        state (make-state tokens opts)
        first-tok (peek-tok state)]
    (when (= (:kind first-tok) :eof)
      (throw (syntax-error "GraphQL document cannot be empty" (:loc first-tok))))
    (let [defs (loop [acc (transient [])]
                 (if (= (:kind (peek-tok state)) :eof)
                   (persistent! acc)
                   (recur (conj! acc (parse-definition state allow-executable?)))))]
      {:kind :document
       :definitions defs
       :loc (:loc first-tok)})))


;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn parse-document
  "Parses a GraphQL September 2026 Document (executable and/or type system
   definitions) into a deterministic EDN AST.

   opts are the pre-plan limits: :max-doc-bytes and :max-tokens (see
   grafir.gql.lexer/tokenize) and :max-parse-depth (default 128), the
   maximum nesting depth of selection sets, values, and types."
  ([source]
   (parse-document source nil))
  ([source opts]
   (parse-doc-internal source opts true)))


(defn parse-type-system
  "Parses a GraphQL September 2026 Type System Document / Extension Document (SDL).
   Rejects executable definitions (operations and fragments)."
  ([source]
   (parse-type-system source nil))
  ([source opts]
   (parse-doc-internal source opts false)))


(defn parse-value
  "Parses a single GraphQL Value (may include variables unless :const? true in opts)."
  ([source]
   (parse-value source nil))
  ([source opts]
   (let [tokens (lexer/tokenize source opts)
         state (make-state tokens opts)
         val-node (parse-value-node state (boolean (:const? opts)))
         trailing (peek-tok state)]
     (when (not= (:kind trailing) :eof)
       (throw (syntax-error (str "Expected EOF, found " (token-desc trailing)) (:loc trailing))))
     val-node)))


(defn parse-type
  "Parses a single GraphQL Type reference (e.g. 'String', '[Int!]!')."
  ([source]
   (parse-type source nil))
  ([source opts]
   (let [tokens (lexer/tokenize source opts)
         state (make-state tokens opts)
         type-node (parse-type-ref state)
         trailing (peek-tok state)]
     (when (not= (:kind trailing) :eof)
       (throw (syntax-error (str "Expected EOF, found " (token-desc trailing)) (:loc trailing))))
     type-node)))
