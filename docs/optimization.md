# Read batching and response equivalence

At each breadth-first level, grafir reuses prepared field definitions for matching selection objects and concrete types, then evaluates per-record authorization before scheduling reads. The executor groups allowed field occurrences by step ID, concrete type, declared parent type, field name, normalized arguments, and meta-field marker. Each group returns outcomes keyed by instance ID, and the executor rebuilds raw nodes in the original selection and instance order so each occurrence keeps its own response path ([executor source](../modules/grafir/src/grafir/exec/read.clj)).

## Clojure batch loaders

For a `:batch-resolve` group, grafir passes the request context, normalized arguments, and a vector of distinct parent values in first-seen order. The parent value itself serves as the lookup key:

- A **map** reply resolves each parent value by key lookup (absent keys and `nil` values both yield `nil`).
- A **`nil`** reply yields `nil` for all occurrences in the group.
- A **sequential** reply must contain one entry per distinct parent in the same order.

grafir maps each outcome back to all original positions and checks list limits against each occurrence's path. For parents `[A B A C B]`, the loader receives `[A B C]`, and a positional reply `[x nil z]` produces `[x nil x z nil]` at the original positions ([executor source](../modules/grafir/src/grafir/exec/read.clj)).

In Lean 4, `Grafir.Batching.resolveBatch_eq` proves that the ordered list of batch outcomes equals resolving each occurrence one by one under a pure reference function for one fixed group and request context. Applying this theorem to grafir assumes lawful key equality matching the executor's deduplication and lookup, and at most one binding per key in keyed replies.

- **The `Agrees` loader contract** requires the loader to return the reference outcome for each requested key. For keyed replies, an omitted key and a `nil` entry both count as a successful missing value; for positional replies, entries must align with the deduplicated keys in first-seen order without reordering list values.
- **Group-wide failures** match one-by-one resolution only when each requested key would produce the same failure before path attachment. In Clojure, a loader exception or wrong-length reply fails the entire group and invokes the exception hook once; value-specific failures such as `LIST_LIMIT_EXCEEDED` run per occurrence after lookup ([Lean model](../lean/Grafir/Batching.lean), [executor source](../modules/grafir/src/grafir/exec/read.clj)).

Response equivalence requires the parent keys and fixed request inputs to determine the outcome. A drifting database snapshot, cross-key dependencies, or mixed per-key failures thrown as one group exception violate that contract. Call counts, hook frequency, elapsed time, deadlines, and side effects sit outside the equivalence proof. The mutation audit exercises reply normalization, wrong-length positional replies, and group-wide failure propagation ([mutation audit](../audit/Audit/Batching.lean)).

## Adapter reads

For adapter steps, the executor hands the group's parent rows to the adapter and looks up each occurrence by its parent key. The PostgreSQL adapter drops `nil` keys, canonicalizes types, deduplicates valid SQL keys, runs one lateral batch query when keys remain, and groups decoded rows by parent key. Non-nil keys with no matching rows receive `nil` for to-one relations, `[]` for to-many relations, or an empty connection ([core executor](../modules/grafir/src/grafir/exec/read.clj), [PostgreSQL executor](../modules/grafir-pg/src/grafir/pg/exec.clj), [SQL compiler](../modules/grafir-pg/src/grafir/pg/sql.clj)).

The fan-out argument carries over when extracted keys and returned values satisfy the same correspondence with single-parent reads, including cardinality-specific empty values. SQL semantics, type canonicalization, deterministic ordering, and snapshot isolation remain obligations of the adapter and database outside the Lean model ([TCB and proof assumptions](architecture.md#trusted-computing-base-tcb-and-proof-assumptions)).

## Shaping and trust boundary

`shape_resolveBatch_eq` passes both ordered outcome lists into the same deterministic assembler, then compares `Grafir.Shaper.shape` outputs and the separate field-error channel. Both sides match across shaped data, error lists, and Non-Null bubbling, inheriting `shape_internal_pruned`, `shape_non_interference`, and `shape_bubbling` ([batching proof](../lean/Grafir/Batching.lean), [shaper proofs](../lean/Grafir/Shaper.lean)).

`leanfran` compiles `Grafir.Batching.normalize`, `requestKeys`, and `resolveReply` into a test-only namespace, and a `test.check` property runs them next to the `grafir.exec` batch path on random parents and keyed, positional, `nil`, and wrong-length replies ([correspondence test](../modules/grafir/test/grafir/batching_model_test.clj)). `resolveReply_eq` ties the generated entry point to `resolveBatch`. Runtime execution uses the Clojure implementation. Grouping, key equality, reply normalization, path attachment, list-limit enforcement, error masking, and shaper input assembly live in the Clojure trusted computing base. The theorem covers one authorized read group with a shared assembler; serial root mutations, request scheduling, adapter SQL, and HTTP batching have their own semantics ([TCB and proof assumptions](architecture.md#trusted-computing-base-tcb-and-proof-assumptions)).
