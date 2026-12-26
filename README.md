<p align="center">
  <img src="docs/assets/banner.png" alt="grafir: Inspectable Plan-IR GraphQL engine for JVM Clojure with a Lean 4 verified kernel" width="880">
</p>

<p align="center">
  <a href="https://clojars.org/io.github.conao3/grafir"><img src="https://img.shields.io/clojars/v/io.github.conao3/grafir.svg" alt="Clojars"></a>
  <a href="https://github.com/conao3/clojure-grafir/releases"><img src="https://img.shields.io/github/v/release/conao3/clojure-grafir" alt="GitHub Release"></a>
  <a href="https://github.com/conao3/clojure-grafir/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflows/ci.yml/badge.svg?branch=master" alt="CI"></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/conao3/clojure-grafir" alt="License: Apache-2.0"></a>
  <a href="modules/grafir/deps.edn"><img src="https://img.shields.io/badge/Clojure-1.12.8-5881D8" alt="Clojure 1.12.8"></a>
  <a href="lean/lean-toolchain"><img src="https://img.shields.io/badge/Lean-v4.35.0-blue" alt="Lean v4.35.0"></a>
  <a href="https://github.com/conao3/clojure-grafir/stargazers"><img src="https://img.shields.io/github/stars/conao3/clojure-grafir?style=flat" alt="GitHub stars"></a>
</p>

# grafir

Suppose a leaderboard returns 50 users and a pull request adds `score` to the query. Before deploying, you need to know two things: whether the score resolver now runs 50 times instead of once, and whether a single failed score can wipe out the entire list.

grafir is a GraphQL engine for JVM Clojure that compiles each query or mutation into an **EDN execution plan** before calling a resolver. You can inspect that plan in the REPL, diff two plans in code review, and enforce the result in CI.

