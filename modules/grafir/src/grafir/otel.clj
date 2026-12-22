(ns grafir.otel
  "Optional OpenTelemetry bridge. Add io.opentelemetry/opentelemetry-api to
   the application classpath before requiring this namespace."
  (:require
    [grafir.core :as grafir])
  (:import
    (io.opentelemetry.api.common
      Attributes)
    (io.opentelemetry.api.trace
      Span
      StatusCode
      Tracer)))


(set! *warn-on-reflection* true)


(def ^:private attributes
  {:duration-ms "grafir.duration_ms"
   :cost-bound "grafir.cost_bound"
   :step-count "grafir.step_count"
   :step-id "grafir.step_id"
   :level "grafir.level"
   :depth "grafir.depth"
   :batch-size "grafir.batch_size"
   :calls "grafir.calls"
   :error-count "grafir.error_count"})


(defn on-event
  "Attach Grafir events to the caller's current span. Pass as :on-event.
   Only known numeric metrics and fixed event names are recorded."
  [{:keys [event] :as data}]
  (let [span (Span/current)]
    (when (and (.isRecording span) (#{:parse :validate :plan :step :statement :shape :complete} event))
      (let [builder (Attributes/builder)]
        (doseq [[k ^String attr] attributes
                :let [n (get data k)]
                :when (number? n)]
          (if (and (integer? n) (<= Long/MIN_VALUE n Long/MAX_VALUE))
            (.put builder attr (long n))
            (.put builder attr (double n))))
        (.addEvent span (str "grafir." (name event)) (.build builder))))))


(defn execute
  "Run one Grafir operation in a child span of the current context. A supplied
   :on-event callback still receives each event. Never export source text,
   response values, aliases, exception details or request context."
  ([tracer schema query]
   (execute tracer schema query nil))
  ([^Tracer tracer schema query opts]
   (let [span (.startSpan (.spanBuilder tracer "grafir.execute"))
         forward (:on-event opts)
         observe (fn [event]
                   (on-event event)
                   (when (fn? forward) (forward event)))]
     (try
       (with-open [_scope (.makeCurrent span)]
         (let [response (grafir/execute schema query (assoc opts :on-event observe))]
           (when (seq (:errors response))
             (.setStatus span StatusCode/ERROR))
           response))
       (catch Throwable t
         (.setStatus span StatusCode/ERROR)
         (throw t))
       (finally (.end span))))))
