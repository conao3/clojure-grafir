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

A schema map defines `:types`, `:scalars`, `:directives`, `:adapters`, `:auth-mode`, `:query-type` / `:mutation-type` (default `:Query` / `:Mutation`), `:introspection?`, and `:default-list-max` (default `100`). `:auth-mode` is `:fail-closed` (default: every field of the configured mutation type and of `:protected? true` types needs an explicit `:auth`), `:strict` (additionally every root Query field), or `:permissive`:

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

Field options include `:deny-code` (custom `extensions.code` for authorization denials), `:internal? true` (a helper field usable by `:requires` but hidden from queries, SDL, and introspection), and `:exposed? false` (hidden from clients). Arguments and input fields carry `:default` only when a default is declared (`:has-default? true`).

### Authorization Predicates (`grafir.auth`)

| Predicate | Meaning |
|---|---|
| `:allow` / `:deny`, named policy keywords | constants and reusable policies |
| `[:role r]` | `ctx` carries role `r` in `:roles` or `:auth/roles` |
| `[:authenticated]` | `ctx` carries a principal (`:user-id`, `:ctx/user-id`, `:sub`, or `:ctx/sub`) |
| `[:self f]` | record field `f` equals the principal |
| `[:= a b]` | equality; fails closed when a `:ctx/*` or `:arg/*` operand is `nil` |
| `[:in a coll]` | membership; fails closed when `a` is `nil` or `coll` is `nil`, empty, or not a collection |
| `[:is-null f]` | record field `f` is `nil` (intentional NULL check) |
| `[:ctx-fn f]` | `(f ctx)`, evaluated statically at plan time |
| `[:record-fn f]` | `(f ctx record)`, evaluated per record at runtime |
| `[:and ...]`, `[:or ...]`, `[:not p]` | combinators |

Operands are `:ctx/<k>` (execution context), `:arg/<k>` or `[:arg :k]` (coerced field arguments, so root Query and Mutation rules evaluate statically in `explain`), other keywords (record fields), or literals (use a set for a literal collection). `java.util.UUID` values compare equal to their string form. The legacy `[:fn f]` predicate is rejected at compile time.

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

An adapter may also implement the optional `PlanningAdapter` protocol:

```clojure
(defprotocol PlanningAdapter
  (plan-field-kind [adapter field-info])   ; :root, :child, or nil
  (plan-parent-key [adapter field-info]))  ; parent field keying a :child batch
```

Without it, a root field bound to the adapter is a `:root` step, a nested field with a composite type is a `:child` step keyed by the parent `:id`, and other fields are read from the parent record. `plan-step` receives an adapter-agnostic step context (`:kind`, `:field-def`, `:parent-type-def`, `:target-type-def`, `:selection`, `:args`, `:ctx`, `:policies`, `:field-max`, `:cardinality`, `:parent-key-field`). grafir executes steps through the generic keys `:step/adapter`, `:step/batch?`, and `:step/batch-parent-key`: a batch step returns a map from parent key value to that parent's value.

`grafir` core knows nothing about JDBC or PostgreSQL; `grafir-pg` registers an adapter implementing `DataSourceAdapter` and `PlanningAdapter` and keeps every `:pg/*` key inside `grafir-pg`.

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

`:plan/auth :status` is `:allowed`, `:partial` (some nullable root Query fields are statically denied and emit no steps, while allowed siblings plan normally), or `:denied` (a denied Non-Null root Query field, or any denied root Mutation field: zero steps). The cost tree adds one item node per list element at every list nesting level, so the Lean-verified `costBound` upper-bounds every shaped node, including scalar list items. The plan's metadata records the `ctx` it was planned for and its source; `execute` re-plans a pre-compiled plan passed with a different `ctx` (or rejects it with `PLAN_CTX_MISMATCH` when no source is recorded).

Trusted Documents (`grafir.plan/trusted-store`) pre-registers approved documents by ID/SHA-256 hash and caches parsed/validated ASTs and static plans so production endpoints reject unregistered ad-hoc queries.

## Execution Model (`grafir.exec`)

1. Root Mutation fields execute serially in document order; each mutation field's returned selection set then runs via the level-by-level executor (receiving any `:grafir/ctx-updates` returned by the resolver). An optional `:wrap-mutation (fn [ctx field-info thunk])` wraps each root mutation field and its selection set; `(thunk overrides)` merges `overrides` (for example `{:pg/tx tx}`) into the context and throws when the field records an error, so a transaction wrapper rolls back and the field resolves to `null`.
2. Read selections execute breadth-first by level. Sibling parents sharing `(type, field, normalized-args)` are batched into a single deduplicated call. A `:batch-resolve` result must be a map keyed by parent, `nil`, or a sequence with exactly one entry per unique parent; any other shape fails the field.
3. List results from resolvers, batch loaders, and adapters larger than the field's effective list max fail with `LIST_LIMIT_EXCEEDED`, keeping the static cost bound sound.
4. Request deadlines (`:timeout-ms`, with the remaining budget passed to each adapter step), cancellation (`Thread/interrupted` / deadline checks), and `:on-event` telemetry hooks wrap parse, plan, step execution (with `:error? true` on failure), and shaping.
5. Unexpected exceptions (`Exception`, never JVM `Error`) are masked (`"Internal server error"`, `INTERNAL_SERVER_ERROR`) and reported to `:on-error (fn [{:keys [throwable path step phase]}])`; explicit domain errors (`ex-info` with `{:grafir/public? true :extensions ...}`) pass through cleanly.
6. Errors carry `extensions.code`: `UNAUTHENTICATED` / `FORBIDDEN` (or the field's `:deny-code`) for static and runtime denials, `BAD_USER_INPUT` for coercion, `GRAPHQL_VALIDATION_FAILED` for validation, and `INTERNAL_SERVER_ERROR` for masked exceptions.
7. Every raw result tree passes through `grafir.kernel/shape-result` (Verified Kernel Result Shaper).

## HTTP (`grafir.http`)

`ring-handler` requires `Content-Type: application/json` or `application/graphql` on POST (HTTP 415 otherwise, which blocks simple cross-site form posts), enforces `:max-body-bytes` (default 1 MiB, HTTP 413) while reading the body, returns HTTP 500 for unexpected exceptions (including in `:context-fn`), and accepts `:adapter-ctx-fn (fn [request ctx])`, `:on-error`, and `:wrap-mutation`.

## PostgreSQL Adapter (`modules/grafir-pg/`)

- **Per-level batch SQL**: Root queries emit parameterized `SELECT ... FROM "table" ...`. Child relation steps emit `FROM unnest(?::...) WITH ORDINALITY AS _p(k, ord) CROSS JOIN LATERAL (SELECT ... FROM "child" WHERE ... ORDER BY ... LIMIT ? OFFSET ?)` so per-parent Top-N limits and deterministic ordering hold for every parent row. Many-to-many relations join through the declared join table inside the `LATERAL` subquery.
- **SQL Authorization**: Row-level predicates compile into parameterized `WHERE` clauses. Nullable `:on-deny :mask` fields compile into `CASE WHEN <pred> THEN "col" ELSE NULL END AS "col"` (silent `null`, zero error). `:mask` on Non-Null fields fails at schema compile time; referencing masked columns in filter, sort, or cursor arguments fails at plan time.
- **Transactions and Error Safety**: Supports `:pg/consistent-read? true` (`REPEATABLE READ READ ONLY` transaction spanning all read levels), accepts `:pg/tx` from a Clojure mutation resolver, propagates `:timeout-ms` via `SET LOCAL statement_timeout`, validates all SQL identifiers strictly, and masks `PSQLException` internals.