[Open the online Playground](https://deva.conao3.com/grafir/playground) to compare eight recorded runs in your browser, or start the [local Playground](docs/playground.md) with `make playground` to edit queries against a live schema.

<p align="center">
  <img src="docs/assets/playground.png" alt="grafir Playground inspecting the SummitLeaderboard execution plan, JSON response, and offline PostgreSQL preview" width="880">
</p>

[Try it offline](#try-it-offline) | [Installation](#installation) | [Run a query](#run-a-query) | [Mastering grafir](https://deva.conao3.com/grafir/)

## Try it offline

From a checkout of `master`, run the [leaderboard demo](examples/plan_report.clj) with the Clojure CLI. With cached dependencies, the script runs offline without a server, database, or Lean installation, and its resolvers throw if invoked.

```sh
clojure -M examples/plan_report.clj
```

The demo plans `{ users(limit: 50) { id score } }` against two versions of the schema, switching `User.score` from `:resolve` to `:batch-resolve`.

| Plan | `:path` | `:step` | `:max-parents` | `:null-at` | Cost bound |
|---|---|---|---:|---|---:|
| Before | `["users" :* "score"]` | `:resolve` | 50 | `["users"]` | 152 |
| After | `["users" :* "score"]` | `:batch-resolve` | 50 | `["users"]` | 152 |

In the first plan, grafir can call the resolver once per user. In the second, grafir groups distinct parents into a single batch call so the loader can fetch scores in one round trip. **The cost bound stays at 152** because it bounds response nodes rather than database queries.

Both plans report `:null-at ["users"]` because `score: Int!` and the elements of `users: [User!]` are Non-Null, so one missing score nulls the entire list.

## Installation

Add [`io.github.conao3/grafir`](https://clojars.org/io.github.conao3/grafir) to `deps.edn`. The core library has no JDBC dependency.

```edn
{:deps {io.github.conao3/grafir {:mvn/version "0.3.1"}}}
```

For batched PostgreSQL reads with per-parent limits, row filters, and column masks, add [`io.github.conao3/grafir-pg`](https://clojars.org/io.github.conao3/grafir-pg) at the same version.

See [SQLite and DynamoDB test fixtures](docs/local-adapters.md) for the optional local modules.

Plan review, execution analysis, and generic output types require grafir 0.3.0 or later; operation review, execution budgets, and error source locations require 0.3.1 or later.

## Run a query

The schema below keeps scores in memory. A `:batch-resolve` loader receives the distinct parent maps for a level and returns one score per parent in the same order.

```clojure
(require '[grafir.core :as grafir])

(def scores {"ada" 42 "lin" 37})

(def schema
  (grafir/compile-schema
    {:types
     {:Query {:fields
              {:users {:type [:list [:non-null :User]]
                       :max 50
                       :resolve (fn [_ _ _] [{:id "ada"} {:id "lin"}])}}}
      :User {:fields
             {:id {:type :ID}
              :score {:type [:non-null :Int]
                      :batch-resolve (fn [_ _ parents]
                                       (mapv (comp scores :id) parents))}}}}}))

(def plan (grafir/explain schema "{ users { id score } }"))
(prn (mapv :step/kind (:plan/steps plan)))
```

```edn
[:resolve :batch-resolve]
```

Because `plan` is an ordinary Clojure map, you can check `:plan/auth` or `:plan/cost-bound` before passing that plan to `execute`.

```clojure
(prn (grafir/execute schema plan))
```

```edn
{:data {:users [{:id "ada" :score 42} {:id "lin" :score 37}]}}
```

To compare the plan against live measurements, call `analyze` instead of `execute`. It runs the operation once, including writes, and returns the GraphQL response alongside the effective plan report and per-step counts.

```clojure
(def run (grafir/analyze schema plan))
(assert (= [1 1] (mapv :calls (:steps run))))
(assert (= [2] (:batch-sizes (second (:steps run)))))
```

Set `:error-locations? true` on `execute`, `analyze`, or `ring-handler` to include
source line and column on execution errors. Locations reflect the actual
field selections after directives and fragment type conditions, while error
paths retain response aliases and list indices.

## Check changes before shipping

With grafir 0.3.1 or later, [review registered operations](docs/operation-review.md) against a candidate schema before deployment. When a mutation adds a new business error variant, existing client operations still validate, yet old fragments fail to select payload fields for that variant. `review-operations` flags those unselected variants alongside plan diffs and `:budget` violations for step calls, response nodes, and depth.

You can also run the [Clantic and cljsound integration example](examples/contracts/README.md) with `make check-contracts` to share one player model across runtime decoding, GraphQL schema exposure, and static type checking.

## Limit untrusted documents

Pass `:limits` to `execute`, `explain`, or `ring-handler` to bound a document before planning. `:max-parse-depth` (default 128) bounds nesting while parsing, and `:max-depth` (default 16) bounds selection depth. [Architecture](docs/architecture.md#validation-grafirgqlvalidate) lists every limit and default.

```clojure
(def deep (grafir/execute schema "{ users { id } }" {:limits {:max-parse-depth 1}}))
(assert (= "GRAPHQL_VALIDATION_FAILED"
           (get-in deep [:errors 0 :extensions :code])))
```

## Documentation

### Guides

- [Mastering grafir](https://deva.conao3.com/grafir/): full guide to planning, batching, authorization, mutations, PostgreSQL, HTTP, Apollo Client, and verification.
- [Plan review](docs/plan-review.md): compare two plans with `plan-diff` and guard batching and nullability in CI.
- [Operation review and budgets](docs/operation-review.md): check registered trusted operations against a candidate schema and enforce execution budgets.
- [Execution analysis and OpenTelemetry](docs/analyze.md): join planned steps to live calls, batch sizes, PostgreSQL statement counts, and trace spans.
- [Schema generics and typed errors](docs/generics.md): declare connections, pages, and typed business error unions with transaction rollback.
- [HTTP](docs/http.md): serve GraphQL from a Ring app with trusted documents, batching, and Apollo Client support.
- [PostgreSQL](docs/postgres.md): plan table-backed queries, relations, row rules, and guarded columns offline.
- [Local Playground](docs/playground.md): run and edit leaderboard queries in a browser with offline SQL previews.

### Reference and internals

- [Errors](docs/errors.md): error codes, public errors, and setup error keywords.
- [Changelog](CHANGELOG.md): user-visible changes in each release, including incompatible ones.
- [Architecture](docs/architecture.md): repository layout, verified kernel boundary, schema frontends, adapter protocols, HTTP handler, and PostgreSQL compiler.
- [Batching equivalence](docs/optimization.md): Lean 4 model of read batching and the contract a loader must satisfy.
- [PostgreSQL batch reads](docs/postgres-optimization.md): shared cursor projections and batched connection assembly.
- [Performance](docs/performance.md): paired cloud benchmarks comparing grafir revisions and Lacinia.

## Scope and verification

grafir supports GraphQL queries and mutations. Subscriptions, federation, `@defer`, and `@stream` remain outside its scope.

[Lean 4 proofs](lean/) verify cycle detection, the static response-node bound when lists honor their limits, batching response equivalence, and response shaping (including Non-Null bubbling, internal field pruning, and non-interference for masked or denied fields). Parsing, authorization evaluation, Clojure-to-kernel conversion, code generation, and SQL execution sit outside the [proof boundary](docs/architecture.md#trusted-computing-base-tcb-and-proof-assumptions). The generated Clojure code ships in the repository, so runtime deployments need no Lean toolchain.

## Contributing

Read [CHARTER.md](CHARTER.md) and [REQUIREMENTS.md](REQUIREMENTS.md) before changing behavior. The Nix development shell provides JDK 25, Clojure 1.12, Lean, `leankeel`, Node.js, and PostgreSQL.

```sh
nix develop
make test-core   # Core unit and property tests
make check-fast  # Formatting, Lean build and proof hygiene, generated code, lint, and JVM tests
make check       # Fast checks plus the GraphQL oracle, PostgreSQL, examples, and OpenTelemetry
make audit       # Mutation audit for the Lean kernel
```

grafir is available under the [Apache License 2.0](LICENSE).
