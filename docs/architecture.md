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

## Shaper conversion on the JVM

`grafir.kernel` specializes the conversion for the pinned leanfran layout.
It checks the generated field descriptors and authorization constructor order
at namespace load. It constructs field specs and raw nodes directly, passes
already indexed children to the generated shape function, and reads only
the projected children and value tags needed to rebuild the response.
The same generated function still decides masking, visibility, errors
and null propagation. The adapter depends on its private generated entry
point and must be reviewed on generator upgrades. The conversion is part
of the trusted code. A randomized test compares the full internal result
with the generic generated wrapper on the same lowered trees.

## Trusted Computing Base (TCB) and Proof Assumptions

### Mechanically proved

- `Grafir.Cycle` (`hasCycle_sound`, `hasCycle_complete`, `hasCycle_exact`, `acyclic_bound`): `hasCycle adj` is `true` exactly when `adj` has no topological ranking, so every cyclic fragment-spread or Non-Null input-object graph is rejected and every acyclic one accepted, and every walk in an accepted graph has at most `acyclicBound adj = adj.size` nodes.
- `Grafir.Cost` (`costBound_sound`, `costBound_attained`, `costBound_mono`, `costBound_ge_self`, `costBound_leaf`): for every execution whose list lengths satisfy `lens[i] <= maxFactor`, the visited node count is at most `costBound`, the bound is reached by the all-maximum execution, and raising a limit never lowers it.
- `Grafir.Shaper` (`shape_eq` and the `shape_*` properties): the linear-time `shape` equals the specification `shapeSpec`, and non-interference, internal field pruning, the Non-Null invariant and bubbling, and error recording hold for every input.
- Every generated function called from Clojure has a `#assay` entry in `audit/` with zero `HOLE` findings (`leanassay`).

### Preconditions the Clojure TCB must uphold

The theorems speak about the flat arrays the kernel receives. These obligations sit outside the proofs and are checked by Clojure tests, `test.check` properties, the `graphql-js` oracle, and live PostgreSQL tests:

- **Pre-order layout**: `grafir.kernel/lower-result` flattens result trees in pre-order, allocating each node's index before its children's, so every child index `c` of node `i` satisfies `i < c`. The Shaper follows only such edges, so an edge violating the layout would be silently dropped rather than shaped.
- **Truthful field specs and decisions**: `FieldSpec.isNonNull` matches the field's GraphQL type, `FieldSpec.isInternal` carries the planner's `:internal?` flag, which is true exactly for the helper fields `grafir.plan` injects (`:requires` fields and adapter parent keys), and each `AuthDecision` reflects the static plan decision combined with the per-record evaluation of record-dependent rules (`[:self f]`, record-field operands, `[:record-fn f]`). The Shaper's guarantees hold relative to these inputs.
- **List lengths bounded by `maxFactor`**: the executor fails every resolver, batch loader, or adapter list longer than the field's effective list max with `LIST_LIMIT_EXCEEDED` (and introspection lists are bounded by the schema-derived list max), which is the hypothesis of `costBound_sound`.
- **Cost tree construction**: `grafir.plan` emits one cost node per selected field (and one item node per list nesting level and per injected helper field), so the bound counts every shaped node.
- **Error path and extension merging**: lifting kernel errors back to GraphQL paths, merging executor field errors (masked exceptions, list limit errors), and applying `:deny-code` extensions happen in Clojure (`grafir.exec`), outside the Shaper proof.
- **Input coercion and validation**: the lexer, parser, validator, and coercion rules are Clojure code checked against `graphql-js` by the differential oracle.
- **SQL generation soundness**: `grafir-pg` compiles row rules, masks, filters, sorts, cursors, and per-parent Top-N into SQL; its correctness (including identifier validation and parameter binding) is tested against live PostgreSQL, not proved.
- **`leanfran` codegen fidelity**: the generated Clojure under `grafir.generated.*` is trusted to implement the Lean definitions; `make check-generated` pins it to the Lean sources and `test.check` mirror tests exercise it.

## Schema Definition and Data-Source Adapter Contract

[Generic output types](generics.md) expand into ordinary concrete GraphQL objects and unions during native schema compilation. The runtime uses the generated union metadata to normalize typed business errors and successful maps before response shaping.

### Native EDN Schema (`grafir.schema.core`)

