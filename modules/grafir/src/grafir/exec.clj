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
    [grafir.budget :as budget]
    [grafir.deadline :as deadline]
    [grafir.error :as error]
    [grafir.exec.mutation :as mutation]
    [grafir.exec.read :as read]
    [grafir.exec.support :as support]
    [grafir.gql.parser :as parser]
    [grafir.gql.validate :as validate]
    [grafir.kernel :as kernel]
    [grafir.plan :as plan]
    [grafir.schema.introspection :as introspection]))


(set! *warn-on-reflection* true)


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
             (read/record-field-locations! (:location-index ectx) path sf)
             ;; A statically masked root Mutation field still blocks every
             ;; mutation, so it reports an error rather than a silent null.
             (if (or (= :deny sa) (and mutation? (= :mask sa)))
               (do
                 (read/record-deny! ectx path (support/lookup-schema-field-def (:all-types ectx) root-type-kw sf))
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


(def ^:private plan-input-keys
  "Request inputs a Plan IR is bound to besides ctx."
  [:variables :operation-name])


(def ^:private plan-bound-keys
  "Bounds a caller may tighten or relax when a Plan IR is re-planned."
  [:limits :max-cost :budget])


(defn- guard-plan
  "Ensures a pre-compiled Plan IR matches the execution request. A plan
   produced by grafir.plan/explain records its ctx, :variables,
   :operation-name, and source document in its metadata.

   The plan is reused as is when ctx matches and every explicitly passed
   :variables or :operation-name equals the planned value. Otherwise it is
   re-planned from its recorded source, with the caller's explicit
   :variables, :operation-name, :limits, :max-cost, and :budget taking
   precedence over the planned ones.

   A plan without that metadata (for example after an EDN round trip) or
   without a source cannot be re-planned and is rejected with
   PLAN_CTX_MISMATCH or PLAN_INPUT_MISMATCH, so static authorization, coerced
   arguments, and adapter queries never reuse another request's decisions."
  [compiled-schema plan ctx opts deadline-ns]
  (let [m (meta plan)
        plan-opts (:grafir/plan-opts m)
        ctx-match? (and (contains? m :grafir/ctx)
                        (= (:grafir/ctx m) ctx))
        input-mismatch? (boolean
                          (some (fn [k]
                                  (and (contains? opts k)
                                       (not= (get opts k) (get plan-opts k))))
                                plan-input-keys))]
    (if (and ctx-match? (not input-mismatch?))
      plan
      (if-let [source (:grafir/source m)]
        (plan/explain compiled-schema source
                      (assoc (merge plan-opts
                                    (select-keys opts (into plan-input-keys plan-bound-keys)))
                             :ctx ctx
                             :deadline-ns deadline-ns))
        (if ctx-match?
          (throw (error/public-error :plan-input-mismatch "Pre-compiled plan does not match the execution variables or operation name"))
          (throw (error/public-error :plan-ctx-mismatch "Pre-compiled plan does not match the execution ctx")))))))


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

   A pre-compiled Plan IR is re-planned from its recorded source when it was
   planned for a different ctx, or when an explicitly passed :variables or
   :operation-name differs from the planned one; the caller's :limits,
   :max-cost, and :budget then apply to the new plan. A plan without a
   recorded source fails with PLAN_CTX_MISMATCH or PLAN_INPUT_MISMATCH.

   When the request has a deadline, the ctx passed to resolvers, batch
   loaders, and :wrap-mutation carries it as :grafir/deadline-ns (a
   System/nanoTime value).

   Returns {:data ...} or {:data ... :errors [...]} (or {:errors [...]} on
   pre-execution errors)."
  ([compiled-schema query-or-plan]
   (execute compiled-schema query-or-plan nil))
  ([compiled-schema query-or-plan opts]
   (let [{:keys [variables operation-name ctx limits max-cost timeout-ms on-event on-error
                 adapter-ctx wrap-mutation error-locations?]} opts
         ctx (or ctx {})
         total-t0 (deadline/now-ns)
         pre-result
         (try
           (let [deadline-ns (deadline/from-timeout total-t0 timeout-ms)
                 _ (deadline/check! deadline-ns)
                 compiled-plan
                 (if (plan-ir? query-or-plan)
                   (let [p (guard-plan compiled-schema query-or-plan ctx opts deadline-ns)]
                     (plan/check-cost! (:plan/cost-bound p) max-cost)
                     (when (some? (:budget opts))
                       (budget/enforce! [p] (:budget opts)))
                     p)
                   (let [trusted? (and (map? query-or-plan) (contains? query-or-plan :trusted/id))
                         doc (cond
                               trusted? (:ast query-or-plan)
                               (string? query-or-plan)
                               (let [pt0 (deadline/now-ns)
                                     d (parser/parse-document query-or-plan limits)]
                                 (support/emit! on-event {:event :parse :duration-ms (deadline/elapsed-ms pt0)})
                                 d)
                               :else query-or-plan)
                         _ (when-not trusted?
                             (let [vt0 (deadline/now-ns)
                                   val-opts (cond-> (or limits {})
                                              deadline-ns (assoc :deadline-ns deadline-ns))
                                   errs (validate/validate-document compiled-schema doc val-opts)]
                               (support/emit! on-event {:event :validate
                                                        :duration-ms (deadline/elapsed-ms vt0)
                                                        :error-count (count errs)})
                               (when (seq errs)
                                 (throw (error/validation-error errs)))))
                         pl-t0 (deadline/now-ns)
                         p (plan/explain compiled-schema
                                         (if trusted? query-or-plan {:trusted/id :prevalidated :ast doc})
                                         {:variables variables
                                          :operation-name operation-name
                                          :ctx ctx
                                          :limits limits
                                          :max-cost max-cost
                                          :budget (:budget opts)
                                          :deadline-ns deadline-ns})]
                     (support/emit! on-event {:event :plan
                                              :duration-ms (deadline/elapsed-ms pl-t0)
                                              :cost-bound (:plan/cost-bound p)
                                              :step-count (count (:plan/steps p))
                                              :depth (:plan/depth p)})
                     p))]
             {:ok? true :plan compiled-plan :deadline-ns deadline-ns})
           (catch Throwable t
             {:ok? false :errors (error/format-pre-exec-error on-error :plan t)}))]
     (if-not (:ok? pre-result)
       (do
         (support/emit! on-event {:event :complete
                                  :duration-ms (deadline/elapsed-ms total-t0)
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
                   :ctx (cond-> ctx
                          (some? deadline-ns) (assoc :grafir/deadline-ns deadline-ns))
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
               (deadline/check! deadline-ns)
               (let [raw-tree
                     (cond
                       root-denied?
                       (build-static-denied-tree ectx root-type root-fields (= :mutation op-type))

                       (= :mutation op-type)
                       {:children (mutation/execute-mutations-serially ectx root-type root-fields)}

                       :else
                       (let [root-map (read/run-read-operation
                                        ectx p
                                        (fn [op-ectx]
                                          (read/execute-instances-level-by-level
                                            op-ectx
                                            [{:id 0
                                              :parent-val nil
                                              :concrete-type root-type
                                              :path []
                                              :shape-fields root-fields}])))]
                         {:children (get root-map 0 [])}))
                     _ (deadline/check! deadline-ns)
                     st0 (deadline/now-ns)
                     shaped (kernel/shape-result raw-tree)
                     final (-> shaped
                               (merge-shaped-errors @field-errors)
                               (apply-deny-codes @deny-codes)
                               (read/attach-field-locations location-index))
                     final (if (and root-denied? (= :mutation op-type))
                             (assoc final :data nil)
                             final)]
                 (support/emit! on-event {:event :shape :duration-ms (deadline/elapsed-ms st0)})
                 final)
               (catch Throwable t
                 {:data nil
                  :errors (error/format-pre-exec-error on-error :execute t)}))]
         (support/emit! on-event {:event :complete
                                  :duration-ms (deadline/elapsed-ms total-t0)
                                  :error-count (count (:errors result))})
         result)))))
