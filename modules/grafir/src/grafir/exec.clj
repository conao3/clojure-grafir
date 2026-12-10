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
    [grafir.gql.coerce :as coerce]
    [grafir.gql.parser :as parser]
    [grafir.gql.validate :as validate]
    [grafir.kernel :as kernel]
    [grafir.plan :as plan]
    [grafir.schema.core :as schema]
    [grafir.schema.introspection :as introspection]))


;; ---------------------------------------------------------------------------
;; Timing, Telemetry, Deadlines & Error Masking
;; ---------------------------------------------------------------------------

(defn- now-ns
  []
  (System/nanoTime))


(defn- elapsed-ms
  [^long start-ns]
  (/ (double (- (now-ns) start-ns)) 1000000.0))


(defn- emit!
  [on-event event-map]
  (when (fn? on-event)
    (on-event event-map)))


(defn- check-deadline!
  [deadline-ns]
  (when (Thread/interrupted)
    (throw (ex-info "Execution cancelled"
                    {:grafir/error-kind :cancelled
                     :grafir/public? true
                     :extensions {:code "CANCELLED"}})))
  (when (and deadline-ns (> (now-ns) (long deadline-ns)))
    (throw (ex-info "Execution timed out"
                    {:grafir/error-kind :timeout
                     :grafir/public? true
                     :extensions {:code "TIMEOUT"}}))))


(defn- mask-exception
  "Converts an exception thrown during field execution into a safe GraphQL
   error map. Preserves :message and :extensions only when {:grafir/public? true}."
  [^Throwable t path]
  (let [data (when (instance? clojure.lang.ExceptionInfo t)
               (ex-data t))]
    (if (true? (:grafir/public? data))
      (cond-> {:message (or (.getMessage t) "Error")
               :path (vec path)}
        (some? (:extensions data)) (assoc :extensions (:extensions data)))
      {:message "Internal server error"
       :path (vec path)})))


(defn- format-pre-exec-error
  [^Throwable t]
  (let [data (when (instance? clojure.lang.ExceptionInfo t)
               (ex-data t))
        ekind (:grafir/error-kind data)]
    (cond
      (= :validation ekind)
      (vec (:errors data))

      (or (contains? #{:syntax :limit :coercion :cost-limit :operation-selection
                       :untrusted-document :timeout :cancelled}
                     ekind)
          (contains? #{:masked-column-in-filter :masked-column-in-sort :masked-column-in-cursor}
                     (:grafir/error data))
          (true? (:grafir/public? data)))
      [(cond-> {:message (or (.getMessage t) "Request error")}
         (seq (:locations data)) (assoc :locations (:locations data))
         (some? (:extensions data)) (assoc :extensions (:extensions data)))]

      :else
      [{:message "Internal server error"}])))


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

                       :else nil)]
        (when (some? resolved)
          (keyword resolved))))))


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
    (if (auth/eval-record (:auth field-def) ctx parent-val (:policies compiled-schema))
      :allow
      (if (= :mask (:on-deny field-def)) :mask :deny))
    :else :allow))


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


