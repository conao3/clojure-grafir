import Leanassay
import Grafir.Batching

open Plausible Grafir.Batching

-- The missing-reply and group-error laws are proved in `Grafir.Batching`. The generated mutants
-- exercise the keyed and positional replies and the distribution of successful results.
set_option assay.failOnHole true in
#assay Grafir.Batching.normalize Grafir.Batching.resolveBatch using
  normalize_keyed normalize_positional normalize_wrong_length
  resolve_stable_order_and_duplicates resolve_keyed_missing resolve_wrong_length

-- The executable instance generated for the JVM test suite. `resolveReply_eq` ties it to
-- `resolveBatch` for every loader and is proved in `Grafir.Batching`.
set_option assay.failOnHole true in
#assay Grafir.Batching.requestKeys Grafir.Batching.resolveReply using
  requestKeys_first_seen resolveReply_positional resolveReply_keyed
  resolveReply_wrong_length resolveReply_group_error
