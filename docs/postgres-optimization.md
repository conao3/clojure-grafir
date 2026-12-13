# PostgreSQL batch read optimization

## Cursor projection and connection assembly

A batched connection needs two values to encode each edge cursor: the active sort value and the primary key. When both components reference the primary-key column under the same PostgreSQL type mapping, the adapter projects one cursor helper column and the executor reuses its decoded value for both components. Sorting by another column or using a different type mapping keeps both helper columns. Cursor helpers stay separate from the node's selected fields, so selected fields keep their own projections and SQL column masks.

The adapter binds distinct typed lookup keys in first-occurrence order. As JDBC returns rows, it decodes each row, groups the batch, and builds each connection once per typed key with matching rows. Distinct input keys that normalize to the same typed key share that assembled connection. Repeated parents still appear at their original response positions with identical child rows in the same order. The adapter omits `nil` keys from the SQL lookup and returns empty connections for invalid non-null or unmatched keys.

## Inspecting the SQL

Check a child connection's `:pg/batch-select` step inside an offline `explain` plan. For a primary-key sort with one type mapping, `:pg/sql` includes `AS "_grafir_cursor_v"`, and `:pg/connection` carries `:shared-cursor-column? true`. Sorting by another column or type mapping adds `AS "_grafir_cursor_pk"`. The standalone helper `pg/compile-child-batch-select` keeps both aliases.

The parameter vector places the parent-key array first, followed by projection parameters, predicate parameters, the per-parent limit, and any optional offset. Each `LATERAL` subquery applies the relation predicate, row authorization, filters, and cursor predicate before enforcing the ordered page limit. Connections still fetch one extra row per parent to compute `hasNextPage`. For a fixed SQL snapshot and request, single-helper and dual-helper projections match whenever decoding is deterministic for the shared type. Grouping preserves JDBC result order, and the core executor restores original response paths when mapping each parent to its connection.

The PostgreSQL integration suite runs the same batch with one and two cursor helpers and checks full equality on the resulting connection maps across typed parent aliases, repeated and missing keys, row authorization, silent masking, per-parent limits, and cursor continuation. Unit tests check projected SQL aliases and verify cursor encoding counts when multiple input keys normalize to one typed key.
