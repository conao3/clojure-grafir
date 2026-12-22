(ns grafir.kernel
  "Bridge between idiomatic EDN and the Verified Kernel (`grafir.generated.*`).

  Each function lowers its EDN input into the flat integer-indexed arrays of
  the Lean modules `Grafir.Cycle`, `Grafir.Cost` and `Grafir.Shaper`, calls the
  generated code, and lifts the result back into EDN."
  (:require
    [grafir.generated.grafir.cost :as cost]
    [grafir.generated.grafir.cycle :as cycle]
    [grafir.generated.grafir.shaper :as shaper]
    [leanfran.runtime :as rt]))


(set! *warn-on-reflection* true)


;; Cycle detection

(defn- lower-graph
  "Lower `{node #{dep ...}}` into an adjacency vector of node indices.
  Dependencies that are not keys become nodes without edges."
  [adj-map]
  (let [nodes (vec (distinct (concat (keys adj-map) (mapcat val adj-map))))
        index (zipmap nodes (range))]
    (mapv (fn [node] (mapv index (get adj-map node))) nodes)))


(defn has-cycle?
  "Whether the directed graph has a cycle. The graph is a map
  `{node #{dep ...}}`, or an already lowered adjacency vector whose entry `i`
  lists the node indices that node `i` depends on."
  [adj]
  (boolean (cycle/has-cycle (if (map? adj)
                              (lower-graph adj)
                              (mapv (fn [deps] (mapv long deps)) adj)))))


;; Static cost bound

(defn- lower-cost-tree
  "Flatten a cost tree into a pre-order vector of `CostNode` maps."
  [tree]
  (letfn [(walk
            [nodes node]
            (let [idx (count nodes)
                  nodes (conj nodes nil)
                  [nodes kids] (reduce (fn [[nodes kids] child]
                                         [(walk nodes child) (conj kids (count nodes))])
                                       [nodes []]
                                       (:children node))]
              (assoc nodes idx {:self-cost (:self-cost node 1)
                                :max-factor (:max-factor node 1)
                                :children kids})))]
    (walk [] tree)))


(defn cost-bound
  "The static cost upper bound of the cost tree
  `{:self-cost n :max-factor m :children [...]}`: `self-cost` (default 1) plus
  `max-factor` (default 1) times the bounds of the children. `nil` costs 0."
  [tree-spec]
  (if (nil? tree-spec)
    0
    (cost/cost-bound (lower-cost-tree tree-spec) 0)))


;; Result shaping

(def ^:private auth-decision
  {:allow :allow
   :mask :silent-mask
   :deny :deny-error})


(defn- node-null?
  [node]
  (if (contains? node :null?)
    (boolean (:null? node))
    (and (not (contains? node :children))
         (not (contains? node :items))
         (nil? (:value node)))))


(defn- lower-result
  "Flatten an execution tree in pre-order. Returns the vectors of field specs,
  raw nodes, authorization decisions, the Clojure-side node kinds and response
  keys, and the value table that the raw nodes refer to by `val-tag` (0 is
  `null`)."
  [root]
  ;; Append each column in place while walking this one response. Freeze
  ;; all columns before passing them to the generated kernel.
  (let [specs (java.util.ArrayList.)
        raw (java.util.ArrayList.)
        auth (java.util.ArrayList.)
        kinds (java.util.ArrayList.)
        keys (java.util.ArrayList.)
        values (java.util.ArrayList.)]
    (letfn [(add
              [node segment k]
              (let [idx (.size raw)
                    null? (node-null? node)
                    kind (cond
                           (contains? node :items) :list
                           (contains? node :children) :object
                           :else :leaf)
                    tag (if (and (= kind :leaf) (not null?))
                          (do (.add values (:value node)) (.size values))
                          0)]
                (.add specs {:name segment
                             :is-non-null (boolean (:non-null? node))
                             :is-internal (boolean (:internal? node))})
                (.add raw nil)
                (.add auth (auth-decision (:auth node :allow) :deny-error))
                (.add kinds kind)
                (.add keys k)
                (let [kids (if null?
                             []
                             (case kind
                               :object (mapv (fn [child] (add child (name (:name child)) (:name child)))
                                             (:children node))
                               :list (mapv (fn [i item] (add item (str i) i)) (range) (:items node))
                               :leaf []))]
                  (.set raw idx {:spec-idx idx :val-tag tag :is-null null? :children kids})
                  idx)))]
      (add root "" nil)
      {:specs (vec specs) :raw (vec raw) :auth (vec auth)
       :kinds (vec kinds) :keys (vec keys) :values (vec values)})))


