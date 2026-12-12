<p align="center">
  <img src="docs/assets/banner.png" alt="Grafir: Inspectable Plan-IR GraphQL engine for JVM Clojure with a Lean 4 verified kernel" width="880">
</p>

<p align="center"><strong>Inspectable Plan-IR GraphQL engine for JVM Clojure with a Lean 4 verified kernel</strong></p>

<p align="center">
  <a href="https://clojars.org/io.github.conao3/grafir"><img src="https://img.shields.io/clojars/v/io.github.conao3/grafir.svg" alt="Clojars"></a>
  <a href="https://github.com/conao3/clojure-grafir/releases"><img src="https://img.shields.io/github/v/release/conao3/clojure-grafir" alt="GitHub Release"></a>
  <a href="https://github.com/conao3/clojure-grafir/actions/workflows/ci.yml"><img src="https://github.com/conao3/clojure-grafir/actions/workflows/ci.yml/badge.svg?branch=master" alt="CI"></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/conao3/clojure-grafir" alt="License: Apache-2.0"></a>
  <a href="modules/grafir/deps.edn"><img src="https://img.shields.io/badge/Clojure-1.12.8-5881D8" alt="Clojure 1.12.8"></a>
  <a href="lean/lean-toolchain"><img src="https://img.shields.io/badge/Lean-v4.35.0-blue" alt="Lean v4.35.0"></a>
  <a href="https://github.com/conao3/clojure-grafir/stargazers"><img src="https://img.shields.io/github/stars/conao3/clojure-grafir?style=flat" alt="GitHub stars"></a>
</p>

<p align="center">
  <a href="#try-it-offline">Try it offline</a> |
  <a href="#quick-example">Quick Example</a> |
  <a href="#installation-depsedn">Installation</a> |
  <a href="#packages">Packages</a> |
  <a href="#verification-and-trusted-computing-base">Verification</a> |
  <a href="#documentation">Documentation</a> |
  <a href="#development">Development</a> |
  <a href="#license">License</a>
</p>

# Grafir

Grafir is an open-source GraphQL engine for JVM Clojure (`io.github.conao3/grafir` and `io.github.conao3/grafir-pg`). It compiles GraphQL operations into inspectable EDN execution plans before performing any I/O and executes them through a Lean 4 verified decision kernel compiled to Clojure via `leanfran`.

**Primary Use Case:** A JVM Clojure backend engineer inspects a GraphQL operation's authorization predicates, execution steps, parameterized SQL, and static cost bound as plain EDN before executing any database query, catching authorization leaks and N+1 regressions in millisecond unit tests and pull-request diffs.

## Try it offline

How many times could a score resolver run for a leaderboard of 50 users? What disappears from the response if one score fails?

Run the [demo](examples/plan_report.clj) from a checkout with the Clojure CLI. It needs no database or Lean installation. Every resolver throws if called. The report API is available on `master` and is not included in the 0.2.0 artifacts.

```sh
clojure -M examples/plan_report.clj
```

The demo plans `{ users(limit: 50) { id score } }` twice. Here is the score row from each plan.

| Path | Step | Max parents | Null on error |
|---|---|---:|---|
| `["users" :* "score"]` | `:resolve` | 50 | `["users"]` |
| `["users" :* "score"]` | `:batch-resolve` | 50 | `["users"]` |

A regular resolver can run once per parent. The batch loader receives the distinct parents together. Both plans have the same response cost bound of 152 nodes. With `users: [User!]` and `score: Int!`, a single score error can null the whole list.

The demo also plans `mutation { save { id detail } }`. A failed nullable `detail` normally leaves `id` visible. If a transaction wrapper rolls back the Non-Null `save` field on that error, the entire `data` value becomes null.

