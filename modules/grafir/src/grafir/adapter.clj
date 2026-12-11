(ns grafir.adapter
  "Public data-source adapter protocols and invocation helpers.

   External adapters (such as grafir-pg) implement DataSourceAdapter to attach
   schema metadata, validate plan fields, produce offline EDN plan steps, and
   execute batched data fetches without coupling grafir core to any database
   driver.")


(defprotocol DataSourceAdapter
  "Extension contract for external data-source adapters."

  (compile-type
    [adapter type-name type-def schema-opts]
    "Validate and enrich a type definition at schema compile time.
     Returns adapter-specific metadata to attach to the compiled type.

     Called for every :object type bound to the adapter: explicitly through
     :adapter, or, without an :adapter key, when the type carries type-level
     keys in the adapter key's namespace or is the named type of fields bound
     to the adapter. schema-opts carries :auth-mode, :default-list-max,
     :policies, :adapters, and :all-types (every raw type definition).")

  (compile-field
    [adapter type-name field-name field-def schema-opts]
    "Validate and enrich a field definition at schema compile time.
     Returns adapter-specific metadata to attach to the compiled field.

     schema-opts :all-types maps every type keyword to its raw definition
     (adapter keys at top level), for cross-type compile-time validation.")

  (validate-plan-field
    [adapter field-ir args auth-meta]
    "Validate a field selection at query plan time (for example, rejecting
     filter or sort arguments over masked columns). Throws ex-info on failure.

     auth-meta carries :masked-fields (the target type's :on-deny :mask
     fields), :ctx, :policies, and :all-types.")

  (plan-step
    [adapter step-ctx]
    "Produce a pure, deterministic EDN plan step map for offline plan
     inspection without performing I/O.")

  (execute-step
    [adapter exec-ctx step parent-rows]
    "Execute a planned step for parent-rows and return raw rows/values.

     grafir reads these generic step keys (an adapter's plan-step may set or
     override them):

     - :step/adapter          registered adapter key (set by grafir)
     - :step/batch?           true for a :child step; execute-step then returns
                              a map from parent key value to that parent's value
     - :step/batch-parent-key parent record field whose values key the batch map

     exec-ctx carries the request ctx merged with the adapter context and the
     remaining request budget as :timeout-ms."))


(defn adapter?
  "Returns true if x satisfies the DataSourceAdapter protocol."
  [x]
  (satisfies? DataSourceAdapter x))


(defn- adapters-map
  [schema-or-adapters]
  (if (and (map? schema-or-adapters) (contains? schema-or-adapters :adapters))
    (:adapters schema-or-adapters)
    schema-or-adapters))


(defn get-adapter
  "Looks up adapter-key in a compiled schema or adapters map. Returns nil if absent."
  [schema-or-adapters adapter-key]
  (get (adapters-map schema-or-adapters) adapter-key))


(defn require-adapter
  "Looks up adapter-key in a compiled schema or adapters map.
   Throws ex-info if the adapter is not registered or does not satisfy
   DataSourceAdapter."
  [schema-or-adapters adapter-key]
  (let [adapter (get-adapter schema-or-adapters adapter-key)]
    (when-not adapter
      (throw (ex-info (str "Unknown data-source adapter: " adapter-key)
                      {:grafir/error :unknown-adapter
                       :adapter adapter-key})))
    (when-not (adapter? adapter)
      (throw (ex-info (str "Registered adapter does not implement DataSourceAdapter: " adapter-key)
                      {:grafir/error :invalid-adapter
                       :adapter adapter-key})))
    adapter))


(defn invoke-compile-type
  "Resolves adapter-key and invokes compile-type."
  [schema-or-adapters adapter-key type-name type-def schema-opts]
  (let [adapter (require-adapter schema-or-adapters adapter-key)]
    (compile-type adapter type-name type-def schema-opts)))


(defn invoke-compile-field
  "Resolves adapter-key and invokes compile-field."
  [schema-or-adapters adapter-key type-name field-name field-def schema-opts]
  (let [adapter (require-adapter schema-or-adapters adapter-key)]
    (compile-field adapter type-name field-name field-def schema-opts)))


(defn invoke-validate-plan-field
  "Resolves adapter-key and invokes validate-plan-field."
  [schema-or-adapters adapter-key field-ir args auth-meta]
  (let [adapter (require-adapter schema-or-adapters adapter-key)]
    (validate-plan-field adapter field-ir args auth-meta)))


(defn invoke-plan-step
  "Resolves adapter-key and invokes plan-step."
  [schema-or-adapters adapter-key step-ctx]
  (let [adapter (require-adapter schema-or-adapters adapter-key)]
    (plan-step adapter step-ctx)))


(defn invoke-execute-step
  "Resolves adapter-key and invokes execute-step."
  [schema-or-adapters adapter-key exec-ctx step parent-rows]
  (let [adapter (require-adapter schema-or-adapters adapter-key)]
    (execute-step adapter exec-ctx step parent-rows)))


;; ---------------------------------------------------------------------------
;; Optional planning extension (adapter-agnostic step shapes)
;; ---------------------------------------------------------------------------

(defprotocol PlanningAdapter
  "Optional extension contract that lets an adapter decide how grafir plans
   its fields. Adapters that do not implement it get the default behavior
   described on `field-step-kind` and `field-parent-key`.

   Every function receives a field-info map:

   {:level           selection depth (0 for root fields)
    :parent-type     parent type keyword
    :field-name      field keyword
    :field-def       compiled field definition (with :adapter-meta)
    :parent-type-def compiled parent type definition
    :target-type-def compiled definition of the field's named type
    :all-types       map of every compiled type keyword to its definition}"

  (plan-field-kind
    [adapter field-info]
    "Returns :root (an independent fetch), :child (a per-level batch fetch
     keyed by a parent key), or nil (a plain value read from the parent record).")

  (plan-parent-key
    [adapter field-info]
    "Returns the parent record field whose values key a :child batch fetch."))


(defn planning-adapter?
  "Returns true if x implements the optional PlanningAdapter protocol."
  [x]
  (satisfies? PlanningAdapter x))


(defn- composite-kind?
  [type-def]
  (contains? #{:object :interface :union} (:kind type-def)))


(defn field-step-kind
  "Determines how a field bound to an adapter is planned: :root, :child, or nil.

   Delegates to PlanningAdapter/plan-field-kind when implemented. Otherwise a
   root field (level 0) is a :root step, a nested field whose named type is
   composite is a :child step, and every other field is read from the parent."
  [adapter field-info]
  (if (planning-adapter? adapter)
    (plan-field-kind adapter field-info)
    (let [{:keys [level target-type-def]} field-info]
      (cond
        (zero? (long level)) :root
        (composite-kind? target-type-def) :child
        :else nil))))


(defn field-parent-key
  "Returns the parent key field for a :child step.

   Delegates to PlanningAdapter/plan-parent-key when implemented. Otherwise
   uses `:parent-key` from the field's adapter metadata, defaulting to :id."
  [adapter field-info]
  (if (planning-adapter? adapter)
    (plan-parent-key adapter field-info)
    (or (get-in field-info [:field-def :adapter-meta :parent-key]) :id)))


;; ---------------------------------------------------------------------------
;; Optional execution extensions (field reads and operation scopes)
;; ---------------------------------------------------------------------------

(defprotocol FieldValueAdapter
  "Optional extension contract that lets an adapter read a plain field value
   from a parent record, for example to resolve a column alias or decode a
   driver value in a record returned by a Clojure resolver. grafir calls it in
   place of its default map lookup for fields bound to the adapter that have
   no resolver."

  (read-field-value
    [adapter field-info parent-val]
    "Returns the value of a field read from parent-val. field-info is
     {:field-name kw :field-def compiled-field-def :parent-type kw
      :parent-type-def compiled-parent-type-def}.

     grafir also calls it to read the parent key of a :step/batch? child step
     when the parent record lacks a plain value under :step/batch-parent-key
     that keys the batch result."))


(defn field-value-adapter?
  "Returns true if x implements the optional FieldValueAdapter protocol."
  [x]
  (satisfies? FieldValueAdapter x))


(defprotocol OperationAdapter
  "Optional extension contract that lets an adapter wrap the execution of a
   whole read (query) operation, for example to run every level inside one
   consistent snapshot."

  (wrap-operation
    [adapter exec-ctx op-info thunk]
    "Must call (thunk overrides) exactly once and return its result.
     overrides (a map or nil) is merged into the adapter context of every
     step. op-info is {:operation :query :step-count n}, where n counts the
     plan steps bound to this adapter. exec-ctx is the request ctx merged with
     the adapter context and the remaining budget as :timeout-ms."))


(defn operation-adapter?
  "Returns true if x implements the optional OperationAdapter protocol."
  [x]
  (satisfies? OperationAdapter x))
