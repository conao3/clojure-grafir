# Review a GraphQL plan in CI

A leaderboard can return exactly the same data after a change that replaces
one batch load with a lookup per user. A response test can pass in both
cases. Use `grafir.core/plan-diff` to see the change and `plan-report` to
test the behavior you want to keep.

Run these blocks in order in a REPL started with `clojure -M` at the root
of a checkout or with Grafir 0.3.0 or later. Both review functions take
plans from `explain`. Use [analyze](analyze.md) for real execution counts.

## Hold the request constant

Use the same operation, variables and caller for both versions of the
schema. Here the only difference is the binding for `User.score`. A throwing
resolver makes accidental execution visible.

```clojure
(require '[grafir.core :as grafir]
         '[clojure.test :refer [deftest is run-tests successful?]])

(defn offline [& _]
  (throw (AssertionError. "Planning called a resolver")))

(defn leaderboard [loader]
  (grafir/compile-schema
    {:types
     {:Query {:fields
              {:users {:type [:list [:non-null :User]]
                       :args {:limit {:type :Int}}
                       :max 100
                       :resolve offline}}}
      :User {:fields
             {:id {:type :ID}
              :score {:type [:non-null :Int] loader offline}}}}}))

(def operation
  "query Leaderboard($n: Int!) { users(limit: $n) { id score } }")

(def request {:variables {:n 50} :ctx {:roles #{:member}}})

(def before (grafir/explain (leaderboard :resolve) operation request))
(def after (grafir/explain (leaderboard :batch-resolve) operation request))

(prn (grafir/plan-diff before after))
```

```edn
{:changed? true
 :fields {:changed [{:path ["users" :* "score"]
                     :changes {:batch? {:before nil :after true}
                               :step {:before :resolve :after :batch-resolve}}}]}}
```

The path uses response names, including aliases. Each `:*` stands for a
list index. For selections under fragments, check `:branches` too. Two
selections can share a response path and apply to different runtime types.

The diff omits unchanged sections. Both plans allow the operation and
bound its cost at 152 nodes. The root and list contribute two nodes, and
each of 50 users contributes one item, one ID and one score.

## Reproduce a regression

Reverse the comparison to simulate a pull request that drops batching.

```clojure
(def regression (grafir/plan-diff after before))
(prn (mapv :path (filter :batching-regression?
                         (get-in regression [:fields :changed]))))
```

```edn
[["users" :* "score"]]
```

A matched field that loses batching and still has a scheduled step is
flagged. A new field can introduce its own per-parent resolver without
losing a previous batch step. Review `:added` and `:removed` as well,
especially if an alias changed.

## Keep the decision in a test

For a permanent check, use your application's compiled schema for `after`.
You can drop the old schema once the change lands. Look up the selection
by path so an unrelated field can move without breaking the test. Checking
the number of matches also catches a missing selection.

```clojure
(deftest leaderboard-plan
  (let [report (grafir/plan-report after)
        rows (filter #(= ["users" :* "score"] (:path %)) (:fields report))
        score (first rows)]
    (is (= :allowed (:authorization report)))
    (is (= 1 (count rows)))
    (is (= [:User :score] (:field score)))
    (is (= :batch-resolve (:step score)))
    (is (= 50 (:max-parents score)))
    (is (= ["users"] (:null-at score)))
    (is (<= (:cost-bound report) 152))))

(when-not (successful? (run-tests *ns*))
  (throw (ex-info "Plan review failed" {})))
```

The last form makes a standalone script exit with an error on failure.
Omit it when your test runner discovers `deftest` forms. To see the test
fail, replace `after` with `before` in the call to `plan-report`. The
batching assertion fails even though the cost assertion passes.

The nullability assertion records a product decision. With `score: Int!`
and `users: [User!]`, one failed score can null the list. If you want
other users to survive that error, try `users: [User]` and expect
`["users" :*]` instead. An empty path `[]` means null root data. For
mutations, inspect `:rollback-null-at` separately if a transaction wrapper
can roll back the root field.

## What still needs a separate test?

| Question | How to check |
|---|---|
| Does the loader issue one query? | Count calls at the data source with representative rows. A batch loader can loop internally. `:max-parents` bounds parent positions, and `:cost-bound` bounds nodes under the planned list limits. Neither measures SQL calls or latency. |
| Did the SQL change? | For PostgreSQL, inspect `:pg/sql` on the original `:plan/steps` and test against PostgreSQL. The diff omits SQL and argument values. Keep raw plans private because parameters can contain request data. |
| Can the caller see the right records? | Compare authorization checks for each role, then execute against allowed and denied records. An allowed operation can still have dynamic checks. The diff omits policy expressions and request context. |

`{:changed? false}` means the compared attributes match. Resolver code
can change without changing any of them. See the
[report reference](architecture.md#offline-plan-reports) for field details
and [performance notes](performance.md) for runtime measurements.
