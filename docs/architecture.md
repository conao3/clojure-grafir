# grafir Architecture

This document covers the internal architecture of `conao3/clojure-grafir`, implementing [CHARTER.md](../CHARTER.md) and [REQUIREMENTS.md](../REQUIREMENTS.md).

## Repository Layout

```text
conao3/clojure-grafir/
├── CHARTER.md
├── REQUIREMENTS.md
├── AGENTS.md
├── flake.nix
├── Makefile
├── deps.edn                  # Root workspace aliases (:test, :test-core, :test-pg, :compare, :otel, :oracle, :build)
├── tests.edn                 # Kaocha test configuration
├── leanfran.toml             # Lean -> Clojure code generation manifest
├── docs/                     # Architecture, review, analysis, performance, and adapter guides
├── lean/                     # Verified Kernel in Lean 4 (package `grafir`)
│   ├── lean-toolchain
│   ├── lakefile.toml
│   └── Grafir/
│       ├── Batching.lean
│       ├── Cost.lean
│       ├── Cycle.lean
│       └── Shaper.lean
├── audit/                    # Separate Lake package for leanassay (#assay)
│   ├── lean-toolchain
│   ├── lakefile.toml
│   └── Audit/
│       ├── Batching.lean
│       ├── Cost.lean
│       ├── Cycle.lean
│       └── Shaper.lean
├── modules/
│   ├── grafir/               # Clojars: io.github.conao3/grafir (zero JDBC deps)
│   │   ├── deps.edn
│   │   ├── src/grafir/
│   │   │   ├── generated/    # Committed leanfran output (do not edit by hand)
│   │   │   ├── gql/          # Lexer, parser, validator, coercion, SDL printer
│   │   │   ├── schema/       # Native EDN compiler, Malli overlay, SDL frontend, introspection
│   │   │   ├── adapter.clj   # Public data-source adapter protocols
│   │   │   ├── analysis.clj  # Plan + runtime event execution analyzer
│   │   │   ├── auth.clj      # Declarative fail-closed authorization predicates
│   │   │   ├── budget.clj    # CI operation budget checks
│   │   │   ├── core.clj      # Public API facade
│   │   │   ├── deadline.clj  # Request deadline arithmetic and checks
│   │   │   ├── error.clj     # Public error catalog, constructors, and masking
│   │   │   ├── exec.clj      # Reference Executor entry point
│   │   │   ├── exec/         # Read levels, serial root mutations, shared helpers
│   │   │   ├── generics.clj  # Generic output type and typed-result expansion
│   │   │   ├── http.clj      # Ring GraphQL-over-HTTP handler
│   │   │   ├── http/         # Request parsing, document resolution, response encoding
│   │   │   ├── kernel.clj    # EDN <-> flat-array lowering/lifting bridge
│   │   │   ├── otel.clj      # OpenTelemetry span bridge
│   │   │   ├── plan.clj      # Pure deterministic planner + Trusted Documents cache
│   │   │   ├── report.clj    # Offline plan report and plan-diff engine
│   │   │   └── review.clj    # CLI/CI trusted-document operation review
│   │   └── test/grafir/
│   └── grafir-pg/            # Clojars: io.github.conao3/grafir-pg
│       ├── deps.edn
│       ├── src/grafir/pg/
│       │   ├── types.clj     # PG type mapping and safe SQL identifier validation
│       │   ├── sql.clj       # Per-level batch SQL and LATERAL Top-N assembly
│       │   ├── sql/          # Authorization, filter, sort, cursor, and value compilers
│       │   ├── exec.clj      # next.jdbc runner, read snapshots, tx handoff, error masking
│       │   ├── adapter.clj   # grafir.adapter implementation for :pg
│       │   └── core.clj      # Public API facade
│       └── test/grafir/pg/
├── bench/                    # Lacinia comparison and revision benchmark drivers
├── examples/                 # Offline plan report and Clantic/cljsound contract fixtures
├── playground/               # Local loopback GraphQL playground server and UI
├── scripts/                  # Generated code, docs examples, OTEL, cljsound, and PG checks
└── test-oracle/              # Differential test suite against graphql-js
```

## Stable API

The public functions, protocols, and vars of these namespaces are the stable API:

- `grafir.core`: schema compilation, planning, review, execution, and HTTP entry points.
- `grafir.auth`: authorization rule validation and evaluation.
- `grafir.adapter`: data-source adapter protocols.
- `grafir.http`: Ring handler, planning middleware, and their defaults.
- `grafir.pg.core`: PostgreSQL adapter, SQL compilers, and cursor helpers.

The schema and option keys, Plan IR version 1, and [error codes](errors.md) described in the documentation are part of the same contract. `grafir.api-test` and `grafir.pg.api-test` snapshot every public var with its arities. All other namespaces are internal and can change in any release. [CHANGELOG.md](../CHANGELOG.md) lists user-visible changes.

## Two-Layer Verified Kernel Boundary

Outer Clojure namespaces work with standard EDN maps and keywords. Before calling the Verified Kernel (`grafir.generated.*`), `grafir.kernel` lowers graphs, cost trees, and raw execution trees into flat integer-indexed vectors (`Nat` IDs):

1. **Cycle Detection (`Grafir.Cycle`)**:
   - Input: `adj : Array (Array Nat)` encoding directed fragment spread edges or Input Object field dependencies.
   - Output: `hasCycle : Bool` and `acyclicBound : Nat` (`adj.size`).
   - Verified properties: rejects all cyclic graphs, accepts all acyclic graphs, and bounds DFS or topological traversal steps by `adj.size`.
2. **Static Cost Upper Bound (`Grafir.Cost`)**:
   - Input: `nodes : Array CostNode` (each carrying `children : Array Nat`, `maxFactor : Nat`, `selfCost : Nat`) and root index `Nat`.
   - Output: `costBound : Nat`.
   - Verified property: for any realized execution tree whose list lengths satisfy `len <= maxFactor`, total visited and shaped nodes stay `<= costBound`.
