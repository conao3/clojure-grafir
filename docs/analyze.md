# Compare a plan with one real execution

Use `grafir.core/analyze` when you need to count calls or see where time went. **It runs the operation once, including writes.** Use [plan review](plan-review.md) for offline inspection.

Three rows can have only two distinct parents. Here the loader sees Ada once, and Grafir restores both occurrences in the response.

```clojure
(require '[grafir.core :as g])

(def schema
  (g/compile-schema
    {:types
     {:Query {:fields {:users {:type [:list :User] :max 50
                               :resolve (constantly [{:id "ada"} {:id "lin"} {:id "ada"}])}}}
      :User {:fields {:score {:type :Int
                              :batch-resolve (fn [_ _ rows]
                                               (mapv (comp {"ada" 42 "lin" 37} :id) rows))}}}}}))

(def run (g/analyze schema "{ leaders: users { score } }"))
(def score (first (filter #(= [:User :score] (:field %)) (get-in run [:report :fields]))))
(def actual (first (filter #(= (:step/id score) (:step-id %)) (:steps run))))

(assert (= ["leaders" :* "score"] (:path score)))
(assert (= 50 (:max-parents score)))
(assert (= 1 (:calls actual)))
(assert (= [2] (:batch-sizes actual)))
(assert (= [42 37 42] (mapv :score (get-in run [:response :data :leaders]))))
```

The response and options match `execute`. The report uses the plan actually authorized and executed, including any replan for a different context. A planning failure returns a GraphQL error response with a nil report and empty steps. Fields read directly from a map do not have their own step. Unreached steps remain in plan order with zero calls.

| Metric | Meaning |
| --- | --- |
| `:calls` | Resolver invocations or loader and adapter calls in completed groups. A regular resolver runs once per allowed parent. |
| `:batch-sizes` | Input sizes per grouped call, including singletons. Clojure loaders receive distinct parents. Adapters receive parent rows and can deduplicate keys internally. Regular resolvers have an empty vector. |
| `:duration-ns` | Elapsed time per step, including grouping results and checking list limits. Overall time includes planning, execution, callbacks and shaping. |
| `:errors` | Failed parent resolutions, before serialization or null propagation. The final GraphQL errors are in `:response`. |
| `:statements` | Data statements reported by instrumented adapters. PostgreSQL reports each attempted data query just before JDBC execution, excluding transaction and timeout commands. |

Uninstrumented I/O inside arbitrary resolvers is invisible. A cancellation can interrupt a group before it emits a completion event. Treat `:response` as application data and keep it out of telemetry. A custom adapter can call the optional zero-argument `:grafir/on-statement` callback in its execution context before a data statement.

## OpenTelemetry

Add `io.opentelemetry/opentelemetry-api` to the application classpath. The optional `grafir.otel` namespace works with your tracer provider. The test uses SDK 1.63.0. Run `make test-otel` for the [in-memory SDK example](../scripts/check-otel.clj).

```clj
(require '[grafir.otel :as otel])

;; Create a child span of the current request, using your configured Tracer.
(otel/execute tracer schema "{ users { score } }")

;; Or add events directly to a span you already own.
(g/analyze schema "{ users { score } }" {:on-event otel/on-event})
```

The child span is named `grafir.execute`. It has error status on GraphQL errors or an escaping exception. A declared business error returned as data has normal status. The bridge records fixed event names and selected numeric attributes. It omits query text, variable values, identifiers supplied by clients, SQL, exception details and responses. Existing application callbacks and other instrumentation have their own data policies.
