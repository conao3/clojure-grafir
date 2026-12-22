# Review a GraphQL plan in CI

Two schema revisions can return identical JSON while one replaces a single batch query with one lookup per user. Response-only tests pass in both cases. Use `grafir.core/plan-diff` to surface structural regressions between revisions, and use `grafir.core/plan-report` to pin the batching, cost, and nullability behavior you want to keep.

This guide covers single-operation review (available in grafir 0.3.0 and later). To audit a full trusted-document store or enforce admission budgets, see [operation review and budgets](operation-review.md). For live call counts and timing, see [execution analysis](analyze.md).

Run the Clojure blocks below in order in a REPL started with `clojure -M` at the repository root or against grafir 0.3.0+.

## Hold the request constant

Compare two schema versions against the same operation, variables, and caller context. In this fixture, only the loader binding on `User.score` changes, and the throwing resolver confirms that planning performs no I/O.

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

Response paths use output names, including aliases, with `:*` standing for a list slot. When a query selects fields inside fragments, inspect `:branches` as well because two selections can share a response path across different runtime types.

`plan-diff` omits unchanged attributes. Both plans authorize the operation and bound the response at 152 nodes: 1 for the root, 1 for the list, and 3 per user (`User`, `id`, and `score`) across 50 users.

## Reproduce a batching regression

Swap the two arguments to simulate a pull request that replaces `:batch-resolve` with `:resolve`.

```clojure
(def regression (grafir/plan-diff after before))
(prn (mapv :path (filter :batching-regression?
                         (get-in regression [:fields :changed]))))
```

```edn
[["users" :* "score"]]
```

grafir sets `:batching-regression? true` whenever a matched field drops from a batched step to an unbatched scheduled step. A brand-new field can introduce a per-parent resolver without matching a prior batch step, so review `:added` and `:removed` alongside `:changed`, in particular when a query renames an alias.

## Pin the decision in a test

Once a change lands, you can drop the baseline schema and assert the target plan against your application schema in `clojure.test`. Looking up the selection by response path lets unrelated fields move without breaking the test, and asserting `(count rows)` catches missing or duplicated paths.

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

The final `when-not` form causes a standalone script to fail with a non-zero exit status; omit it when a test runner discovers `deftest` forms. Replacing `after` with `before` breaks the `:batch-resolve` assertion while the cost bound still passes.

The `:null-at` assertion captures a product contract. With `score: Int!` and `users: [User!]`, a single score failure nulls the whole `users` list. Changing the list element to nullable (`users: [User]`) moves `:null-at` to `["users" :*]` so other users survive; an empty path `[]` means the entire `data` map becomes `null`. For mutations wrapped in transactions, inspect `:rollback-null-at` as well.

## Checks outside a plan diff

| Question | How to verify |
|---|---|
| Does the loader issue one downstream query? | Count calls at the data source with representative rows. A batch loader can still loop inside its body; `:max-parents` bounds parent positions and `:cost-bound` bounds shaped nodes, neither of which counts SQL queries or latency. |
| Did the generated SQL change? | Inspect `:pg/sql` on `:plan/steps` and run integration tests against PostgreSQL. Plan diffs omit SQL and argument values; keep raw plans private because parameters can carry user input. |
| Can each role see the right records? | Diff plans across representative roles, then execute against allowed and denied rows. An `:allowed` operation can still contain dynamic per-record checks, and diffs omit policy expressions and request contexts. |

A `{:changed? false}` diff confirms that the compared plan attributes match, even if resolver code changed underneath. See the [offline plan report reference](architecture.md#offline-plan-reports) for all report keys and [performance measurements](performance.md) for latency methodology.
