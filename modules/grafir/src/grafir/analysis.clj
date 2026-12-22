(ns grafir.analysis
  "Correlates the effective execution plan and per-request events by step ID."
  (:require
    [grafir.exec :as exec]
    [grafir.report :as report]))


(set! *warn-on-reflection* true)


(defn- initial-step
  [step]
  {:step-id (:step/id step)
   :kind (:step/kind step)
   :calls 0
   :batch-sizes []
   :duration-ns 0
   :errors 0
   :statements 0})


(defn- record-event
  [row event]
  (case (:event event)
    :statement (update row :statements inc)
    :step (cond-> (-> row
                      (update :calls + (:calls event))
                      (update :duration-ns + (:duration-ns event))
                      (update :errors + (:error-count event)))
            (not= :resolve (:step-kind event))
            (update :batch-sizes conj (:batch-size event)))))


(defn analyze
  [schema query opts]
  (let [plan (volatile! nil)
        rows (volatile! {})
        observe (fn [p]
                  (vreset! plan p)
                  (vreset! rows (into {} (map (juxt :step/id initial-step)) (:plan/steps p))))
        forward (:on-event opts)
        on-event (fn [event]
                   (when (#{:step :statement} (:event event))
                     (vswap! rows update (:step-id event) record-event event))
                   (when (fn? forward) (forward event)))
        start (System/nanoTime)
        response (exec/execute schema query (assoc opts ::exec/observe-plan observe :on-event on-event))
        elapsed (- (System/nanoTime) start)]
    {:response response
     :duration-ns elapsed
     :report (some-> @plan report/plan-report)
     :steps (mapv (comp @rows :step/id) (:plan/steps @plan))}))