A schema map defines `:types`, `:scalars`, `:directives`, `:adapters`, `:auth-mode`, `:query-type` / `:mutation-type` (default `:Query` / `:Mutation`), `:introspection?`, `:introspection-disabled-message`, and `:default-list-max` (default `100`). `:auth-mode` is `:fail-closed` (default: every field of the configured mutation type and of `:protected? true` types needs an explicit `:auth`), `:strict` (additionally every root Query field), or `:permissive`:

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

`:enum-values` selects the coerced representation of enum input values: `:string` (default, `"ADMIN"`) or `:keyword` (`:ADMIN`). Enum literals, variables, variable defaults, and declared argument and input field `:default` values all follow the mode, so a `:default :ADMIN` and client input `ADMIN` reach resolvers as the same value. Declared defaults are normalized when arguments are coerced (enum names, list wrapping, keyword keys and nested field defaults of input objects); the compiled `:default` stays as declared, so introspection and the SDL printer render it as an enum literal.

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

Objects specify `:malli/ref <registry-key>` and control exposed fields in one of four ways: `:expose [<kw> ...]` (allowlist; Malli fields configured under `:fields` are exposed automatically without repeating them in `:expose`), `:exclude [<kw> ...]` (denylist), Malli entry or schema metadata `{:grafir/exclude true}`, or omitting both `:expose` and `:exclude` to expose all non-excluded Malli map keys. Specifying both `:expose` and `:exclude`, referencing missing keys, or exposing/configuring an excluded key fails at compile time. Standard types map deterministically (`[:maybe T]` -> nullable, non-maybe -> `[:non-null T]`, `:string` -> `:String`, `:boolean` -> `:Boolean`, `:double` -> `:Float`, `:gql/int32` -> `:Int`, `:gql/id` -> `:ID`, `[:enum ...]` -> GraphQL enum, `[:vector T]` / `[:sequential T]` -> `[:list T]`). `[:re ...]` -> `:String`. Callers may register custom `:type-mappers` (e.g. `:uuid` -> `:ID`, `:inst` -> `:DateTime`, `:int` -> `:Int`, unwrapping `:and` refinements). Any unmapped/unmappable exposed construct (`:map-of`, `:multi`, `:fn`, invalid enum names) fails at compile time.

An input type with `:kind :input-object` (or `:one-of? true`) and `:malli/ref` expands the Malli map into input object fields with the same exposure rules. Optional Malli keys become nullable input fields, references to other Malli-backed input types become nested input objects, and `:one-of? true` declares `@oneOf` (every field nullable). Object and input types may share one Malli ref; references resolve to the type of the same kind. The compiled input type keeps `:malli/ref` and a `:malli/explain` validator over the Malli map restricted to the exposed keys. After GraphQL literal or variable coercion (and before any step runs), the validator checks domain constraints such as `[:string {:min 1 :max 100}]`, `[:int {:min 0}]`, `[:re ...]`, and `:and` refinements. Only fields whose Malli schema bottoms out in a type with the coerced representation (`:string`, `:boolean`, `:double`, `:float`, `:int`, `:gql/int32`, `:gql/id`, `:re`, possibly inside `:maybe`, `:and`, `:vector`, or `:sequential`) are validated; enums, nested input objects (validated at their own level), and custom-mapped types such as `:uuid` rely on GraphQL coercion. An explicit `null` on an optional key counts as absent. An argument may also declare `:malli/schema`, validated against its coerced value. A failure is a public error with `extensions` `{:code "BAD_USER_INPUT" :argumentPath [...] :problems [{:path [...] :message "..."}]}` carrying humanized Malli messages, and the request returns `{:errors [...]}` without `:data`.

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

`compile-type` runs for every `:object` type bound to the adapter: explicitly through `:adapter k`, or, without an `:adapter` key, when the type carries type-level keys in the namespace `(name k)` (such as `:pg/table` for `:pg`) or is the named type of fields bound to `k`. Namespaced keys decide first; a type that matches several adapters stays unbound. An inferred type gets `:adapter` and `:adapter-meta` on its compiled definition, while its fields keep their own binding (a field inherits an adapter only from an explicit type `:adapter`). The `schema-opts` passed to both compile hooks carry `:auth-mode`, `:default-list-max`, `:policies`, `:adapters`, and `:all-types`, the map of every raw (post-Malli) type definition with adapter keys at top level (such as `:pg/table`), so `compile-field` can validate its target type at compile time.