Use the same [report](docs/architecture.md#offline-plan-reports) in a test to flag a particular resolver for review when its parent count grows.

```clojure
(let [report (grafir/plan-report (grafir/explain schema query))]
  (assert (not-any? #(and (= [:User :score] (:field %))
                          (= :resolve (:step %))
                          (> (:max-parents %) 1))
                    (:fields report))))
```

## Quick Example

```clojure
(require '[grafir.core :as grafir]
         '[grafir.pg.core :as grafir-pg])

(def compiled
  (grafir/compile-schema
    {:adapters {:pg (grafir-pg/adapter)}
     :types {:User {:pg/table :users
                    :fields {:id    {:type [:non-null :ID]}
                             :email {:type :String
                                     :auth [:or [:role :admin] [:self :id]]
                                     :on-deny :mask}}}
             :Query {:fields {:users {:type [:list :User]
                                      :args {:limit {:type :Int :default 20 :max 50}}
                                      :adapter :pg
                                      :pg/table :users
                                      :pg/order-by [[:id :asc]]}}}}}))

(grafir/explain compiled
  "query ListUsers($limit: Int = 20) { users(limit: $limit) { id email } }"
  {:variables {:limit 20}
   :ctx {:user-id "u-42" :roles #{:member}}})
```

Returns an immutable Plan IR EDN map without opening a database connection:

```clojure
{:plan/version    1
 :plan/operation  {:type :query :name "ListUsers"}
 :plan/cost-bound 62
 :plan/depth      2
 :plan/auth       {:status :allowed
                   :predicates [{:path ["users" "email"]
                                 :type :User
                                 :field :email
                                 :rule [:or [:role :admin] [:self :id]]
                                 :on-deny :mask
                                 :static :dynamic}]}
 :plan/steps      [{:step/id      0
                    :step/kind    :pg/root-select
                    :step/level   0
                    :step/adapter :pg
                    :pg/table     :users
                    :pg/sql       ["SELECT \"_t\".\"id\" AS \"id\", CASE WHEN \"_t\".\"id\" = ? THEN \"_t\".\"email\" ELSE NULL END AS \"email\" FROM \"users\" AS \"_t\" ORDER BY \"_t\".\"id\" ASC LIMIT ?"
                                   "u-42" 20]}]
 :plan/shape      {:root :Query
                   :fields [{:field-name :users :step/id 0 :children [...]}]}}
```

## Installation (`deps.edn`)

```clojure
{:deps {io.github.conao3/grafir    {:mvn/version "0.2.0"}
        io.github.conao3/grafir-pg {:mvn/version "0.2.0"}}}
```

Include only `io.github.conao3/grafir` if you don't need PostgreSQL integration.

## Packages

| Clojars Coordinate | Role |
|---|---|
| `io.github.conao3/grafir` | Core GraphQL September 2026 engine, native EDN schema, Malli overlay (`:expose`, `:exclude`, `{:grafir/exclude true}`), SDL input/export, Plan IR (`grafir/explain`), Trusted Documents, Lean 4 verified kernel (`grafir.generated.*`), per-level batching executor, Ring HTTP handler. Zero JDBC dependencies. |
| `io.github.conao3/grafir-pg` | PostgreSQL read-query adapter over `next.jdbc`: per-level batch SQL, per-parent Top-N (`LATERAL`), row-level `WHERE` and silent column `:mask` authorization, consistent read snapshot and mutation transaction handoff. |

## Verification and Trusted Computing Base

Core decision logic (cycle detection and bounded traversal, static cost upper-bound soundness, and Result Shaper non-interference, internal field pruning, Non-Null bubbling, and error recording) is implemented and proved in Lean 4 (`lean/`), mutation-audited with `leanassay` (`audit/` with zero `HOLE` findings), and compiled to Clojure (`modules/grafir/src/grafir/generated/`) via `leanfran`. Runtime users need only JVM Clojure; no Lean toolchain is required at runtime.

| Component | Inside Lean 4 Proof? | Verification Method |
|---|---|---|
| Verified Kernel (`lean/` -> `grafir.generated.*`) | Yes | Lean 4 proofs + `audit/` (`leanassay`, 0 holes) + `test.check` mirror tests |
| GraphQL parser, validator, coercion | Partial (cycle checks and cost in kernel) | Differential spec suite against `graphql-js` (`test-oracle/`) |
| EDN-to-flat-array lowering and lifting | No (TCB) | Round-trip property tests + end-to-end `test.check` tests |
| `leanfran` Lean-to-Clojure code generator | No (TCB) | Upstream `leanfran` tests + `test.check` mirror tests on generated Clojure |
| `grafir-pg` SQL compiler and `next.jdbc` execution | No (TCB) | Live PostgreSQL integration tests and differential tests against reference execution |
| Ring HTTP layer (`grafir.http`) | No (TCB) | Unit and HTTP integration tests |

## Documentation

- [CHARTER.md](CHARTER.md): Immutable product purpose and invariants.
- [REQUIREMENTS.md](REQUIREMENTS.md): Ideal user-facing requirements grouped by package.
- [docs/architecture.md](docs/architecture.md): Internal architecture, IR formats, and verification design.

## Development

```bash
nix develop
make check       # format check, Lean build, generated-code check, clj-kondo, kaocha tests
make audit       # Lean 4 mutation audit via leanassay (0 holes)
make test-pg     # PostgreSQL integration tests
make test-oracle # Differential spec tests against graphql-js
```

## License

Apache License 2.0. See [LICENSE](LICENSE).
