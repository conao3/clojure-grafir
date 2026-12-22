;; Compare complete text-to-data calls, interleaved in the same JVM.
(ns compare
  (:require
    [com.walmartlabs.lacinia :as lacinia]
    [com.walmartlabs.lacinia.schema :as schema]
    [grafir.core :as grafir]))


(set! *warn-on-reflection* true)


(defn workload
  [n]
  (let [rows (mapv (fn [i] {:id (str i) :name (str "player-" i) :score i}) (range n))
        users (constantly rows)
        rank (fn [_ _ user] (inc (:score user)))
        query "{ users { id name score rank } }"
        expected {:data {:users (mapv #(assoc % :rank (inc (:score %))) rows)}}
        g (grafir/compile-schema
            {:types {:Query {:fields {:users {:type [:list :User] :max n :resolve users}}}
                     :User {:fields {:id {:type :ID} :name {:type :String} :score {:type :Int}
                                     :rank {:type :Int :resolve rank}}}}})
        l (schema/compile
            {:queries {:users {:type '(list :User) :resolve users}}
             :objects {:User {:fields {:id {:type 'ID} :name {:type 'String} :score {:type 'Int}
                                       :rank {:type 'Int :resolve rank}}}}})
        engines [[:grafir #(grafir/execute g query)]
                 [:lacinia #(lacinia/execute l query nil nil)]]]
    (doseq [[engine run] engines]
      (when-not (= expected (run))
        (throw (ex-info "Different response" {:engine engine :rows n}))))
    engines))


(defn measure
  [engines samples]
  (reduce
    (fn [result i]
      (reduce (fn [acc [engine run]]
                (let [start (System/nanoTime)
                      response (run)
                      ns (- (System/nanoTime) start)]
                  (when (:errors response)
                    (throw (ex-info "Execution failed" {:engine engine})))
                  (update acc engine (fnil conj []) ns)))
              result
              (if (even? i) engines (rseq engines))))
    {}
    (range samples)))


(let [[warmup samples] (mapv parse-long (or (seq *command-line-args*) ["500" "1000"]))]
  (println "JDK" (System/getProperty "java.version") "Clojure" (clojure-version)
           "warmup" warmup "samples" samples)
  (doseq [n [1 100]]
    (let [engines (workload n)]
      (measure engines warmup)
      (doseq [[engine times] (measure engines samples)]
        (let [sorted-times (vec (sort times))
              us #(/ (nth sorted-times (dec (long (Math/ceil (* samples %))))) 1000.0)]
          (printf "%-10s %3d rows  p50 %9.1f  p95 %9.1f  p99 %9.1f us%n"
                  (name engine) n (us 0.50) (us 0.95) (us 0.99)))))))


(shutdown-agents)
