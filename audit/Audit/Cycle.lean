import Leanassay
import Grafir.Cycle

open Plausible

-- The ranking and reachability proofs are in Grafir.Cycle. Use decidable laws that
-- distinguish generated mutants here.
#assay Grafir.Cycle.hasCycle Grafir.Cycle.acyclicBound Grafir.Cycle.step Grafir.Cycle.reach using
  Grafir.Cycle.size_reach Grafir.Cycle.mem_reach_zero Grafir.Cycle.mem_step
  Grafir.Cycle.mem_reach_succ Grafir.Cycle.hasCycle_false_of_isRanking Grafir.Cycle.closed_mem_reach
  Grafir.Cycle.hasCycle_complete Grafir.Cycle.hasCycle_empty Grafir.Cycle.hasCycle_self_loop
  Grafir.Cycle.hasCycle_edge_back Grafir.Cycle.hasCycle_no_edges Grafir.Cycle.mem_reach_of_isWalk
  Grafir.Cycle.acyclic_bound Grafir.Cycle.acyclicBound_eq
