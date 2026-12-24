(ns ^:no-doc grafir.exec.read
  "Level-by-level execution of read selections: batches the steps of one level,
   applies dynamic authorization, and builds the raw nodes grafir.kernel shapes."
  (:require
    [grafir.adapter :as adapter]
    [grafir.auth :as auth]
    [grafir.deadline :as deadline]
    [grafir.error :as error]
    [grafir.exec.support :as support]
    [grafir.generics :as generics]
    [grafir.schema.core :as schema]
    [grafir.schema.introspection :as introspection]))


(set! *warn-on-reflection* true)


(defn eval-dynamic-auth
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


(defn record-deny!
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
  (error/public-error :list-limit (str "List result of " n " items exceeds the maximum of " max-n) {:extensions {:count n
                                                                                                                 :max max-n}
                                                                                                    :data {:path (vec path)}}))


(defn check-list-max!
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


(defn emit-step!
  [on-event step kind size t0 res-map]
  (when (and on-event step)
    (let [duration (- (deadline/now-ns) t0)
          failures (count (remove :ok? (vals res-map)))]
      (support/emit! on-event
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
                   (error/report-error! (:on-error ectx) t {:path (vec (nth (first group) 3))
                                                            :step (:step/id step)
                                                            :phase :execute})
                   (let [quiet (dissoc ectx :on-error)]
                     (reduce
                       (fn [acc [inst-idx _ _ fpath]]
                         (assoc acc inst-idx {:ok? false :value nil :error (support/mask-exception quiet t fpath step)}))
                       {}
                       group)))]
    (deadline/check! deadline-ns)
    (cond
      ;; Meta introspection fields
      (:meta-field? first-sf)
      (let [t0 (deadline/now-ns)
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
                            (error/rethrow-if-abort! t)
                            (assoc acc inst-idx {:ok? false :value nil :error (support/mask-exception ectx t fpath step)}))))
                      {}
                      group)]
        (emit-step! on-event step :introspection (count group) t0 res-map)
        res-map)

      ;; DataSourceAdapter step
      (some? (:step/adapter step))
      (let [t0 (deadline/now-ns)
            parent-rows (mapv #(nth % 5) group)
            remaining (deadline/step-timeout-ms deadline-ns)
            exec-ctx (cond-> (merge ctx adapter-ctx)
                       (some? remaining) (assoc :timeout-ms remaining)
                       (fn? on-event) (assoc :grafir/on-statement
                                             #(support/emit! on-event {:event :statement :step-id (:step/id step)})))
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
                                 (let [pk (support/batch-parent-key-value ectx raw-res parent-type pk-field parent-val)]
                                   {:ok? true :value (read-result first-fdef sf fpath (get raw-res pk))})
                                 (catch Throwable t
                                   (error/rethrow-if-abort! t)
                                   {:ok? false :value nil :error (support/mask-exception ectx t fpath step)}))))
                      {}
                      group))
                  (reduce
                    (fn [acc [inst-idx sf _ fpath]]
                      (assoc acc inst-idx
                             (try
                               {:ok? true :value (read-result first-fdef sf fpath raw-res)}
                               (catch Throwable t
                                 (error/rethrow-if-abort! t)
                                 {:ok? false :value nil :error (support/mask-exception ectx t fpath step)}))))
                    {}
                    group)))
              (catch Throwable t
                (error/rethrow-if-abort! t)
                (fail-all t)))]
        (emit-step! on-event step (:step/kind step) (count parent-rows) t0 res-map)
        res-map)

      ;; Clojure :batch-resolve loader
      (fn? (:batch-resolve first-fdef))
      (let [t0 (deadline/now-ns)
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
                               (error/rethrow-if-abort! t)
                               {:ok? false :value nil :error (support/mask-exception ectx t fpath step)}))))
                  {}
                  group))
              (catch Throwable t
                (error/rethrow-if-abort! t)
                (fail-all t)))]
        (emit-step! on-event step :batch-resolve (count unique-parents) t0 res-map)
        res-map)

      ;; Standard Clojure :resolve
      (fn? (:resolve first-fdef))
      (let [t0 (deadline/now-ns)
            resolve-fn (:resolve first-fdef)
            res-map
            (reduce
              (fn [acc [inst-idx sf _ fpath _ parent-val]]
                (deadline/check! deadline-ns)
                (try
                  (let [[v _] (support/unwrap-resolver-result (resolve-fn ctx args parent-val))]
                    (assoc acc inst-idx {:ok? true :value (read-result first-fdef sf fpath v)}))
                  (catch Throwable t
                    (error/rethrow-if-abort! t)
                    (assoc acc inst-idx {:ok? false :value nil :error (support/mask-exception ectx t fpath step)}))))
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
                   {:ok? true :value (read-result fdef sf fpath (support/lookup-field-value ectx fdef concrete-type
                                                                                            field-name parent-val))}
                   (catch Throwable t
                     (error/rethrow-if-abort! t)
                     {:ok? false :value nil :error (support/mask-exception ectx t fpath step)}))))
        {}
        group))))


