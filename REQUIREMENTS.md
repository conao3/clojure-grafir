# grafir Requirements

This document defines the ideal functional and quality requirements of grafir from the user's perspective, grouped by package. Each requirement carries an unordered 5-character lowercase alphanumeric ID (`REQ-xxxxx`). Internal data structures and verification tooling are delegated to the codebase and `docs/architecture.md`.

## `grafir`

Core JVM Clojure GraphQL engine, distributed under Apache-2.0 with no database driver dependencies.

### GraphQL Specification

- **REQ-n6kf2 Query and mutation parsing and validation**: Parse and validate GraphQL September 2026 executable documents and SDL for Queries and Mutations, reporting accurate line and column locations on syntax errors, enforcing all standard validation rules including fragment spread and input object cycle rejection, and explicitly rejecting unsupported operations (Subscriptions, `@defer`, `@stream`).
- **REQ-43n1h Type system, input coercion, and custom scalars**: Support built-in scalars (`Int`, `Float`, `String`, `Boolean`, `ID`), enums, input objects (including `@oneOf`), interfaces, unions, lists, Non-Null types, standard directives (`@include`, `@skip`, `@deprecated`, `@oneOf`, `@specifiedBy`), strict variable and literal coercion, and bidirectional custom scalar contracts (literal parsing, variable parsing, output serialization).
- **REQ-9qjgr Introspection and production controls**: Serve GraphQL introspection queries (`__schema`, `__type`, `__typename`) reflecting the compiled schema while excluding unexposed internal fields and honoring visibility rules, and allow disabling or authorizing introspection in production.
- **REQ-hqq2z Non-Null bubbling, error paths, and exception masking**: Never place `null` in a Non-Null response slot; propagate `null` upward to the nearest nullable ancestor (or root null data), record exactly one error with the exact GraphQL path for each erroring denial or Non-Null failure, and mask unexpected internal exceptions while preserving explicit domain errors with `extensions`.

### Schema Authoring and Extension

- **REQ-0yr3c Native Clojure EDN schema definition**: Define and validate GraphQL schemas directly in Clojure EDN with Clojure resolvers and batch loaders without requiring SDL or Malli.
- **REQ-g7p4x Generic output types and business errors**: Expand reusable result, edge, connection and page types into standard GraphQL types with deterministic names and collision checks. Return declared business errors as selected data, mask undeclared errors and let a root mutation request transactional rollback while preserving a successfully resolved business result.
- **REQ-1yz5b Malli schema overlay**: Reuse existing Malli map domain schemas with flexible field exposure controls: an explicit `:expose` allowlist (implicitly including Malli keys configured in `:fields`), an `:exclude` denylist, Malli field metadata `{:grafir/exclude true}`, or omitting both `:expose` and `:exclude` to expose all non-excluded fields. Reject conflicting or unknown exposure directives at compile time, map standard Malli types deterministically, support user-registered custom type mappers for domain types and predicates, and reject unmapped or unmappable exposed constructs at compile time without silently downgrading to an untyped JSON scalar.
- **REQ-zx3qk GraphQL SDL input and export**: Parse standard GraphQL SDL text (including schema extensions) and bind Clojure resolvers, batch loaders, authorization policies, and adapter metadata, rejecting unbound root fields at compile time unless explicitly default-resolved. Print any compiled schema back to standard GraphQL SDL for client tooling.
- **REQ-eg5gq Data-source adapter extension contract**: Expose a public extension contract so external adapters attach schema metadata, plan steps, offline plan inspection details, and execution handlers without coupling `grafir` core to database drivers.

### Plan Inspection and Trusted Documents

- **REQ-70yjk Pure deterministic pre-execution plan inspection**: Compile a GraphQL operation, variables, and execution context into an immutable, deterministic EDN execution plan containing steps, authorization predicates, adapter query metadata, and a static cost upper bound without performing any I/O, suitable for unit tests and pull-request snapshot diffs.
- **REQ-61p79 Trusted documents allowlist and plan caching**: Support a server-registered allowlist of approved GraphQL documents so production endpoints accept only registered document IDs or hashes and execute cached pre-compiled plans without parsing ad-hoc queries.

### Authorization and Protection

