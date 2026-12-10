# Grafir Architecture

This document describes the internal architecture of `conao3/clojure-grafir`, implementing [CHARTER.md](../CHARTER.md) and [REQUIREMENTS.md](../REQUIREMENTS.md).

## Repository Layout

```text
conao3/clojure-grafir/
├── CHARTER.md
├── REQUIREMENTS.md
├── AGENTS.md
├── docs/architecture.md
├── flake.nix
├── Makefile
├── deps.edn                  # Root workspace aliases (:test, :pg, :lint, :build)
├── tests.edn                 # Kaocha test configuration
├── leanfran.toml             # Lean -> Clojure code generation manifest
├── lean/                     # Verified Kernel in Lean 4 (package `grafir`)
│   ├── lean-toolchain
│   ├── lakefile.toml
│   └── Grafir/
│       ├── Cycle.lean
│       ├── Cost.lean
│       └── Shaper.lean
├── audit/                    # Separate Lake package for leanassay (#assay)
│   ├── lean-toolchain
│   ├── lakefile.toml
│   └── Audit/
│       ├── Cycle.lean
│       ├── Cost.lean
│       └── Shaper.lean
├── modules/
│   ├── grafir/               # Clojars: io.github.conao3/grafir (zero JDBC deps)
│   │   ├── deps.edn
│   │   ├── src/grafir/
│   │   │   ├── generated/    # Committed leanfran output (never edit by hand)
│   │   │   ├── gql/          # Lexer, parser, validator, coercion, SDL printer
│   │   │   ├── schema/       # Native EDN compiler, Malli overlay, SDL frontend, introspection
│   │   │   ├── adapter.clj   # Public data-source adapter protocol
│   │   │   ├── auth.clj      # Declarative fail-closed authorization predicates
│   │   │   ├── kernel.clj    # EDN <-> flat-array lowering/lifting bridge
│   │   │   ├── plan.clj      # Pure deterministic planner + Trusted Documents cache
│   │   │   ├── exec.clj      # Reference Executor (serial root mutations, level batching)
│   │   │   ├── http.clj      # Ring GraphQL-over-HTTP handler
│   │   │   └── core.clj      # Public API facade
│   │   └── test/grafir/
│   └── grafir-pg/            # Clojars: io.github.conao3/grafir-pg
│       ├── deps.edn
│       ├── src/grafir/pg/
│       │   ├── types.clj     # PG type mapping and safe SQL identifier validation
│       │   ├── sql.clj       # Per-level batch SQL, LATERAL Top-N, WHERE/CASE WHEN authz
│       │   ├── exec.clj      # next.jdbc runner, read snapshots, tx handoff, error masking
│       │   ├── adapter.clj   # grafir.adapter implementation for :pg
│       │   └── core.clj      # Public API facade
│       └── test/grafir/pg/
├── scripts/
│   └── check-generated.sh    # Verifies generated Clojure matches lean/
└── test-oracle/              # Differential test suite against graphql-js
```

## Two-Layer Verified Kernel Boundary

Outer Clojure namespaces use idiomatic EDN maps and keywords. Before entering the Verified Kernel (`grafir.generated.*`), `grafir.kernel` lowers graphs, cost trees, and execution results into flat integer-indexed vectors (`Nat` IDs):

1. **Cycle Detection (`Grafir.Cycle`)**:
   - Input: `adj : Array (Array Nat)` representing directed fragment spread edges or Input Object field dependencies.
   - Output: `hasCycle : Bool`, plus `acyclicBound : Nat` (`adj.size`).
   - Verified properties: rejects every cyclic graph, accepts every acyclic graph, and bounds DFS/topological traversal steps by `adj.size`.
2. **Static Cost Upper Bound (`Grafir.Cost`)**:
   - Input: `nodes : Array CostNode` (each carrying `children : Array Nat`, `maxFactor : Nat`, `selfCost : Nat`) and root index `Nat`.
   - Output: `costBound : Nat`.
   - Verified property: for any realized execution tree whose list lengths satisfy `len <= maxFactor`, total visited/shaped nodes are `<= costBound`.
3. **Result Shaper (`Grafir.Shaper`)**:
   - Input: flat arrays of `FieldSpec` (`isNonNull`, `isInternal`, `fieldName`), `RawNode` (`valTag`, `isNull`, `children`), `AuthDecision` (`allow`, `silentMask`, `denyError`), and root node index.
   - Output: `ShapeResult` containing shaped flat nodes, `dataNull : Bool`, and `errors : Array ErrorEntry` (each with exact GraphQL `path`).
   - Verified properties:
     - **Non-interference**: changing the raw value of any node with `silentMask` or `denyError` produces the exact same `ShapeResult`.
     - **Internal field pruning**: no node with `isInternal = true` (`:requires`) appears in shaped output.
     - **Non-Null invariant and bubbling**: no `null` appears in a Non-Null slot; nulling or `denyError` on a Non-Null field propagates `null` up to the nearest nullable ancestor (or sets `dataNull = true`).
     - **Error recording**: `silentMask` emits 0 errors; `denyError` emits 1 error with the exact path.

## Schema Definition and Data-Source Adapter Contract

### Native EDN Schema (`grafir.schema.core`)

A schema map defines `:types`, `:scalars`, `:directives`, `:adapters`, `:auth-mode` (`:fail-closed` default for mutations and protected types), `:introspection?`, and `:default-list-max` (default `100`):