(defn- lift-path
  [path]
  (mapv (fn [segment]
          (if (re-matches #"\d+" segment) (parse-long segment) segment))
        path))


(defn- build-ordered-object
  [response-keys lift children]
  ;; PersistentArrayMap retains insertion order up to eight distinct keys.
  ;; Preserve order even past that threshold, with the last duplicate winning.
  (if (<= (count children) 8)
    (reduce (fn [m i] (assoc m (nth response-keys i) (lift i))) (array-map) children)
    (let [entries (java.util.LinkedHashMap.)]
      (doseq [i children]
        (.put entries (nth response-keys i) (lift i)))
      (apply array-map (mapcat (juxt key val) entries)))))


;; Specialize the conversion at the pinned generated boundary. Check the
;; layout once, before any request. Never guess field offsets after codegen.
(defn- check-layout!
  [type expected]
  (let [descriptor (get (rt/registered-types) (str "Grafir.Shaper." type))]
    (when-not (= expected (or (:ctors descriptor) (:fields descriptor)))
      (throw (ex-info "Unexpected generated shaper layout" {:type type})))))


(check-layout! "AuthDecision" [:allow :silent-mask :deny-error])


(check-layout! "FieldSpec" [[:name [:obj 0] :string]
                            [:is-non-null [:scalar 0] :bool]
                            [:is-internal [:scalar 1] :bool]])


(check-layout! "RawNode" [[:spec-idx [:obj 0] :nat]
                          [:val-tag [:obj 1] :nat]
                          [:is-null [:scalar 0] :bool]
                          [:children [:obj 2] [:array :nat]]])


(check-layout! "ShapeResult" [[:data-null [:scalar 0] :bool]
                              [:nodes [:obj 0] [:array [:ref "Grafir.Shaper.ShapedNode"]]]
                              [:errors [:obj 1] [:array [:ref "Grafir.Shaper.ShapeError"]]]])


(check-layout! "ShapedNode" [[:spec-idx [:obj 0] :nat]
                             [:val-tag [:obj 1] :nat]
                             [:is-null [:scalar 0] :bool]
                             [:visible [:scalar 1] :bool]
                             [:children [:obj 2] [:array :nat]]])


(defn- run-shaper
  "Lowered indices are non-negative and children are already vectors.
   Pass them to the same generated function called by shaper/shape."
  [{:keys [specs raw auth]}]
  (#'shaper/lean--Grafir-Shaper-shape
   (mapv (fn [{:keys [name is-non-null is-internal]}]
           (doto (rt/ctor 0 1 2 name)
             (rt/sset! 0 (if is-non-null 1 0))
             (rt/sset! 1 (if is-internal 1 0)))) specs)
   (mapv (fn [{:keys [spec-idx val-tag children is-null]}]
           (doto (rt/ctor 0 3 1 spec-idx val-tag children)
             (rt/sset! 0 (if is-null 1 0)))) raw)
   (mapv #(case % :allow 0 :silent-mask 1 :deny-error 2) auth)
   0))


(defn- lift-data
  [{:keys [kinds values] response-keys :keys} nodes idx]
  (letfn [(lift
            [i]
            (let [node (nth nodes i)]
              (when (zero? (rt/sproj node 0))
                (case (nth kinds i)
                  :object (build-ordered-object response-keys lift (rt/proj node 2))
                  :list (mapv lift (rt/proj node 2))
                  :leaf (nth values (dec (rt/proj node 1)))))))]
    (lift idx)))


(defn shape-result
  "Shape an execution tree into a GraphQL response `{:data ... :errors [...]}`.

  A node is `{:name n :non-null? b :internal? b :auth :allow|:mask|:deny
  :value v :children [...]}`; a list field carries `:items [...]` instead of
  `:children`, and `:null? true` marks an object or list as `null`. The root
  node is the response data object. Internal fields are pruned, `:mask`
  returns `null` silently, `:deny` returns `null` with an error, and `null` in
  a Non-Null field bubbles to the nearest nullable ancestor. The response is
  built from the kernel result only, so the values of masked and denied fields
  never reach it."
  [root-tree]
  (let [{:keys [auth] :as lowered} (lower-result root-tree)
        result (run-shaper lowered)
        errors (mapv (fn [{:keys [node-idx path]}]
                       {:message (if (= :deny-error (nth auth node-idx))
                                   "Not authorized"
                                   "Cannot return null for non-nullable field")
                        :path (lift-path path)})
                     (rt/to-clj [:array [:ref "Grafir.Shaper.ShapeError"]] (rt/proj result 1)))
        data (when (zero? (rt/sproj result 0))
               (lift-data lowered (rt/proj result 0) 0))]
    (cond-> {:data data}
      (seq errors) (assoc :errors errors))))
