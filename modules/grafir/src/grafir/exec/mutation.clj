(ns ^:no-doc grafir.exec.mutation
  "Serial execution of root Mutation fields in document order, including
   :grafir/ctx-updates handoff and :wrap-mutation."
  (:require
    [grafir.deadline :as deadline]
    [grafir.error :as error]
    [grafir.exec.read :as read]
    [grafir.exec.support :as support]
    [grafir.generics :as generics]
    [grafir.kernel :as kernel]
    [grafir.schema.introspection :as introspection]))


(set! *warn-on-reflection* true)


(defn- path-under?
  [prefix path]
  (and (>= (count path) (count prefix))
       (= prefix (subvec (vec path) 0 (count prefix)))))


(defn- errors-under?
  [field-errors-map prefix]
  (boolean (some #(path-under? prefix %) (keys field-errors-map))))


(defn- clear-path-state!
  "Drops the field errors and denial codes recorded at or below prefix."
  [ectx prefix]
  (let [drop-under (fn [m] (into {} (remove (fn [[path _]] (path-under? prefix path))) m))]
    (vswap! (:field-errors ectx) drop-under)
    (when-let [codes (:deny-codes ectx)]
      (vswap! codes drop-under))))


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
        t0 (deadline/now-ns)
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
                [unwrapped ctx-updates] (support/unwrap-resolver-result raw)
                [v rollback?] (generics/resolve-result fdef unwrapped)]
            {:ok? true :value (read/check-list-max! sf fpath v) :ctx-updates ctx-updates :rollback? rollback?})
          (catch Throwable t
            (error/rethrow-if-abort! t)
            {:ok? false :value nil :error (support/mask-exception ectx t fpath step)}))]
    (when on-event (read/emit-step! on-event step :mutation 1 t0 {0 outcome}))
    (if (:ok? outcome)
      (let [child-ectx (if (map? (:ctx-updates outcome))
                         (-> ectx
                             (update :ctx merge (:ctx-updates outcome))
                             (update :adapter-ctx merge (:ctx-updates outcome)))
                         ectx)
            child-collector (volatile! [])
            node (read/build-value-node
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
                                (read/execute-instances-level-by-level child-ectx next-instances)
                                {})
            spliced (read/splice-resolved-children node resolved-children)]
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
    (deadline/check! deadline-ns)
    (let [rkey (:response-key sf)
          fpath [(:response-name sf)]
          non-null? (boolean (:non-null? sf))
          internal? (boolean (:internal? sf))
          fdef (support/lookup-schema-field-def all-types root-type-kw sf)
          decision (read/eval-dynamic-auth schema ctx nil sf fdef)]
      (read/record-field-locations! (:location-index ectx) fpath sf)
      (case decision
        :mask
        {:name rkey :non-null? non-null? :internal? internal? :auth :mask :null? true}

        :deny
        (do
          (read/record-deny! ectx fpath fdef)
          {:name rkey :non-null? non-null? :internal? internal? :auth :deny :null? true})

        :allow
        (if-not (fn? wrap-mutation)
          (:node (run-mutation-field ectx root-type-kw sf fdef nil))
          (let [result (volatile! nil)
                run-field (fn [overrides]
                            ;; A wrapper may call the thunk again (for example
                            ;; a transaction retry): each attempt starts with
                            ;; no recorded error under this field.
                            (clear-path-state! ectx fpath)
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
                            (support/mask-exception ectx (ex-info ":wrap-mutation did not call its thunk"
                                                                  {:grafir/error-kind :wrap-mutation})
                                                    fpath nil))
                    null-node)

                  (:failed? r) null-node
                  (:rollback? r) (:node r)
                  :else node))
              (catch Throwable t
                (error/rethrow-if-abort! t)
                (if (:grafir/mutation-rollback (ex-data t))
                  (let [r @result]
                    (if (and (:rollback? r) (not (:failed? r))) (:node r) null-node))
                  (do
                    (when-not (contains? @field-errors fpath)
                      (vswap! field-errors assoc fpath (support/mask-exception ectx t fpath nil)))
                    null-node))))))))))


(defn execute-mutations-serially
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
