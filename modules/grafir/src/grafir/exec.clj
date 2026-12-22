(ns grafir.exec
  "Reference GraphQL Executor for Grafir.

   Executes root Mutation fields serially in document order (supporting
   :grafir/ctx-updates transaction handoff for post-mutation selection sets),
   executes sibling read selections level by level with deduplicated batching
   for :batch-resolve and DataSourceAdapter steps, enforces request deadlines
   and cancellation, emits zero-dependency observability events, masks internal
   exceptions, and shapes every result through grafir.kernel/shape-result."
  (:require
    [grafir.adapter :as adapter]
    [grafir.auth :as auth]
    [grafir.budget :as budget]
    [grafir.generics :as generics]
    [grafir.gql.coerce :as coerce]
    [grafir.gql.parser :as parser]
    [grafir.gql.validate :as validate]
    [grafir.kernel :as kernel]
    [grafir.plan :as plan]
    [grafir.schema.core :as schema]
    [grafir.schema.introspection :as introspection]))


(set! *warn-on-reflection* true)


;; ---------------------------------------------------------------------------
;; Timing, Telemetry, Deadlines & Error Masking
;; ---------------------------------------------------------------------------

(defn- now-ns
  []
  (System/nanoTime))


(defn- elapsed-ms
  [^long start-ns]
  (/ (double (- (now-ns) start-ns)) 1000000.0))


(defn rethrow-if-fatal!
  "Rethrows fatal JVM errors (ThreadDeath and VirtualMachineError other than
   StackOverflowError) that must never be caught by request or field boundaries."
  [^Throwable t]
  (when (or (instance? ThreadDeath t)
            (and (instance? VirtualMachineError t)
                 (not (instance? StackOverflowError t))))
    (throw t)))


(defn- emit!
  [on-event event-map]
  (when (fn? on-event)
    (try
      (on-event event-map)
      (catch Throwable t
        (rethrow-if-fatal! t)
        nil))))


(defn- cancelled-error
  ([]
   (ex-info "Execution cancelled"
            {:grafir/error-kind :cancelled
             :grafir/public? true
             :extensions {:code "CANCELLED"}}))
  ([^Throwable cause]
   (ex-info "Execution cancelled"
            {:grafir/error-kind :cancelled
             :grafir/public? true
             :extensions {:code "CANCELLED"}}
            cause)))


(defn- rethrow-if-abort!
  [^Throwable t]
  (rethrow-if-fatal! t)
  (when (instance? InterruptedException t)
    (.interrupt (Thread/currentThread))
    (throw (cancelled-error t)))
  (when (contains? #{:timeout :cancelled} (:grafir/error-kind (ex-data t)))
    (throw t)))


(def ^:private ^:const max-timeout-ms
  4611686018427)


(defn- compute-deadline-ns
  [^long start-ns timeout-ms]
  (when (some? timeout-ms)
    (when (or (not (number? timeout-ms))
              (and (float? timeout-ms) (Double/isNaN (double timeout-ms))))
      (throw (ex-info (str "Invalid :timeout-ms option: " (pr-str timeout-ms))
                      {:grafir/error-kind :invalid-option})))
    (let [clamped (cond
                    (>= timeout-ms max-timeout-ms) max-timeout-ms
                    (<= timeout-ms (- max-timeout-ms)) (- max-timeout-ms)
                    :else (long (Math/ceil (double timeout-ms))))]
      (unchecked-add start-ns (* clamped 1000000)))))


(defn- check-deadline!
  [deadline-ns]
  (when (Thread/interrupted)
    (.interrupt (Thread/currentThread))
    (throw (cancelled-error)))
  (when (and deadline-ns (pos? (unchecked-subtract (long (now-ns)) (long deadline-ns))))
    (throw (ex-info "Execution timed out"
                    {:grafir/error-kind :timeout
                     :grafir/public? true
                     :extensions {:code "TIMEOUT"}}))))


(defn- remaining-timeout-ms
  "Returns the remaining request budget in whole milliseconds (at least 1, so
   adapters never read 0 as \"no timeout\"), or
   nil when the request has no deadline."
  [deadline-ns]
  (when deadline-ns
    (max 1 (long (Math/ceil (/ (double (unchecked-subtract (long deadline-ns) (long (now-ns)))) 1000000.0))))))


(def ^:private internal-error-extensions
  {:code "INTERNAL_SERVER_ERROR"})


(defn- public-exception?
  [^Throwable t]
  (true? (:grafir/public? (ex-data t))))


(defn report-error!
  "Invokes the :on-error hook (if any) for an unexpected (non-public) exception."
  [on-error ^Throwable t info]
  (when (and (fn? on-error) (not (public-exception? t)))
    (try
      (on-error (assoc info :throwable t))
      (catch Throwable hook-err
        (rethrow-if-fatal! hook-err)
        nil))))


(defn- mask-exception
  "Converts an exception thrown during field execution into a safe GraphQL
   error map. Preserves :message and :extensions only when {:grafir/public? true}.
   Reports unexpected exceptions to the :on-error hook of ectx."
  [ectx ^Throwable t path step]
  (let [data (ex-data t)]
    (if (true? (:grafir/public? data))
      (cond-> {:message (or (.getMessage t) "Error")
               :path (vec path)}
        (some? (:extensions data)) (assoc :extensions (:extensions data)))
      (do
        (report-error! (:on-error ectx) t {:path (vec path)
                                           :step (:step/id step)
                                           :phase :execute})
        {:message "Internal server error"
         :path (vec path)
         :extensions internal-error-extensions}))))


(def ^:private public-error-kinds
  #{:syntax :limit :coercion :cost-limit :operation-selection
    :untrusted-document :timeout :cancelled :malformed-json :method-not-allowed
    :unsupported-media-type :payload-too-large :plan-ctx-mismatch})


(def ^:private default-error-codes
  {:syntax "GRAPHQL_PARSE_FAILED"
   :limit "GRAPHQL_VALIDATION_FAILED"
   :coercion "BAD_USER_INPUT"
   :operation-selection "OPERATION_RESOLUTION_FAILURE"})


(defn- with-default-code
  [err code]
  (if (and code (nil? (get-in err [:extensions :code])))
    (assoc-in err [:extensions :code] code)
    err))


