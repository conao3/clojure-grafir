<p align="center">
  <img src="docs/assets/banner.png" alt="Grafir: Inspectable Plan-IR GraphQL engine for JVM Clojure with a Lean 4 verified kernel" width="880">
</p>

<p align="center">
  <a href="https://clojars.org/io.github.conao3/grafir"><img src="https://img.shields.io/clojars/v/io.github.conao3/grafir.svg" alt="Clojars"></a>
  <a href="https://github.com/conao3/clojure-grafir/releases"><img src="https://img.shields.io/github/v/release/conao3/clojure-grafir" alt="GitHub Release"></a>
  <a href="https://github.com/conao3/clojure-grafir/actions/workflows/ci.yml"><img src="https://github.com/conao3/clojure-grafir/actions/workflows/ci.yml/badge.svg?branch=master" alt="CI"></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/conao3/clojure-grafir" alt="License: Apache-2.0"></a>
  <a href="modules/grafir/deps.edn"><img src="https://img.shields.io/badge/Clojure-1.12.8-5881D8" alt="Clojure 1.12.8"></a>
  <a href="lean/lean-toolchain"><img src="https://img.shields.io/badge/Lean-v4.35.0-blue" alt="Lean v4.35.0"></a>
  <a href="https://github.com/conao3/clojure-grafir/stargazers"><img src="https://img.shields.io/github/stars/conao3/clojure-grafir?style=flat" alt="GitHub stars"></a>
</p>

# Grafir

A leaderboard returns 50 users. Someone adds `score` to the query. Could the
score resolver now run 50 times? Could one failed score hide all 50 users?

Grafir is a GraphQL engine for JVM Clojure. It compiles a query or mutation
into an **EDN execution plan** before calling a resolver. You can answer both
questions in the REPL and keep the answers in a test.

[Open the Playground](https://deva.conao3.com/grafir/playground) to compare
eight recorded runs in your browser. To edit the query and run it on Grafir,
start the [local Playground](docs/playground.md) with `make playground`.

## Try it offline

From a checkout of `master`, run the [leaderboard demo](examples/plan_report.clj)
with the Clojure CLI. Once dependencies are cached, it runs offline. The
resolvers throw if called. You need no server, database or Lean installation.

```sh
clojure -M examples/plan_report.clj
```

The demo plans `{ users(limit: 50) { id score } }` twice. Compare the
`score` rows from the two reports.

| Plan | `:path` | `:step` | `:max-parents` | `:null-at` | Cost bound |
|---|---|---|---:|---|---:|
| Before | `["users" :* "score"]` | `:resolve` | 50 | `["users"]` | 152 |
| After | `["users" :* "score"]` | `:batch-resolve` | 50 | `["users"]` | 152 |

The first resolver can run once per user. The second receives the distinct
parents together in one call and can fetch all scores at once. **The cost
bound stays at 152** because it counts response nodes. The number of database
queries depends on what the loader does.

A failed score can still null the entire list. Both `score: Int!` and the
items of `users: [User!]` are Non-Null, so the error propagates to `users`.

[Compare plans in CI](docs/plan-review.md) | [Install](#installation) | [Run a query](#run-a-query) | [Mastering Grafir](https://deva.conao3.com/grafir/)

## Installation

Add [Grafir](https://clojars.org/io.github.conao3/grafir)
to `deps.edn`. The core package has no JDBC dependency.

```edn
{:deps {io.github.conao3/grafir {:mvn/version "0.3.0"}}}
```

For PostgreSQL reads, also add
[`io.github.conao3/grafir-pg`](https://clojars.org/io.github.conao3/grafir-pg)
at the same version. It plans parameterized SQL for batched reads, including
per-parent limits, row filters and column masks.

The plan review, analysis and generic type examples require Grafir 0.3.0 or
later. To use the local modules from source, start `clojure -M` at the
repository root.

## Run a query

This schema keeps the scores in memory. The batch loader receives a collection
of parents and returns one score per parent in the same order.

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

The plan is a Clojure map. You can inspect `:plan/auth` or check
`:plan/cost-bound` before handing the same plan to the executor.

```clojure
(prn (grafir/execute schema plan))
```

```edn
{:data {:users [{:id "ada" :score 42} {:id "lin" :score 37}]}}
```

To measure one execution, replace `execute` with `analyze`. It runs the
operation, including any writes, and returns the response together with the
effective plan report and measured steps.

```clojure
(def run (grafir/analyze schema plan))
(assert (= [1 1] (mapv :calls (:steps run))))
(assert (= [2] (:batch-sizes (second (:steps run)))))
```

## Check a change before shipping

From the development checkout, [review all registered operations](docs/operation-review.md)
against a new schema. A mutation can still validate while returning a new
error variant the client's fragments never selected. Use `review-operations`
to find it, and `:budget` to cap planned calls, response nodes and depth.

[Run the Clantic and cljsound example](examples/contracts/README.md) with
`make check-contracts`. The same player model checks incoming data, defines
the public GraphQL projection and lets the editor catch a mistyped key.

## Where to go next

- [Execution analysis and OpenTelemetry](docs/analyze.md) connects a planned field to live calls, batch sizes, PostgreSQL statement counts and trace events.
- [Generics and typed errors](docs/generics.md) shows how to return a declared business error as GraphQL data and request rollback.
- [PostgreSQL batch reads](docs/postgres-optimization.md) explains when connections can share a cursor column.
- [Batching equivalence](docs/optimization.md) explains the Lean proof and the contract a loader must satisfy.

- [Mastering Grafir](https://deva.conao3.com/grafir/) is the guide to building applications with Grafir.
- [Plan review](docs/plan-review.md) shows how to compare two plans and catch a lost batch loader in CI.
- [Architecture](docs/architecture.md) covers native schemas, Malli overlays, GraphQL SDL, authorization, the Ring handler and the PostgreSQL adapter.
- [Performance](docs/performance.md) explains how to measure runtime behavior.

## Scope and verification

Grafir supports queries and mutations. Subscriptions, federation, `@defer`
and `@stream` are outside its scope.

[Lean 4 proofs](lean/) cover cycle detection, the node bound when lists
respect their limits, and response shaping, including null propagation and
the exclusion of internal and denied values. The proofs assume correct inputs
to the kernel. Parsing, policy evaluation, conversion to kernel inputs,
code generation and SQL execution remain outside the
[proof boundary](docs/architecture.md#trusted-computing-base-tcb-and-proof-assumptions).
The generated Clojure ships with Grafir.

## Contributing

Read the [charter](CHARTER.md) and [requirements](REQUIREMENTS.md) before
changing behavior. The development shell provides JDK 25, Clojure 1.12,
Lean, Node.js and PostgreSQL.

```sh
nix develop
make test-core   # Core unit and property tests
make check       # Full checks, including graphql-js and PostgreSQL tests
make audit       # Mutation audit for the Lean kernel
```

Grafir is licensed under the [Apache License 2.0](LICENSE).
