# PostgreSQL batch read optimization

## Cursor projection and connection assembly

A batched connection normally needs the active sort value and primary key to
encode each cursor. When both components refer to the primary-key column and
use the same PostgreSQL type mapping, the adapter projects one cursor helper.
The executor uses its decoded value for both components of the cursor. Sorts
over a different column or with a different type mapping retain both helpers.
The cursor helpers are separate from the node's selected fields, so a selected
field still uses its own projection and any SQL column mask.

The adapter binds distinct typed lookup keys in first-occurrence order. It
decodes each returned row as it groups the batch and assembles each connection
once per typed key with rows. Exact input keys that resolve to the same typed
key receive the same connection. Repeated parents still appear at their
original response positions, with the same child rows in the same order.
Null keys are omitted from the lookup. Invalid non-null keys and unmatched
keys receive empty connections for this step.

## Inspecting the SQL

Inspect a child connection's `:pg/batch-select` step in the offline plan. For
a primary-key sort with one type mapping, the SQL in `:pg/sql` contains
`AS "_grafir_cursor_v"`, and `:pg/connection` contains
`:shared-cursor-column? true`. With a different sort column or type mapping,
the SQL also contains `AS "_grafir_cursor_pk"`. The public standalone
`pg/compile-child-batch-select` function retains both aliases.

The parameter vector still places the parent-key array first, followed by
projection and predicate parameters and the per-parent limit and optional
offset. Each lateral subquery applies the relation predicate, row
authorization, filters, and cursor predicate before the ordered page is
limited. Connections still fetch one extra row per parent to compute
`hasNextPage`. For a fixed SQL snapshot and request, the two cursor
projections are equivalent when decoding is deterministic for the shared
type. Grouping appends rows in JDBC result order, and the core executor
retains the original response paths when it looks up each parent's result.

The PostgreSQL integration test executes the same batch with one and two
cursor helpers and compares the complete connection maps. It covers typed
parent aliases, repeated and missing keys, row authorization, silent masking,
a per-parent limit, and cursor continuation. Unit tests check the projected
aliases and count cursor encodings when multiple input keys resolve to the
same typed key.
