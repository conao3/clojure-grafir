;; Exercise the optional bridge with the real SDK and an in-memory processor.
(ns check-otel
  (:require
    [grafir.core :as grafir]
    [grafir.otel :as otel])
  (:import
    (io.opentelemetry.api.trace
      Span
      StatusCode)
    (io.opentelemetry.sdk.trace
      ReadableSpan
      SdkTracerProvider
      SpanProcessor)
    (io.opentelemetry.sdk.trace.data
      EventData
      SpanData)))


(set! *warn-on-reflection* true)


(def spans (atom []))


(def processor
  (reify SpanProcessor
    (isStartRequired [_] false)

    (isEndRequired [_] true)

    (onStart [_ _ _])

    (onEnd [_ span] (swap! spans conj (.toSpanData ^ReadableSpan span)))))


(def schema
  (grafir/compile-schema
    {:types {:Query {:fields {:value {:type :String :resolve (constantly "private-value")}
                              :broken {:type :String :resolve (fn [& _] (throw (Exception. "private-error")))}}}}}))


(with-open [provider (-> (SdkTracerProvider/builder) (.addSpanProcessor processor) .build)]
  (let [tracer (.get provider "grafir.test")
        parent (.startSpan (.spanBuilder tracer "parent"))
        seen (atom [])]
    (try
      (with-open [_scope (.makeCurrent parent)]
        (assert (= {:data {:privateAlias "private-value"}}
                   (otel/execute tracer schema "{privateAlias: value}"
                                 {:ctx {:token "private-token"} :on-event #(swap! seen conj %)})))
        (assert (seq (:errors (otel/execute tracer schema "{broken}"))))
        (assert (seq (:errors (otel/execute tracer schema "{"))))
        (assert (= parent (Span/current)))
        (grafir/execute schema "{value}" {:on-event otel/on-event}))
      (finally (.end parent)))
    (assert (= 4 (count @spans)))
    (let [[^SpanData ok ^SpanData broken ^SpanData bad ^SpanData outer] @spans
          events (.getEvents ok)]
      (assert (= (.getSpanId outer) (.getParentSpanId ok)))
      (assert (= (mapv #(str "grafir." (name (:event %))) @seen)
                 (mapv (fn [^EventData e] (.getName e)) events)))
      (assert (some (fn [^EventData e] (= "grafir.step" (.getName e))) events))
      (assert (seq (.getEvents outer)))
      (assert (= StatusCode/UNSET (.getStatusCode (.getStatus ok))))
      (assert (every? (fn [^SpanData s] (= StatusCode/ERROR (.getStatusCode (.getStatus s)))) [broken bad]))
      (assert (not (re-find #"private" (str @spans)))))))


(println "OpenTelemetry propagation, events, errors and redaction passed")
