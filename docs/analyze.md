# Execution analysis and OpenTelemetry

Use `grafir.core/analyze` when you need live call counts, batch sizes, step durations, or SQL statement counts for one execution. **Because `analyze` runs the operation once, it also executes mutations.** For offline checks with no I/O, use [plan review](plan-review.md).

In this example, three returned user rows contain only two distinct parents (`"ada"` appears twice). The batch loader sees Ada once, and Grafir restores both positions in the response.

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

`analyze` accepts the same arguments and options as `execute`. Its `:report` reflects the plan that Grafir authorized and executed, including any replan triggered by a different context. When planning fails, `analyze` returns the GraphQL error response with a `nil` report and an empty `:steps` vector. Plain map lookups have no step of their own, and unreached steps stay in plan order with zero calls.

| Metric | Meaning |
| --- | --- |
| `:calls` | Completed invocations of a resolver, batch loader, or adapter step. An unbatched resolver runs once per allowed parent. |
| `:batch-sizes` | Input sizes per grouped call, including singletons. Clojure batch loaders receive distinct parent maps; adapters receive parent rows and may deduplicate keys inside the adapter. Unbatched resolvers report `[]`. |
| `:duration-ns` | Elapsed nanoseconds for the step, including result grouping and list-limit checks. Total operation duration covers planning, execution, callbacks, and shaping. |
| `:errors` | Failed parent resolutions counted before serialization or Non-Null bubbling. Final GraphQL errors appear under `:response`. |
| `:statements` | Data statements reported by instrumented adapters. `grafir-pg` reports each attempted data query before JDBC execution, excluding transaction and timeout commands. |

Uninstrumented I/O inside custom resolvers does not appear in `:statements`, and cancellation can stop a group before it emits a completion event. Treat `:response` as application data and keep it out of telemetry pipelines. Custom adapters can invoke the optional zero-argument `:grafir/on-statement` callback on their execution context before each data statement.

## OpenTelemetry

Add `io.opentelemetry/opentelemetry-api` to your application classpath to use the optional `grafir.otel` namespace with your configured tracer provider (verified against SDK 1.69.1). Run `make test-otel` to execute the [in-memory SDK example](../scripts/check-otel.clj).

```clj
(require '[grafir.otel :as otel])

;; Start a child span of the current request span using your Tracer.
(otel/execute tracer schema "{ users { score } }")

;; Or attach Grafir events to a span you already manage.
(g/analyze schema "{ users { score } }" {:on-event otel/on-event})
```

`otel/execute` creates a child span named `grafir.execute` and sets error status on GraphQL errors or uncaught exceptions. Declared business errors returned as data keep normal span status. The bridge emits fixed event names (`grafir.step`, `grafir.complete`, etc.) with numeric attributes only, omitting query text, variables, client identifiers, SQL, exception messages, and response bodies. Application callbacks and other instrumentation maintain their own data policies.