3. **Result Shaper (`Grafir.Shaper`)**:
   - Input: flat arrays of `FieldSpec` (`isNonNull`, `isInternal`, `fieldName`), `RawNode` (`valTag`, `isNull`, `children`), `AuthDecision` (`allow`, `silentMask`, `denyError`), and root node index.
   - Output: `ShapeResult` containing shaped flat nodes, `dataNull : Bool`, and `errors : Array ErrorEntry` (each carrying the exact GraphQL `path`).
   - Verified properties:
     - **Non-interference**: altering the raw value of any node marked `silentMask` or `denyError` yields the identical `ShapeResult`.
     - **Internal field pruning**: no node with `isInternal = true` (`:requires`) appears in shaped output.
     - **Non-Null invariant and bubbling**: no `null` appears in a Non-Null slot; nulling or `denyError` on a Non-Null field bubbles `null` up to the nearest nullable ancestor (or sets `dataNull = true`).
     - **Error recording**: `silentMask` emits 0 errors; `denyError` emits 1 error with the exact GraphQL path.
4. **Batching Equivalence (`Grafir.Batching`)**:
   - Models level batching over deduplicated parent keys; see [batching equivalence](optimization.md) for theorem names and loader preconditions.

## Shaper conversion on the JVM

`grafir.kernel` specializes shaper conversion for the pinned `leanfran` layout. At namespace load time, it checks the generated field descriptors and authorization constructor order. It builds field specs and raw nodes in flat buffers, passes pre-indexed children to the generated shape function, and reads back only the projected children and value tags needed to assemble the EDN response.

The generated Lean function still makes all masking, visibility, error, and null-propagation decisions. Because this bridge calls a private generated entry point, review it on generator upgrades. It belongs to the Clojure TCB, and a randomized test compares its full internal output against the generic generated wrapper on identical lowered trees.

## Trusted Computing Base (TCB) and Proof Assumptions

### Formal Lean proofs

- `Grafir.Cycle` (`hasCycle_sound`, `hasCycle_complete`, `hasCycle_exact`, `acyclic_bound`): `hasCycle adj` returns `true` if and only if `adj` has no topological ranking. The kernel rejects all cyclic fragment-spread or Non-Null input-object graphs, accepts all acyclic ones, and bounds walks in accepted graphs by `acyclicBound adj = adj.size`.
- `Grafir.Cost` (`costBound_sound`, `costBound_attained`, `costBound_mono`, `costBound_ge_self`, `costBound_leaf`): for any execution whose list lengths satisfy `lens[i] <= maxFactor`, total visited nodes do not exceed `costBound`, the all-maximum execution attains that bound, and raising a limit does not lower it.
- `Grafir.Shaper` (`shape_eq` and the `shape_*` theorems): the linear-time `shape` implementation matches the specification `shapeSpec`, upholding non-interference, internal field pruning, Non-Null bubbling, and error recording for all inputs.
- `Grafir.Batching`: proves response equivalence between per-parent calls and deduplicated batch calls under the key-consistency assumptions in [optimization.md](optimization.md).
- Each generated function called from Clojure has a `#assay` entry in `audit/` with zero `HOLE` findings (`leanassay`).

### Preconditions the Clojure TCB must uphold

The Lean theorems reason over the flat arrays passed into the kernel. The obligations below sit outside the proofs and rely on Clojure unit tests, `test.check` properties, the `graphql-js` differential oracle, and live PostgreSQL integration tests:

- **Pre-order layout**: `grafir.kernel/lower-result` flattens result trees in pre-order, assigning each node's index before its children so each child index `c` of node `i` satisfies `i < c`. The Shaper follows only forward indices and drops out-of-order edges.
- **Truthful field specs and decisions**: `FieldSpec.isNonNull` must match the GraphQL type, `FieldSpec.isInternal` must mirror the planner's `:internal?` flag (true for `:requires` fields and adapter parent keys), and each `AuthDecision` must combine static plan decisions with per-record checks (`[:self f]`, record-field operands, `[:record-fn f]`).
- **List lengths bounded by `maxFactor`**: the executor fails any resolver, batch loader, or adapter list exceeding the field's effective list max with `LIST_LIMIT_EXCEEDED` (and bounds introspection lists by the schema-derived list max), satisfying the hypothesis of `costBound_sound`.
- **Cost tree construction**: `grafir.plan` emits one cost node per selected field, plus one item node per list nesting level and per injected helper field, so the bound accounts for all shaped nodes.
- **Error path and extension merging**: lifting kernel errors into GraphQL paths, merging executor field errors (masked exceptions, list limit errors), and attaching `:deny-code` extensions run in `grafir.exec` outside the Shaper proof.
- **Input coercion and validation**: the lexer, parser, validator, and coercion rules run in Clojure and pass differential checks against `graphql-js`.
- **SQL generation soundness**: `grafir-pg` compiles row rules, column masks, filters, sorts, cursors, and per-parent Top-N into SQL; integration tests against live PostgreSQL verify identifier validation, parameter binding, and result semantics.
- **`leanfran` codegen fidelity**: generated Clojure under `grafir.generated.*` must match the Lean definitions; `make check-generated` pins generated sources to `lean/`, and `test.check` mirror tests exercise them.
- **`leanfran` runtime version**: generated code links against `leanfran.runtime`, so `modules/grafir/deps.edn` pins `io.github.conao3/leanfran` to the release of the generator in `flake.lock`. `make check-generated` fails when the two versions differ.
- **Batching correspondence**: the generated `Grafir.Batching` functions ship only on the test classpath. A `test.check` property compares them with the `grafir.exec` batch path on random parents and loader replies.

## Schema Definition and Data-Source Adapter Contract

[Generic output types](generics.md) expand into concrete GraphQL objects and unions during native schema compilation. At runtime, the executor reads the generated union metadata to normalize typed business errors and success maps before response shaping.

### Native EDN Schema (`grafir.schema.core`)

A schema map accepts `:types`, `:scalars`, `:directives`, `:adapters`, `:auth-mode`, `:query-type` / `:mutation-type` (default `:Query` / `:Mutation`), `:introspection?`, `:introspection-disabled-message`, and `:default-list-max` (default `100`).

