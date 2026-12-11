# Grafir Project Charter

Grafir is an open-source GraphQL engine for JVM Clojure. It compiles GraphQL operations into inspectable EDN execution plans before performing any I/O and enforces authorization, batching, and response shaping predictably.

## Purpose

Make GraphQL authorization, query planning, and N+1 prevention inspectable as plain Clojure data before a query touches a database.

- Developers inspect an operation's authorization predicates, execution steps, parameterized queries, and static cost bound as plain EDN in millisecond unit tests and pull-request diffs.
- Teams adopt Grafir incrementally from existing Clojure schema definitions or standard GraphQL SDL without rewriting working business logic.
- Core security, bounded traversal, cost-bound, and response-shaping guarantees are rigorously verified while runtime users depend only on standard JVM Clojure libraries.

## Principles

Regardless of how the implementation evolves, preserve these four invariants.

### Inspectable Execution Before I/O

- Every GraphQL operation compiles into an immutable, deterministic EDN execution plan before any resolver, database query, or network call runs.
- Plan inspection requires no live database or external service and exposes authorization decisions, execution steps, and the static cost upper bound.

### Fail-Closed Authorization and Non-Interference

- Unexposed domain fields, protected fields or mutations without explicit authorization rules, silent masks on Non-Null fields, and filter or sort arguments over fields that may be masked for the caller are rejected before data fetches run.
- Denied or masked field values never affect the shaped GraphQL response, internally fetched helper fields never appear in response data, and Non-Null bubbling records exact GraphQL error paths.

### Predictable Batching and Shaper Integrity

- Per-level batching and database batch queries keep query counts independent of row count, bounded by the number of distinct relation selection steps.
- Database results always pass through the response shaper rather than bypassing it with raw JSON passthrough.

### Honest Verification Boundaries and Focused Scope

- Runtime users never need external verification toolchains installed, the core engine stays free of database driver dependencies, and the Trusted Computing Base is explicitly documented.
- Scope stays focused on JVM Clojure queries and mutations: incremental delivery (`@defer`, `@stream`), Subscriptions, Federation, non-PostgreSQL database adapters, and automatic database-to-GraphQL schema generation stay outside the engine.

## Document and Implementation Roles

- This Charter defines the immutable purpose and invariants, and [REQUIREMENTS.md](REQUIREMENTS.md) defines the ideal functional and quality requirements from the user's perspective. Both describe only the ideal state and contain no work plans, phases, milestones, or implementation status.
- Package coordinates, module layout, internal data structures, EDN key names, and the choice between formal proofs and automated tests are left to the implementation (`docs/architecture.md` and code). As long as this Charter and [REQUIREMENTS.md](REQUIREMENTS.md) are satisfied, the implementation may be freely refactored or simplified.
