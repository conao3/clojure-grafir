(ns grafir.kernel-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [clojure.test.check.clojure-test :refer [defspec]]
    [clojure.test.check.generators :as gen]
    [clojure.test.check.properties :as prop]
    [grafir.generated.grafir.shaper :as shaper]
    [grafir.kernel :as kernel]
    [leanfran.runtime :as rt]))


(set! *warn-on-reflection* true)


;; has-cycle?

(deftest has-cycle-test
  (testing "graphs without cycles"
    (is (false? (kernel/has-cycle? {})))
    (is (false? (kernel/has-cycle? {:a #{}})))
    (is (false? (kernel/has-cycle? {:a #{:b} :b #{:c}})))
    (is (false? (kernel/has-cycle? {:a #{:b :c} :b #{:d} :c #{:d}}))))
  (testing "graphs with cycles"
    (is (true? (kernel/has-cycle? {:a #{:a}})))
    (is (true? (kernel/has-cycle? {:a #{:b} :b #{:a}})))
    (is (true? (kernel/has-cycle? {:a #{:b} :b #{:c} :c #{:a} :d #{}})))
    (is (true? (kernel/has-cycle? {"FragA" #{"FragB"} "FragB" #{"FragC"} "FragC" #{"FragB"}}))))
  (testing "lowered adjacency vectors"
    (is (false? (kernel/has-cycle? [])))
    (is (false? (kernel/has-cycle? [[1] [2] []])))
    (is (true? (kernel/has-cycle? [[1] [2] [0]])))
    (is (false? (kernel/has-cycle? [[5]])))))


(def ^:private gen-dag
  "A random acyclic graph: every edge goes from a node to a later node."
  (gen/let [n (gen/choose 1 12)
            edges (gen/vector (gen/tuple (gen/choose 0 (dec n)) (gen/choose 0 (dec n))))]
    (reduce (fn [g [u v]]
              (cond
                (< u v) (update g u conj v)
                (> u v) (update g v conj u)
                :else g))
            (zipmap (range n) (repeat #{}))
            edges)))


(defn- reachable?
  [g from to]
  (loop [seen #{} frontier [from]]
    (if-let [[x & more] (seq frontier)]
      (cond
        (= x to) true
        (seen x) (recur seen more)
        :else (recur (conj seen x) (into (vec more) (get g x))))
      false)))


(defspec acyclic-graphs-are-accepted 200
  (prop/for-all [g gen-dag]
                (false? (kernel/has-cycle? g))))


(defspec self-loops-are-rejected 200
  (prop/for-all [g gen-dag
                 pick gen/nat]
                (let [v (nth (keys g) (mod pick (count g)))]
                  (true? (kernel/has-cycle? (update g v conj v))))))


(defspec back-edges-are-rejected 200
  (prop/for-all [g gen-dag
                 a gen/nat
                 b gen/nat]
                (let [ks (vec (keys g))
                      u (nth ks (mod a (count ks)))
                      v (nth ks (mod b (count ks)))
                      g' (update g v conj u)]
                  (= (or (= u v) (reachable? g u v))
                     (kernel/has-cycle? g')))))


;; cost-bound

(deftest cost-bound-test
  (is (= 0 (kernel/cost-bound nil)))
  (is (= 1 (kernel/cost-bound {})))
  (is (= 3 (kernel/cost-bound {:self-cost 3})))
  (is (= 21 (kernel/cost-bound {:self-cost 1 :max-factor 10 :children [{:self-cost 2}]})))
  (is (= 81 (kernel/cost-bound {:self-cost 1
                                :max-factor 10
                                :children [{:self-cost 2}
                                           {:max-factor 5 :children [{}]}]})))
  (is (= 1 (kernel/cost-bound {:max-factor 0 :children [{:self-cost 100}]}))))


(def ^:private gen-cost-tree
  (gen/recursive-gen
    (fn [inner]
      (gen/let [self-cost (gen/choose 0 5)
                max-factor (gen/choose 0 5)
                children (gen/vector inner 0 3)]
        {:self-cost self-cost :max-factor max-factor :children children}))
    (gen/let [self-cost (gen/choose 0 5)]
      {:self-cost self-cost :max-factor 1 :children []})))


(defn- realized-cost
  "The work of one execution in which each list returns `(pick node)` items."
  [pick node]
  (+ (:self-cost node 1)
     (* (pick node) (reduce + 0 (map #(realized-cost pick %) (:children node))))))


(defspec cost-bound-covers-self-cost 200
  (prop/for-all [t gen-cost-tree]
                (<= (:self-cost t) (kernel/cost-bound t))))


(defspec cost-bound-is-monotone-in-max-factor 200
  (prop/for-all [t gen-cost-tree
                 d (gen/choose 0 5)]
                (<= (kernel/cost-bound t) (kernel/cost-bound (update t :max-factor + d)))))


(defspec cost-bound-is-sound 200
  (prop/for-all [t gen-cost-tree
                 seed gen/nat]
                (let [rng (java.util.Random. seed)
                      pick (fn [node] (.nextInt rng (inc (:max-factor node 1))))]
                  (<= (realized-cost pick t) (kernel/cost-bound t)))))


(defspec cost-bound-is-attained 200
  (prop/for-all [t gen-cost-tree]
                (= (realized-cost #(:max-factor % 1) t) (kernel/cost-bound t))))


;; shape-result

(deftest shape-result-test
  (testing "allowed values pass through"
    (is (= {:data {:user {:id "1" :name "Ann"}}}
           (kernel/shape-result {:children [{:name :user
                                             :children [{:name :id :non-null? true :value "1"}
                                                        {:name :name :value "Ann"}]}]}))))
  (testing "internal fields are pruned"
    (is (= {:data {:user {:id "1"}}}
           (kernel/shape-result {:children [{:name :user
                                             :children [{:name :id :value "1"}
                                                        {:name :owner-id :internal? true :value 7}]}]}))))
  (testing "silent masks return null without an error"
    (is (= {:data {:user {:id "1" :email nil}}}
           (kernel/shape-result {:children [{:name :user
                                             :children [{:name :id :value "1"}
                                                        {:name :email :auth :mask :value "a@b"}]}]}))))
  (testing "denials return null with an error at the exact path"
    (is (= {:data {:user {:id "1" :email nil}}
            :errors [{:message "Not authorized" :path ["user" "email"]}]}
           (kernel/shape-result {:children [{:name :user
                                             :children [{:name :id :value "1"}
                                                        {:name :email :auth :deny :value "a@b"}]}]}))))
  (testing "a denied Non-Null field bubbles to the nearest nullable ancestor"
    (is (= {:data {:user nil}
            :errors [{:message "Not authorized" :path ["user" "ssn"]}]}
           (kernel/shape-result {:children [{:name :user
                                             :children [{:name :id :value "1"}
                                                        {:name :ssn :non-null? true :auth :deny :value "x"}]}]}))))
  (testing "a null Non-Null field bubbles to data"
    (is (= {:data nil
            :errors [{:message "Cannot return null for non-nullable field" :path ["me" "id"]}]}
           (kernel/shape-result {:children [{:name :me
                                             :non-null? true
                                             :children [{:name :id :non-null? true :value nil}]}]}))))
  (testing "list items carry their index in the path"
    (is (= {:data {:tags nil}
            :errors [{:message "Cannot return null for non-nullable field" :path ["tags" 1]}]}
           (kernel/shape-result {:children [{:name :tags
                                             :items [{:value "a"} {:non-null? true :value nil}]}]})))
    (is (= {:data {:tags ["a" nil]}}
           (kernel/shape-result {:children [{:name :tags :items [{:value "a"} {:value nil}]}]})))))


(def ^:private gen-leaf
  (gen/let [non-null? gen/boolean
            internal? (gen/frequency [[9 (gen/return false)] [1 (gen/return true)]])
            auth (gen/elements [:allow :allow :allow :mask :deny])
            value (gen/frequency [[5 gen/small-integer] [1 (gen/return nil)]])]
    {:non-null? non-null? :internal? internal? :auth auth :value value}))


(defn- name-children
  [children]
  (vec (map-indexed (fn [i c] (assoc c :name (keyword (str "f" i)))) children)))


(def ^:private gen-node
  (gen/recursive-gen
    (fn [inner]
      (gen/let [base gen-leaf
                kind (gen/elements [:object :list])
                kids (gen/vector inner 0 3)]
        (if (= kind :object)
          (-> base (dissoc :value) (assoc :children (name-children kids)))
          (-> base (dissoc :value) (assoc :items (mapv #(dissoc % :name :internal?) kids))))))
    gen-leaf))


(def ^:private gen-root
  (gen/fmap (fn [kids] {:children (name-children kids)}) (gen/vector gen-node 0 4)))


(defspec generated-wrapper-agreement 400
  (prop/for-all [tree gen-root]
                (let [{:keys [specs raw auth] :as input} (#'kernel/lower-result tree)]
                  (= (shaper/shape specs raw auth 0)
                     (rt/to-clj [:ref "Grafir.Shaper.ShapeResult"] (#'kernel/run-shaper input))))))


(deftest preserve-wide-object-order-test
  (doseq [n [0 1 7 8 9 24]]
    (let [names (mapv #(keyword (str "field" %)) (range n))
          fields (mapv (fn [k] {:name k :value 1}) names)
          tree {:children (cond-> fields (pos? n) (conj {:name (first names) :value 2}))}
          data (:data (kernel/shape-result tree))]
      (is (= names (vec (keys data))))
      (when (pos? n) (is (= 2 (get data (first names))))))))


(defn- update-nodes
  "Apply `f` to every node of the tree."
  [node f]
  (let [node (f node)]
    (cond-> node
      (:children node) (update :children (fn [cs] (mapv #(update-nodes % f) cs)))
      (:items node) (update :items (fn [cs] (mapv #(update-nodes % f) cs))))))


(defn- node-paths
  "The `[path node]` pairs of the tree, with field names as strings and list
  indices as integers."
  ([node] (node-paths [] node))
  ([path node]
   (cons [path node]
         (concat (mapcat (fn [c] (node-paths (conj path (name (:name c))) c)) (:children node))
                 (mapcat (fn [i c] (node-paths (conj path i) c)) (range) (:items node))))))


(defspec non-interference 300
  (prop/for-all [tree gen-root
                 junk (gen/one-of [gen/small-integer gen/string-alphanumeric (gen/return nil)])]
                (let [scrambled (update-nodes tree (fn [node]
                                                     (if (#{:mask :deny} (:auth node))
                                                       (cond-> (assoc node :value junk)
                                                         (or (:children node) (:items node))
                                                         (assoc :null? (nil? junk)))
                                                       node)))]
                  (= (kernel/shape-result tree) (kernel/shape-result scrambled)))))


(defn- data-at
  [data path]
  (reduce (fn [d seg] (if (int? seg) (nth d seg) (get d (keyword seg)))) data path))


(defn- shown-paths
  "The `[path node]` pairs whose ancestors all appear in `data` as non-null."
  [data tree]
  (filter (fn [[path _]]
            (every? (fn [n] (some? (data-at data (subvec path 0 n)))) (range (count path))))
          (rest (node-paths tree))))


(defspec internal-fields-are-pruned 300
  (prop/for-all [tree gen-root]
                (let [{:keys [data]} (kernel/shape-result tree)]
                  (every? (fn [[path node]]
                            (or (not (:internal? node))
                                (not (contains? (data-at data (pop path)) (keyword (peek path))))))
                          (shown-paths data tree)))))


(defspec non-null-slots-are-never-null 300
  (prop/for-all [tree gen-root]
                (let [{:keys [data]} (kernel/shape-result tree)]
                  (every? (fn [[path node]]
                            (or (not (:non-null? node))
                                (:internal? node)
                                (some? (data-at data path))))
                          (shown-paths data tree)))))


(defspec silent-masks-emit-no-error 300
  (prop/for-all [tree gen-root]
                (let [{:keys [errors]} (kernel/shape-result tree)
                      masked (set (keep (fn [[path node]] (when (= :mask (:auth node)) path)) (node-paths tree)))]
                  (not-any? #(masked (:path %)) errors))))


(defn- reached-paths
  "The `[path node]` pairs that the shaper visits: every ancestor is allowed,
  non-null and not internal, and the node itself is not internal."
  [tree]
  (letfn [(visit
            [path node]
            (when-not (:internal? node)
              (cons [path node]
                    (when (and (= :allow (:auth node :allow))
                               (not (and (not (contains? node :children))
                                         (not (contains? node :items))
                                         (nil? (:value node)))))
                      (concat (mapcat (fn [c] (visit (conj path (name (:name c))) c)) (:children node))
                              (mapcat (fn [i c] (visit (conj path i) c)) (range) (:items node)))))))]
    (visit [] tree)))


(defspec errors-are-exactly-denials-and-non-null-violations 300
  (prop/for-all [tree gen-root]
                (let [{:keys [errors]} (kernel/shape-result tree)
                      expected (keep (fn [[path node]]
                                       (cond
                                         (= :deny (:auth node)) {:message "Not authorized" :path path}
                                         (and (= :allow (:auth node :allow))
                                              (:non-null? node)
                                              (not (contains? node :children))
                                              (not (contains? node :items))
                                              (nil? (:value node)))
                                         {:message "Cannot return null for non-nullable field" :path path}))
                                     (reached-paths tree))]
                  (= (vec expected) (vec errors)))))


(defn- wide-result-tree
  "A response with `n` list items of 4 fields each (`5n + 2` kernel nodes): a
  Non-Null field, a nullable field, a denied field, and an internal field."
  [n]
  {:children [{:name :users
               :items (vec (for [i (range n)]
                             {:children [{:name :id :non-null? true :value (str i)}
                                         {:name :name :value "x"}
                                         {:name :email :auth :deny :value "a@b"}
                                         {:name :owner-id :internal? true :value i}]}))}]})


(defn- best-ms
  "The fastest of `runs` timed calls of `f`, in milliseconds, after `runs`
  warm-up calls."
  [runs f]
  (dotimes [_ runs] (f))
  (apply min (repeatedly runs (fn []
                                (let [start (System/nanoTime)]
                                  (f)
                                  (/ (- (System/nanoTime) start) 1e6))))))


(deftest shape-result-scales-linearly-test
  (let [mid (wide-result-tree 1000)
        large (wide-result-tree 2000)]
    (testing "large results are shaped completely"
      (let [{:keys [data errors]} (kernel/shape-result large)]
        (is (= 2000 (count (:users data))))
        (is (= {:id "1999" :name "x" :email nil} (peek (:users data))))
        (is (= 2000 (count errors)))
        (is (= ["users" 1999 "email"] (:path (peek errors))))))
    (testing "shaping 5,000 nodes takes well under 250 ms"
      (is (< (best-ms 3 #(kernel/shape-result mid)) 250)))
    (testing "shaping 10,000 nodes takes well under 500 ms"
      (is (< (best-ms 3 #(kernel/shape-result large)) 500)))))