`:auth-mode` selects compile-time authorization checks:
- `:fail-closed` (default): requires an explicit `:auth` on all fields of the mutation type and all `:protected? true` types.
- `:strict`: adds the same requirement for all root Query fields.
- `:permissive`: skips compile-time `:auth` checks.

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

`:enum-values` controls the coerced representation of enum input values: `:string` (default, `"ADMIN"`) or `:keyword` (`:ADMIN`). Enum literals, variables, variable defaults, and declared `:default` values all follow this mode, so `:default :ADMIN` and client input `ADMIN` reach resolvers as the same value. Coercion normalizes declared defaults (enum names, list wrapping, keyword keys, and nested input object defaults), while the compiled `:default` retains its declared form for introspection and SDL printing.

Field options include `:deny-code` (custom `extensions.code` on authorization denials), `:internal? true` (helper field usable by `:requires` and hidden from queries, SDL, and introspection), and `:exposed? false` (hidden from clients). Arguments and input fields carry `:default` only when the schema declares one (`:has-default? true`).

### Authorization Predicates (`grafir.auth`)

| Predicate | Meaning |
|---|---|
| `:allow` / `:deny`, named policy keywords | constants and reusable policies |
| `[:role r]` | `ctx` carries role `r` in `:roles` or `:auth/roles` |
| `[:authenticated]` | `ctx` carries a principal (`:user-id`, `:ctx/user-id`, `:sub`, or `:ctx/sub`) |
| `[:self f]` | record field `f` equals the principal; fails closed without a principal or when `f` is `nil` |
| `[:= a b]` | equality; fails closed when a referenced operand is `nil`; a literal `nil` operand is a NULL check |
| `[:in a coll]` | membership; fails closed when `a` or a referenced `coll` is `nil`; an empty `coll` has no members |
| `[:is-null f]` | record field `f` is `nil` (intentional NULL check) |
| `[:ctx-fn f]` | `(f ctx)`, evaluated at plan time |
| `[:record-fn f]` | `(f ctx record)`, evaluated per record at runtime |
| `[:and ...]`, `[:or ...]`, `[:not p]` | boolean combinators |

Rules evaluate in three values: allow, deny, and missing. A comparison is missing when a value it needs is absent. `[:not p]` swaps allow and deny and keeps missing, `[:and ...]` denies if any branch denies, `[:or ...]` allows if any branch allows, and a missing result denies access. `[:not [:= :tenant_id :ctx/tenant]]` therefore rejects a request without a tenant instead of allowing it. `:pg/row-authz` SQL follows the same table with `NULL` as missing, and a differential property test compares both evaluators against live PostgreSQL.

A principal that is `nil` or a blank string counts as absent. Schema compilation rejects a literal right operand of `:in` that is empty or not a set or vector.

Operands can be `:ctx/<k>` (execution context), `:arg/<k>` or `[:arg :k]` (coerced field arguments, allowing root Query and Mutation rules to evaluate at plan time in `explain`), other keywords (record fields), or literals (use a set for a literal collection). `java.util.UUID` values compare equal to their string form. The compiler rejects the legacy `[:fn f]` predicate.

### Malli Schema Overlay (`grafir.schema.malli`)

Object types can reference `:malli/ref <registry-key>` and choose exposed fields through one of four rules:
- `:expose [<kw> ...]`: allowlist (Malli fields configured under `:fields` expose on their own without repeating them in `:expose`).
- `:exclude [<kw> ...]`: denylist.
- Entry or schema metadata `{:grafir/exclude true}`.
- Omitting both `:expose` and `:exclude`, which exposes all non-excluded Malli map keys.

Supplying both `:expose` and `:exclude`, naming missing keys, or exposing or configuring an excluded key fails compilation. Standard types map with fixed rules: `[:maybe T]` becomes nullable, non-maybe becomes `[:non-null T]`, `:string` -> `:String`, `:boolean` -> `:Boolean`, `:double` -> `:Float`, `:gql/int32` -> `:Int`, `:gql/id` -> `:ID`, `[:enum ...]` -> GraphQL enum, `[:vector T]` / `[:sequential T]` -> `[:list T]`, and `[:re ...]` -> `:String`. Register custom `:type-mappers` for types like `:uuid` -> `:ID`, `:inst` -> `:DateTime`, `:int` -> `:Int`, or `:and` unwrapping. Any unmapped construct (`:map-of`, `:multi`, `:fn`, invalid enum names) fails compilation.

Input types with `:kind :input-object` (or `:one-of? true`) and `:malli/ref` expand the Malli map under the same exposure rules. Optional Malli keys become nullable input fields, references to other Malli-backed input types become nested input objects, and `:one-of? true` marks `@oneOf` (all fields nullable). Object and input types may share one Malli ref, resolving references to the matching kind.

Compiled input types keep `:malli/ref` and a `:malli/explain` validator restricted to exposed keys. After GraphQL literal or variable coercion and before any step executes, the validator checks domain constraints (`[:string {:min 1 :max 100}]`, `[:int {:min 0}]`, `[:re ...]`, `:and` refinements) on fields whose underlying Malli type matches the coerced representation (`:string`, `:boolean`, `:double`, `:float`, `:int`, `:gql/int32`, `:gql/id`, `:re`, including wrappers `:maybe`, `:and`, `:vector`, `:sequential`). Enums, nested input objects (validated at their own level), and custom-mapped types such as `:uuid` rely on GraphQL coercion. An explicit `null` on an optional key counts as absent. Individual arguments can also declare `:malli/schema`. Validation failures return `{:errors [...]}` with no `:data` and public `extensions` `{:code "BAD_USER_INPUT" :argumentPath [...] :problems [{:path [...] :message "..."}]}` carrying humanized Malli messages.

### GraphQL SDL Frontend and Printer (`grafir.schema.sdl`, `grafir.gql.sdl-printer`)

The SDL frontend parses GraphQL September 2026 SDL (including `extend type`, `@oneOf`, and directives on directives) and attaches Clojure `:resolvers`, `:batch-resolvers`, `:auth`, `:scalars`, and adapter metadata. `grafir.gql.sdl-printer/print-schema` prints any compiled schema back to standard SDL.