(declare execute-instances-level-by-level)


(defn build-value-node
  "Builds a raw node (or registers composite child instances into child-collector)
   for a resolved field value according to its GraphQL type expression."
  [ectx field-type val node-meta path child-collector]
  (let [{:keys [schema all-types ctx field-errors]} ectx
        non-null? (schema/non-null-type? field-type)
        inner (support/unwrap-non-null field-type)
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
        (vswap! field-errors assoc (vec path) (support/mask-exception ectx err path nil))
        (assoc base-meta :null? true))

      ;; List type (handles nested lists too)
      (and (vector? inner) (= :list (first inner)))
      (cond
        (not (sequential? val))
        (let [err (ex-info (str "Expected sequential value for list type, got " (type val))
                           {:grafir/error-kind :serialization})]
          (vswap! field-errors assoc (vec path) (support/mask-exception ectx err path nil))
          (assoc base-meta :null? true))

        (and list-max (> (count val) (long list-max)))
        (do
          (vswap! field-errors assoc (vec path)
                  (support/mask-exception ectx (list-limit-error path (count val) list-max) path nil))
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
            (let [ser (support/serialize-leaf schema all-types inner val)]
              (if (nil? ser)
                (assoc base-meta :null? true)
                (assoc base-meta :value ser)))
            (catch Throwable t
              (error/rethrow-if-abort! t)
              (vswap! field-errors assoc (vec path) (support/mask-exception ectx t path nil))
              (assoc base-meta :null? true)))

          (:object :interface :union)
          (let [concrete (try
                           (or (support/resolve-concrete-type all-types ctx inner val)
                               (throw (ex-info (str "Could not resolve concrete object type for " (name inner))
                                               {:grafir/error-kind :type-resolution
                                                :abstract-type inner})))
                           (catch Throwable t
                             (error/rethrow-if-abort! t)
                             (vswap! field-errors assoc (vec path) (support/mask-exception ectx t path nil))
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


(defn splice-resolved-children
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
    (every? #(support/type-matches-condition? all-types concrete-type %) conds)
    (support/type-matches-condition? all-types concrete-type (:type-condition sf))))


(defn- merge-static-auth
  [a b]
  (cond
    (or (= :deny a) (= :deny b)) :deny
    (or (= :mask a) (= :mask b)) :mask
    :else :allow))


(defn record-field-locations!
  [location-index path sf]
  (when location-index
    (when-let [locations (seq (:grafir/locations (meta sf)))]
      (vswap! location-index assoc path locations))))


(defn attach-field-locations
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
            [sf (support/lookup-schema-field-def all-types concrete-type sf)
             [(:step/id sf)
              (when (nil? (:step/id sf)) (:response-key sf))
              concrete-type (:parent-type sf) (:field-name sf) (:args sf) (:meta-field? sf)]])
          applicable)))


(defn execute-instances-level-by-level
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
              (deadline/check! (:deadline-ns ectx))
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


(defn run-read-operation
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
                      (let [remaining (deadline/step-timeout-ms deadline-ns)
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