(defn- execute-batch-group!
  "Resolves a single batched group of [inst-idx sf field-def field-path] entries.
   Returns a map of inst-idx -> {:ok? bool :value v :error err-map}."
  [ectx group]
  (let [{:keys [schema ctx adapter-ctx steps-by-id deadline-ns on-event timeout-ms]} ectx
        [_ first-sf first-fdef _] (first group)
        step (when-let [sid (:step/id first-sf)]
               (get steps-by-id sid))
        args (:args first-sf)
        field-name (:field-name first-sf)]
    (check-deadline! deadline-ns)
    (cond
      ;; Meta introspection fields
      (:meta-field? first-sf)
      (reduce
        (fn [acc [inst-idx sf _ fpath concrete-type]]
          (try
            (let [v (case field-name
                      :__typename (introspection/introspect-typename concrete-type)
                      :__schema (introspection/introspect-schema schema ctx)
                      :__type (introspection/introspect-type schema ctx (:name (:args sf)))
                      nil)]
              (assoc acc inst-idx {:ok? true :value v}))
            (catch Throwable t
              (assoc acc inst-idx {:ok? false :value nil :error (mask-exception t fpath)}))))
        {}
        group)

      ;; DataSourceAdapter step
      (some? (:step/adapter step))
      (let [t0 (now-ns)
            parent-rows (mapv #(nth % 5) group)
            exec-ctx (cond-> (merge ctx adapter-ctx)
                       (some? timeout-ms) (assoc :timeout-ms timeout-ms))
            res-map
            (try
              (let [raw-res (adapter/invoke-execute-step
                              schema (:step/adapter step) exec-ctx step parent-rows)]
                (if (= :pg/batch-select (:step/kind step))
                  (let [pk-field (or (:pg/parent-key-field step) :id)]
                    (reduce
                      (fn [acc [inst-idx _ _ _ _ parent-val]]
                        (let [pk (get parent-val pk-field)]
                          (assoc acc inst-idx {:ok? true :value (get raw-res pk)})))
                      {}
                      group))
                  (reduce
                    (fn [acc [inst-idx]]
                      (assoc acc inst-idx {:ok? true :value raw-res}))
                    {}
                    group)))
              (catch Throwable t
                (reduce
                  (fn [acc [inst-idx _ _ fpath]]
                    (assoc acc inst-idx {:ok? false :value nil :error (mask-exception t fpath)}))
                  {}
                  group)))]
        (emit! on-event {:event :step
                         :step-id (:step/id step)
                         :step-kind (:step/kind step)
                         :level (:step/level step)
                         :batch-size (count parent-rows)
                         :duration-ms (elapsed-ms t0)})
        res-map)

      ;; Clojure :batch-resolve loader
      (fn? (:batch-resolve first-fdef))
      (let [t0 (now-ns)
            parent-vals (mapv #(nth % 5) group)
            unique-parents (dedupe-preserving-order parent-vals)
            res-map
            (try
              (let [batch-res ((:batch-resolve first-fdef) ctx args unique-parents)
                    lookup (cond
                             (map? batch-res)
                             (fn [p] (get batch-res p))

                             (and (sequential? batch-res) (= (count batch-res) (count unique-parents)))
                             (let [by-parent (zipmap unique-parents batch-res)]
                               (fn [p] (get by-parent p)))

                             :else
                             (fn [_] batch-res))]
                (reduce
                  (fn [acc [inst-idx _ _ _ _ parent-val]]
                    (assoc acc inst-idx {:ok? true :value (lookup parent-val)}))
                  {}
                  group))
              (catch Throwable t
                (reduce
                  (fn [acc [inst-idx _ _ fpath]]
                    (assoc acc inst-idx {:ok? false :value nil :error (mask-exception t fpath)}))
                  {}
                  group)))]
        (emit! on-event {:event :step
                         :step-id (:step/id step)
                         :step-kind :batch-resolve
                         :level (or (:step/level step) 0)
                         :batch-size (count unique-parents)
                         :duration-ms (elapsed-ms t0)})
        res-map)

      ;; Standard Clojure :resolve
      (fn? (:resolve first-fdef))
      (let [t0 (now-ns)
            resolve-fn (:resolve first-fdef)
            res-map
            (reduce
              (fn [acc [inst-idx _ _ fpath _ parent-val]]
                (check-deadline! deadline-ns)
                (try
                  (let [[v _] (unwrap-resolver-result (resolve-fn ctx args parent-val))]
                    (assoc acc inst-idx {:ok? true :value v}))
                  (catch Throwable t
                    (assoc acc inst-idx {:ok? false :value nil :error (mask-exception t fpath)}))))
              {}
              group)]
        (emit! on-event {:event :step
                         :step-id (:step/id step)
                         :step-kind :resolve
                         :level (or (:step/level step) 0)
                         :batch-size (count group)
                         :duration-ms (elapsed-ms t0)})
        res-map)

      ;; Default map property lookup
      :else
      (reduce
        (fn [acc [inst-idx _ _ _ _ parent-val]]
          (assoc acc inst-idx {:ok? true :value (default-field-lookup parent-val field-name)}))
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
        base-meta (assoc node-meta :non-null? non-null?)]
    (cond
      (nil? val)
      (assoc base-meta :null? true)

      ;; List type (handles nested lists too)
      (and (vector? inner) (= :list (first inner)))
      (if-not (sequential? val)
        (do
          (vswap! field-errors assoc (vec path)
                  {:message "Internal server error" :path (vec path)})
          (assoc base-meta :null? true))
        (let [elem-type (second inner)
              items (vec (map-indexed
                           (fn [i item]
                             (build-value-node
                               ectx elem-type item
                               {:auth :allow
                                :internal? false
                                :shape-children (:shape-children node-meta)}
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
              (vswap! field-errors assoc (vec path) (mask-exception t path))
              (assoc base-meta :null? true)))

          (:object :interface :union)
          (let [concrete (resolve-concrete-type all-types ctx inner val)]
            (if-not concrete
              (do
                (vswap! field-errors assoc (vec path)
                        {:message "Internal server error" :path (vec path)})
                (assoc base-meta :null? true))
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

                               (not (:internal? sf))
                               (assoc :internal? false))))
                {:order (conj order rkey)
                 :by-key (assoc by-key rkey sf)})))
          {:order [] :by-key {}}
          shape-fields)]
    (mapv by-key order)))


(defn- execute-instances-level-by-level
  "Executes a vector of object instances at the current level, batching all
   sibling field resolutions across instances before recursing to the next level.
   Returns a map of instance-id -> vector of raw child nodes."
  [ectx instances]
  (if (empty? instances)
    {}
    (let [{:keys [schema all-types ctx field-errors]} ectx
          ;; Step 1: Determine applicable shape fields & auth decisions per instance
          inst-fields (volatile! {})
          batch-groups (volatile! {})
          batch-order (volatile! [])]
      (doseq [{:keys [id parent-val concrete-type path shape-fields]} instances]
        (let [applicable (->> shape-fields
                              (filter #(type-matches-conditions? all-types concrete-type %))
                              (merge-applicable-shape-fields))
              decisions (mapv (fn [sf]
                                (let [fdef (lookup-schema-field-def all-types concrete-type sf)
                                      decision (eval-dynamic-auth schema ctx parent-val sf fdef)
                                      fpath (conj path (:response-name sf))]
                                  (when (= :allow decision)
                                    (let [bkey [(:step/id sf) concrete-type (:parent-type sf) (:field-name sf) (:args sf) (:meta-field? sf)]]
                                      (when-not (contains? @batch-groups bkey)
                                        (vswap! batch-order conj bkey))
                                      (vswap! batch-groups update bkey (fnil conj [])
                                              [id sf fdef fpath concrete-type parent-val])))
                                  {:sf sf
                                   :field-def fdef
                                   :decision decision
                                   :path fpath}))
                              applicable)]
          (vswap! inst-fields assoc id decisions)))

      ;; Step 2: Execute each batch group once
      (let [resolved-values
            (reduce
              (fn [acc bkey]
                (let [group (get @batch-groups bkey)
                      group-results (execute-batch-group! ectx group)]
                  (reduce-kv (fn [a inst-idx res]
                               (assoc a [inst-idx bkey] res))
                             acc
                             group-results)))
              {}
              @batch-order)
            ;; Step 3: Build raw nodes for this level and collect next-level instances
            child-collector (volatile! [])
            level-nodes-by-id
            (reduce
              (fn [acc {:keys [id concrete-type]}]
                (let [entries (get @inst-fields id)
                      nodes (mapv (fn [{:keys [sf decision path]}]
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
                                        {:name rkey
                                         :non-null? non-null?
                                         :internal? internal?
                                         :auth :deny
                                         :null? true}

                                        :allow
                                        (let [bkey [(:step/id sf) concrete-type (:parent-type sf) (:field-name sf) (:args sf) (:meta-field? sf)]
                                              res (get resolved-values [id bkey])]
                                          (if (:ok? res)
                                            (build-value-node
                                              ectx (:type sf) (:value res)
                                              {:name rkey
                                               :internal? internal?
                                               :auth :allow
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
                   level-nodes-by-id)))))


;; ---------------------------------------------------------------------------
;; Serial Root Mutation Execution (REQ-hho2d)
;; ---------------------------------------------------------------------------

(defn- execute-mutations-serially
  "Executes root Mutation fields strictly serially in document order.
   Propagates :grafir/ctx-updates from each mutation resolver into the
   post-mutation selection set's ctx and adapter-ctx."
  [ectx root-type-kw root-shape-fields]
  (let [{:keys [schema all-types ctx steps-by-id deadline-ns on-event field-errors]} ectx]
    (mapv
      (fn [sf]
        (check-deadline! deadline-ns)
        (let [rkey (:response-key sf)
              fpath [(:response-name sf)]
              non-null? (boolean (:non-null? sf))
              internal? (boolean (:internal? sf))
              fdef (lookup-schema-field-def all-types root-type-kw sf)
              decision (eval-dynamic-auth schema ctx nil sf fdef)]
          (case decision
            :mask
            {:name rkey :non-null? non-null? :internal? internal? :auth :mask :null? true}

            :deny
            {:name rkey :non-null? non-null? :internal? internal? :auth :deny :null? true}

            :allow
            (let [t0 (now-ns)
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
                          [v ctx-updates] (unwrap-resolver-result raw)]
                      {:ok? true :value v :ctx-updates ctx-updates})
                    (catch Throwable t
                      {:ok? false :value nil :error (mask-exception t fpath)}))]
              (emit! on-event {:event :step
                               :step-id (:step/id step)
                               :step-kind :mutation
                               :level 0
                               :batch-size 1
                               :duration-ms (elapsed-ms t0)})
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
                              :shape-children (:children sf)}
                             fpath
                             child-collector)
                      next-instances @child-collector
                      resolved-children (if (seq next-instances)
                                          (execute-instances-level-by-level child-ectx next-instances)
                                          {})]
                  (splice-resolved-children node resolved-children))
                (do
                  (when-let [err (:error outcome)]
                    (vswap! field-errors assoc fpath err))
                  {:name rkey :non-null? non-null? :internal? internal? :auth :allow :null? true}))))))
      root-shape-fields)))


;; ---------------------------------------------------------------------------
;; Static Root Denial Shaping
;; ---------------------------------------------------------------------------

(defn- build-static-denied-tree
  [root-shape-fields]
  {:children
   (mapv (fn [sf]
           (let [sa (:static-auth sf)]
             (if (= :deny sa)
               {:name (:response-key sf)
                :non-null? (boolean (:non-null? sf))
                :internal? (boolean (:internal? sf))
                :auth :deny
                :null? true}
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
  (let [kernel-errors (vec (:errors shaped))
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
   - :adapter-ctx    optional extra context merged for data-source adapters

   Returns {:data ...} or {:data ... :errors [...]} (or {:errors [...]} on
   pre-execution errors)."
  ([compiled-schema query-or-plan]
   (execute compiled-schema query-or-plan nil))
  ([compiled-schema query-or-plan opts]
   (let [{:keys [variables operation-name ctx limits max-cost timeout-ms on-event adapter-ctx]} opts
         total-t0 (now-ns)
         deadline-ns (when (some? timeout-ms)
                       (+ total-t0 (* (long timeout-ms) 1000000)))
         pre-result
         (try
           (check-deadline! deadline-ns)
           (let [compiled-plan
                 (if (and (map? query-or-plan) (contains? query-or-plan :plan/version))
                   query-or-plan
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
                                          :deadline-ns deadline-ns})]
                     (emit! on-event {:event :plan
                                      :duration-ms (elapsed-ms pl-t0)
                                      :cost-bound (:plan/cost-bound p)
                                      :step-count (count (:plan/steps p))
                                      :depth (:plan/depth p)})
                     p))]
             {:ok? true :plan compiled-plan})
           (catch Throwable t
             {:ok? false :errors (format-pre-exec-error t)}))]
     (if-not (:ok? pre-result)
       (do
         (emit! on-event {:event :complete
                          :duration-ms (elapsed-ms total-t0)
                          :error-count (count (:errors pre-result))})
         {:errors (:errors pre-result)})
       (let [p (:plan pre-result)
             op-type (get-in p [:plan/operation :type])
             root-type (get-in p [:plan/shape :root])
             root-fields (get-in p [:plan/shape :fields])
             field-errors (volatile! {})
             result
             (try
               (check-deadline! deadline-ns)
               (let [raw-tree
                     (if (= :denied (get-in p [:plan/auth :status]))
                       (build-static-denied-tree root-fields)
                       (let [all-types (introspection/all-types compiled-schema)
                             steps-by-id (into {} (map (juxt :step/id identity)) (:plan/steps p))
                             ectx {:schema compiled-schema
                                   :all-types all-types
                                   :ctx (or ctx {})
                                   :adapter-ctx (or adapter-ctx {})
                                   :steps-by-id steps-by-id
                                   :deadline-ns deadline-ns
                                   :timeout-ms timeout-ms
                                   :on-event on-event
                                   :field-errors field-errors}]
                         (if (= :mutation op-type)
                           {:children (execute-mutations-serially ectx root-type root-fields)}
                           (let [root-map (execute-instances-level-by-level
                                            ectx
                                            [{:id 0
                                              :parent-val nil
                                              :concrete-type root-type
                                              :path []
                                              :shape-fields root-fields}])]
                             {:children (get root-map 0 [])}))))
                     _ (check-deadline! deadline-ns)
                     st0 (now-ns)
                     shaped (kernel/shape-result raw-tree)
                     final (merge-shaped-errors shaped @field-errors)]
                 (emit! on-event {:event :shape :duration-ms (elapsed-ms st0)})
                 final)
               (catch Throwable t
                 {:data nil
                  :errors (format-pre-exec-error t)}))]
         (emit! on-event {:event :complete
                          :duration-ms (elapsed-ms total-t0)
                          :error-count (count (:errors result))})
         result)))))