```clojure
{:types {:Query {:fields {:user {:type :User
                                 :args {:id {:type [:non-null :ID]}}
                                 :resolve (fn [ctx args _] ...)}}}
         :User  {:fields {:id    {:type [:non-null :ID]}
                          :email {:type :String
                                  :auth [:or [:role :admin] [:self :id]]
                                  :on-deny :mask}}}}
 :scalars {:DateTime {:parse-literal ... :parse-value ... :serialize ...}}}
```

Type expressions use `:Int`, `:Float`, `:String`, `:Boolean`, `:ID`, named type keywords (`:User`), `[:non-null T]`, and `[:list T]`.

### Malli Schema Overlay (`grafir.schema.malli`)

Objects specify `:malli/ref <registry-key>` and control exposed fields in one of four ways: `:expose [<kw> ...]` (allowlist; Malli fields configured under `:fields` are exposed automatically without repeating them in `:expose`), `:exclude [<kw> ...]` (denylist), Malli entry or schema metadata `{:grafir/exclude true}`, or omitting both `:expose` and `:exclude` to expose all non-excluded Malli map keys. Specifying both `:expose` and `:exclude`, referencing missing keys, or exposing/configuring an excluded key fails at compile time. Standard types map deterministically (`[:maybe T]` -> nullable, non-maybe -> `[:non-null T]`, `:string` -> `:String`, `:boolean` -> `:Boolean`, `:double` -> `:Float`, `:gql/int32` -> `:Int`, `:gql/id` -> `:ID`, `[:enum ...]` -> GraphQL enum, `[:vector T]` / `[:sequential T]` -> `[:list T]`). Callers may register custom `:type-mappers` (e.g. `:uuid` -> `:ID`, `:inst` -> `:DateTime`, unwrapping `:and` refinements). Any unmapped/unmappable exposed construct (`:map-of`, `:multi`, `:fn`, invalid enum names) fails at compile time.

### GraphQL SDL Frontend and Printer (`grafir.schema.sdl`, `grafir.gql.sdl-printer`)

Parses GraphQL September 2026 SDL (including `extend type`, `@oneOf`, and directives on directives) and binds Clojure `:resolvers`, `:batch-resolvers`, `:auth`, `:scalars`, and adapter metadata. `grafir.gql.sdl-printer/print-schema` renders any compiled schema back to standard SDL.

### Data-Source Adapter Protocol (`grafir.adapter`)

```clojure
(defprotocol DataSourceAdapter
  (compile-type [adapter type-name type-def schema-opts])
  (compile-field [adapter type-name field-name field-def schema-opts])
  (validate-plan-field [adapter field-ir args auth-meta])
  (plan-step [adapter step-ctx])
  (execute-step [adapter exec-ctx step parent-rows]))
```

`grafir` core knows nothing about JDBC or PostgreSQL; `grafir-pg` registers an adapter implementing `DataSourceAdapter`.

## Plan IR (`grafir.plan`)

`grafir/explain` is pure and deterministic (zero I/O), returning:

```clojure
{:plan/version    1
 :plan/operation  {:type :query :name "GetUser"}
 :plan/cost-bound 12
 :plan/depth      2
 :plan/auth       {:status :allowed :predicates [...]}
 :plan/steps      [{:step/id 0 :step/level 0 :step/kind ... :step/depends-on [] ...}]
 :plan/shape      {:root :Query :fields [...]}}
```

Trusted Documents (`grafir.plan/trusted-store`) pre-registers approved documents by ID/SHA-256 hash and caches parsed/validated ASTs and static plans so production endpoints reject unregistered ad-hoc queries.

## Execution Model (`grafir.exec`)

1. Root Mutation fields execute serially in document order; each mutation field's returned selection set then runs via the level-by-level executor (receiving any `:pg/tx` returned in resolver metadata).
2. Read selections execute breadth-first by level. Sibling parents sharing `(type, field, normalized-args)` are batched into a single deduplicated call.
3. Request deadlines (`:timeout-ms`), cancellation (`Thread/interrupted` / deadline checks), and `:on-event` telemetry hooks wrap parse, plan, step execution, and shaping.
4. Unexpected exceptions are masked (`"Internal server error"`); explicit domain errors (`ex-info` with `{:grafir/public? true :extensions ...}`) pass through cleanly.
5. Every raw result tree passes through `grafir.kernel/shape-result` (Verified Kernel Result Shaper).

## PostgreSQL Adapter (`modules/grafir-pg/`)

- **Per-level batch SQL**: Root queries emit parameterized `SELECT ... FROM "table" ...`. Child relation steps emit `FROM unnest(?::...) WITH ORDINALITY AS _p(k, ord) CROSS JOIN LATERAL (SELECT ... FROM "child" WHERE ... ORDER BY ... LIMIT ? OFFSET ?)` so per-parent Top-N limits and deterministic ordering hold for every parent row. Many-to-many relations join through the declared join table inside the `LATERAL` subquery.
- **SQL Authorization**: Row-level predicates compile into parameterized `WHERE` clauses. Nullable `:on-deny :mask` fields compile into `CASE WHEN <pred> THEN "col" ELSE NULL END AS "col"` (silent `null`, zero error). `:mask` on Non-Null fields fails at schema compile time; referencing masked columns in filter, sort, or cursor arguments fails at plan time.
- **Transactions and Error Safety**: Supports `:pg/consistent-read? true` (`REPEATABLE READ READ ONLY` transaction spanning all read levels), accepts `:pg/tx` from a Clojure mutation resolver, propagates `:timeout-ms` via `SET LOCAL statement_timeout`, validates all SQL identifiers strictly, and masks `PSQLException` internals.