### Data-Source Adapter Protocol (`grafir.adapter`)

```clojure
(defprotocol DataSourceAdapter
  (compile-type [adapter type-name type-def schema-opts])
  (compile-field [adapter type-name field-name field-def schema-opts])
  (validate-plan-field [adapter field-ir args auth-meta])
  (plan-step [adapter step-ctx])
  (execute-step [adapter exec-ctx step parent-rows]))
```

Adapters may also implement optional protocols to customize planning, field reads, and read-operation wrapping without coupling `grafir` core to any driver:

```clojure
(defprotocol PlanningAdapter
  (plan-field-kind [adapter field-info])   ; :root, :child, or nil
  (plan-parent-key [adapter field-info]))  ; parent field keying a :child batch

(defprotocol FieldValueAdapter
  (read-field-value [adapter field-info parent-val]))   ; plain field reads

(defprotocol OperationAdapter
  (wrap-operation [adapter exec-ctx op-info thunk]))    ; whole read operation
```

- **Type and field compilation**: `compile-type` runs for each `:object` type bound to the adapter, either through explicit `:adapter k` or through inference (type-level keys in namespace `(name k)` such as `:pg/table`, or serving as the named type of fields bound to `k`). Namespaced keys win first; a type matching multiple adapters stays unbound. Inferred types gain `:adapter` and `:adapter-meta`, while fields inherit an adapter only from an explicit type `:adapter`. `schema-opts` passes `:auth-mode`, `:default-list-max`, `:policies`, `:adapters`, and `:all-types` (raw post-Malli type definitions with top-level adapter keys) so `compile-field` can validate target types during compilation.
- **Step planning**: Without `PlanningAdapter`, a root field bound to an adapter plans as a `:root` step, a nested composite field plans as a `:child` step keyed by parent `:id`, and scalar fields read from the parent record. `PlanningAdapter` receives `:all-types` (compiled type definitions) in `field-info`. `plan-step` receives `:kind`, `:field-def`, `:parent-type-def`, `:target-type-def`, `:all-types`, `:selection`, `:args`, `:ctx`, `:policies`, `:field-max`, `:cardinality`, and `:parent-key-field`. `validate-plan-field` receives `auth-meta` with `:masked-fields`, `:ctx`, `:policies`, and `:all-types`. Execution dispatches through `:step/adapter`, `:step/batch?`, and `:step/batch-parent-key`, expecting batch steps to return a map from parent key value to child result.
- **Field reads**: `read-field-value` overrides map lookup for resolver-less fields bound to the adapter (`field-info` has `{:field-name :field-def :parent-type :parent-type-def}`). For `:step/batch?` steps, the executor looks up `:step/batch-parent-key` in the parent map first and falls back to `read-field-value` when the parent key field's adapter (or parent type's adapter) implements `FieldValueAdapter`, allowing raw mutation rows with aliased columns to feed child relations.
- **Operation wrapping**: `wrap-operation` wraps level-by-level execution of query operations (not mutations or `explain`). It must call `(thunk overrides)` once, merging `overrides` into each step's adapter context. `op-info` supplies `{:operation :query :step-count n}`.

`grafir` core carries no JDBC or PostgreSQL dependencies; `grafir-pg` implements all four protocols and isolates all `:pg/*` keys inside `modules/grafir-pg/`.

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

`:plan/auth :status` takes one of three values:
- `:allowed`: all root fields passed static authorization.
- `:partial`: one or more nullable root Query fields failed static authorization and emit no steps, while allowed siblings plan as usual.
- `:denied`: a Non-Null root Query field or any root Mutation field failed static authorization, yielding zero steps.

The cost tree adds one item node per list element at each list nesting level, ensuring the Lean-verified `costBound` bounds all shaped nodes including scalar list items. Plan metadata records the planning `ctx`, variables, operation name, and source document. `execute` reuses a plan as is when `ctx` matches and any `:variables` and `:operation-name` it receives equal the planned ones. Otherwise it plans again from the source, and the caller's `:limits`, `:max-cost`, and `:budget` replace the planned ones. A plan without a source (for example after an EDN round trip) fails with `PLAN_CTX_MISMATCH` or `PLAN_INPUT_MISMATCH`.

A field selected through an interface or union plans once per possible object type unless its plan is the same for all of them. Each planned selection carries `:type-conditions` and brings the `:auth`, `:requires`, resolver, and adapter of its object type, so rules and helper fields of a concrete type apply under an abstract selection.

Trusted Documents (`grafir.core/trusted-store`) pre-register approved documents by ID and SHA-256 hash. A keyword or symbol ID also resolves by its string form, including the namespace (`:board/top` is `"board/top"`). Two IDs that share a string form fail with `:duplicate-trusted-document-id`. The optional third argument `{:limits {...}}` sets the pre-plan limits for parsing and validating every registered document. Each stored entry holds only request-independent data: the parsed and validated AST, `:trusted/operations`, and `:trusted/fragments`. `explain` and `execute` skip parsing and validation, then bind `ctx` and variables per request (operation selection, coercion, static authorization, adapter steps), keeping principal-specific values out of the store. `grafir.plan/find-trusted` looks up an entry without throwing.

Coercion errors include `extensions.argumentPath` starting at the argument or variable name (for example `["input" "address" "zip"]`).

### Offline plan reports

`(grafir.core/plan-report plan)` projects a v1 `explain` result into deterministic EDN for review without calling resolvers or adapters. The report captures the operation, depth, shaped-node cost bound, root authorization status, and field checks (using planner paths without list indices; dynamic checks still require runtime data).

Each item in `:fields` describes one public selection in plan order:

- `:field` names the schema field as `[parent-type field-name]`. `:path` preserves aliases and marks each list dimension with `:*`. Abstract selections can share paths, with local `:type-conditions` recording fragment constraints.
- `:step` and `:step/id` reference the scheduled step; plain map reads omit them, and plan-time denied operations keep their shape with zero steps. `:batch?` marks batch loaders and adapter batch steps.
- `:max-parents` multiplies the planned limits of all enclosing lists across all dimensions. Runtime call counts still depend on actual data, authorization, and batching, and a custom resolver may issue multiple backend queries.
- `:null-at` points to the nearest nullable response position if that field fails under Non-Null propagation (`[]` denotes null root `data`), describing one failure in isolation.
- Mutation descendants add `:rollback-null-at` when their root mutation step exists, showing propagation if a `:wrap-mutation` transaction rolls back that root field. The report does not inspect whether the caller installs a wrapper or whether writes commit.

