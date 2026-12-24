(ns grafir.batching-model-test
  "Differential test between the executor's :batch-resolve path and the Lean
   model Grafir.Batching (generated into grafir.generated.grafir.batching for
   this test suite only)."
  (:require
    [clojure.test :refer [deftest is testing]]
    [clojure.test.check.clojure-test :refer [defspec]]
    [clojure.test.check.generators :as gen]
    [clojure.test.check.properties :as prop]
    [grafir.core :as grafir]
    [grafir.generated.grafir.batching :as model]))


(def ^:private mismatch-code
  "Model error code standing for a positional reply of the wrong length."
  0)


(def ^:private ^:dynamic *loader* nil)


(def ^:private schema
  (grafir/compile-schema
    {:types {:Slot {:fields {:key {:type [:non-null :Int]}
                             :value {:type :Int
                                     :batch-resolve (fn [_ _ parents] (*loader* parents))}}}
             :Query {:fields {:slots {:type [:list :Slot]
                                      :args {:keys {:type [:list [:non-null :Int]]}}
                                      :resolve (fn [_ args _]
                                                 (mapv (fn [k] {:key k}) (:keys args)))}}}}}))


(defn- model-reply
  "The Lean model's view of a loader reply description."
  [{:keys [kind entries values code]}]
  (case kind
    :missing {:tag :ok :value {:tag :missing}}
    :keyed {:tag :ok :value {:tag :keyed :entries (vec entries)}}
    :positional {:tag :ok :value {:tag :positional :values (vec values)}}
    :error {:tag :error :value code}))


(defn- loader-reply
  "What the Clojure loader returns (or throws) for a reply description."
  [{:keys [kind entries values code]}]
  (case kind
    :missing nil
    :keyed (into {} (map (fn [[k v]] [{:key k} v])) entries)
    :positional (vec values)
    :error (throw (ex-info "loader failed"
                           {:grafir/public? true
                            :extensions {:code (str "LOADER_" code)}}))))


(defn- run-executor
  "Runs one batch group through grafir.exec. Returns the keys the loader
   received and the per-slot outcomes in the model's representation."
  [slots describe-reply]
  (let [requested (atom nil)
        result (binding [*loader* (fn [parents]
                                    (let [ks (mapv :key parents)]
                                      (reset! requested ks)
                                      (loader-reply (describe-reply ks))))]
                 (grafir/execute schema "query Q($keys: [Int!]) { slots(keys: $keys) { value } }"
                                 {:variables {"keys" slots}}))
        errors (into {} (map (juxt :path identity)) (:errors result))]
    {:requested @requested
     :outcomes (map-indexed
                 (fn [i slot]
                   (if-let [err (get errors ["slots" i "value"])]
                     (let [code (get-in err [:extensions :code])]
                       {:tag :error
                        :value (if (= "INTERNAL_SERVER_ERROR" code)
                                 mismatch-code
                                 (parse-long (subs code (count "LOADER_"))))})
                     {:tag :ok :value (:value slot)}))
                 (get-in result [:data :slots]))}))


(defn- reply-describer
  "Builds a deterministic reply description for the requested keys from a
   generated recipe."
  [{:keys [kind values drop-keys code extra]}]
  (fn [ks]
    (let [value-of (fn [i] (nth values (mod i (count values))))]
      (case kind
        :missing {:kind :missing}
        :keyed {:kind :keyed
                :entries (into []
                               (comp (map-indexed (fn [i k] [k (value-of i)]))
                                     (remove (fn [[k _]] (contains? drop-keys k))))
                               ks)}
        :positional {:kind :positional
                     :values (mapv value-of (range (count ks)))}
        :wrong-length {:kind :positional
                       :values (mapv value-of (range (+ (count ks) (long extra))))}
        :error {:kind :error :code code}))))


(def ^:private gen-recipe
  (gen/hash-map
    :kind (gen/elements [:missing :keyed :positional :wrong-length :error])
    :values (gen/vector (gen/one-of [(gen/return nil) (gen/choose 0 9)]) 1 6)
    :drop-keys (gen/set (gen/choose 0 5))
    :code (gen/choose 1 9)
    :extra (gen/elements [1 2])))


(defspec executor-batch-path-matches-lean-model 200
  (prop/for-all [slots (gen/vector (gen/choose 0 5) 1 8)
                 recipe gen-recipe]
                (let [describe (reply-describer recipe)
                      {:keys [requested outcomes]} (run-executor slots describe)
                      model-keys (model/request-keys slots)]
                  (and (= model-keys requested)
                       (= (model/resolve-reply mismatch-code (model-reply (describe model-keys)) slots)
                          outcomes)))))


(deftest batch-path-examples-match-lean-model-test
  (testing "duplicates share one loader call in first-seen order"
    (let [describe (reply-describer {:kind :positional :values [7 nil 8]})
          {:keys [requested outcomes]} (run-executor [3 1 3 2 1] describe)]
      (is (= [3 1 2] requested (model/request-keys [3 1 3 2 1])))
      (is (= [{:tag :ok :value 7} {:tag :ok :value nil} {:tag :ok :value 7}
              {:tag :ok :value 8} {:tag :ok :value nil}]
             outcomes
             (model/resolve-reply mismatch-code (model-reply (describe [3 1 2])) [3 1 3 2 1])))))
  (testing "a wrong-length positional reply fails every slot"
    (let [describe (reply-describer {:kind :wrong-length :values [1] :extra 1})
          {:keys [outcomes]} (run-executor [3 1 3] describe)]
      (is (= (repeat 3 {:tag :error :value mismatch-code})
             outcomes
             (model/resolve-reply mismatch-code (model-reply (describe [3 1])) [3 1 3]))))))
