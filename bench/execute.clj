;; A single-threaded JVM benchmark. Run with make bench from the repository root.
(ns execute
  (:require
    [grafir.core :as grafir]))


(set! *warn-on-reflection* true)


(defn workload
  [n]
  (let [rows (mapv (fn [i] {:id (str i) :name (str "user-" i) :score i}) (range n))
        schema (grafir/compile-schema
                 {:types {:Query {:fields {:users {:type [:list :User] :max n
                                                   :resolve (constantly rows)}}}
                          :User {:fields {:id {:type :ID}
                                          :name {:type :String}
                                          :score {:type :Int}
                                          :rank {:type :Int
                                                 :batch-resolve (fn [_ _ parents]
                                                                  (mapv #(inc (:score %)) parents))}}}}})
        query "{ users { id name score rank } }"
        plan (grafir/explain schema query)
        expected {:data {:users (mapv #(assoc % :rank (inc (:score %))) rows)}}]
    (doseq [op [plan query]]
      (when-not (= expected (grafir/execute schema op))
        (throw (ex-info "Benchmark response mismatch" {:rows n}))))
    [[:preplanned #(grafir/execute schema plan)]
     [:end-to-end #(grafir/execute schema query)]]))


(defn measure
  [f warmup samples]
  (dotimes [_ warmup] (f))
  (let [times (sort (repeatedly samples
                                (fn []
                                  (let [t (System/nanoTime)]
                                    (f)
                                    (- (System/nanoTime) t)))))
        us (fn [q] (/ (nth times (dec (long (Math/ceil (* samples q))))) 1000.0))]
    (printf "p50 %9.1f  p95 %9.1f  p99 %9.1f us%n" (us 0.50) (us 0.95) (us 0.99))))


(let [[warmup samples] (mapv parse-long (or (seq *command-line-args*) ["200" "500"]))]
  (println "JDK" (System/getProperty "java.version") "Clojure" (clojure-version)
           "warmup" warmup "samples" samples)
  (doseq [n [1 100]
          [label f] (workload n)]
    (printf "%-12s %3d rows  " (name label) n)
    (measure f warmup samples)))