Reports omit internal selections, argument maps, SQL text, authorization expressions, and request metadata. Operation names, aliases, schema names, and derived limits stay visible, so review reports before publishing them. `plan-report` is a Clojure projection verified by tests outside the Lean proofs.

### Comparing two plans

`grafir.core/plan-diff` aligns two v1 plans by response path and inherited fragment conditions, ignoring step numbering and query field order while keeping root mutation order. It reports deltas in authorization summaries, node bounds, depth, batching, and nullable boundaries, flagging any matched selection that drops from batched to unbatched execution with `:batching-regression? true`. See the [plan review guide](plan-review.md) for CI usage.

[Execution analysis](analyze.md) joins the effective plan with events from a single run. See [batching equivalence](optimization.md) for the Lean model and loader assumptions.

## Validation (`grafir.gql.validate`)

`:limits` bounds the work before planning:

| Key | Default | Bounds |
|---|---:|---|
| `:max-doc-bytes` | 65536 | UTF-8 document size |
| `:max-tokens` | 10000 | lexical tokens |
| `:max-parse-depth` | 128 | nesting of selections, values, and types while parsing |
| `:max-depth` | 16 | selection depth |
| `:max-aliases` | 64 | aliased fields |
| `:max-errors` | 100 | reported validation errors |

When `:introspection?` is `false`, selecting `__schema` or `__type` on the query root fails validation with `{:errors [...]}` (no `:data`, zero steps planned or run), `extensions` `{:validationErrorCode "INTROSPECTION_DISABLED" :code "GRAPHQL_VALIDATION_FAILED"}`, and the configured `:introspection-disabled-message` when set. `__typename` remains available. `:introspection-auth` depends on `ctx` and runs at plan time.

## Execution Model (`grafir.exec`)

1. **Root mutations**: Root Mutation fields run one after another in document order. Each mutation's returned selection set runs through the level-by-level executor and receives any `:grafir/ctx-updates` returned by the resolver. An optional `:wrap-mutation (fn [ctx field-info thunk])` wraps each root mutation and its selection set: `(thunk overrides)` merges `overrides` (such as `{:pg/tx tx}`) into `ctx` and throws if the field records an error, letting a transaction wrapper roll back while resolving the field to `null` and keeping the original child error path. When an error bubbles to root `data`, later root writes do not run while earlier commits remain in effect. A failure contained by a nullable boundary allows later root writes to proceed. A wrapper can call its thunk again to retry: each attempt starts without the errors of the previous one. Every root mutation needs a resolver, so a schema without one fails with `:unbound-root-field`. A typed business result marked `:rollback? true` raises the rollback signal through `:wrap-mutation` while preserving the shaped result when its selection succeeds.
2. **Level-by-level reads**: Read selections execute breadth-first by depth. Sibling parents sharing `(type, field, normalized-args)` combine into one deduplicated call. A `:batch-resolve` loader must return a map keyed by parent, `nil`, or a sequence with one entry per unique parent; any other shape fails the field.
3. **List bounds**: Resolvers, batch loaders, and adapters that return more items than the field's effective list max fail with `LIST_LIMIT_EXCEEDED`, preserving the soundness of the static cost bound.
4. **Deadlines and telemetry**: `:timeout-ms` tracks remaining request budget (passing it to each adapter step), checks `Thread/interrupted` and deadlines, and emits `:on-event` hooks around parse, plan, step execution (with `:error? true` on failure), and shaping. Resolvers, batch loaders, and `:wrap-mutation` read the deadline from `ctx` as `:grafir/deadline-ns`, a `System/nanoTime` value that is present only when the request has a timeout.
5. **Exception masking**: Unexpected `Exception` instances (not JVM `Error`) mask to `"Internal server error"` (`INTERNAL_SERVER_ERROR`) and forward to `:on-error (fn [{:keys [throwable path step phase]}])`. Explicit domain errors (`ex-info` with `{:grafir/public? true :extensions ...}`) pass through intact.
6. **Error codes**: Denials carry `UNAUTHENTICATED`, `FORBIDDEN`, or the field's `:deny-code`; coercion carries `BAD_USER_INPUT`; validation carries `GRAPHQL_VALIDATION_FAILED`; masked exceptions carry `INTERNAL_SERVER_ERROR`. [Errors](errors.md) lists every code.
7. **Kernel shaping**: All raw result trees run through `grafir.kernel/shape-result`. The bridge freezes request-local buffers into vectors before invoking generated code.
8. **Execution cost cap**: `:max-cost` applies to precompiled plans as well, including plans rebound to a new context, before any resolver or adapter executes.
9. **Source locations**: Set `:error-locations? true` on `execute`, `analyze`, or `ring-handler` to attach source line and column to execution errors. Locations come from the field selections that survived directive evaluation and apply to the runtime object type. A merged field can report more than one location; an error at a list index points to the enclosing field and retains the index in its response path. Request errors remain independent of the option. Invalid variable values point to the variable declaration and retain any nested input path in `extensions.argumentPath`.
10. **Level reuse**: Within a read level, instances sharing a selection and concrete type reuse field definitions and batch keys while still evaluating record authorization per instance. See [Measuring grafir execution](performance.md).

## HTTP (`grafir.http`)

The [HTTP guide](http.md) shows how to configure a handler. This section specifies its behavior.

`ring-handler` requires `Content-Type: application/json` or `application/graphql` on `POST` (returning HTTP 415 otherwise to block simple cross-site form posts), enforces `:max-body-bytes` (default 1 MiB, HTTP 413) on both `Content-Length` and stream reads, accepts a `POST` `:body` that upstream middleware already decoded into a map (or into a sequence for a batch) in both dialects and leaves the size limit of that body to the middleware, returns HTTP 500 for unexpected exceptions (including inside `:context-fn`), and accepts `:adapter-ctx-fn (fn [request ctx])`, `:on-error`, and `:wrap-mutation`.