- **REQ-pv2t4 Declarative fail-closed authorization**: Express composable authorization predicates on fields and mutations. Reject protected fields or mutations lacking an explicit authorization rule at schema compile time, and reject statically unauthorized operations at plan time before emitting or running data-fetch steps.
- **REQ-fc50u Non-interference, silent masking, and internal field pruning**: Separate silent masking (returning `null` with no error) from erroring denial (recording a path error and triggering Non-Null bubbling), guarantee that changing the raw value of any denied or masked field never alters shaped output or errors, and strip internally fetched helper fields so they never appear in response data.
- **REQ-5twvx Static cost upper bound and bounded engine traversal**: Require declared or default maximum list limits, compute a sound static cost upper bound so actual visited and shaped nodes never exceed the bound when list sizes respect their limits, and guarantee that engine traversal and shaping terminate within a bounded step count.
- **REQ-v5zga Pre-plan DoS limits**: Enforce configurable limits on document size, lexical token count, selection depth, alias count, and validation error count, aborting over-budget planning early before execution.

### Execution, Observability, and HTTP

- **REQ-hho2d Automatic per-level batching and serial root mutations**: Execute root Mutation fields serially in document order per GraphQL semantics. Execute sibling read selections level by level, grouping parent keys into a single deduplicated batch loader call per distinct `(type, field, normalized-args)` step, and support mixing standard resolvers, batch loaders, and adapter steps within one plan.
- **REQ-l2mh0 Request timeouts, cancellation, and step observability**: Support per-request deadlines and cancellation propagation, plus zero-dependency hooks exposing parse, plan, static cost, batch size, and per-step timing telemetry.
- **REQ-r8w5k Execution analysis**: Correlate the authorized plan with measured work for one execution. Report resolver calls, batch sizes, adapter-reported statements and durations. Support optional OpenTelemetry events without exporting request values.
- **REQ-1u2oc GraphQL over HTTP transport**: Provide a Ring-compatible HTTP handler supporting `application/graphql-response+json` and `application/json`, `operationName` resolution, rejecting Mutations on HTTP `GET`, enforcing `Content-Type` and body-size limits on `POST`, enforcing static cost limits, and exposing the computed execution plan and static cost to Ring middleware before execution. Let applications serve Apollo Server clients unchanged through configuration alone: Apollo's request validation, CSRF prevention, automatic persisted query registration, content negotiation with HTTP 406, HTTP status policy (including error-declared statuses), error field locations, error formatting, response headers, and JSON encoding.
- **REQ-rl81p Zero runtime verification overhead and documented TCB**: Ship JVM Clojure artifacts requiring no external verification toolchains at runtime, and explicitly document the Trusted Computing Base and verification boundaries.

## `grafir-pg`

PostgreSQL read-query adapter for `grafir`, distributed separately under Apache-2.0. Write mutations run in standard Clojure transactions and hand their connection to `grafir-pg` for post-mutation selection sets.

- **REQ-9bu5h Per-level batch SQL and response shaping**: Compile relational traversals into parameterized per-level batch SQL over JDBC with identifier injection protection, bounding SQL query count by distinct relation selection steps rather than row count, exposing generated SQL during offline plan inspection without a live database connection, and decoding typed database rows through `grafir`'s response shaper with no raw JSON passthrough.
- **REQ-dbw5s Per-parent Top-N, filtering, sorting, pagination, and many-to-many traversal**: Enforce per-parent list limits with deterministic ordering inside batch SQL rather than global `LIMIT`, support explicit schema-declared argument predicates (rejecting unmapped arguments at compile time), filter, sort, and cursor (including connections) or offset pagination arguments, and support many-to-many join-table traversals and mixed SQL plus Clojure resolver plans.
- **REQ-q3xy1 SQL row-level and silent column-masking authorization**: Compile row-level rules into SQL `WHERE` predicates and nullable silent column masks into SQL `CASE WHEN ... ELSE NULL END` without emitting an error. Reject column masking on Non-Null fields and non-SQL predicates in SQL authorization rules at compile time, and reject queries referencing masked columns in filter, sort, cursor, or argument predicates at plan time unless statically authorized for the request context, preventing value inference.
- **REQ-uoj0m Transactions, snapshot consistency, and mutation connection handoff**: Execute multi-level read batches within a single consistent read transaction snapshot when configured, accept an existing JDBC transaction connection opened by a Clojure mutation resolver so post-mutation selection sets observe uncommitted changes atomically, and propagate statement timeouts.
- **REQ-hej5p PostgreSQL type mapping and error safety**: Map PostgreSQL types (`uuid`, `timestamptz`, `date`, `citext`, `numeric`, `jsonb`, `inet`, integer and float widths, arrays, PostgreSQL enums, and user-registered custom type mappers) deterministically with compile-time rejection of unmapped types, and mask low-level database exception details from GraphQL responses while preserving causes for server-side error hooks.
