(ns grafir.gql.validate
  "GraphQL September 2026 executable document validator with pre-plan DoS limits
   (max-depth, max-aliases, max-errors) and Lean-verified cycle detection for
   fragment spreads."
  (:require
    [clojure.set :as set]
    [grafir.gql.coerce :as coerce]
    [grafir.gql.parser :as parser]
    [grafir.kernel :as kernel]
    [grafir.schema.core :as schema]
    [grafir.schema.introspection :as introspection]))


(set! *warn-on-reflection* true)


(def default-opts
  "Default pre-plan DoS limits for document validation."
  {:max-depth 16
   :max-aliases 64
   :max-errors 100})


(def ^:private int32-min -2147483648)
(def ^:private int32-max 2147483647)


(def ^:private unsupported-directives
  #{"defer" "stream"})


(def ^:private typename-field-def
  {:name :__typename
   :type [:non-null :String]
   :args {}})


(def ^:private schema-field-def
  {:name :__schema
   :type [:non-null :__Schema]
   :args {}})


(def ^:private type-field-def
  {:name :__type
   :type :__Type
   :args {:name {:name :name
                 :type [:non-null :String]
                 :has-default? false}}})


(defn- check-deadline!
  [deadline-ns]
  (when (Thread/interrupted)
    (throw (ex-info "Execution cancelled"
                    {:grafir/error-kind :cancelled
                     :grafir/public? true
                     :extensions {:code "CANCELLED"}})))
  (when (and deadline-ns (pos? (unchecked-subtract (System/nanoTime) (long deadline-ns))))
    (throw (ex-info "Execution timed out"
                    {:grafir/error-kind :timeout
                     :grafir/public? true
                     :extensions {:code "TIMEOUT"}}))))


(defn- make-ctx
  [compiled-schema doc opts]
  (let [{:keys [max-depth max-aliases max-errors deadline-ns timeout-ms]} (merge default-opts opts)
        eff-deadline (or deadline-ns
                         (when (some? timeout-ms)
                           (+ (System/nanoTime) (* (long timeout-ms) 1000000))))
        all-types (introspection/all-types compiled-schema)]
    {:schema compiled-schema
     :all-types all-types
     :directives (:directives compiled-schema)
     :doc doc
     :max-depth max-depth
     :max-aliases max-aliases
     :max-errors max-errors
     :deadline-ns eff-deadline
     :errors (volatile! [])
     :alias-count (volatile! 0)
     :alias-limit-reported? (volatile! false)
     :fragments (volatile! {})
     :frag-alias-counts (volatile! {})
     :frag-dir-usages (volatile! {})}))


(defn- add-error!
  ([vctx message]
   (add-error! vctx message nil))
  ([vctx message loc]
   (add-error! vctx message loc nil))
  ([vctx message loc extensions]
   (let [err (cond-> {:message message}
               loc (assoc :locations [loc])
               extensions (assoc :extensions extensions))
         errs (vswap! (:errors vctx) conj err)]
     (when (and (:max-errors vctx)
                (>= (count errs) (long (:max-errors vctx))))
       (throw (ex-info "Maximum validation error count reached"
                       {:grafir/max-errors-reached true}))))))


(defn- lookup-type
  [vctx type-kw]
  (get (:all-types vctx) type-kw))


(defn- composite-kind?
  [kind]
  (contains? #{:object :interface :union} kind))


(defn- input-kind?
  [kind]
  (contains? #{:scalar :enum :input-object} kind))


(defn- leaf-kind?
  [kind]
  (contains? #{:scalar :enum} kind))


(defn- possible-types
  "Returns the set of concrete :object type keywords that satisfy type-kw."
  [all-types type-kw]
  (let [tdef (get all-types type-kw)]
    (case (:kind tdef)
      :object #{type-kw}
      :union (set (:members tdef))
      :interface (into #{}
                       (keep (fn [[k v]]
                               (when (and (= :object (:kind v))
                                          (contains? (set (:interfaces v)) type-kw))
                                 k)))
                       all-types)
      #{})))


(defn- fragment-spread-possible?
  [all-types parent-type-kw frag-type-kw]
  (boolean
    (seq (set/intersection (possible-types all-types parent-type-kw)
                           (possible-types all-types frag-type-kw)))))


(defn- lookup-field
  [vctx parent-type-kw field-name]
  (cond
    (= field-name "__typename")
    typename-field-def

    (and (= field-name "__schema")
         (= parent-type-kw (:query-type (:schema vctx))))
    schema-field-def

    (and (= field-name "__type")
         (= parent-type-kw (:query-type (:schema vctx))))
    type-field-def

    :else
    (let [tdef (lookup-type vctx parent-type-kw)]
      (when (contains? #{:object :interface} (:kind tdef))
        (let [fdef (get-in tdef [:fields (keyword field-name)])]
          (when (and fdef (schema/field-exposed? fdef))
            fdef))))))


(defn- introspection-disabled-field?
  "Returns true when fname is __schema or __type on the query root type and the
   compiled schema disables introspection (:introspection? false). __typename
   stays available per the GraphQL specification."
  [vctx parent-type-kw fname]
  (and (false? (:introspection? (:schema vctx)))
       (contains? #{"__schema" "__type"} fname)
       (= parent-type-kw (:query-type (:schema vctx)))))


(defn- op-root-type
  [compiled-schema op-type]
  (case op-type
    :query (:query-type compiled-schema)
    :mutation (:mutation-type compiled-schema)
    nil))


(defn- op-directive-location
  [op-type]
  (case op-type
    :query :QUERY
    :mutation :MUTATION
    :subscription :SUBSCRIPTION
    :QUERY))


(defn- enum-value-names
  [type-def]
  (into #{}
        (map (fn [v]
               (cond
                 (map? v) (name (:name v))
                 (keyword? v) (name v)
                 :else (str v))))
        (:values type-def)))


;; ---------------------------------------------------------------------------
;; Value & Variable Usage Validation
;; ---------------------------------------------------------------------------

(defn- valid-int32?
  [v]
  (and (integer? v) (>= v int32-min) (<= v int32-max)))


(defn- valid-finite-float?
  [v]
  (and (number? v) (Double/isFinite (double v))))


(defn- collect-nested-variables!
  "Walks an AST value node inside a custom scalar literal, recording any nested
   :variable nodes into var-usages with :any-input? true and returning true when
   at least one nested variable was encountered."
  [value-node var-usages]
  (case (:kind value-node)
    :variable
    (do
      (when var-usages
        (vswap! var-usages conj {:name (:name value-node)
                                 :any-input? true
                                 :loc (:loc value-node)}))
      true)

    :list
    (reduce (fn [found? item]
              (or (collect-nested-variables! item var-usages) found?))
            false
            (:values value-node))

    :object
    (reduce (fn [found? {:keys [value]}]
              (or (collect-nested-variables! value var-usages) found?))
            false
            (:fields value-node))

    false))


(defn- validate-value!
  "Validates an AST value node against expected-type. Records variable usages
   into var-usages (volatile vector of {:name :type :has-default? :one-of? :loc})."
  [vctx value-node expected-type has-location-default? var-usages]
  (let [loc (:loc value-node)
        vkind (:kind value-node)]
    (cond
      (= vkind :variable)
      (when var-usages
        (vswap! var-usages conj {:name (:name value-node)
                                 :type expected-type
                                 :has-default? has-location-default?
                                 :one-of? false
                                 :loc loc}))

      (schema/non-null-type? expected-type)
      (if (= vkind :null)
        (add-error! vctx "Expected non-null value, found null" loc)
        (validate-value! vctx value-node (second expected-type) has-location-default? var-usages))

      (= vkind :null)
      nil

      (and (vector? expected-type) (= :list (first expected-type)))
      (let [inner (second expected-type)]
        (if (= vkind :list)
          (doseq [item (:values value-node)]
            (validate-value! vctx item inner false var-usages))
          ;; Single-item-to-list coercion
          (validate-value! vctx value-node inner false var-usages)))

      :else
      (let [tdef (lookup-type vctx expected-type)]
        (when tdef
          (case (:kind tdef)
            :scalar
            (case expected-type
              :Int (when-not (and (= vkind :int) (valid-int32? (:value value-node)))
                     (add-error! vctx (str "Expected 32-bit Int value, found " (name vkind)) loc))
              :Float (when-not (and (or (= vkind :float) (= vkind :int))
                                    (valid-finite-float? (:value value-node)))
                       (add-error! vctx (str "Expected Float value, found " (name vkind)) loc))
              :String (when-not (= vkind :string)
                        (add-error! vctx (str "Expected String value, found " (name vkind)) loc))
              :Boolean (when-not (= vkind :boolean)
                         (add-error! vctx (str "Expected Boolean value, found " (name vkind)) loc))
              :ID (when-not (or (= vkind :string) (= vkind :int))
                    (add-error! vctx (str "Expected ID value, found " (name vkind)) loc))
              ;; Custom scalar
              (when-not (collect-nested-variables! value-node var-usages)
                (when-let [parse-lit (:parse-literal tdef)]
                  (try
                    (let [res (parse-lit value-node)]
                      (when (= res :grafir/invalid)
                        (add-error! vctx (str "Invalid value for scalar " (name expected-type)) loc)))
                    (catch Exception e
                      (add-error! vctx (str "Invalid value for scalar " (name expected-type)
                                            ": " (.getMessage e))
                                  loc))))))

            :enum
            (if (= vkind :enum)
              (when-not (contains? (enum-value-names tdef) (:value value-node))
                (add-error! vctx (str "Invalid enum value '" (:value value-node)
                                      "' for enum " (name expected-type))
                            loc))
              (add-error! vctx (str "Expected enum value for " (name expected-type)
                                    ", found " (name vkind))
                          loc))

            :input-object
            (if (not= vkind :object)
              (add-error! vctx (str "Expected input object " (name expected-type)
                                    ", found " (name vkind))
                          loc)
              (let [schema-fields (:fields tdef)
                    one-of? (boolean (:one-of? tdef))
                    seen (volatile! {})]
                (doseq [fnode (:fields value-node)]
                  (let [fname (:name fnode)
                        fkw (keyword fname)
                        floc (:loc fnode)
                        fval (:value fnode)]
                    (if (contains? @seen fname)
                      (add-error! vctx (str "Duplicate input field '" fname "' on " (name expected-type)) floc)
                      (vswap! seen assoc fname fnode))
                    (if-let [fdef (get schema-fields fkw)]
                      (do
                        (when one-of?
                          (cond
                            (= (:kind fval) :null)
                            (add-error! vctx (str "@oneOf input object " (name expected-type)
                                                  " field '" fname "' must not be null")
                                        (:loc fval))

                            (= (:kind fval) :variable)
                            (when var-usages
                              (vswap! var-usages conj {:name (:name fval)
                                                       :type (:type fdef)
                                                       :has-default? false
                                                       :one-of? true
                                                       :loc (:loc fval)}))))
                        (when-not (and one-of? (= (:kind fval) :variable))
                          (validate-value! vctx fval (:type fdef) (boolean (:has-default? fdef)) var-usages)))
                      (add-error! vctx (str "Unknown input field '" fname "' on " (name expected-type)) floc))))
                (when one-of?
                  (when (not= (count (:fields value-node)) 1)
                    (add-error! vctx (str "@oneOf input object " (name expected-type)
                                          " must specify exactly one field")
                                loc)))
                (doseq [[fkw fdef] schema-fields]
                  (when (and (schema/non-null-type? (:type fdef))
                             (not (:has-default? fdef))
                             (not (contains? @seen (name fkw))))
                    (add-error! vctx (str "Missing required input field '" (name fkw)
                                          "' on " (name expected-type))
                                loc)))))

            nil))))))


;; ---------------------------------------------------------------------------
;; Arguments & Directives Validation
;; ---------------------------------------------------------------------------

(defn- validate-arguments!
  [vctx ast-args arg-defs owner-desc owner-loc var-usages]
  (let [seen (volatile! #{})]
    (doseq [arg ast-args]
      (let [aname (:name arg)
            akw (keyword aname)
            aloc (:loc arg)]
        (if (contains? @seen aname)
          (add-error! vctx (str "Duplicate argument '" aname "' on " owner-desc) aloc)
          (vswap! seen conj aname))
        (if-let [adef (get arg-defs akw)]
          (validate-value! vctx (:value arg) (:type adef) (boolean (:has-default? adef)) var-usages)
          (add-error! vctx (str "Unknown argument '" aname "' on " owner-desc) aloc))))
    (doseq [[akw adef] arg-defs]
      (when (and (schema/non-null-type? (:type adef))
                 (not (:has-default? adef))
                 (not (contains? @seen (name akw))))
        (add-error! vctx (str "Missing required argument '" (name akw) "' on " owner-desc) owner-loc)))))


(defn- validate-directives!
  [vctx directives location-kw var-usages]
  (let [seen (volatile! #{})]
    (doseq [d directives]
      (let [dname (:name d)
            dkw (keyword dname)
            dloc (:loc d)]
        (if (contains? unsupported-directives dname)
          (add-error! vctx (str "Directive @" dname " is not supported") dloc)
          (if-let [ddef (get (:directives vctx) dkw)]
            (do
              (when-not (contains? (set (:locations ddef)) location-kw)
                (add-error! vctx (str "Directive @" dname " may not be used on " (name location-kw)) dloc))
              (when (and (contains? @seen dname) (not (:repeatable? ddef)))
                (add-error! vctx (str "Directive @" dname " can only be used once at this location") dloc))
              (vswap! seen conj dname)
              (validate-arguments! vctx (:arguments d) (:args ddef) (str "@" dname) dloc var-usages))
            (add-error! vctx (str "Unknown directive @" dname) dloc)))))))


;; ---------------------------------------------------------------------------
;; Fragment Cycle Detection (Lean 4 Verified Kernel)
;; ---------------------------------------------------------------------------

(defn- collect-direct-spreads
  [sel-set]
  (letfn [(walk
            [acc ss]
            (if-not ss
              acc
              (reduce (fn [a sel]
                        (case (:kind sel)
                          :fragment-spread (conj a (:name sel))
                          :inline-fragment (walk a (:selection-set sel))
                          :field (walk a (:selection-set sel))
                          a))
                      acc
                      (:selections ss))))]
    (walk #{} sel-set)))


(defn- find-cyclic-fragments
  "Returns set of fragment names that participate in a cycle."
  [adj deadline-ns]
  (let [cyclic (volatile! #{})]
    (doseq [start (keys adj)]
      (check-deadline! deadline-ns)
      (let [visited (volatile! #{})]
        (letfn [(reaches-start?
                  [node]
                  (check-deadline! deadline-ns)
                  (let [neighbors (get adj node)]
                    (if (contains? neighbors start)
                      true
                      (boolean
                        (some (fn [n]
                                (when-not (contains? @visited n)
                                  (vswap! visited conj n)
                                  (reaches-start? n)))
                              neighbors)))))]
          (when (reaches-start? start)
            (vswap! cyclic conj start)))))
    @cyclic))


(defn- validate-fragment-cycles!
  [vctx fragment-defs]
  (let [adj (into {}
                  (map (fn [fdef]
                         [(:name fdef) (collect-direct-spreads (:selection-set fdef))]))
                  fragment-defs)]
    (when (and (seq adj) (kernel/has-cycle? adj))
      (let [cyclic-names (find-cyclic-fragments adj (:deadline-ns vctx))]
        (if (seq cyclic-names)
          (doseq [fdef fragment-defs
                  :when (contains? cyclic-names (:name fdef))]
            (add-error! vctx (str "Cannot spread fragment '" (:name fdef) "' within itself") (:loc fdef)))
          (add-error! vctx "Fragment definitions contain a cycle" (:loc (first fragment-defs))))))))


;; ---------------------------------------------------------------------------
;; Overlapping Fields Can Be Merged
;; ---------------------------------------------------------------------------

(defn- normalize-ast-value
  [v]
  (when v
    (case (:kind v)
      :variable [:variable (:name v)]
      :int [:int (:value v)]
      :float [:float (:value v)]
      :string [:string (:value v)]
      :boolean [:boolean (:value v)]
      :null [:null]
      :enum [:enum (:value v)]
      :list [:list (mapv normalize-ast-value (:values v))]
      :object [:object (into {}
                             (map (fn [{:keys [name value]}]
                                    [name (normalize-ast-value value)]))
                             (:fields v))]
      [(:kind v) (:value v)])))


(defn- normalize-ast-args
  [args]
  (if (empty? args)
    {}
    (into {}
          (map (fn [{:keys [name value]}]
                 [name (normalize-ast-value value)]))
          args)))


(defn- same-response-shape?
  [all-types t1 t2]
  (cond
    (or (schema/non-null-type? t1) (schema/non-null-type? t2))
    (and (schema/non-null-type? t1)
         (schema/non-null-type? t2)
         (same-response-shape? all-types (second t1) (second t2)))

    (or (and (vector? t1) (= :list (first t1)))
        (and (vector? t2) (= :list (first t2))))
    (and (vector? t1) (= :list (first t1))
         (vector? t2) (= :list (first t2))
         (same-response-shape? all-types (second t1) (second t2)))

    :else
    (let [d1 (get all-types t1)
          d2 (get all-types t2)]
      (cond
        (or (leaf-kind? (:kind d1)) (leaf-kind? (:kind d2)))
        (= t1 t2)

        (and (composite-kind? (:kind d1)) (composite-kind? (:kind d2)))
        true

        :else (= t1 t2)))))


(defn- collect-fields-for-merge
  [vctx parent-type-kw sel-set seen-frags]
  (check-deadline! (:deadline-ns vctx))
  (let [fragments @(:fragments vctx)]
    (reduce
      (fn [acc sel]
        (check-deadline! (:deadline-ns vctx))
        (case (:kind sel)
          :field
          (let [fdef (lookup-field vctx parent-type-kw (:name sel))]
            (conj acc {:parent-type parent-type-kw
                       :field sel
                       :field-def fdef
                       :response-name (or (:alias sel) (:name sel))}))

          :inline-fragment
          (let [next-type (if-let [tc (:type-condition sel)]
                            (keyword tc)
                            parent-type-kw)
                next-tdef (lookup-type vctx next-type)]
            (if (and next-tdef (composite-kind? (:kind next-tdef)))
              (into acc (collect-fields-for-merge vctx next-type (:selection-set sel) seen-frags))
              acc))

          :fragment-spread
          (let [fname (:name sel)]
            (if (contains? @seen-frags fname)
              acc
              (if-let [frag (get fragments fname)]
                (let [next-type (keyword (:type-condition frag))
                      next-tdef (lookup-type vctx next-type)]
                  (vswap! seen-frags conj fname)
                  (if (and next-tdef (composite-kind? (:kind next-tdef)))
                    (into acc (collect-fields-for-merge vctx next-type (:selection-set frag) seen-frags))
                    acc))
                acc)))

          acc))
      []
      (:selections sel-set))))


(defn- dedupe-merge-group
  [deadline-ns group]
  (loop [remaining group
         seen #{}
         acc (transient [])]
    (if (empty? remaining)
      (persistent! acc)
      (let [entry (first remaining)
            _ (check-deadline! deadline-ns)
            norm-args (normalize-ast-args (get-in entry [:field :arguments]))
            sig [(:parent-type entry) (get-in entry [:field :name]) norm-args]]
        (if (contains? seen sig)
          (recur (rest remaining) seen acc)
          (recur (rest remaining)
                 (conj seen sig)
                 (conj! acc (assoc entry :norm-args norm-args))))))))


(defn- make-merge-state
  []
  {:sel-ids (java.util.IdentityHashMap.)
   :visited (volatile! #{})})


(defn- sel-set-id!
  [^java.util.IdentityHashMap sel-ids sel-set]
  (or (.get sel-ids sel-set)
      (let [id (Integer/valueOf (inc (.size sel-ids)))]
        (.put sel-ids sel-set id)
        id)))


(defn- dedupe-parent-sel-pairs
  [^java.util.IdentityHashMap sel-ids pairs]
  (loop [remaining pairs
         seen #{}
         deduped (transient [])
         key-vec (transient [])]
    (if (empty? remaining)
      [(persistent! deduped) (persistent! key-vec)]
      (let [[pt ss :as pair] (first remaining)]
        (if (or (nil? ss) (empty? (:selections ss)))
          (recur (rest remaining) seen deduped key-vec)
          (let [k [pt (sel-set-id! sel-ids ss)]]
            (if (contains? seen k)
              (recur (rest remaining) seen deduped key-vec)
              (recur (rest remaining)
                     (conj seen k)
                     (conj! deduped pair)
                     (conj! key-vec k)))))))))


(defn- validate-overlapping-fields-pairs!
  [vctx parent-sel-pairs ^long depth merge-state]
  (let [deadline-ns (:deadline-ns vctx)
        _ (check-deadline! deadline-ns)
        [deduped key-vec] (dedupe-parent-sel-pairs (:sel-ids merge-state) parent-sel-pairs)]
    (when (and (seq deduped)
               (not (contains? @(:visited merge-state) key-vec)))
      (vswap! (:visited merge-state) conj key-vec)
      (let [seen-frags (volatile! #{})
            entries (reduce (fn [acc [pt ss]]
                              (into acc (collect-fields-for-merge vctx pt ss seen-frags)))
                            []
                            deduped)
            grouped (group-by :response-name entries)
            all-types (:all-types vctx)
            max-depth (:max-depth vctx)
            next-depth (inc depth)
            depth-exceeded? (and max-depth (> next-depth (long max-depth)))]
        (doseq [[rname group] grouped
                :when (> (count group) 1)]
          (let [unique-group (dedupe-merge-group deadline-ns group)
                n (count unique-group)]
            (when (> n 1)
              (dotimes [i n]
                (check-deadline! deadline-ns)
                (let [a (nth unique-group i)
                      pa (:parent-type a)
                      fa (:field a)
                      da (:field-def a)
                      na (:norm-args a)
                      pa-kind (:kind (get all-types pa))]
                  (doseq [j (range (inc i) n)]
                    (check-deadline! deadline-ns)
                    (let [b (nth unique-group j)
                          pb (:parent-type b)
                          fb (:field b)
                          db (:field-def b)
                          nb (:norm-args b)
                          pb-kind (:kind (get all-types pb))]
                      (when (and da db)
                        (when-not (same-response-shape? all-types (:type da) (:type db))
                          (add-error! vctx
                                      (str "Fields '" rname "' conflict because they return conflicting types")
                                      (:loc fb)))
                        (when (or (= pa pb)
                                  (not= :object pa-kind)
                                  (not= :object pb-kind))
                          (when (not= (:name fa) (:name fb))
                            (add-error! vctx
                                        (str "Fields '" rname "' conflict because '" (:name fa)
                                             "' and '" (:name fb) "' are different fields")
                                        (:loc fb)))
                          (when (not= na nb)
                            (add-error! vctx
                                        (str "Fields '" rname "' conflict because they have differing arguments")
                                        (:loc fb))))))))))))
        ;; Recursively check merged sub-selection sets preserving each selection set's parent type
        (when-not depth-exceeded?
          (doseq [[_ group] grouped]
            (let [sub-sels (into []
                                 (keep (fn [{:keys [field field-def]}]
                                         (when (and field-def (:selection-set field))
                                           (let [ret-type (schema/unwrap-type (:type field-def))
                                                 ret-def (get all-types ret-type)]
                                             (when (and ret-def (composite-kind? (:kind ret-def)))
                                               [ret-type (:selection-set field)])))))
                                 group)]
              (when (seq sub-sels)
                (validate-overlapping-fields-pairs! vctx sub-sels next-depth merge-state)))))))))


(defn- validate-overlapping-fields!
  ([vctx parent-type-kw sel-set]
   (validate-overlapping-fields! vctx parent-type-kw sel-set (make-merge-state)))
  ([vctx parent-type-kw sel-set merge-state]
   (when sel-set
     (validate-overlapping-fields-pairs! vctx [[parent-type-kw sel-set]] 0 merge-state))))


;; ---------------------------------------------------------------------------
;; Selection Set Validation (with depth & alias limits)
;; ---------------------------------------------------------------------------

(defn- saturating-add
  ^long [^long cap ^long a ^long b]
  (let [rem (- cap a)]
    (if (<= rem b)
      cap
      (+ a b))))


(defn- alias-cap
  ^long [max-aliases]
  (if max-aliases
    (let [m (long max-aliases)]
      (if (= m Long/MAX_VALUE) Long/MAX_VALUE (inc m)))
    Long/MAX_VALUE))


(defn- compute-fragment-alias-counts
  [fragments max-aliases]
  (let [cap (alias-cap max-aliases)
        memo (volatile! {})]
    (letfn [(count-sel-set
              [ss visiting]
              (if-not ss
                0
                (reduce
                  (fn [^long acc sel]
                    (case (:kind sel)
                      :field
                      (let [self (if (:alias sel) 1 0)
                            sub (count-sel-set (:selection-set sel) visiting)]
                        (saturating-add cap acc (saturating-add cap self sub)))

                      :inline-fragment
                      (saturating-add cap acc (count-sel-set (:selection-set sel) visiting))

                      :fragment-spread
                      (saturating-add cap acc (count-frag (:name sel) visiting))

                      acc))
                  0
                  (:selections ss))))
            (count-frag
              [fname visiting]
              (cond
                (contains? @memo fname) (long (get @memo fname))
                (contains? visiting fname) 0
                :else
                (let [cnt (if-let [fdef (get fragments fname)]
                            (count-sel-set (:selection-set fdef) (conj visiting fname))
                            0)]
                  (vswap! memo assoc fname cnt)
                  cnt)))]
      (doseq [fname (keys fragments)]
        (count-frag fname #{}))
      @memo)))


(defn- record-aliases!
  [vctx ^long delta loc]
  (when (pos? delta)
    (let [max-aliases (:max-aliases vctx)
          cap (alias-cap max-aliases)
          cnt (vswap! (:alias-count vctx) #(saturating-add cap (long %) delta))]
      (when (and max-aliases (> (long cnt) (long max-aliases))
                 (not @(:alias-limit-reported? vctx)))
        (vreset! (:alias-limit-reported? vctx) true)
        (add-error! vctx
                    (str "Alias count exceeds maximum allowed limit of " max-aliases)
                    loc)))))


(defn- validate-selection-set!
  [vctx parent-type-kw sel-set depth visited-frags validated-frags var-usages used-frags]
  (when sel-set
    (check-deadline! (:deadline-ns vctx))
    (let [fragments @(:fragments vctx)
          all-types (:all-types vctx)
          max-depth (:max-depth vctx)]
      (doseq [sel (:selections sel-set)]
        (check-deadline! (:deadline-ns vctx))
        (case (:kind sel)
          :field
          (let [fname (:name sel)
                floc (:loc sel)
                next-depth (inc (long depth))
                depth-exceeded? (and max-depth (> next-depth (long max-depth)))]
            (when depth-exceeded?
              (add-error! vctx
                          (str "Query depth " next-depth " exceeds maximum allowed depth of " max-depth)
                          floc))
            (when (:alias sel)
              (record-aliases! vctx 1 floc))
            (validate-directives! vctx (:directives sel) :FIELD var-usages)
            (if-let [fdef (when-not (introspection-disabled-field? vctx parent-type-kw fname)
                            (lookup-field vctx parent-type-kw fname))]
              (do
                (validate-arguments! vctx (:arguments sel) (:args fdef)
                                     (str (name parent-type-kw) "." fname) floc var-usages)
                (let [return-named (schema/unwrap-type (:type fdef))
                      return-def (lookup-type vctx return-named)
                      return-kind (:kind return-def)
                      sub-sel (:selection-set sel)]
                  (cond
                    (leaf-kind? return-kind)
                    (when sub-sel
                      (add-error! vctx
                                  (str "Field '" fname "' must not have a selection since type '"
                                       (name return-named) "' has no subfields")
                                  (:loc sub-sel)))

                    (composite-kind? return-kind)
                    (if sub-sel
                      (when-not depth-exceeded?
                        (validate-selection-set! vctx return-named sub-sel next-depth visited-frags validated-frags var-usages used-frags))
                      (add-error! vctx
                                  (str "Field '" fname "' of type '" (name return-named)
                                       "' must have a selection of subfields")
                                  floc)))))
              (if (introspection-disabled-field? vctx parent-type-kw fname)
                (add-error! vctx
                            (or (:introspection-disabled-message (:schema vctx))
                                (str "GraphQL introspection has been disabled, but the requested query contained the field \""
                                     fname "\"."))
                            floc
                            {:validationErrorCode "INTROSPECTION_DISABLED"})
                (add-error! vctx
                            (str "Cannot query field '" fname "' on type '" (name parent-type-kw) "'")
                            floc))))

          :inline-fragment
          (do
            (validate-directives! vctx (:directives sel) :INLINE_FRAGMENT var-usages)
            (let [tc (:type-condition sel)
                  target-type-kw (if tc (keyword tc) parent-type-kw)]
              (if tc
                (let [tdef (lookup-type vctx target-type-kw)]
                  (cond
                    (nil? tdef)
                    (add-error! vctx (str "Unknown type '" tc "' in inline fragment") (:loc sel))

                    (not (composite-kind? (:kind tdef)))
                    (add-error! vctx (str "Fragment cannot condition on non-composite type '" tc "'") (:loc sel))

                    (not (fragment-spread-possible? all-types parent-type-kw target-type-kw))
                    (add-error! vctx
                                (str "Fragment cannot be spread here as objects of type '"
                                     (name parent-type-kw) "' can never be of type '" tc "'")
                                (:loc sel))

                    :else
                    (validate-selection-set! vctx target-type-kw (:selection-set sel) depth visited-frags validated-frags var-usages used-frags)))
                (validate-selection-set! vctx parent-type-kw (:selection-set sel) depth visited-frags validated-frags var-usages used-frags))))

          :fragment-spread
          (let [fname (:name sel)
                sloc (:loc sel)]
            (validate-directives! vctx (:directives sel) :FRAGMENT_SPREAD var-usages)
            (if-let [frag (get fragments fname)]
              (do
                (when used-frags
                  (vswap! used-frags conj fname))
                (let [frag-type-kw (keyword (:type-condition frag))
                      frag-tdef (lookup-type vctx frag-type-kw)]
                  (when (and frag-tdef (composite-kind? (:kind frag-tdef)))
                    (when-not (fragment-spread-possible? all-types parent-type-kw frag-type-kw)
                      (add-error! vctx
                                  (str "Fragment '" fname "' cannot be spread here as objects of type '"
                                       (name parent-type-kw) "' can never be of type '" (:type-condition frag) "'")
                                  sloc))
                    (let [cache-key [fname depth]]
                      (when-not (contains? visited-frags fname)
                        (if (contains? @validated-frags cache-key)
                          (record-aliases! vctx (long (get @(:frag-alias-counts vctx) fname 0)) sloc)
                          (do
                            (vswap! validated-frags conj cache-key)
                            (validate-selection-set! vctx frag-type-kw (:selection-set frag) depth
                                                     (conj visited-frags fname) validated-frags var-usages used-frags))))))))
              (add-error! vctx (str "Unknown fragment '" fname "'") sloc)))

          nil)))))


;; ---------------------------------------------------------------------------
;; Variable Compatibility Rules
;; ---------------------------------------------------------------------------

(defn- variable-allowed-in-position?
  [all-types var-type has-non-null-var-default? loc-type loc-has-default? one-of?]
  (cond
    one-of?
    (and (schema/non-null-type? var-type)
         (schema/subtype? all-types (second var-type) loc-type))

    (and (schema/non-null-type? loc-type)
         (not (schema/non-null-type? var-type)))
    (and (or has-non-null-var-default? loc-has-default?)
         (schema/subtype? all-types var-type (second loc-type)))

    :else
    (schema/subtype? all-types var-type loc-type)))


(defn- validate-operation!
  [vctx op used-frags]
  (let [op-type (:operation op)
        op-loc (:loc op)]
    ;; Reset per-operation alias count
    (vreset! (:alias-count vctx) 0)
    (vreset! (:alias-limit-reported? vctx) false)
    (if (= :subscription op-type)
      (add-error! vctx "Subscriptions are not supported" op-loc)
      (let [var-defs (volatile! {})
            var-usages (volatile! [])]
        ;; Validate variable definitions
        (doseq [vd (:variable-definitions op)]
          (let [vname (:name vd)
                vloc (:loc vd)
                vtype (coerce/ast-type->edn (:type vd))
                base-type (schema/unwrap-type vtype)
                base-def (lookup-type vctx base-type)]
            (if (contains? @var-defs vname)
              (add-error! vctx (str "There can be only one variable named '$" vname "'") vloc)
              (vswap! var-defs assoc vname {:type vtype
                                            :default-value (:default-value vd)
                                            :loc vloc}))
            (cond
              (nil? base-def)
              (add-error! vctx (str "Unknown type '" (name base-type) "' for variable '$" vname "'") vloc)

              (not (input-kind? (:kind base-def)))
              (add-error! vctx (str "Variable '$" vname "' cannot be non-input type '" (name base-type) "'") vloc)

              :else
              (when-let [dv (:default-value vd)]
                (validate-value! vctx dv vtype false nil)))
            (validate-directives! vctx (:directives vd) :VARIABLE_DEFINITION nil)))
        ;; Validate operation directives
        (validate-directives! vctx (:directives op) (op-directive-location op-type) var-usages)
        ;; Validate selection set against root type
        (let [op-used-frags (volatile! #{})]
          (if-let [root-type (op-root-type (:schema vctx) op-type)]
            (do
              (validate-overlapping-fields! vctx root-type (:selection-set op))
              (validate-selection-set! vctx root-type (:selection-set op) 0 #{} (volatile! #{}) var-usages op-used-frags))
            (add-error! vctx (str "Schema is not configured for " (name op-type) " operations") op-loc))
          (when used-frags
            (vswap! used-frags into @op-used-frags))
          (let [frag-dir-usages @(:frag-dir-usages vctx)]
            (doseq [fname @op-used-frags
                    :let [du (get frag-dir-usages fname)]
                    :when (seq du)]
              (vswap! var-usages into du))))
        ;; Check all variable uses defined & in allowed positions
        (let [defined @var-defs
              used-names (volatile! #{})
              all-types (:all-types vctx)]
          (doseq [{:keys [name type has-default? one-of? any-input? loc]} @var-usages]
            (if-let [vd (get defined name)]
              (do
                (vswap! used-names conj name)
                (when-not any-input?
                  (let [dv (:default-value vd)
                        has-non-null-default? (and (some? dv) (not= :null (:kind dv)))]
                    (when-not (variable-allowed-in-position?
                                all-types (:type vd) has-non-null-default? type has-default? one-of?)
                      (add-error! vctx
                                  (str "Variable '$" name "' is not allowed in this position")
                                  loc)))))
              (add-error! vctx (str "Variable '$" name "' is not defined") loc)))
          ;; Check all declared variables are used
          (doseq [[vname vd] defined]
            (when-not (contains? @used-names vname)
              (add-error! vctx (str "Variable '$" vname "' is never used") (:loc vd)))))))))


;; ---------------------------------------------------------------------------
;; Public Entrypoint
;; ---------------------------------------------------------------------------

(defn validate-document
  "Validates a parsed GraphQL executable document AST against compiled-schema.
   Returns a vector of error maps [{:message str :locations [{:line n :column m}]}].
   An empty vector [] indicates a valid document.

   Options:
   - :max-depth   (default 16)
   - :max-aliases (default 64)
   - :max-errors  (default 100)"
  ([compiled-schema document]
   (validate-document compiled-schema document nil))
  ([compiled-schema document opts]
   (let [doc (if (string? document)
               (parser/parse-document document opts)
               document)
         vctx (make-ctx compiled-schema doc opts)]
     (try
       (let [defs (:definitions doc)
             operations (volatile! [])
             fragments (volatile! [])
             op-names (volatile! #{})
             frag-map (volatile! {})]
         ;; Pass 1: Classify definitions, enforce executable-only, unique names
         (doseq [d defs]
           (case (:kind d)
             :operation-definition
             (do
               (vswap! operations conj d)
               (when-let [oname (:name d)]
                 (if (contains? @op-names oname)
                   (add-error! vctx (str "There can be only one operation named '" oname "'") (:loc d))
                   (vswap! op-names conj oname))))

             :fragment-definition
             (let [fname (:name d)]
               (vswap! fragments conj d)
               (if (contains? @frag-map fname)
                 (add-error! vctx (str "There can be only one fragment named '" fname "'") (:loc d))
                 (vswap! frag-map assoc fname d)))

             (add-error! vctx (str "Document contains non-executable definition (" (name (:kind d)) ")") (:loc d))))

         (vreset! (:fragments vctx) @frag-map)
         (vreset! (:frag-alias-counts vctx)
                  (compute-fragment-alias-counts @frag-map (:max-aliases vctx)))

         ;; Lone anonymous operation
         (let [ops @operations]
           (when (> (count ops) 1)
             (doseq [op ops
                     :when (nil? (:name op))]
               (add-error! vctx "This anonymous operation must be the only defined operation" (:loc op)))))

         ;; Validate fragment definitions (type condition, directives, cycles)
         (doseq [fdef @fragments]
           (let [dir-usages (volatile! [])]
             (validate-directives! vctx (:directives fdef) :FRAGMENT_DEFINITION dir-usages)
             (when (seq @dir-usages)
               (vswap! (:frag-dir-usages vctx) update (:name fdef) (fnil into []) @dir-usages)))
           (let [tc (:type-condition fdef)
                 tdef (lookup-type vctx (keyword tc))]
             (cond
               (nil? tdef)
               (add-error! vctx (str "Unknown type '" tc "' on fragment '" (:name fdef) "'") (:loc fdef))

               (not (composite-kind? (:kind tdef)))
               (add-error! vctx (str "Fragment '" (:name fdef) "' cannot condition on non-composite type '" tc "'") (:loc fdef)))))

         (validate-fragment-cycles! vctx @fragments)

         ;; Validate each operation and track used fragments
         (let [used-frags (volatile! #{})
               unused-validated-frags (volatile! #{})
               unused-merge-state (make-merge-state)]
           (doseq [op @operations]
             (validate-operation! vctx op used-frags))

           ;; Unused fragments & standalone validation of unused fragments
           (doseq [fdef @fragments]
             (let [fname (:name fdef)]
               (when-not (contains? @used-frags fname)
                 (add-error! vctx (str "Fragment '" fname "' is never used") (:loc fdef))
                 (let [frag-type-kw (keyword (:type-condition fdef))
                       frag-tdef (lookup-type vctx frag-type-kw)
                       cache-key [fname 0]]
                   (when (and frag-tdef
                              (composite-kind? (:kind frag-tdef))
                              (not (contains? @unused-validated-frags cache-key)))
                     (vreset! (:alias-count vctx) 0)
                     (vreset! (:alias-limit-reported? vctx) false)
                     (vswap! unused-validated-frags conj cache-key)
                     (validate-overlapping-fields! vctx frag-type-kw (:selection-set fdef) unused-merge-state)
                     (validate-selection-set! vctx
                                              frag-type-kw
                                              (:selection-set fdef)
                                              0
                                              #{fname}
                                              unused-validated-frags
                                              (volatile! [])
                                              nil))))))))

       (catch clojure.lang.ExceptionInfo e
         (when-not (:grafir/max-errors-reached (ex-data e))
           (throw e))))
     @(:errors vctx))))
