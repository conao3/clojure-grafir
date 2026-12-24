# Changelog

This file lists user-visible changes to `io.github.conao3/grafir` and `io.github.conao3/grafir-pg`, which share one version. Entries marked **Breaking** can require a change in your schema, client, or tests.

## Unreleased

### Authorization

- **Breaking:** authorization rules evaluate in three values. A comparison without the value it needs is missing, and `:not` keeps it missing, so `[:not [:= :tenant_id :ctx/tenant]]` denies a request without a tenant.
- **Breaking:** `[:= :a :b]` between two record fields denies when either is `nil`. Use `[:is-null f]` for NULL checks.
- **Breaking:** schema compilation rejects a literal right operand of `:in` that is empty or not a set or vector.
- **Breaking:** a blank principal counts as absent.
- Fields selected through an interface or union apply the `:auth`, `:requires`, resolver, and adapter of each concrete type.
- `grafir.auth/eval-record-outcome` returns `:allow`, `:deny`, or `:missing`.

### Planning and execution

- **Breaking:** a schema with a root mutation field without a resolver fails to compile with `:unbound-root-field`.
- **Breaking:** `execute` plans a precompiled plan again when `:variables` or `:operation-name` differ from the planned ones, and honors the caller's `:limits`, `:max-cost`, and `:budget`. A plan without a source fails with `PLAN_INPUT_MISMATCH`.
- **Breaking:** trusted document IDs resolve by their namespaced string form (`:board/top` is `"board/top"`), and duplicate IDs fail with `:duplicate-trusted-document-id`.
- `trusted-store` accepts `{:limits {...}}` as its third argument.
- `:limits` accepts `:max-parse-depth` (default 128).
- Resolvers, batch loaders, and `:wrap-mutation` receive the request deadline as `:grafir/deadline-ns` in `ctx`.
- A `:wrap-mutation` retry starts without the errors of the previous attempt.
- `Int` and `ID` variables accept a number with an empty fractional part, such as `1.0`, as GraphQL September 2026 specifies.
- `includeDeprecated` introspection arguments have type `Boolean!`.

### HTTP

- **Breaking:** building a handler with an invalid `:apq` option fails with `:invalid-option`.
- **Breaking:** `:apq` does not store a query above `:max-entry-bytes` (default 65536).
- The `:apollo` dialect accepts a body that upstream middleware already decoded.

### PostgreSQL

- **Breaking:** a field `:pg/row-authz` narrows the rule of its target type instead of replacing it.
- **Breaking:** filters, sorts, and `:pg/args` over any column whose `:auth` rule does not allow the request fail during planning. Set `:pg/allow-filter-when-unauthorized? true` on an `:on-deny :error` field to allow them.
- **Breaking:** a `null` value in a `:=` filter matches zero rows, and `:!=` compiles to `IS DISTINCT FROM`. Use `:is-null` to select NULL rows.

### API and documentation

- `grafir.core`, `grafir.auth`, `grafir.adapter`, `grafir.http`, and `grafir.pg.core` are the stable API. All other namespaces are internal.
- **Breaking:** helpers of the internal `grafir.exec` and `grafir.pg.sql` namespaces moved to `grafir.error`, `grafir.deadline`, `grafir.exec.*`, and `grafir.pg.sql.*`.
- New guides cover [HTTP](docs/http.md), [PostgreSQL](docs/postgres.md), and [errors](docs/errors.md).

## 0.3.1

- Review a trusted store against a candidate schema with `review-operations`.
- Enforce `:budget` limits on response nodes, depth, and step calls, and check them with `budget-report`.
- Add source locations to execution errors with `:error-locations? true`.
- Reduce shaping and connection decoding work.

## 0.3.0

- Compare plans with `plan-report` and `plan-diff`.
- Measure one execution with `analyze`, with an optional OpenTelemetry bridge.
- Declare connections, pages, and typed business errors through schema generics.

Earlier releases are described in the [GitHub releases](https://github.com/conao3/clojure-grafir/releases).
