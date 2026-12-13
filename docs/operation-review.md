# Check registered operations and budgets before deployment

These APIs live on the `master` development checkout (after Grafir 0.3.0).

Suppose a client handles `Player` and `OverLimit` from `award`, and the next server release adds `RoundClosed` to `:errors`. The old mutation continues to validate, and the generated union name stays `AwardResult`, so ordinary schema validation misses the impact on deployed clients.

```clojure
(require '[grafir.core :as g])

(defn board [errors]
  (g/compile-schema
    {:types
     {:Player {:fields {:score {:type :Int}}}
      :OverLimit {:fields {:limit {:type :Int}}}
      :RoundClosed {:fields {:reason {:type :String}}}
      :Query {:fields {:status {:type :String :resolve (constantly "open")}}}
      :Mutation {:fields
                 {:award {:type :Player :errors errors :auth [:role :referee]
                          :resolve (fn [& _] (throw (AssertionError. "unexpected write")))}}}}}))

(def baseline (board [:OverLimit]))
(def candidate (board [:OverLimit :RoundClosed]))
(def store
  (g/trusted-store baseline
    {:scorecard "mutation Post { award {
                    __typename ... on Player { score } ... on OverLimit { limit }
                  } }"}))
(def scenarios [{:label :ref :ctx {:roles #{:referee}}}])
(def check
  (first (:checks (g/review-operations store candidate {:scenarios scenarios}))))
(assert (= :review (:status check)))
(assert (nil? (:diff check)))
(assert (= [:unselected-variant] (:findings check)))
(assert (= [:RoundClosed] (get-in check [:unions 0 :newly-unselected])))
```

When the server returns `RoundClosed`, the deployed client receives only `{:__typename "RoundClosed"}` (or an empty map if the operation omitted `__typename`). Ship a fallback branch in the client before enabling the new outcome on the server.

`review-operations` treats a union member as selected when the operation requests at least one applicable public field besides `__typename` after directive evaluation. It cannot inspect client application code to see whether a switch statement handles the type.

## Running operation review in CI

A trusted store indexes documents by ID and SHA-256 hash. `review-operations` evaluates each registered document once per named operation and scenario. Each scenario supplies a unique `:label` plus optional `:variables` and `:ctx`. Split stores when different operations require distinct fixtures for the same variable name.

Keep scenario labels and document IDs non-sensitive. The review output omits variable values, contexts, SQL, and error messages. A scenario that fails to plan against the baseline schema gets status `:invalid-baseline`; one that breaks on the candidate gets `:incompatible`. Because GraphQL validates whole documents, a broken fragment affects all operations in that document.

For a strict CI gate, expose the store and candidate schema as vars in an application namespace and run `grafir.review/check!`. It prints the EDN report and exits with a non-zero code on any status other than `:unchanged`.

```sh
clojure -X grafir.review/check! :store app.review/store :candidate app.review/candidate \
  :scenarios '[{:label :ref :ctx {:roles #{:referee}}}]'
```

Use `grafir.core/review-operations` from Clojure when you need a custom acceptance policy. Inspect `:diff` for path, null-boundary, mutation-order, and authorization changes, and inspect `:findings` for lost batching, cost increases, unselected union variants, and budget violations. An unchanged report still cannot detect changes inside resolver bodies, dynamic policies with the same static summary, or generated SQL.

## Separate admission budgets from observed work

Pass `:budget` to `explain`, `execute`, `analyze`, `wrap-plan`, or `ring-handler` to reject operations that exceed planned limits before any resolver runs. You can also pass `:budget` to `review-operations` to check all candidate plans in CI.

```clojure
(def limits {:step-calls 1 :depth 1 :response-nodes 2})
(def p (g/explain baseline "{ status }" {:budget limits}))
(assert (:ok? (g/budget-report p limits)))
(assert (= "BUDGET_EXCEEDED"
           (get-in (g/execute baseline p {:budget {:step-calls 0}})
                   [:errors 0 :extensions :code])))

(def run (g/analyze baseline p))
(assert (:ok? (g/budget-report run {:step-calls 1 :sql-statements 0})))
;; Supply the count from a client instrumented at the I/O boundary.
(assert (= [{:dimension :external-requests :value 3 :limit 1}]
           (:violations (g/budget-report run {:external-requests 1} 3))))
```

In an HTTP batch request, Grafir sums `:response-nodes` and `:step-calls` across all operations in the batch and checks the maximum `:depth`.

- **`:response-nodes`** checks Grafir's static cost bound, including injected helper nodes.
- **`:step-calls`** counts scheduled step invocations, including adapters. An unbatched step can run once per parent position, while a batch step on a concrete parent type runs at most once per level. Abstract parents can split by concrete runtime type, so the planner reserves one call per parent position. This estimate sits outside the Lean cost proof and ignores fields with no scheduled step.
- **Observed budgets** (`budget-report` on an `analyze` map) count completed step events and adapter-reported data statements. A failed or cancelled operation can produce incomplete counts, so assert response success alongside the budget. Pass a third argument to check external request counts collected by your own client; omitting a required counter fails the check.

Observed checks run after execution, including any writes, making them suited for tests rather than request admission. Enforce hard live limits at the HTTP admission boundary and in your database or downstream clients.
