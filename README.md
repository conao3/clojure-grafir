<p align="center"><img src="docs/assets/banner.png" alt="grafir: Inspectable Plan-IR GraphQL engine for JVM Clojure with a Lean 4 verified kernel" width="880"></p>
<p align="center"><strong>Inspectable Plan-IR GraphQL engine for JVM Clojure with a Lean 4 verified kernel</strong></p>
<p align="center"><a href="https://clojars.org/io.github.conao3/grafir"><img src="https://img.shields.io/clojars/v/io.github.conao3/grafir.svg" alt="Clojars"></a> <a href="https://github.com/conao3/clojure-grafir/releases"><img src="https://img.shields.io/github/v/release/conao3/clojure-grafir" alt="GitHub Release"></a> <a href="https://github.com/conao3/clojure-grafir/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflows/ci.yml/badge.svg?branch=master" alt="CI"></a> <a href="LICENSE"><img src="https://img.shields.io/github/license/conao3/clojure-grafir" alt="License: Apache-2.0"></a> <a href="modules/grafir/deps.edn"><img src="https://img.shields.io/badge/Clojure-1.12.8-5881D8" alt="Clojure 1.12.8"></a> <a href="lean/lean-toolchain"><img src="https://img.shields.io/badge/Lean-v4.37.1-blue" alt="Lean v4.37.1"></a> <a href="https://github.com/conao3/clojure-grafir/stargazers"><img src="https://img.shields.io/github/stars/conao3/clojure-grafir?style=flat" alt="GitHub stars"></a></p>
<p align="center"><a href="#quick-start">Quick start</a> | <a href="#before-and-after">Before and after</a> | <a href="#capabilities">Capabilities</a> | <a href="#license">License</a></p>
<h1>grafir</h1>

Most GraphQL engines hide resolver dispatch, batching, authorization, and cost checks behind runtime callbacks, so N+1 queries and policy regressions show up only after deployment. `grafir` compiles every GraphQL query and mutation into an inspectable, diffable EDN Plan-IR before invoking any resolver. Core planner semantics are backed by a Lean 4 verified kernel in `lean/`.

## Quick start

Add `grafir` (and optionally `grafir-pg` for PostgreSQL) to `deps.edn`:

```edn
{:deps {io.github.conao3/grafir    {:mvn/version "0.4.0"}
        io.github.conao3/grafir-pg {:mvn/version "0.4.0"}}}
```

Compile a schema, inspect the execution plan, and execute or analyze an operation:

```clojure
(require '[grafir.core :as grafir])

(def schema-sdl
  "type Author { name: String }
   type Post { id: ID, title: String, author: Author }
   type Query { posts: [Post] }")

(def resolvers
  {:Query {:posts (fn [_ _ _]
                    [{:id "1" :title "Hello" :author {:name "Ada"}}])}})

(def compiled
  (grafir/compile-sdl schema-sdl {:resolvers resolvers}))

;; Inspect the EDN Plan-IR before running any resolver
(grafir/explain compiled "{ posts { id title author { name } } }" {})

;; Execute normally
(grafir/execute compiled "{ posts { id title author { name } } }" {})

;; Execute and collect per-step runtime metrics alongside plan metadata
(grafir/analyze compiled "{ posts { id title author { name } } }" {})
```

Run the offline plan report demo directly from this repository:

```bash
clojure -M examples/plan_report.clj
```

## Before and after

Running `clojure -M examples/plan_report.clj` compares a naive per-item `:resolve` step against a batched `:batch-resolve` step directly in the Plan-IR and analysis output:

```edn
;; Before: per-item resolver (N+1 calls)
{:op :resolve
 :field :Post/author
 :calls 5
 :batch-sizes [1 1 1 1 1]
 :plan/cost-bound 12
 :plan/auth :allow}

;; After: batched resolver (1 call for all parents)
{:op :batch-resolve
 :field :Post/author
 :calls 1
 :batch-sizes [5]
 :plan/cost-bound 7
 :plan/auth :allow}
```

Because every plan is plain EDN data, you can snapshot plans in tests, diff them in pull requests, and catch N+1 regressions before code reaches production.

## Capabilities

| API / Module | Purpose |
| --- | --- |
| `grafir/compile-schema` | Compile GraphQL SDL and resolvers (queries and mutations) into a validated runtime schema. |
| `grafir/explain` | Produce the inspectable, diffable EDN Plan-IR without invoking resolvers. |
| `grafir/execute` | Run a compiled operation and return a standard GraphQL response map. |
| `grafir/analyze` | Return the GraphQL response plus per-step `:calls`, `:batch-sizes`, `:plan/cost-bound`, and `:plan/auth`. |
| `ring-handler` | Serve compiled schemas over HTTP with standard Ring middleware. |
| `review-operations` | Review a set of persisted or candidate GraphQL operations against plan, cost, and auth rules. |
| `io.github.conao3/grafir-pg` | PostgreSQL integration module for compiling and executing SQL-backed resolvers. |
| `lean/` | Lean 4 verified kernel modeling planner invariants and execution rules. |

### Examples and contracts

- Run `clojure -M examples/plan_report.clj` for the offline N+1 vs batched plan comparison.
- See [examples/contracts/README.md](examples/contracts/README.md) for operation contract tests and plan review workflows.

## License

Licensed under the [Apache License 2.0](LICENSE).
