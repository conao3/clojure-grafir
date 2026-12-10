(ns grafir.kernel
  "Bridge between idiomatic EDN and the Verified Kernel (`grafir.generated.*`).

  Each function lowers its EDN input into the flat integer-indexed arrays of
  the Lean modules `Grafir.Cycle`, `Grafir.Cost` and `Grafir.Shaper`, calls the
  generated code, and lifts the result back into EDN."
  (:require
    [grafir.generated.grafir.cost :as cost]
    [grafir.generated.grafir.cycle :as cycle]
    [grafir.generated.grafir.shaper :as shaper]))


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
  (letfn [(add
            [acc node segment k kind]
            (let [idx (count (:raw acc))
                  null? (node-null? node)
                  leaf? (= kind :leaf)
                  values (:values acc)
                  tag (if (and leaf? (not null?)) (inc (count values)) 0)
                  acc (-> acc
                          (update :specs conj {:name segment
                                               :is-non-null (boolean (:non-null? node))
                                               :is-internal (boolean (:internal? node))})
                          (update :raw conj nil)
                          (update :auth conj (auth-decision (:auth node :allow) :deny-error))
                          (update :kinds conj kind)
                          (update :keys conj k)
                          (update :values #(if (pos? tag) (conj % (:value node)) %)))
                  children (cond
                             (= kind :object) (map (fn [child]
                                                     [child (name (:name child)) (:name child) (child-kind child)])
                                                   (:children node))
                             (= kind :list) (map-indexed (fn [i item] [item (str i) i (child-kind item)])
                                                         (:items node))
                             :else nil)
                  [acc kids] (reduce (fn [[acc kids] [child seg k kind]]
                                       [(add acc child seg k kind) (conj kids (count (:raw acc)))])
                                     [acc []]
                                     (when-not null? children))]
              (assoc-in acc [:raw idx] {:spec-idx idx
                                        :val-tag tag
                                        :is-null null?
                                        :children kids})))
          (child-kind
            [node]
            (cond
              (contains? node :items) :list
              (contains? node :children) :object
              :else :leaf))]
    (add {:specs [] :raw [] :auth [] :kinds [] :keys [] :values []} root "" nil (child-kind root))))


(defn- lift-path
  [path]
  (mapv (fn [segment]
          (if (re-matches #"\d+" segment) (parse-long segment) segment))
        path))


(defn- build-ordered-object
  [response-keys lift children]
  (if (empty? children)
    {}
    (let [{:keys [order vals]}
          (reduce (fn [{:keys [order vals] :as acc} c]
                    (let [k (nth response-keys c)
                          v (lift c)]
                      (if (contains? vals k)
                        (assoc-in acc [:vals k] v)
                        {:order (conj order k)
                         :vals (assoc vals k v)})))
                  {:order [] :vals {}}
                  children)]
      (apply array-map (mapcat (fn [k] [k (get vals k)]) order)))))


(defn- lift-data
  [{:keys [kinds values] response-keys :keys} nodes idx]
  (letfn [(lift
            [i]
            (let [{:keys [is-null val-tag children]} (nth nodes i)]
              (when-not is-null
                (case (nth kinds i)
                  :object (build-ordered-object response-keys lift children)
                  :list (mapv lift children)
                  :leaf (nth values (dec val-tag))))))]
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
  (let [{:keys [specs raw auth] :as lowered} (lower-result root-tree)
        result (shaper/shape specs raw auth 0)
        errors (mapv (fn [{:keys [node-idx path]}]
                       {:message (if (= :deny-error (nth auth node-idx))
                                   "Not authorized"
                                   "Cannot return null for non-nullable field")
                        :path (lift-path path)})
                     (:errors result))
        data (when-not (:data-null result)
               (lift-data lowered (:nodes result) 0))]
    (cond-> {:data data}
      (seq errors) (assoc :errors errors))))