(defn format-request-errors
  "Converts a pre-execution exception into a vector of GraphQL error maps.
   Returns [errors public?]: public? is false for unexpected internal errors."
  [^Throwable t]
  (let [data (ex-data t)
        ekind (:grafir/error-kind data)]
    (cond
      (= :validation ekind)
      [(mapv #(with-default-code % "GRAPHQL_VALIDATION_FAILED") (:errors data)) true]

      (or (contains? public-error-kinds ekind)
          (contains? #{:masked-column-in-filter :masked-column-in-sort :masked-column-in-cursor}
                     (:grafir/error data))
          (true? (:grafir/public? data)))
      [[(cond-> {:message (or (.getMessage t) "Request error")}
          (seq (:locations data)) (assoc :locations (:locations data))
          (some? (:extensions data)) (assoc :extensions (:extensions data))
          (and (= :coercion ekind) (seq (:path data)))
          (assoc-in [:extensions :argumentPath] (vec (:path data)))
          (contains? default-error-codes ekind)
          (with-default-code (get default-error-codes ekind)))]
       true]

      :else
      [[{:message "Internal server error"
         :extensions internal-error-extensions}]
       false])))


(defn- format-pre-exec-error
  [on-error phase ^Throwable t]
  (rethrow-if-fatal! t)
  (let [t (if (instance? InterruptedException t)
            (do (.interrupt (Thread/currentThread)) (cancelled-error t))
            t)
        [errors public?] (format-request-errors t)]
    (when-not public?
      (report-error! on-error t {:phase phase}))
    errors))


;; ---------------------------------------------------------------------------
;; Type & Value Helpers
;; ---------------------------------------------------------------------------

(defn- type-matches-condition?
  [all-types concrete-type-kw condition-kw]
  (or (nil? condition-kw)
      (= concrete-type-kw condition-kw)
      (let [cond-def (get all-types condition-kw)
            tdef (get all-types concrete-type-kw)]
        (case (:kind cond-def)
          :interface (contains? (set (:interfaces tdef)) condition-kw)
          :union (contains? (set (:members cond-def)) concrete-type-kw)
          false))))


(defn- resolve-concrete-type
  [all-types ctx abstract-type-kw value]
  (let [tdef (get all-types abstract-type-kw)]
    (if (= :object (:kind tdef))
      abstract-type-kw
      (let [resolved (cond
                       (fn? (:resolve-type tdef))
                       ((:resolve-type tdef) ctx value)

                       (and (map? value) (some? (:__typename value)))
                       (:__typename value)

                       (and (map? value) (some? (:grafir/type value)))
                       (:grafir/type value)

                       (some? (:type (meta value)))
                       (:type (meta value))

                       :else nil)
            candidate (cond
                        (keyword? resolved) resolved
                        (and (string? resolved) (seq resolved)) (keyword resolved)
                        (symbol? resolved) (keyword (name resolved))
                        :else nil)
            cdef (when candidate (get all-types candidate))]
        (when (and candidate
                   (= :object (:kind cdef))
                   (type-matches-condition? all-types candidate abstract-type-kw))
          candidate)))))


(defn- unwrap-resolver-result
  "Extracts [value ctx-updates] from a resolver return value.
   Supports both {:grafir/value v :grafir/ctx-updates m} and metadata ^{:grafir/ctx-updates m}."
  [res]
  (cond
    (and (map? res) (contains? res :grafir/value))
    [(:grafir/value res) (:grafir/ctx-updates res)]

    (and (instance? clojure.lang.IObj res)
         (some? (:grafir/ctx-updates (meta res))))
    [res (:grafir/ctx-updates (meta res))]

    :else
    [res nil]))


(defn- unwrap-non-null
  [type-expr]
  (if (schema/non-null-type? type-expr)
    (second type-expr)
    type-expr))


(defn- serialize-leaf
  [compiled-schema all-types named-type-kw value]
  (if (nil? value)
    nil
    (let [tdef (get all-types named-type-kw)]
      (case (:kind tdef)
        :scalar
        (coerce/serialize-scalar compiled-schema named-type-kw value)

        :enum
        (let [s (cond
                  (keyword? value) (name value)
                  (string? value) value
                  :else (throw (ex-info (str "Invalid enum output value for " (name named-type-kw))
                                        {:grafir/error-kind :serialization})))
              valid (into #{} (map (comp name :name)) (:values tdef))]
          (if (contains? valid s)
            s
            (throw (ex-info (str "Invalid enum value '" s "' for " (name named-type-kw))
                            {:grafir/error-kind :serialization}))))

        value))))


(defn- default-field-lookup
  [parent-val field-kw]
  (when (map? parent-val)
    (if (contains? parent-val field-kw)
      (get parent-val field-kw)
      (get parent-val (name field-kw)))))


(defn- lookup-field-value
  "Reads a plain field value from parent-val, delegating to the field's
   adapter when it implements grafir.adapter/FieldValueAdapter."
  [ectx field-def parent-type field-kw parent-val]
  (if-let [adp (when field-def (get (:field-readers ectx) (:adapter field-def)))]
    (adapter/read-field-value adp {:field-name field-kw
                                   :field-def field-def
                                   :parent-type parent-type
                                   :parent-type-def (get (:all-types ectx) parent-type)}
                              parent-val)
    (default-field-lookup parent-val field-kw)))


(defn- batch-parent-key-value
  "Returns the key of parent-val in an adapter batch result raw-res. The plain
   value under pk-field wins when raw-res contains it. Otherwise, when
   pk-field is a field of parent-type whose adapter (or the parent type's
   adapter) implements grafir.adapter/FieldValueAdapter, the key is read
   through read-field-value, so aliased keys in raw records resolve too."
  [ectx raw-res parent-type pk-field parent-val]
  (let [plain (get parent-val pk-field)]
    (if (contains? raw-res plain)
      plain
      (let [type-def (get (:all-types ectx) parent-type)
            field-def (get-in type-def [:fields pk-field])
            adp (when field-def
                  (get (:field-readers ectx) (or (:adapter field-def) (:adapter type-def))))]
        (if adp
          (adapter/read-field-value adp {:field-name pk-field
                                         :field-def field-def
                                         :parent-type parent-type
                                         :parent-type-def type-def}
                                    parent-val)
          plain)))))


(defn- lookup-schema-field-def
  [all-types concrete-type-kw sf]
  (or (get-in all-types [concrete-type-kw :fields (:field-name sf)])
      (get-in all-types [(:parent-type sf) :fields (:field-name sf)])))


;; ---------------------------------------------------------------------------
;; Level-by-Level Read Execution
;; ---------------------------------------------------------------------------

(defn- eval-dynamic-auth
  [compiled-schema ctx parent-val sf field-def]
  (cond
    (= :mask (:static-auth sf)) :mask
    (= :deny (:static-auth sf)) :deny
    (some? (:auth field-def))
    (if (auth/eval-record (:auth field-def) ctx parent-val (:policies compiled-schema) (:args sf))
      :allow
      (if (= :mask (:on-deny field-def)) :mask :deny))
    :else :allow))


(defn- deny-extensions
  "Returns the GraphQL error extensions for an authorization denial:
   the field's :deny-code, else UNAUTHENTICATED without a principal, else FORBIDDEN."
  [ctx field-def]
  {:code (or (:deny-code field-def)
             (if (auth/authenticated? ctx) "FORBIDDEN" "UNAUTHENTICATED"))})


(defn- record-deny!
  [ectx path field-def]
  (when-let [codes (:deny-codes ectx)]
    (vswap! codes assoc (vec path) (deny-extensions (:ctx ectx) field-def))))


(defn- dedupe-preserving-order
  [xs]
  (loop [remaining xs
         seen #{}
         acc []]
    (if (empty? remaining)
      acc
      (let [x (first remaining)]
        (if (contains? seen x)
          (recur (rest remaining) seen acc)
          (recur (rest remaining) (conj seen x) (conj acc x)))))))


(defn- list-limit-error
  [path n max-n]
  (ex-info (str "List result of " n " items exceeds the maximum of " max-n)
           {:grafir/error-kind :list-limit
            :grafir/public? true
            :path (vec path)
            :extensions {:code "LIST_LIMIT_EXCEEDED"
                         :count n
                         :max max-n}}))


(defn- check-list-max!
  "Throws when a list field value has more items than its effective list max
   (REQ-5twvx). Non-list values pass through unchanged."
  [sf path value]
  (when-let [max-n (:list-max sf)]
    (when (and (sequential? value) (> (count value) (long max-n)))
      (throw (list-limit-error path (count value) max-n))))
  value)


(defn- read-result
  [field sf path value]
  (check-list-max! sf path (generics/read-value field value)))


(defn- emit-step!
  [on-event step kind size t0 res-map]
  (when (and on-event step)
    (let [duration (- (now-ns) t0)
          failures (count (remove :ok? (vals res-map)))]
      (emit! on-event
             (cond-> {:event :step
                      :step-id (:step/id step)
                      :step-kind kind
                      :level (or (:step/level step) 0)
                      :batch-size size
                      :calls (if (= :resolve kind) size 1)
                      :duration-ns duration
                      :duration-ms (/ (double duration) 1000000.0)
                      :error-count failures}
               (pos? failures) (assoc :error? true))))))


(defn- batch-lookup
  "Builds a parent -> value lookup from a :batch-resolve result. Accepts a map
   keyed by parent, nil (every parent gets nil), or a sequential result with
   exactly one entry per unique parent. Throws on any other shape."
  [batch-res unique-parents]
  (cond
    (map? batch-res)
    (fn [p] (get batch-res p))

    (nil? batch-res)
    (constantly nil)

    (and (sequential? batch-res) (= (count batch-res) (count unique-parents)))
    (let [by-parent (zipmap unique-parents batch-res)]
      (fn [p] (get by-parent p)))

    :else
    (throw (ex-info (str ":batch-resolve returned " (if (sequential? batch-res)
                                                      (str (count batch-res) " results for "
                                                           (count unique-parents) " parents")
                                                      "an unsupported result shape"))
                    {:grafir/error-kind :batch-result-mismatch
                     :result-count (when (sequential? batch-res) (count batch-res))
                     :parent-count (count unique-parents)}))))


(defn- execute-batch-group!
  "Resolves a single batched group of [inst-idx sf field-def field-path] entries.
   Returns a map of inst-idx -> {:ok? bool :value v :error err-map}."
  [ectx group]
  (let [{:keys [schema ctx adapter-ctx steps-by-id deadline-ns on-event]} ectx
        [_ first-sf first-fdef _] (first group)
        step (when-let [sid (:step/id first-sf)]
               (get steps-by-id sid))
        args (:args first-sf)
        field-name (:field-name first-sf)
        fail-all (fn [t]
                   ;; One failed step is one exception: report it once, then
                   ;; record a masked error for every parent in the group.
                   (report-error! (:on-error ectx) t {:path (vec (nth (first group) 3))
                                                      :step (:step/id step)
                                                      :phase :execute})
                   (let [quiet (dissoc ectx :on-error)]
                     (reduce
                       (fn [acc [inst-idx _ _ fpath]]
                         (assoc acc inst-idx {:ok? false :value nil :error (mask-exception quiet t fpath step)}))
                       {}
                       group)))]
    (check-deadline! deadline-ns)
    (cond
      ;; Meta introspection fields
      (:meta-field? first-sf)
      (let [t0 (now-ns)
            res-map (reduce
                      (fn [acc [inst-idx sf _ fpath concrete-type]]
                        (try
                          (let [v (case field-name
                                    :__typename (introspection/introspect-typename concrete-type)
                                    :__schema (introspection/introspect-schema schema ctx)
                                    :__type (introspection/introspect-type schema ctx (:name (:args sf)))
                                    nil)]
                            (assoc acc inst-idx {:ok? true :value v}))
                          (catch Throwable t
                            (rethrow-if-abort! t)
                            (assoc acc inst-idx {:ok? false :value nil :error (mask-exception ectx t fpath step)}))))
                      {}
                      group)]
        (emit-step! on-event step :introspection (count group) t0 res-map)
        res-map)

      ;; DataSourceAdapter step
      (some? (:step/adapter step))
      (let [t0 (now-ns)
            parent-rows (mapv #(nth % 5) group)
            remaining (remaining-timeout-ms deadline-ns)
            exec-ctx (cond-> (merge ctx adapter-ctx)
                       (some? remaining) (assoc :timeout-ms remaining)
                       (fn? on-event) (assoc :grafir/on-statement
                                             #(emit! on-event {:event :statement :step-id (:step/id step)})))
            res-map
            (try
              (let [raw-res (adapter/invoke-execute-step
                              schema (:step/adapter step) exec-ctx step parent-rows)]
                (if (:step/batch? step)
                  (let [pk-field (or (:step/batch-parent-key step) :id)]
                    (when-not (or (nil? raw-res) (map? raw-res))
                      (throw (ex-info "Adapter batch step must return a map keyed by parent key"
                                      {:grafir/error-kind :batch-result-mismatch
                                       :step (:step/id step)})))
                    (reduce
                      (fn [acc [inst-idx sf _ fpath parent-type parent-val]]
                        (assoc acc inst-idx
                               (try
                                 (let [pk (batch-parent-key-value ectx raw-res parent-type pk-field parent-val)]
                                   {:ok? true :value (read-result first-fdef sf fpath (get raw-res pk))})
                                 (catch Throwable t
                                   (rethrow-if-abort! t)
                                   {:ok? false :value nil :error (mask-exception ectx t fpath step)}))))
                      {}
                      group))
                  (reduce
                    (fn [acc [inst-idx sf _ fpath]]
                      (assoc acc inst-idx
                             (try
                               {:ok? true :value (read-result first-fdef sf fpath raw-res)}
                               (catch Throwable t
                                 (rethrow-if-abort! t)
                                 {:ok? false :value nil :error (mask-exception ectx t fpath step)}))))
                    {}
                    group)))
              (catch Throwable t
                (rethrow-if-abort! t)
                (fail-all t)))]
        (emit-step! on-event step (:step/kind step) (count parent-rows) t0 res-map)
        res-map)

      ;; Clojure :batch-resolve loader
      (fn? (:batch-resolve first-fdef))
      (let [t0 (now-ns)
            parent-vals (mapv #(nth % 5) group)
            unique-parents (dedupe-preserving-order parent-vals)
            res-map
            (try
              (let [batch-res ((:batch-resolve first-fdef) ctx args unique-parents)
                    lookup (batch-lookup batch-res unique-parents)]
                (reduce
                  (fn [acc [inst-idx sf _ fpath _ parent-val]]
                    (assoc acc inst-idx
                           (try
                             {:ok? true :value (read-result first-fdef sf fpath (lookup parent-val))}
                             (catch Throwable t
                               (rethrow-if-abort! t)
                               {:ok? false :value nil :error (mask-exception ectx t fpath step)}))))
                  {}
                  group))
              (catch Throwable t
                (rethrow-if-abort! t)
                (fail-all t)))]
        (emit-step! on-event step :batch-resolve (count unique-parents) t0 res-map)
        res-map)

      ;; Standard Clojure :resolve
      (fn? (:resolve first-fdef))
      (let [t0 (now-ns)
            resolve-fn (:resolve first-fdef)
            res-map
            (reduce
              (fn [acc [inst-idx sf _ fpath _ parent-val]]
                (check-deadline! deadline-ns)
                (try
                  (let [[v _] (unwrap-resolver-result (resolve-fn ctx args parent-val))]
                    (assoc acc inst-idx {:ok? true :value (read-result first-fdef sf fpath v)}))
                  (catch Throwable t
                    (rethrow-if-abort! t)
                    (assoc acc inst-idx {:ok? false :value nil :error (mask-exception ectx t fpath step)}))))
              {}
              group)]
        (emit-step! on-event step :resolve (count group) t0 res-map)
        res-map)

      ;; Default map property lookup
      :else
      (reduce
        (fn [acc [inst-idx sf fdef fpath concrete-type parent-val]]
          (assoc acc inst-idx
                 (try
                   {:ok? true :value (read-result fdef sf fpath (lookup-field-value ectx fdef concrete-type
                                                                                    field-name parent-val))}
                   (catch Throwable t
                     (rethrow-if-abort! t)
                     {:ok? false :value nil :error (mask-exception ectx t fpath step)}))))
        {}
        group))))


(declare execute-instances-level-by-level)


(defn- build-value-node
  "Builds a raw node (or registers composite child instances into child-collector)
   for a resolved field value according to its GraphQL type expression."
  [ectx field-type val node-meta path child-collector]
  (let [{:keys [schema all-types ctx field-errors]} ectx
        non-null? (schema/non-null-type? field-type)
        inner (unwrap-non-null field-type)
        list-max (:list-max node-meta)
        base-meta (-> node-meta
                      (dissoc :list-max)
                      (assoc :non-null? non-null?))]
    (cond
      (nil? val)
      (assoc base-meta :null? true)

      ;; Reaching this point with a marker means that an ordinary list
      ;; contained an undeclared business error. Never serialize its payload.
      (generics/business-error? val)
      (let [err (ex-info "Undeclared business error" {:grafir/error :undeclared-business-error})]
        (vswap! field-errors assoc (vec path) (mask-exception ectx err path nil))
        (assoc base-meta :null? true))

      ;; List type (handles nested lists too)
      (and (vector? inner) (= :list (first inner)))
      (cond
        (not (sequential? val))
        (let [err (ex-info (str "Expected sequential value for list type, got " (type val))
                           {:grafir/error-kind :serialization})]
          (vswap! field-errors assoc (vec path) (mask-exception ectx err path nil))
          (assoc base-meta :null? true))

        (and list-max (> (count val) (long list-max)))
        (do
          (vswap! field-errors assoc (vec path)
                  (mask-exception ectx (list-limit-error path (count val) list-max) path nil))
          (assoc base-meta :null? true))

        :else
        (let [elem-type (second inner)
              items (vec (map-indexed
                           (fn [i item]
                             (build-value-node
                               ectx elem-type item
                               (cond-> {:auth :allow
                                        :internal? false
                                        :shape-children (:shape-children node-meta)}
                                 list-max (assoc :list-max list-max))
                               (conj path i)
                               child-collector))
                           val))]
          (assoc base-meta :items items)))

      ;; Named type
      :else
      (let [tdef (get all-types inner)
            kind (:kind tdef)]
        (case kind
          (:scalar :enum)
          (try
            (let [ser (serialize-leaf schema all-types inner val)]
              (if (nil? ser)
                (assoc base-meta :null? true)
                (assoc base-meta :value ser)))
            (catch Throwable t
              (rethrow-if-abort! t)
              (vswap! field-errors assoc (vec path) (mask-exception ectx t path nil))
              (assoc base-meta :null? true)))

          (:object :interface :union)
          (let [concrete (try
                           (or (resolve-concrete-type all-types ctx inner val)
                               (throw (ex-info (str "Could not resolve concrete object type for " (name inner))
                                               {:grafir/error-kind :type-resolution
                                                :abstract-type inner})))
                           (catch Throwable t
                             (rethrow-if-abort! t)
                             (vswap! field-errors assoc (vec path) (mask-exception ectx t path nil))
                             nil))]
            (if-not concrete
              (assoc base-meta :null? true)
              (let [cid (count @child-collector)]
                (vswap! child-collector conj {:id cid
                                              :parent-val val
                                              :concrete-type concrete
                                              :path (vec path)
                                              :shape-fields (:shape-children node-meta)})
                (assoc base-meta :child-ref cid))))

          (assoc base-meta :value val))))))


(defn- splice-resolved-children
  "Replaces {:child-ref cid} placeholders with resolved {:children [...]} vectors."
  [node resolved-by-cid]
  (cond
    (contains? node :child-ref)
    (-> node
        (dissoc :child-ref :shape-children)
        (assoc :children (get resolved-by-cid (:child-ref node) [])))

    (contains? node :items)
    (-> node
        (dissoc :shape-children)
        (assoc :items (mapv #(splice-resolved-children % resolved-by-cid) (:items node))))

    :else
    (dissoc node :shape-children)))


(defn- type-matches-conditions?
  [all-types concrete-type sf]
  (if-let [conds (seq (:type-conditions sf))]
    (every? #(type-matches-condition? all-types concrete-type %) conds)
    (type-matches-condition? all-types concrete-type (:type-condition sf))))


(defn- merge-static-auth
  [a b]
  (cond
    (or (= :deny a) (= :deny b)) :deny
    (or (= :mask a) (= :mask b)) :mask
    :else :allow))


(defn- record-field-locations!
  [location-index path sf]
  (when location-index
    (when-let [locations (seq (:grafir/locations (meta sf)))]
      (vswap! location-index assoc path locations))))


(defn- attach-field-locations
  [result location-index]
  (if (and location-index (seq (:errors result)))
    (update result :errors
            (fn [errors]
              (mapv (fn [{:keys [path locations] :as error}]
                      (if (and (seq path) (empty? locations))
                        ;; A failing list item has the location of its enclosing field.
                        (let [field-path (loop [p (vec path)]
                                           (if (integer? (peek p))
                                             (recur (pop p))
                                             p))]
                          (if-let [field-locations (get @location-index field-path)]
                            (assoc error :locations (into [] (distinct) field-locations))
                            error))
                        error))
                    errors)))
    result))


(defn- merge-applicable-shape-fields
  [shape-fields]
  (let [{:keys [order by-key]}
        (reduce
          (fn [{:keys [order by-key] :as acc} sf]
            (let [rkey (:response-key sf)]
              (if (contains? by-key rkey)
                (update-in acc [:by-key rkey]
                           (fn [existing]
                             (cond-> (assoc existing
                                            :static-auth (merge-static-auth (:static-auth existing)
                                                                            (:static-auth sf)))
                               (seq (:children sf))
                               (update :children (fnil into []) (:children sf))

                               (seq (:grafir/locations (meta sf)))
                               (vary-meta update :grafir/locations (fnil into []) (:grafir/locations (meta sf)))

                               (not (:internal? sf))
                               (assoc :internal? false))))
                {:order (conj order rkey)
                 :by-key (assoc by-key rkey sf)})))
          {:order [] :by-key {}}
          shape-fields)]
    (mapv by-key order)))


(defn- prepare-fields
  "Resolve type conditions and field definitions once per selection and
   concrete type. Neither record data nor authorization decisions are cached."
  [all-types concrete-type shape-fields]
  (let [applicable (->> shape-fields
                        (filter #(type-matches-conditions? all-types concrete-type %))
                        (merge-applicable-shape-fields))]
    (mapv (fn [sf]
            [sf (lookup-schema-field-def all-types concrete-type sf)
             [(:step/id sf)
              (when (nil? (:step/id sf)) (:response-key sf))
              concrete-type (:parent-type sf) (:field-name sf) (:args sf) (:meta-field? sf)]])
          applicable)))


(defn- execute-instances-level-by-level
  "Executes a vector of object instances at the current level, batching all
   sibling field resolutions across instances before recursing to the next level.
   Returns a map of instance-id -> vector of raw child nodes."
  [ectx instances]
  (if (empty? instances)
    {}
    (let [{:keys [schema all-types ctx field-errors location-index]} ectx
          ;; Step 1: Determine applicable shape fields & auth decisions per instance
          prepared (java.util.IdentityHashMap.)
          batch-groups (volatile! {})
          batch-order (volatile! [])
          inst-fields
          (mapv
            (fn [{:keys [id parent-val concrete-type path shape-fields]}]
              (check-deadline! (:deadline-ns ectx))
              (let [by-type (.get prepared shape-fields)
                    fields (or (get by-type concrete-type)
                               (let [fields (prepare-fields all-types concrete-type shape-fields)]
                                 (.put prepared shape-fields (assoc by-type concrete-type fields))
                                 fields))]
                (mapv (fn [[sf fdef bkey]]
                        (let [decision (eval-dynamic-auth schema ctx parent-val sf fdef)
                              fpath (conj path (:response-name sf))]
                          (record-field-locations! location-index fpath sf)
                          (when (= :allow decision)
                            (when-not (contains? @batch-groups bkey)
                              (vswap! batch-order conj bkey))
                            (vswap! batch-groups update bkey (fnil conj [])
                                    [id sf fdef fpath concrete-type parent-val]))
                          [sf fdef bkey decision fpath]))
                      fields)))
            instances)
          ;; Step 2: Keep each group's result indexed by instance. Re-keying every
          ;; result by [instance group] would copy the full result map again.
          resolved-values
          (reduce (fn [acc bkey]
                    (assoc acc bkey (execute-batch-group! ectx (get @batch-groups bkey))))
                  {}
                  @batch-order)
          ;; Step 3: Build raw nodes for this level and collect next-level instances
          child-collector (volatile! [])
          level-nodes-by-id
          (reduce
            (fn [acc {:keys [id]}]
              (let [entries (nth inst-fields id)
                    nodes (mapv (fn [[sf field-def bkey decision path]]
                                  (let [rkey (:response-key sf)
                                        internal? (boolean (:internal? sf))
                                        non-null? (boolean (:non-null? sf))]
                                    (case decision
                                      :mask
                                      {:name rkey
                                       :non-null? non-null?
                                       :internal? internal?
                                       :auth :mask
                                       :null? true}

                                      :deny
                                      (do
                                        (record-deny! ectx path field-def)
                                        {:name rkey
                                         :non-null? non-null?
                                         :internal? internal?
                                         :auth :deny
                                         :null? true})

                                      :allow
                                      (let [res (get (get resolved-values bkey) id)]
                                        (if (:ok? res)
                                          (build-value-node
                                            ectx (:type sf) (:value res)
                                            {:name rkey
                                             :internal? internal?
                                             :auth :allow
                                             :list-max (:list-max sf)
                                             :shape-children (:children sf)}
                                            path
                                            child-collector)
                                          (do
                                            (when-let [err (:error res)]
                                              (vswap! field-errors assoc (vec path) err))
                                            {:name rkey
                                             :non-null? non-null?
                                             :internal? internal?
                                             :auth :allow
                                             :null? true}))))))
                                entries)]
                (assoc acc id nodes)))
            {}
            instances)
          next-instances @child-collector
          resolved-children (if (seq next-instances)
                              (execute-instances-level-by-level ectx next-instances)
                              {})]
      ;; Step 4: Splice resolved children into this level's nodes
      (reduce-kv (fn [acc id nodes]
                   (assoc acc id (mapv #(splice-resolved-children % resolved-children) nodes)))
                 {}
                 level-nodes-by-id))))


;; ---------------------------------------------------------------------------
;; Serial Root Mutation Execution (REQ-hho2d)
;; ---------------------------------------------------------------------------

(defn- path-under?
  [prefix path]
  (and (>= (count path) (count prefix))
       (= prefix (subvec (vec path) 0 (count prefix)))))


(defn- errors-under?
  [field-errors-map prefix]
  (boolean (some #(path-under? prefix %) (keys field-errors-map))))


(defn- run-mutation-field
  "Executes one root mutation field and its post-mutation selection set.
   ctx-overrides (from a :wrap-mutation hook, such as an open transaction) are merged
   into ctx and adapter-ctx. Returns {:node raw-node :failed? bool}."
  [ectx root-type-kw sf fdef ctx-overrides]
  (let [{:keys [on-event steps-by-id field-errors]} ectx
        ectx (if (map? ctx-overrides)
               (-> ectx
                   (update :ctx merge ctx-overrides)
                   (update :adapter-ctx merge ctx-overrides))
               ectx)
        ctx (:ctx ectx)
        rkey (:response-key sf)
        fpath [(:response-name sf)]
        non-null? (boolean (:non-null? sf))
        internal? (boolean (:internal? sf))
        t0 (now-ns)
        step (when-let [sid (:step/id sf)] (get steps-by-id sid))
        args (:args sf)
        outcome
        (try
          (let [raw (cond
                      (:meta-field? sf)
                      (case (:field-name sf)
                        :__typename (introspection/introspect-typename root-type-kw)
                        nil)

                      (fn? (:resolve fdef))
                      ((:resolve fdef) ctx args nil)

                      :else nil)
                [unwrapped ctx-updates] (unwrap-resolver-result raw)
                [v rollback?] (generics/resolve-result fdef unwrapped)]
            {:ok? true :value (check-list-max! sf fpath v) :ctx-updates ctx-updates :rollback? rollback?})
          (catch Throwable t
            (rethrow-if-abort! t)
            {:ok? false :value nil :error (mask-exception ectx t fpath step)}))]
    (when on-event (emit-step! on-event step :mutation 1 t0 {0 outcome}))
    (if (:ok? outcome)
      (let [child-ectx (if (map? (:ctx-updates outcome))
                         (-> ectx
                             (update :ctx merge (:ctx-updates outcome))
                             (update :adapter-ctx merge (:ctx-updates outcome)))
                         ectx)
            child-collector (volatile! [])
            node (build-value-node
                   child-ectx (:type sf) (:value outcome)
                   {:name rkey
                    :internal? internal?
                    :auth :allow
                    :list-max (:list-max sf)
                    :shape-children (:children sf)}
                   fpath
                   child-collector)
            next-instances @child-collector
            resolved-children (if (seq next-instances)
                                (execute-instances-level-by-level child-ectx next-instances)
                                {})
            spliced (splice-resolved-children node resolved-children)]
        ;; A rollback replaces the subtree with null. Save its original error
        ;; paths first, keeping explicit resolver errors over kernel diagnostics.
        (when (fn? (:wrap-mutation ectx))
          (doseq [err (:errors (kernel/shape-result {:children [spliced]}))]
            (vswap! field-errors update (:path err) #(or % err))))
        {:node spliced :failed? (errors-under? @field-errors fpath) :rollback? (:rollback? outcome)})
      (do
        (when-let [err (:error outcome)]
          (vswap! field-errors assoc fpath err))
        {:node {:name rkey :non-null? non-null? :internal? internal? :auth :allow :null? true}
         :failed? true}))))


(defn- execute-mutation-root
  [ectx root-type-kw sf]
  (let [{:keys [schema all-types ctx deadline-ns field-errors wrap-mutation]} ectx]
    (check-deadline! deadline-ns)
    (let [rkey (:response-key sf)
          fpath [(:response-name sf)]
          non-null? (boolean (:non-null? sf))
          internal? (boolean (:internal? sf))
          fdef (lookup-schema-field-def all-types root-type-kw sf)
          decision (eval-dynamic-auth schema ctx nil sf fdef)]
      (record-field-locations! (:location-index ectx) fpath sf)
      (case decision
        :mask
        {:name rkey :non-null? non-null? :internal? internal? :auth :mask :null? true}

        :deny
        (do
          (record-deny! ectx fpath fdef)
          {:name rkey :non-null? non-null? :internal? internal? :auth :deny :null? true})

        :allow
        (if-not (fn? wrap-mutation)
          (:node (run-mutation-field ectx root-type-kw sf fdef nil))
          (let [result (volatile! nil)
                run-field (fn [overrides]
                            (let [r (run-mutation-field ectx root-type-kw sf fdef overrides)]
                              (vreset! result r)
                              (when (or (:failed? r) (:rollback? r))
                                (throw (ex-info "Mutation rolled back"
                                                {:grafir/mutation-rollback true})))
                              (:node r)))
                thunk (fn
                        ([] (run-field nil))
                        ([overrides] (run-field overrides)))
                field-info {:type root-type-kw
                            :field (:field-name sf)
                            :response-key rkey
                            :path fpath
                            :args (:args sf)}
                null-node {:name rkey :non-null? non-null? :internal? internal? :auth :allow :null? true}]
            (try
              (let [node (wrap-mutation ctx field-info thunk)
                    r @result]
                (cond
                  (nil? r)
                  (do
                    (vswap! field-errors assoc fpath
                            (mask-exception ectx (ex-info ":wrap-mutation did not call its thunk"
                                                          {:grafir/error-kind :wrap-mutation})
                                            fpath nil))
                    null-node)

                  (:failed? r) null-node
                  (:rollback? r) (:node r)
                  :else node))
              (catch Throwable t
                (rethrow-if-abort! t)
                (if (:grafir/mutation-rollback (ex-data t))
                  (let [r @result]
                    (if (and (:rollback? r) (not (:failed? r))) (:node r) null-node))
                  (do
                    (when-not (contains? @field-errors fpath)
                      (vswap! field-errors assoc fpath (mask-exception ectx t fpath nil)))
                    null-node))))))))))


(defn- execute-mutations-serially
  "Executes root Mutation fields strictly serially in document order.
   Propagates :grafir/ctx-updates from each mutation resolver into the
   post-mutation selection set's ctx and adapter-ctx.

   When (:wrap-mutation ectx) is a function, each root mutation field and its
   post-mutation selection set run inside (wrap-mutation ctx field-info thunk).
   The thunk takes an optional ctx-overrides map (for example an open transaction),
   and throws when the mutation or its selection set records an error, so a
   wrapper such as next.jdbc/with-transaction rolls back. A failed field resolves
   to null. A typed business rollback preserves its successful selection."
  [ectx root-type-kw root-shape-fields]
  (loop [remaining (seq root-shape-fields)
         nodes []]
    (if-let [sf (first remaining)]
      (let [node (execute-mutation-root ectx root-type-kw sf)
            nodes (conj nodes node)
            more (next remaining)]
        ;; A root failure must be known before starting another write.
        ;; Wrapped fields have already passed the shaper or become null.
        (if (and more (:non-null? node)
                 (or (:null? node)
                     (and (not (fn? (:wrap-mutation ectx)))
                          (nil? (:data (kernel/shape-result {:children [node]}))))))
          nodes
          (recur more nodes)))
      nodes)))


(defn- run-read-operation
  "Runs f (a function of ectx) for a read operation, wrapped by every adapter
   that has steps in the plan and implements grafir.adapter/OperationAdapter
   (in adapter key order). Overrides returned through each wrapper's thunk are
   merged into the adapter context."
  [ectx plan f]
  (let [{:keys [schema ctx adapter-ctx deadline-ns]} ectx
        step-counts (frequencies (keep :step/adapter (:plan/steps plan)))
        wrappers (->> step-counts
                      (sort-by (comp str key))
                      (keep (fn [[ak n]]
                              (let [adp (adapter/get-adapter schema ak)]
                                (when (and adp (adapter/operation-adapter? adp))
                                  [adp n])))))
        base (fn [overrides]
               (f (cond-> ectx
                    (map? overrides) (update :adapter-ctx merge overrides))))
        wrapped (reduce
                  (fn [inner [adp n]]
                    (fn [overrides]
                      (let [remaining (remaining-timeout-ms deadline-ns)
                            exec-ctx (cond-> (merge ctx adapter-ctx overrides)
                                       (some? remaining) (assoc :timeout-ms remaining))
                            result (volatile! ::not-called)]
                        (adapter/wrap-operation adp exec-ctx {:operation :query :step-count n}
                                                (fn
                                                  ([] (vreset! result (inner overrides)))
                                                  ([more]
                                                   (vreset! result (inner (merge overrides more))))))
                        (when (= ::not-called @result)
                          (throw (ex-info "OperationAdapter/wrap-operation did not call its thunk"
                                          {:grafir/error-kind :wrap-operation})))
                        @result)))
                  base
                  wrappers)]
    (wrapped nil)))


;; ---------------------------------------------------------------------------
;; Static Root Denial Shaping
;; ---------------------------------------------------------------------------

(defn- build-static-denied-tree
  "Builds the raw tree for a plan whose root was statically denied (a denied
   Non-Null Query root field, or any denied Mutation root field). Denied
   fields record an authorization error; every other field is null without
   an error because the root data is null."
  [ectx root-type-kw root-shape-fields mutation?]
  {:children
   (mapv (fn [sf]
           (let [sa (:static-auth sf)
                 path [(:response-name sf)]]
             (record-field-locations! (:location-index ectx) path sf)
             ;; A statically masked root Mutation field still blocks every
             ;; mutation, so it reports an error rather than a silent null.
             (if (or (= :deny sa) (and mutation? (= :mask sa)))
               (do
                 (record-deny! ectx path (lookup-schema-field-def (:all-types ectx) root-type-kw sf))
                 {:name (:response-key sf)
                  :non-null? (boolean (:non-null? sf))
                  :internal? (boolean (:internal? sf))
                  :auth :deny
                  :null? true})
               {:name (:response-key sf)
                :non-null? false
                :internal? (boolean (:internal? sf))
                :auth (if (= :mask sa) :mask :allow)
                :null? true})))
         root-shape-fields)})


;; ---------------------------------------------------------------------------
;; Error Merging with Verified Kernel Result Shaper
;; ---------------------------------------------------------------------------

(defn- merge-shaped-errors
  "Combines errors produced by grafir.kernel/shape-result with explicit
   resolver/serialization errors recorded in field-errors (by exact :path).
   When both exist at the same path (e.g., a resolver threw on a Non-Null field),
   keeps exactly one error preserving the resolver's masked/public message and
   extensions."
  [shaped field-errors]
  (let [;; A wrapper can replace a failed selection with a null root field.
        ;; The new Non-Null violation there is propagation of the child error.
        child-roots (when (seq field-errors)
                      (into #{} (keep #(when (next %) (first %))) (keys field-errors)))
        kernel-errors (remove (fn [{:keys [path]}]
                                (and (= 1 (count path)) (contains? child-roots (first path))))
                              (:errors shaped))
        replaced-paths (volatile! #{})
        merged-kernel (mapv (fn [kerr]
                              (if-let [ferr (get field-errors (:path kerr))]
                                (do
                                  (vswap! replaced-paths conj (:path kerr))
                                  ferr)
                                kerr))
                            kernel-errors)
        extra-field-errors (into []
                                 (keep (fn [[p err]]
                                         (when-not (contains? @replaced-paths p)
                                           err)))
                                 field-errors)
        all-errors (into merged-kernel extra-field-errors)]
    (if (seq all-errors)
      (assoc shaped :errors all-errors)
      (dissoc shaped :errors))))


;; ---------------------------------------------------------------------------
;; Public Executor API
;; ---------------------------------------------------------------------------

(defn- apply-deny-codes
  "Attaches authorization extensions to the kernel's denial errors by exact path."
  [shaped deny-codes]
  (if (and (seq deny-codes) (seq (:errors shaped)))
    (update shaped :errors
            (fn [errs]
              (mapv (fn [err]
                      (if-let [ext (and (= "Not authorized" (:message err))
                                        (nil? (:extensions err))
                                        (get deny-codes (:path err)))]
                        (assoc err :extensions ext)
                        err))
                    errs)))
    shaped))


(defn- plan-ir?
  [x]
  (and (map? x) (contains? x :plan/version)))


(defn- guard-plan-ctx
  "Ensures a pre-compiled Plan IR matches the execution ctx. A plan produced by
   grafir.plan/explain records the ctx it was planned for in its metadata;
   when it differs from ctx the plan is re-planned from its recorded source.
   A plan without that metadata (for example after an EDN round trip) or
   without a source is rejected, so static authorization and adapter queries
   never reuse another principal's decisions."
  [compiled-schema plan ctx deadline-ns]
  (let [m (meta plan)]
    (if (and (contains? m :grafir/ctx)
             (= (:grafir/ctx m) ctx))
      plan
      (if-let [source (:grafir/source m)]
        (plan/explain compiled-schema source
                      (assoc (:grafir/plan-opts m)
                             :ctx ctx
                             :deadline-ns deadline-ns))
        (throw (ex-info "Pre-compiled plan does not match the execution ctx"
                        {:grafir/error-kind :plan-ctx-mismatch
                         :grafir/public? true
                         :extensions {:code "PLAN_CTX_MISMATCH"}}))))))


(defn execute
  "Executes a GraphQL query string, parsed AST, trusted-store entry, or
   pre-compiled Plan IR against compiled-schema.

   Options:
   - :variables      raw variables map
   - :operation-name string operation name
   - :ctx            application execution context
   - :limits         DoS limits map
   - :max-cost       optional maximum allowed static cost bound
   - :timeout-ms     optional per-request timeout in milliseconds
   - :on-event       optional telemetry callback (fn [event-map] ...)
   - :error-locations? add source locations to execution errors with paths
   - :on-error       optional callback (fn [{:keys [throwable path step phase]}] ...)
                     invoked for every unexpected exception that is masked
   - :adapter-ctx    optional extra context merged for data-source adapters
   - :wrap-mutation  optional (fn [ctx field-info thunk] ...) wrapping each
                     root mutation field and its selection set (see
                     execute-mutations-serially)

   A pre-compiled Plan IR is re-planned (or rejected) when it was planned for
   a different ctx.

   Returns {:data ...} or {:data ... :errors [...]} (or {:errors [...]} on
   pre-execution errors)."
  ([compiled-schema query-or-plan]
   (execute compiled-schema query-or-plan nil))
  ([compiled-schema query-or-plan opts]
   (let [{:keys [variables operation-name ctx limits max-cost timeout-ms on-event on-error
                 adapter-ctx wrap-mutation error-locations?]} opts
         ctx (or ctx {})
         total-t0 (now-ns)
         pre-result
         (try
           (let [deadline-ns (compute-deadline-ns total-t0 timeout-ms)
                 _ (check-deadline! deadline-ns)
                 compiled-plan
                 (if (plan-ir? query-or-plan)
                   (let [p (guard-plan-ctx compiled-schema query-or-plan ctx deadline-ns)]
                     (plan/check-cost! (:plan/cost-bound p) max-cost)
                     (when (some? (:budget opts))
                       (budget/enforce! [p] (:budget opts)))
                     p)
                   (let [trusted? (and (map? query-or-plan) (contains? query-or-plan :trusted/id))
                         doc (cond
                               trusted? (:ast query-or-plan)
                               (string? query-or-plan)
                               (let [pt0 (now-ns)
                                     d (parser/parse-document query-or-plan limits)]
                                 (emit! on-event {:event :parse :duration-ms (elapsed-ms pt0)})
                                 d)
                               :else query-or-plan)
                         _ (when-not trusted?
                             (let [vt0 (now-ns)
                                   val-opts (cond-> (or limits {})
                                              deadline-ns (assoc :deadline-ns deadline-ns))
                                   errs (validate/validate-document compiled-schema doc val-opts)]
                               (emit! on-event {:event :validate
                                                :duration-ms (elapsed-ms vt0)
                                                :error-count (count errs)})
                               (when (seq errs)
                                 (throw (ex-info "GraphQL document validation failed"
                                                 {:grafir/error-kind :validation
                                                  :grafir/public? true
                                                  :errors errs})))))
                         pl-t0 (now-ns)
                         p (plan/explain compiled-schema
                                         (if trusted? query-or-plan {:trusted/id :prevalidated :ast doc})
                                         {:variables variables
                                          :operation-name operation-name
                                          :ctx ctx
                                          :limits limits
                                          :max-cost max-cost
                                          :budget (:budget opts)
                                          :deadline-ns deadline-ns})]
                     (emit! on-event {:event :plan
                                      :duration-ms (elapsed-ms pl-t0)
                                      :cost-bound (:plan/cost-bound p)
                                      :step-count (count (:plan/steps p))
                                      :depth (:plan/depth p)})
                     p))]
             {:ok? true :plan compiled-plan :deadline-ns deadline-ns})
           (catch Throwable t
             {:ok? false :errors (format-pre-exec-error on-error :plan t)}))]
     (if-not (:ok? pre-result)
       (do
         (emit! on-event {:event :complete
                          :duration-ms (elapsed-ms total-t0)
                          :error-count (count (:errors pre-result))})
         {:errors (:errors pre-result)})
       (let [p (:plan pre-result)
             deadline-ns (:deadline-ns pre-result)
             _ (when-let [observe (::observe-plan opts)] (observe p))
             op-type (get-in p [:plan/operation :type])
             root-type (get-in p [:plan/shape :root])
             root-fields (get-in p [:plan/shape :fields])
             field-errors (volatile! {})
             deny-codes (volatile! {})
             location-index (when error-locations? (volatile! {}))
             all-types (introspection/all-types compiled-schema)
             ectx {:schema compiled-schema
                   :all-types all-types
                   :ctx ctx
                   :adapter-ctx (or adapter-ctx {})
                   :steps-by-id (into {} (map (juxt :step/id identity)) (:plan/steps p))
                   :deadline-ns deadline-ns
                   :on-event on-event
                   :on-error on-error
                   :wrap-mutation wrap-mutation
                   :field-readers (into {}
                                        (filter (fn [[_ a]] (adapter/field-value-adapter? a)))
                                        (:adapters compiled-schema))
                   :field-errors field-errors
                   :location-index location-index
                   :deny-codes deny-codes}
             root-denied? (= :denied (get-in p [:plan/auth :status]))
             result
             (try
               (check-deadline! deadline-ns)
               (let [raw-tree
                     (cond
                       root-denied?
                       (build-static-denied-tree ectx root-type root-fields (= :mutation op-type))

                       (= :mutation op-type)
                       {:children (execute-mutations-serially ectx root-type root-fields)}

                       :else
                       (let [root-map (run-read-operation
                                        ectx p
                                        (fn [op-ectx]
                                          (execute-instances-level-by-level
                                            op-ectx
                                            [{:id 0
                                              :parent-val nil
                                              :concrete-type root-type
                                              :path []
                                              :shape-fields root-fields}])))]
                         {:children (get root-map 0 [])}))
                     _ (check-deadline! deadline-ns)
                     st0 (now-ns)
                     shaped (kernel/shape-result raw-tree)
                     final (-> shaped
                               (merge-shaped-errors @field-errors)
                               (apply-deny-codes @deny-codes)
                               (attach-field-locations location-index))
                     final (if (and root-denied? (= :mutation op-type))
                             (assoc final :data nil)
                             final)]
                 (emit! on-event {:event :shape :duration-ms (elapsed-ms st0)})
                 final)
               (catch Throwable t
                 {:data nil
                  :errors (format-pre-exec-error on-error :execute t)}))]
         (emit! on-event {:event :complete
                          :duration-ms (elapsed-ms total-t0)
                          :error-count (count (:errors result))})
         result)))))
