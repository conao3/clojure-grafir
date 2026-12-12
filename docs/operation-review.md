# Check registered operations before a deployment

Use the development checkout for these APIs. A client handles `Player` and
`OverLimit`. The next server can also return `RoundClosed`. The query
continues to validate, and even the field's type name stays `AwardResult`.
What will the client receive for a closed round?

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

The new case returns only `__typename`. Without that selection the client
would see an empty object. Give the client a fallback before enabling the
new outcome. A selected payload means at least one applicable public field
besides `__typename`. The review sees the operation after directives are
evaluated. It cannot tell whether client code handles a type.

The store indexes documents by ID and hash. Review visits each entry once
per named operation and scenario. Each scenario supplies a unique `:label`
and optional `:variables` and `:ctx`. Split stores for operations that need
different fixtures for the same variable. Use non-sensitive labels and
document IDs. The report excludes variable values, contexts, SQL and error
messages. A scenario that cannot plan against the original schema is
`:invalid-baseline`. A failure only on the candidate is `:incompatible`.
Validation applies to a whole document, so a broken fragment can affect
every operation registered together.

For a strict CI check, define the store and candidate as vars in a trusted
application namespace and run the following command from the application.
It prints EDN and exits unsuccessfully on every status except `:unchanged`.

```sh
clojure -X grafir.review/check! :store app.review/store :candidate app.review/candidate \
  :scenarios '[{:label :ref :ctx {:roles #{:referee}}}]'
```

Use the library API to implement a different policy. Inspect `:diff` for
changed selection paths, null boundaries, mutation order and planned
authorization. `:findings` also flags lost batching, increased cost and
budget violations. A stable report cannot detect arbitrary resolver changes,
a different dynamic policy with the same plan summary, or changes in SQL.

## Keep admission separate from observed work

```clojure
(def limits {:step-calls 1 :depth 1 :response-nodes 2})
(def p (g/explain baseline "{ status }" {:budget limits}))
(assert (:ok? (g/budget-report p limits)))
(assert (= "BUDGET_EXCEEDED"
           (get-in (g/execute baseline p {:budget {:step-calls 0}})
                   [:errors 0 :extensions :code])))

(def run (g/analyze baseline p))
(assert (:ok? (g/budget-report run {:step-calls 1 :sql-statements 0})))
;; Supply the count from a client instrumented at the actual I/O boundary.
(assert (= [{:dimension :external-requests :value 3 :limit 1}]
           (:violations (g/budget-report run {:external-requests 1} 3))))
```

Pass `:budget` to `explain`, `execute`, `analyze`, `wrap-plan` or
`ring-handler` to reject excessive planned work before any resolver runs.
In an HTTP batch the server sums response nodes and step calls and takes
the maximum depth. A review can also apply a budget to each candidate plan.

- `:response-nodes` uses Grafir's cost bound, including helper nodes.
- `:step-calls` counts scheduled step invocations, including adapters.
  Each ordinary step can run once per parent position. A batch step with
  a concrete parent runs at most once. Abstract parents may split by type,
  so the estimate reserves one call per position. This is a planner
  estimate outside the Lean cost proof. It excludes work with no step ID.
- A measured report counts completed step events and adapter-reported
  data statements. A failed or cancelled operation can yield incomplete
  measurements. Assert response success as well. The optional third
  argument supplies a count from your own external client. A missing
  counter is rejected when the budget requires it.

Measured checks happen after execution, including any writes. They are
useful in tests. Apply live limits at the service or database boundary.