Without `PlanningAdapter`, a root field bound to the adapter is a `:root` step, a nested field with a composite type is a `:child` step keyed by the parent `:id`, and other fields are read from the parent record. The field-info map passed to `PlanningAdapter` also carries `:all-types` (every compiled type definition). `plan-step` receives an adapter-agnostic step context (`:kind`, `:field-def`, `:parent-type-def`, `:target-type-def`, `:all-types`, `:selection`, `:args`, `:ctx`, `:policies`, `:field-max`, `:cardinality`, `:parent-key-field`). `validate-plan-field` receives `auth-meta` with `:masked-fields`, `:ctx`, `:policies`, and `:all-types`. grafir executes steps through the generic keys `:step/adapter`, `:step/batch?`, and `:step/batch-parent-key`: a batch step returns a map from parent key value to that parent's value.

Two more optional protocols hook into execution without coupling grafir to any driver:

```clojure
(defprotocol FieldValueAdapter
  (read-field-value [adapter field-info parent-val]))   ; plain field reads

(defprotocol OperationAdapter
  (wrap-operation [adapter exec-ctx op-info thunk]))    ; whole read operation
```

- `read-field-value` replaces the default map lookup for resolver-less fields bound to the adapter (`field-info` is `{:field-name :field-def :parent-type :parent-type-def}`, where `:parent-type-def` is the compiled parent type definition with its `:adapter-meta`), so an adapter can resolve column aliases and decode driver values in records returned by Clojure resolvers. The executor resolves which adapters implement it once per request.
- For a `:step/batch?` step, the executor keys each parent into the batch map by the plain value under `:step/batch-parent-key` when the map contains it. Otherwise, when the parent key is a field of the parent type whose adapter (the field's, else the parent type's) implements `FieldValueAdapter`, it reads the key through `read-field-value`, so aliased keys in raw records (for example a mutation resolver's raw return value) resolve like query rows.
- `wrap-operation` wraps the level-by-level execution of a query operation (never mutations, never `explain`). It must call `(thunk overrides)` exactly once; `overrides` is merged into the adapter context of every step. `op-info` is `{:operation :query :step-count n}` with the number of plan steps bound to that adapter.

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

Trusted Documents (`grafir.plan/trusted-store`) pre-registers approved documents by ID and SHA-256 hash. Each entry caches only request-independent structure: the parsed and validated AST, its operation list (`:trusted/operations`), and its fragment index (`:trusted/fragments`). `explain` and `execute` reuse them without parsing or validating again, then bind `ctx` and variables per request (operation selection, variable coercion, static authorization, and adapter steps), so no principal-specific decision or value is ever cached. `grafir.plan/find-trusted` looks up an entry without throwing.

Coercion errors carry `extensions.argumentPath` starting at the argument (or variable) name, for example `["input" "address" "zip"]`.

### Offline plan reports

`(grafir.core/plan-report plan)` projects a v1 `explain` result into deterministic EDN for review. It reads the existing plan without invoking resolvers or adapters. The report includes the operation, depth, shaped-node cost bound, root authorization status and field checks. Check paths use the planner's convention of omitting list indices. A dynamic check still needs runtime data.

Each entry in `:fields` describes one public selection in plan order.

- `:field` identifies the schema field as `[parent-type field-name]`. The response `:path` preserves aliases and uses `:*` for each list index. Abstract selections can share paths. Local `:type-conditions` describe fragment constraints where present.
- `:step` and `:step/id` refer to a scheduled step. Plain property reads have no step. A statically denied operation can retain a shape while all its steps are absent. `:batch?` marks batch loaders and adapter batch steps.
- `:max-parents` multiplies the planned limits of all enclosing lists, including each dimension of nested lists. It bounds the parent positions for this selection under those limits. Actual calls depend on runtime data, authorization and batching. A resolver may do arbitrary work, so this cannot predict the number of database queries.
- `:null-at` is the nearest nullable response position if the field itself fails under standard Non-Null propagation. An empty path means null root data. This describes one failure in isolation.
- Mutation descendants also include `:rollback-null-at` when their root mutation step is present. It describes propagation if a `:wrap-mutation` transaction rolls back that root field. The report cannot determine whether a wrapper is installed or whether a write commits.

Reports omit internal selections, argument maps, SQL, authorization expressions and request metadata. Operation names, aliases, schema names and derived limits remain visible. Review reports before sharing. The report is a Clojure projection tested against execution and is outside the Lean proofs.

### Comparing two plans

`grafir.core/plan-diff` compares v1 plans by response path and inherited fragment conditions. It ignores step numbering and query field order. It preserves root mutation order and reports changes to authorization summaries, node bounds, depth, batching and nullable boundaries. A matched selection that changes from a batch to an unbatched scheduled step carries `:batching-regression? true`. The [plan review guide](plan-review.md) shows how to check a specific operation in CI.

[Execution analysis](analyze.md) joins the effective plan to events from one execution. See [batching equivalence](optimization.md) for the Lean model and its assumptions about the loader.

## Validation (`grafir.gql.validate`)

With `:introspection? false`, selecting `__schema` or `__type` on the query root is a validation error (`GRAPHQL_VALIDATION_FAILED`, `{:errors [...]}` without `:data`, zero steps planned or run) whose extensions are `{validationErrorCode: "INTROSPECTION_DISABLED", code: "GRAPHQL_VALIDATION_FAILED"}` and whose message is the schema's `:introspection-disabled-message` when set. `__typename` stays available. `:introspection-auth` depends on `ctx` and is enforced at plan time.

## Execution Model (`grafir.exec`)

1. Root Mutation fields execute serially in document order; each mutation field's returned selection set then runs via the level-by-level executor (receiving any `:grafir/ctx-updates` returned by the resolver). An optional `:wrap-mutation (fn [ctx field-info thunk])` wraps each root mutation field and its selection set; `(thunk overrides)` merges `overrides` (for example `{:pg/tx tx}`) into the context and throws when the field records an error, so a transaction wrapper rolls back and the field resolves to `null`. The error keeps its original child path. When an error propagates to root data, execution stops before the next root write. Earlier commits remain in effect. A failure contained by a nullable boundary allows later fields to run. A typed business result with `:rollback? true` raises the rollback signal through the transaction wrapper but retains the shaped result if its selection succeeds.
2. Read selections execute breadth-first by level. Sibling parents sharing `(type, field, normalized-args)` are batched into a single deduplicated call. A `:batch-resolve` result must be a map keyed by parent, `nil`, or a sequence with exactly one entry per unique parent; any other shape fails the field.
3. List results from resolvers, batch loaders, and adapters larger than the field's effective list max fail with `LIST_LIMIT_EXCEEDED`, keeping the static cost bound sound.
4. Request deadlines (`:timeout-ms`, with the remaining budget passed to each adapter step), cancellation (`Thread/interrupted` / deadline checks), and `:on-event` telemetry hooks wrap parse, plan, step execution (with `:error? true` on failure), and shaping.
5. Unexpected exceptions (`Exception`, never JVM `Error`) are masked (`"Internal server error"`, `INTERNAL_SERVER_ERROR`) and reported to `:on-error (fn [{:keys [throwable path step phase]}])`; explicit domain errors (`ex-info` with `{:grafir/public? true :extensions ...}`) pass through cleanly.
6. Errors carry `extensions.code`: `UNAUTHENTICATED` / `FORBIDDEN` (or the field's `:deny-code`) for static and runtime denials, `BAD_USER_INPUT` for coercion, `GRAPHQL_VALIDATION_FAILED` for validation, and `INTERNAL_SERVER_ERROR` for masked exceptions.
7. Every raw result tree passes through `grafir.kernel/shape-result` (Verified Kernel Result Shaper). The Clojure bridge freezes its request-local buffers into vectors before calling generated code.
8. An execution-time `:max-cost` applies to precompiled plans too, including plans rebound to a different context. The budget check precedes resolver and adapter execution.
9. Within a read level, instances sharing a selection and concrete type reuse the same field definitions and batch keys. Record authorization runs for each instance. See the [measurement procedure](performance.md).

## HTTP (`grafir.http`)

`ring-handler` requires `Content-Type: application/json` or `application/graphql` on POST (HTTP 415 otherwise, which blocks simple cross-site form posts), enforces `:max-body-bytes` (default 1 MiB, HTTP 413) on a declared `Content-Length` and while reading the body, returns HTTP 500 for unexpected exceptions (including in `:context-fn`), and accepts `:adapter-ctx-fn (fn [request ctx])`, `:on-error`, and `:wrap-mutation`.

A request passes two stages. The HTTP stage runs CSRF prevention, request parsing, `Accept` negotiation, and `:context-fn`; its errors are rejected HTTP requests, answered without `:result-headers` and replaceable through `:error-response-fn (fn [request error-kind response])`. The GraphQL stage resolves the document (Trusted Documents, APQ), parses and validates it, registers an APQ document, rejects a Mutation over GET with HTTP 405 and `Allow: POST` (before variable coercion), plans, and executes; its responses carry `:result-headers`. Response bodies list `errors` before `data`, every error lists `message`, `locations`, `path`, and `extensions` in that order, and `:write-json`, `:read-json`, and `:trailing-newline?` select the JSON codec and framing.

- **Request dialects**: `:request-dialect :grafir` (default) parses requests as described above. `:request-dialect :apollo` validates them as Apollo Server 4/5 does: a POST body is JSON when its `Content-Type` is `application/json` or `*/*+json` (an empty body reads as `{}`, malformed JSON is error kind `:malformed-json`) and must be a non-empty object whose `query` is a string, `variables` and `extensions` objects (a JSON-encoded string is named as such), and `operationName` a string; a JSON array answers `Operation batching disabled.` unless `:allow-batch?`; a GET may carry only an `application/json` `Content-Type` (HTTP 415) and each search parameter once, with `variables` and `extensions` JSON objects; a request without a `query` or persisted query is a GraphQL-stage error. These errors answer HTTP 400 `BAD_REQUEST` with Apollo's messages, and a Mutation over GET answers `GET requests only support query operations, not mutation operations` (HTTP 405, `BAD_REQUEST`). Query strings decode as `URLSearchParams` (`+` is a space, a component with a malformed escape or invalid UTF-8 stays undecoded).
- **CSRF prevention**: `:csrf-prevention true` (or `{:request-headers [...]}`) rejects with HTTP 400 `BAD_REQUEST`, before reading the body, every request a browser can send cross-site without a CORS preflight: one without `Content-Type`, or whose `Content-Type` essence (parsed as in WHATWG MIME Sniffing) is `application/x-www-form-urlencoded`, `multipart/form-data`, or `text/plain`, unless it carries a non-empty value for one of the request headers (default `x-apollo-operation-name`, `apollo-require-preflight`). The message is Apollo Server's and lists those headers.
- **HTTP status policy**: a GraphQL request answered without data has the status `:request-error-status` (default 200 for `application/json` and 400 for `application/graphql-response+json`), or 500 when an error is `INTERNAL_SERVER_ERROR`; a result with data is 200. With `:error-http-extensions? true` the first error carrying `extensions.http {:status n :headers {...}}` sets the status and headers, also when data is present, and `extensions.http` is removed. `:error-locations? true` gives an execution error with a `path` and no `locations` the location of the first field node answering that path (through aliases, inline fragments, and fragment spreads). `:default-error-code` fills a missing `extensions.code`, and `:format-error (fn [error])` post-processes every error.

- **Per-request timeout**: the budget of each request is the non-nil result of `:timeout-ms-fn (fn [request])`, else `:grafir/timeout-ms` on the Ring request, else the static `:timeout-ms`. It bounds planning, and execution again from its start for a single operation (each operation of a batch shares the planning deadline), and an exhausted budget answers `TIMEOUT`. `wrap-plan` resolves the planning deadline the same way. An AWS Lambda handler builds `ring-handler` once at cold start and passes each invocation's remaining `Lambda-Runtime-Deadline-Ms` budget through `:timeout-ms-fn` or `:grafir/timeout-ms`.

- **Content negotiation**: the `Accept` header is parsed into media ranges with `q` values. Each type of `:media-types` (server preference order, default `[:graphql-response+json :json]`) takes the `q` of its most specific matching range (exact, `application/*`, `*/*`); `q=0` excludes a type. The highest `q` wins, ties go to the more specific match and then to the type listed first, which is also the answer when `Accept` is missing or excludes every type. With `:reject-unacceptable? true` an `Accept` header excluding every type answers HTTP 406 (`BAD_REQUEST`) after request validation and before planning.
- **Trusted Documents and APQ**: `documentId` resolves only through `:trusted-store` (`UNTRUSTED_DOCUMENT` otherwise). The Apollo APQ hash (`extensions.persistedQuery.sha256Hash`, from the POST body or the GET `extensions` parameter) resolves to a registered document; an unregistered hash falls back to the accompanying `query` unless `:trusted-only? true` (`UNTRUSTED_DOCUMENT`), and without a `query` it returns `PERSISTED_QUERY_NOT_FOUND`, the Apollo Client signal to resend with the full query. `:apq {:cache (grafir.http/apq-cache-atom) :max-entries n}` adds Apollo's registration protocol: the extension must have `version` 1 and a sent `query` must hash to `sha256Hash` (HTTP 400 otherwise, with Apollo's messages and code `INTERNAL_SERVER_ERROR`); the query is registered once it validates, keeping the newest `:max-entries` (default 1000) documents; a hash alone runs a `:trusted-store` entry or a registered document (registered documents only without `:trusted-only?`), and an unknown hash answers `PERSISTED_QUERY_NOT_FOUND` with HTTP 200 and `Cache-Control: private, no-cache, must-revalidate`.
- **Batching**: with `:allow-batch? true` (default `false`) a POST JSON array of request objects is a batch of at most `:max-batch-size` operations (default `10`). An empty batch fails with HTTP 400 `BAD_USER_INPUT` and an oversized one with HTTP 400 `BATCH_LIMIT_EXCEEDED`. Every operation is planned before any runs; an operation whose planning fails keeps its error at its position, and the sum of `:plan/cost-bound` over the planned operations must not exceed `:max-cost` (HTTP 400 `COST_LIMIT_EXCEEDED`, nothing executed). Operations then execute in order under one shared `:timeout-ms` deadline, and the response is a JSON array of GraphQL responses in request order. `wrap-plan` attaches `:grafir/batch` and the summed `:grafir/cost-bound` for a batch and calls `:on-plan` once per planned operation.

## PostgreSQL Adapter (`modules/grafir-pg/`)

`(grafir.pg.core/adapter opts)` accepts `:pg/datasource` (or `:datasource`), `:pg/consistent-read?`, `:max-offset` (default `10000`), `:max-in-values` (default `1000`), `:max-ilike-length` (default `256`), `:max-ilike-wildcards` (default `10`), and `:type-mappers`. The adapter implements `DataSourceAdapter`, `PlanningAdapter`, `FieldValueAdapter`, and `OperationAdapter`.

### Schema keys

| Key | On | Meaning |
|---|---|---|
| `:pg/table`, `:pg/schema`, `:pg/pk`, `:pg/pk-type` | type (or root field) | table, PostgreSQL schema, primary key column, and its type |
| `:pg/columns` | type | unexposed DB columns and their types (`{:author_id :uuid}` or `{:author_id {:pg/type :uuid}}`) usable by `:pg/row-authz`, `:requires`, and `:pg/parent-key` |
| `:pg/row-authz` | type or field | row-level rule compiled into `WHERE` |
| `:pg/column`, `:pg/type` | field | DB column name (defaults to the field name) and PostgreSQL type |
| `:pg/fk`, `:pg/parent-key`, `:pg/parent-key-type`, `:pg/join` | relation field | child FK column, parent key field, its type, and many-to-many join table |
| `:pg/args` | root or relation field | maps GraphQL arguments to predicates: `{:id :id}` or `{:id {:column :id :pg-type :uuid :op := :required? false}}` with ops `:= :!= :< :<= :> :>= :in :ilike` |
| `:pg/filters`, `:pg/sorts` | list field | allowlisted `filter` and `sort` argument entries |
| `:pg/pagination`, `:pg/max-offset` | list field | `:cursor`, `:offset`, or `:both` (default), and the maximum `offset` |
| `:pg/max-in-values`, `:pg/max-ilike-length`, `:pg/max-ilike-wildcards` | root or relation field | per-field overrides of the adapter's client input limits |
| `:pg/connection?` | connection field | Relay-style connection helper |

Every argument of a SQL-backed `:pg` field (one without `:resolve` or `:batch-resolve`) must be a reserved argument (`filter`, `sort`, `cursor`, `after`, `limit`, `first`, `offset`) or be mapped by `:pg/args`; any other argument fails schema compilation, so an argument is never silently ignored. A `:pg/args` argument that is not provided omits its predicate (or matches nothing when `:required? true`); an argument explicitly provided as `null` matches nothing, so an optional key argument never degrades into an unfiltered query.

### Per-level batch SQL

Root queries emit parameterized `SELECT ... FROM "table" ...`. Parent keys for child steps bind and group by their typed value under `:pg/parent-key-type`, so a Clojure parent resolver may return a key as a string (for example a UUID string, in any case) while the child relation uses `:uuid`: the batch result is keyed by each parent's exact key value, and a key that is not a valid value of the type matches no rows. Child relation steps emit `FROM unnest(?::...) WITH ORDINALITY AS _p(k, ord) CROSS JOIN LATERAL (SELECT ... FROM "child" WHERE ... ORDER BY ... LIMIT ? OFFSET ?)` so per-parent Top-N limits and deterministic ordering hold for every parent row. Many-to-many relations join through the declared join table inside the `LATERAL` subquery. A belongs-to relation uses `:pg/fk :id` with `:pg/parent-key` naming the parent's FK column (a field or an unexposed `:pg/columns` entry); the planner injects that key as an internal helper column, and the Verified Kernel Shaper prunes it.

Column names and types resolve against the whole target type (every column field plus `:pg/columns`), not only the selected fields, so row rules over unselected camelCase fields (mapped by `:pg/column`) or unexposed columns always use the right DB name and type. Selected fields' `:requires` that name `:pg/columns` entries are fetched as helper columns.

### Filters, sorts, and pagination

- Filter ops: `:= :!= :< :<= :> :>= :in :ilike`, `:is-null` (`true` -> `IS NULL`, `false` -> `IS NOT NULL`), and `:ilike-any` over `:columns` (`{:search {:columns [:name :email] :op :ilike-any}}` -> `("_t"."name" ILIKE ? OR "_t"."email" ILIKE ?)`).
- `sort` accepts `{by: F, dir: D}` (one-element lists too), `[F D]`, or `F`. Field names may be strings (GraphQL enum values) or keywords and match the `:pg/sorts` allowlist exactly, then case-insensitively; directions are case-insensitive.
- `ORDER BY` puts the sort column first with `NULLS LAST` (both directions), then the primary key ascending. Keyset cursors (`{v, pk}`) continue with `(col > ? OR (col = ? AND pk > ?) OR col IS NULL)` (`<` for `DESC`), and a cursor whose `v` is `NULL` continues with `(col IS NULL AND pk > ?)`, so rows with NULL sort keys are never skipped.
- `:pg/pagination` rejects `cursor`/`after` on `:offset` fields and `offset` on `:cursor` fields; `offset` above `:pg/max-offset` (field), `:max-offset` (adapter), or `10000` is rejected.
- Client input limits: an `:in` filter or `:pg/args` `:in` list holds at most `:max-in-values` values, and an `:ilike` / `:ilike-any` pattern (filter or `:pg/args`) is at most `:max-ilike-length` characters with at most `:max-ilike-wildcards` `%` and `_` characters. Exceeding one is a public `BAD_USER_INPUT` error at plan time.
- Client input errors (`:invalid-cursor`, `:invalid-limit`, `:invalid-offset`, `:invalid-sort`, `:invalid-filter`, `:invalid-argument`, `:offset-limit-exceeded`, `:pagination-mode-violation`, including values that fail PostgreSQL type encoding) are public errors with `extensions.code` `BAD_USER_INPUT`.

### Connections

A field with `:pg/connection? true` returns a connection object type whose `edges` list items carry `node` (a `:pg` type) and `cursor`, plus `pageInfo { hasNextPage hasPreviousPage startCursor endCursor }`. The node type supplies the table, primary key, row rule, and masks. The page size `n` is `min(first or limit, the field's :max or the default list max, the edges field's list max)`, so the static cost bound stays sound. The SQL fetches `LIMIT n + 1` rows (visible in `explain`) with the active sort value and primary key as helper columns; execution returns `n` edges, `hasNextPage` is true when `n + 1` rows arrived, each cursor encodes the edge's sort value and primary key, and `hasPreviousPage` is true when an `after`/`cursor` or a positive `offset` was given. A connection over a child relation (`:pg/fk` / `:pg/join`) builds one connection per parent.

### SQL authorization

Row-level predicates compile into parameterized `WHERE` clauses and nullable `:on-deny :mask` fields compile into `CASE WHEN <pred> THEN "col" ELSE NULL END AS "col"` (silent `null`, zero error). Rules are first partially evaluated by `grafir.auth/simplify-rule` with `ctx` and the coerced arguments, so `[:role r]`, `[:authenticated]`, and `[:ctx-fn f]` fold into `TRUE` / `FALSE`. The principal comes from `grafir.auth/ctx-user-id` (`:user-id`, `:ctx/user-id`, `:sub`, `:ctx/sub`).

| Predicate | SQL |
|---|---|
| `[:self col]` | `"_t"."col" = ?` (`FALSE` without a principal) |
| `[:= col :ctx/k]`, `[:= col :arg/k]` | `"_t"."col" = ?`, `FALSE` when the value is `nil` |
| `[:= col nil]` (literal), `[:is-null col]` | `"_t"."col" IS NULL` |
| `[:in col rhs]` | `"_t"."col" = ANY(?::type[])` for `:ctx/*`, `:arg/*` / `[:arg :k]`, or a literal set or vector (sorted deterministically); `FALSE` when `rhs` is `nil` or empty; the column type must be known |
| `[:in value col]` | `? = ANY("_t"."col")` over an array column |
| `[:and ...]`, `[:or ...]`, `[:not p]` | combined with constant folding |

`[:record-fn f]` (also behind a named policy) and `[:in col col]` cannot run in SQL: `:pg/row-authz` and masked column rules using them fail at schema compile time. `:on-deny :mask` on a Non-Null field fails at schema compile time. Filtering, sorting, cursor pagination, or `:pg/args` over a masked column fail at plan time unless that column's `:auth` rule statically evaluates to `:allow` for the request `ctx` (for example an operator filtering by `User.email`). For connections, the emitted cursors expose the sort value, so sorting a connection by any field whose `:auth` rule is not statically `:allow` is rejected as well.

### Types and output alignment

Supported PostgreSQL types: `:uuid`, `:text`, `:varchar`, `:citext`, `:int2`, `:int4`, `:int8`, `:float4`, `:float8`, `:numeric`, `:bool`, `:date`, `:timestamptz`, `:jsonb`, `:inet`, `[:array t]`, and `[:pg-enum name]`. `citext` and `inet` parameters bind as typed `PGobject`s so comparisons use their operators (case-insensitive `citext` equality). Unknown types fail at compile time. Custom types register through `:type-mappers`:

```clojure
(grafir.pg.core/adapter
  {:type-mappers {:macaddr {:sql "macaddr"          ; validated identifier
                            :encode (fn [v] ...)    ; Clojure -> JDBC parameter
                            :decode (fn [v] ...)    ; JDBC value -> Clojure
                            :to-string (fn [v] ...) ; optional String/ID rendering
                            :graphql :String}}})
```

Rows decode into typed values (`UUID`, `Instant`, `LocalDate`, `BigDecimal`, Clojure maps for `jsonb`, keywords for enums), and parent keys, cursors, and authorization read those typed values. At leaf read time a value bound to the built-in `String` or `ID` scalar is rendered as a string (`int8` as decimal text, `timestamptz` and `date` as ISO-8601, `jsonb` as JSON text); values bound to custom scalars such as `DateTime` or `JSON` keep their typed representation. Bind `int8` to `String`, `ID`, or a custom 64-bit scalar, because a value beyond 32 bits fails the built-in `Int`.

`read-field-value` also reads records returned by Clojure resolvers, such as an `INSERT ... RETURNING *` row from a mutation: a field matches its alias, then its `:pg/column` (including table-qualified keys such as `:posts/view_count`), and raw driver values decode through `:pg/type`. Child relations below such a record read their parent keys from the record directly, so return unqualified column keys (`next.jdbc.result-set/as-unqualified-maps`) when the selection traverses relations.

### Transactions, timeouts, and errors

- `:pg/consistent-read? true` (adapter option, or `:adapter-ctx` per request, which takes precedence) runs every level of a read operation with two or more `:pg` steps inside one `REPEATABLE READ READ ONLY` transaction (`OperationAdapter`), unless the request already supplies `:pg/tx`. `grafir.pg.core/with-consistent-read` opens such a snapshot explicitly.
- A Clojure mutation resolver may hand its open transaction to post-mutation selection sets through `:grafir/ctx-updates {:pg/tx tx}`.
- Each step runs with the remaining request budget (`:timeout-ms`): inside grafir's own snapshot transaction `SET LOCAL statement_timeout` runs once; on a caller's open transaction the previous transaction-local value is saved and restored around each statement, so it never leaks into the caller's later statements; on a datasource each statement runs in a short transaction with `SET LOCAL`, so pooled connections never keep the setting. JDBC statement timeouts apply as well.
- SQL identifiers are validated strictly. `SQLException`s become `ex-info` `"Database query failed"` with `{:grafir/error :db-error :grafir/error-kind :database :sql-state ...}` and the original exception as its cause, so `:on-error` sees the cause while the GraphQL response shows only `"Internal server error"`.