Each request crosses two stages:
1. **HTTP stage**: CSRF prevention, request parsing, `Accept` negotiation, and `:context-fn`. Errors here reject the HTTP request without `:result-headers` and pass through `:error-response-fn (fn [request error-kind response])`.
2. **GraphQL stage**: Document lookup (Trusted Documents, APQ), parsing, validation, APQ registration, rejecting Mutation over `GET` with HTTP 405 and `Allow: POST` (before variable coercion), planning, and execution. Responses here include `:result-headers`.

JSON bodies serialize `errors` before `data` and order each error's keys as `message`, `locations`, `path`, `extensions`. `:write-json`, `:read-json`, and `:trailing-newline?` configure serialization and framing.

- **Request dialects**: `:request-dialect :grafir` (default) uses the rules above. `:request-dialect :apollo` matches Apollo Server 4/5 validation: `POST` parses JSON for `application/json` or `*/*+json` (empty body reads as `{}`, invalid JSON yields `:malformed-json`) and expects a non-empty object with string `query`, object `variables` and `extensions` (naming JSON-encoded strings when sent), and string `operationName`. A JSON array returns `"Operation batching disabled."` unless `:allow-batch?` is `true`. `GET` accepts only `application/json` `Content-Type` (HTTP 415), unique query params, and JSON-object `variables` and `extensions`. Missing `query` and persisted query moves to the GraphQL stage. Dialect errors return HTTP 400 `BAD_REQUEST` with Apollo messages; Mutation over `GET` returns HTTP 405 `BAD_REQUEST` with `"GET requests only support query operations, not mutation operations"`. Query strings follow `URLSearchParams` (`+` decodes as space; malformed escapes or invalid UTF-8 stay undecoded).
- **CSRF prevention**: `:csrf-prevention true` (or `{:request-headers [...]}`) rejects cross-site requests that skip CORS preflight with HTTP 400 `BAD_REQUEST` before reading the body: requests missing `Content-Type` or with WHATWG MIME essence `application/x-www-form-urlencoded`, `multipart/form-data`, or `text/plain`, unless they include a non-empty header from the allowlist (default `x-apollo-operation-name`, `apollo-require-preflight`).
- **HTTP status policy**: GraphQL responses without `data` use `:request-error-status` (default 200 for `application/json`, 400 for `application/graphql-response+json`) or 500 when an error carries `INTERNAL_SERVER_ERROR`; responses with `data` return 200. With `:error-http-extensions? true`, the first error carrying `extensions.http {:status n :headers {...}}` overrides status and headers even when `data` is present, and strips `extensions.http`. `:error-locations? true` also includes source locations on execution errors, for both single and batched requests. `:default-error-code` supplies fallback `extensions.code` values, and `:format-error (fn [error])` post-processes each error.
- **Per-request timeout**: The handler resolves each request's timeout from `:timeout-ms-fn (fn [request])`, then `:grafir/timeout-ms` on the Ring request, then static `:timeout-ms`. The budget spans both planning and execution across single and batched requests; exhaustion returns `TIMEOUT`. `wrap-plan` uses the same deadline rules, letting AWS Lambda handlers build `ring-handler` once at cold start and pass `Lambda-Runtime-Deadline-Ms` per invocation.
- **Content negotiation**: The handler parses `Accept` media ranges with `q` weights. Each entry in `:media-types` (default `[:graphql-response+json :json]`) takes the `q` of its most specific matching range (exact, `application/*`, `*/*`), with `q=0` excluding it. Highest `q` wins, breaking ties by specificity and then `:media-types` order (also used when `Accept` is absent or excludes all types). `:reject-unacceptable? true` turns total exclusion into HTTP 406 (`BAD_REQUEST`) after request validation and before planning.
- **Trusted Documents and APQ**: `documentId` resolves through `:trusted-store` (`UNTRUSTED_DOCUMENT` if missing). Apollo's APQ hash (`extensions.persistedQuery.sha256Hash` in `POST` or `GET`) resolves registered entries, falling back to an accompanying `query` unless `:trusted-only? true` (`UNTRUSTED_DOCUMENT`), or returning `PERSISTED_QUERY_NOT_FOUND` when no `query` accompanies an unknown hash. Adding `:apq {:cache (grafir.http/apq-cache-atom) :max-entries n :max-entry-bytes b}` enables Apollo's APQ registration protocol: `version` must equal `1` and any sent `query` must hash to `sha256Hash` (HTTP 400 `INTERNAL_SERVER_ERROR` otherwise). Validated queries register up to `:max-entries` (default 1000, evicting oldest); a query above `:max-entry-bytes` (default 65536 UTF-8 bytes) runs without registration. Building a handler with an invalid `:apq` option fails with `:invalid-option`; unknown hashes return `PERSISTED_QUERY_NOT_FOUND` with HTTP 200 and `Cache-Control: private, no-cache, must-revalidate`.
- **Batching**: With `:allow-batch? true` (default `false`), a `POST` JSON array runs up to `:max-batch-size` operations (default 10). Empty arrays fail with HTTP 400 `BAD_USER_INPUT`; oversized batches fail with HTTP 400 `BATCH_LIMIT_EXCEEDED`. The handler plans all operations before running any, keeping per-item planning errors in place and checking the summed `:plan/cost-bound` against `:max-cost` (HTTP 400 `COST_LIMIT_EXCEEDED`, zero steps executed). Planned operations then execute in order under one `:timeout-ms` deadline and return a JSON array. `wrap-plan` attaches `:grafir/batch` and the summed `:grafir/cost-bound` and invokes `:on-plan` once per planned operation.

## PostgreSQL Adapter (`modules/grafir-pg/`)

The [PostgreSQL guide](postgres.md) builds a schema step by step. This section specifies the adapter.

`(grafir.pg.core/adapter opts)` accepts `:pg/datasource` (or `:datasource`), `:pg/consistent-read?`, `:max-offset` (default `10000`), `:max-in-values` (default `1000`), `:max-ilike-length` (default `256`), `:max-ilike-wildcards` (default `10`), and `:type-mappers`. It implements `DataSourceAdapter`, `PlanningAdapter`, `FieldValueAdapter`, and `OperationAdapter`.

### Schema keys

| Key | On | Meaning |
|---|---|---|
| `:pg/table`, `:pg/schema`, `:pg/pk`, `:pg/pk-type` | type (or root field) | table, PostgreSQL schema, primary key column, and its type |
| `:pg/columns` | type | unexposed DB columns and their types (`{:author_id :uuid}` or `{:author_id {:pg/type :uuid}}`) usable by `:pg/row-authz`, `:requires`, and `:pg/parent-key` |
| `:pg/row-authz` | type or field | row-level rule compiled into `WHERE`; a field rule adds to its target type's rule (`[:and type field]`) |
| `:pg/column`, `:pg/type` | field | DB column name (defaults to the field name) and PostgreSQL type |
| `:pg/fk`, `:pg/parent-key`, `:pg/parent-key-type`, `:pg/join` | relation field | child FK column, parent key field, its type, and many-to-many join table |
| `:pg/args` | root or relation field | maps GraphQL arguments to predicates: `{:id :id}` or `{:id {:column :id :pg-type :uuid :op := :required? false}}` with ops `:= :!= :< :<= :> :>= :in :ilike` |
| `:pg/filters`, `:pg/sorts` | list field | allowlisted `filter` and `sort` argument entries |
| `:pg/allow-filter-when-unauthorized?` | field with `:auth` | `true` permits `filter`, `sort`, and `:pg/args` over this column when its rule does not allow the request; invalid with `:on-deny :mask` |
| `:pg/pagination`, `:pg/max-offset` | list field | `:cursor`, `:offset`, or `:both` (default), and the maximum `offset` |
| `:pg/max-in-values`, `:pg/max-ilike-length`, `:pg/max-ilike-wildcards` | root or relation field | per-field overrides of the adapter's client input limits |
| `:pg/connection?` | connection field | Relay-style connection helper |

Each argument on a SQL-backed `:pg` field (without `:resolve` or `:batch-resolve`) must be a reserved argument (`filter`, `sort`, `cursor`, `after`, `limit`, `first`, `offset`) or appear in `:pg/args`; unmapped arguments fail schema compilation so no argument drops out of sight. Omitting a `:pg/args` argument skips its predicate (or matches zero rows when `:required? true`); passing explicit `null` matches zero rows so an optional key argument cannot degrade into an unfiltered scan.

### Per-level batch SQL

Root queries emit parameterized `SELECT ... FROM "table" ...`. Child steps bind and group parent keys under `:pg/parent-key-type`, allowing a Clojure parent resolver to return a UUID string (any case) for a `:uuid` relation; the batch result maps back to each parent's exact key value, while invalid key values match zero rows.

Child relation steps emit:

```sql
FROM unnest(?::...) WITH ORDINALITY AS _p(k, ord)
CROSS JOIN LATERAL (SELECT ... FROM "child" WHERE ... ORDER BY ... LIMIT ? OFFSET ?)
```

This enforces deterministic ordering and per-parent Top-N limits across all parent rows. Many-to-many relations join through `:pg/join` inside the `LATERAL` subquery. Belongs-to relations set `:pg/fk :id` with `:pg/parent-key` pointing to the parent's FK column (a field or `:pg/columns` entry); the planner injects that column as an internal helper and the Verified Kernel Shaper strips it from output.

Column names and types resolve across the full target type (all column fields plus `:pg/columns`) rather than selected fields alone, so row rules over unselected camelCase fields (mapped via `:pg/column`) or unexposed columns generate valid SQL. Selected fields' `:requires` entries pointing to `:pg/columns` fetch as internal helper columns.

### Filters, sorts, and pagination

- **Filter ops**: `:=`, `:!=`, `:<`, `:<=`, `:>`, `:>=`, `:in`, `:ilike`, `:is-null` (`true` -> `IS NULL`, `false` -> `IS NOT NULL`), and `:ilike-any` over `:columns` (`{:search {:columns [:name :email] :op :ilike-any}}` -> `("_t"."name" ILIKE ? OR "_t"."email" ILIKE ?)`).
- **NULL semantics**: a `null` value in `:=` matches zero rows; use `:is-null` to select NULL rows. `:!=` compiles to `IS DISTINCT FROM`, so it also returns rows whose column is NULL. `:pg/args` follow the same rules.
- **Sort inputs**: `sort` accepts `{by: F, dir: D}` (including one-element lists), `[F D]`, or `F`. Field names can be strings or keywords, matching `:pg/sorts` exact-first then case-insensitive; directions are case-insensitive.
- **Ordering and cursors**: `ORDER BY` places the sort column first with `NULLS LAST` (both directions), then primary key ascending. Keyset cursors (`{v, pk}`) continue with `(col > ? OR (col = ? AND pk > ?) OR col IS NULL)` (`<` for `DESC`), and a `NULL` cursor value continues with `(col IS NULL AND pk > ?)` so rows with NULL sort keys do not vanish.
- **Pagination limits**: `:pg/pagination` rejects `cursor`/`after` on `:offset` fields and `offset` on `:cursor` fields; `offset` above `:pg/max-offset` (field), `:max-offset` (adapter), or `10000` fails at plan time.
- **Input bounds**: `:in` lists accept at most `:max-in-values` entries; `:ilike` / `:ilike-any` patterns accept at most `:max-ilike-length` characters and `:max-ilike-wildcards` `%`/`_` wildcards. Violations fail at plan time with public `BAD_USER_INPUT`.
- **Error codes**: `:invalid-cursor`, `:invalid-limit`, `:invalid-offset`, `:invalid-sort`, `:invalid-filter`, `:invalid-argument`, `:offset-limit-exceeded`, `:pagination-mode-violation`, and PostgreSQL encoding failures all surface as public `BAD_USER_INPUT` errors.

### Connections

A field with `:pg/connection? true` returns a Relay-style connection whose `edges` carry `node` (a `:pg` type) and `cursor`, plus `pageInfo { hasNextPage hasPreviousPage startCursor endCursor }`. The node type supplies the table, primary key, row rule, and masks. Page size `n` takes `min(first or limit, field :max or default list max, edges list max)` to preserve the static cost bound.

The generated SQL fetches `LIMIT n + 1` rows (visible in `explain`) along with cursor helper columns (see [PostgreSQL batch read optimization](postgres-optimization.md)). Execution returns `n` edges, sets `hasNextPage` when row `n + 1` arrives, encodes each edge cursor from sort value and primary key, and sets `hasPreviousPage` when `after`, `cursor`, or a positive `offset` is present. Child connections build one connection per parent.

### SQL authorization

Row-level predicates compile into parameterized `WHERE` clauses, and nullable `:on-deny :mask` fields compile into `CASE WHEN <pred> THEN "col" ELSE NULL END AS "col"` (returning `null` with zero errors). `grafir.auth/simplify-rule` first folds `[:role r]`, `[:authenticated]`, and `[:ctx-fn f]` against `ctx` and coerced arguments into `TRUE` or `FALSE`, and folds a comparison with an absent value into `NULL::boolean`, reading the principal via `grafir.auth/ctx-user-id` (`:user-id`, `:ctx/user-id`, `:sub`, `:ctx/sub`).

| Predicate | SQL |
|---|---|
| `[:self col]` | `"_t"."col" = ?` (`FALSE` without a principal, `NULL::boolean` inside `[:not ...]`) |
| `[:= col :ctx/k]`, `[:= col :arg/k]` | `"_t"."col" = ?`; without a value, `FALSE`, or `NULL::boolean` inside `[:not ...]` |
| `[:= col nil]` (literal), `[:is-null col]` | `"_t"."col" IS NULL` |
| `[:in col rhs]` | `"_t"."col" = ANY(?::type[])` for `:ctx/*`, `:arg/*` / `[:arg :k]`, or a literal set or vector (sorted for stable SQL); `FALSE` when `rhs` is empty; without a value, `FALSE`, or `NULL::boolean` inside `[:not ...]`; requires a known column type |
| `[:in value col]` | `? = ANY("_t"."col")` over an array column |
| `[:and ...]`, `[:or ...]`, `[:not p]` | combined with constant folding |

Because `[:record-fn f]` (even behind a named policy) and `[:in col col]` cannot translate to SQL, using them in `:pg/row-authz` or masked column rules fails schema compilation. Putting `:on-deny :mask` on a Non-Null field also fails compilation. Filtering, sorting, cursor pagination, or `:pg/args` over a column whose field has an `:auth` rule fails at plan time unless the rule folds to `:allow` for the request `ctx`, because row membership and order reveal the value. Declare `:pg/allow-filter-when-unauthorized? true` on an `:on-deny :error` field to accept that disclosure. Cursor pagination and connection sorts ignore the opt-in, since a cursor contains the sort value itself.

### Types and output alignment

Built-in PostgreSQL types cover `:uuid`, `:text`, `:varchar`, `:citext`, `:int2`, `:int4`, `:int8`, `:float4`, `:float8`, `:numeric`, `:bool`, `:date`, `:timestamptz`, `:jsonb`, `:inet`, `[:array t]`, and `[:pg-enum name]`. `citext` and `inet` bind as typed `PGobject` instances so PostgreSQL applies their native operators (such as case-insensitive `citext` equality). Unknown types fail compilation. Register custom types through `:type-mappers`:

```clojure
(grafir.pg.core/adapter
  {:type-mappers {:macaddr {:sql "macaddr"          ; validated identifier
                            :encode (fn [v] ...)    ; Clojure -> JDBC parameter
                            :decode (fn [v] ...)    ; JDBC value -> Clojure
                            :to-string (fn [v] ...) ; optional String/ID rendering
                            :graphql :String}}})
```

JDBC rows decode into typed JVM values (`UUID`, `Instant`, `LocalDate`, `BigDecimal`, Clojure maps for `jsonb`, keywords for enums) used by parent keys, cursors, and authorization. At leaf read time, values bound to built-in `String` or `ID` render as text (`int8` as decimal, `timestamptz` and `date` as ISO-8601, `jsonb` as JSON), whereas custom scalars like `DateTime` or `JSON` keep their typed values. Map `int8` to `String`, `ID`, or a custom 64-bit scalar, because values beyond 32 bits fail GraphQL `Int`.

`read-field-value` also handles maps returned by Clojure resolvers such as `INSERT ... RETURNING *`: a field looks up its alias first, then its `:pg/column` (including table-qualified keys like `:posts/view_count`), and decodes raw driver values through `:pg/type`. Return unqualified column keys (`next.jdbc.result-set/as-unqualified-maps`) when a mutation's selection traverses child relations so child steps can read parent keys from the record.

### Transactions, timeouts, and errors

- **Consistent reads**: Setting `:pg/consistent-read? true` (on the adapter or per request via `:adapter-ctx`, which wins) wraps any read operation with two or more `:pg` steps in a single `REPEATABLE READ READ ONLY` transaction via `OperationAdapter`, unless the request supplies `:pg/tx`. `grafir.pg.core/with-consistent-read` opens this snapshot on demand.
- **Mutation handoff**: A Clojure mutation resolver can pass its open transaction to post-mutation selection sets through `:grafir/ctx-updates {:pg/tx tx}`.
- **Statement timeouts**: Each step enforces the remaining `:timeout-ms` budget via both JDBC timeouts and PostgreSQL `SET LOCAL statement_timeout`. Inside grafir's snapshot transaction, `SET LOCAL` runs once; inside a caller's transaction, grafir saves and restores the prior transaction-local value around each statement; against a plain datasource, each statement runs in a short transaction so pooled connections stay clean.
- **SQL safety and error masking**: The adapter validates all SQL identifiers against strict rules. `SQLException` becomes `ex-info` `"Database query failed"` with `{:grafir/error :db-error :grafir/error-kind :database :sql-state ...}` and the original cause attached, letting `:on-error` inspect the failure while clients receive only `"Internal server error"`.
