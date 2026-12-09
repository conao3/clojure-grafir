/-!
# Directed graph cycle detection

A graph is an adjacency array `adj : Array (Array Nat)`: node `u < adj.size` has an edge to every
`v < adj.size` listed in `adj[u]`. Indices at or above `adj.size` are dangling and carry no edges.

`reach adj k` is the set of nodes that start a walk of `k` edges. The sets shrink as `k` grows, and
`hasCycle adj` reports whether a node still starts a walk of `adj.size` edges. The theorems show
that this decides exactly whether the graph lacks a topological ranking bounded by `adj.size`
(`hasCycle_sound`, `hasCycle_exact`), that every closed walk is detected (`hasCycle_complete`), and
that in an accepted graph every walk visits at most `acyclicBound adj` nodes (`acyclic_bound`).
-/

namespace Grafir.Cycle

/-- One refinement round: keep the nodes with an edge into `s`. -/
def step (adj : Array (Array Nat)) (s : Array Bool) : Array Bool :=
  Array.ofFn fun (v : Fin adj.size) => adj[v].any fun w => s.getD w false

/-- `reach adj k`: the nodes that start a walk of `k` edges. -/
def reach (adj : Array (Array Nat)) : Nat → Array Bool
  | 0 => Array.replicate adj.size true
  | k + 1 => step adj (reach adj k)

/-- Whether the graph has a cycle reachable as an arbitrarily long walk. -/
def hasCycle (adj : Array (Array Nat)) : Bool :=
  (reach adj adj.size).contains true

/-- Upper bound on the number of nodes of every walk in an acyclic graph, and on the number of
refinement rounds. -/
def acyclicBound (adj : Array (Array Nat)) : Nat :=
  adj.size

/-- An edge between two in-range nodes. -/
def Edge (adj : Array (Array Nat)) (u v : Nat) : Prop :=
  u < adj.size ∧ v < adj.size ∧ v ∈ adj.getD u #[]

/-- Whether `p` is a walk: every node is in range and consecutive nodes are joined by an edge. -/
def isWalk (adj : Array (Array Nat)) : List Nat → Bool
  | [] => true
  | [v] => decide (v < adj.size)
  | u :: v :: rest => decide (u < adj.size) && decide (v < adj.size) &&
      (adj.getD u #[]).contains v && isWalk adj (v :: rest)

/-- Whether `p` is a closed walk: a nonempty walk that ends with an edge back to its first node. -/
def isClosedWalk (adj : Array (Array Nat)) (p : List Nat) : Bool :=
  match p with
  | [] => false
  | v :: _ => isWalk adj (p ++ [v])

/-- A topological ranking with ranks below `adj.size`: every edge strictly decreases the rank. -/
def TopoRanked (adj : Array (Array Nat)) : Prop :=
  ∃ rank : Nat → Nat, (∀ v, v < adj.size → rank v < adj.size) ∧
    ∀ u v, Edge adj u v → rank v < rank u

/-- Whether `rank` is a topological ranking of `adj` with ranks below `adj.size`. -/
def isRanking (adj : Array (Array Nat)) (rank : Array Nat) : Bool :=
  (List.range adj.size).all fun u =>
    decide (rank.getD u 0 < adj.size) &&
      (adj.getD u #[]).all fun v => !decide (v < adj.size) || decide (rank.getD v 0 < rank.getD u 0)

/-! ## Membership in the refinement sets -/

/-- Node `v` belongs to the set `s`. -/
def Mem (s : Array Bool) (v : Nat) : Prop := s.getD v false = true

instance (s : Array Bool) (v : Nat) : Decidable (Mem s v) := by
  unfold Mem; infer_instance

theorem size_reach (adj : Array (Array Nat)) (k : Nat) : (reach adj k).size = adj.size := by
  cases k <;> simp [reach, step]

theorem Mem.lt {s : Array Bool} {v : Nat} (h : Mem s v) : v < s.size := by
  unfold Mem at h
  simp only [Array.getD_eq_getD_getElem?] at h
  by_cases hv : v < s.size
  · exact hv
  · simp [Array.getElem?_eq_none (Nat.le_of_not_lt hv)] at h

theorem mem_reach_lt {adj : Array (Array Nat)} {k v : Nat} (h : Mem (reach adj k) v) :
    v < adj.size := by
  have := h.lt
  rwa [size_reach] at this

theorem mem_reach_zero (adj : Array (Array Nat)) (v : Nat) :
    Mem (reach adj 0) v ↔ v < adj.size := by
  simp only [Mem, reach, Array.getD_eq_getD_getElem?]
  by_cases hv : v < adj.size <;> simp [hv]

theorem getD_adj (adj : Array (Array Nat)) {v : Nat} (hv : v < adj.size) :
    adj.getD v #[] = adj[v] := by
  simp [Array.getD_eq_getD_getElem?, hv]

theorem mem_step (adj : Array (Array Nat)) (s : Array Bool) (v : Nat) :
    Mem (step adj s) v ↔ v < adj.size ∧ ∃ w, w ∈ adj.getD v #[] ∧ Mem s w := by
  by_cases hv : v < adj.size
  · rw [getD_adj adj hv]
    simp only [Mem, step, Array.getD_eq_getD_getElem?, Array.getElem?_ofFn, hv, dite_true,
      Option.getD_some, Array.any_eq_true, true_and]
    constructor
    · rintro ⟨i, hi, h⟩
      exact ⟨_, Array.getElem_mem hi, h⟩
    · rintro ⟨w, hw, h⟩
      obtain ⟨i, hi, rfl⟩ := Array.mem_iff_getElem.1 hw
      exact ⟨i, hi, h⟩
  · simp [Mem, step, Array.getD_eq_getD_getElem?, hv]

theorem mem_reach_succ (adj : Array (Array Nat)) (k v : Nat) :
    Mem (reach adj (k + 1)) v ↔ v < adj.size ∧ ∃ w, w ∈ adj.getD v #[] ∧ Mem (reach adj k) w :=
  mem_step adj (reach adj k) v

/-- The refinement sets shrink. -/
theorem reach_antitone (adj : Array (Array Nat)) (k : Nat) :
    ∀ v, Mem (reach adj (k + 1)) v → Mem (reach adj k) v := by
  induction k with
  | zero =>
    intro v h
    exact (mem_reach_zero adj v).2 (mem_reach_lt h)
  | succ k ih =>
    intro v h
    obtain ⟨hv, w, hw, hm⟩ := (mem_reach_succ adj (k + 1) v).1 h
    exact (mem_reach_succ adj k v).2 ⟨hv, w, hw, ih w hm⟩

theorem reach_antitone_le (adj : Array (Array Nat)) {j k : Nat} (hjk : j ≤ k) (v : Nat)
    (h : Mem (reach adj k) v) : Mem (reach adj j) v := by
  induction hjk with
  | refl => exact h
  | step _ ih => exact ih (reach_antitone adj _ v h)

theorem hasCycle_eq_true_iff (adj : Array (Array Nat)) :
    hasCycle adj = true ↔ ∃ v, Mem (reach adj adj.size) v := by
  simp only [hasCycle, Array.contains_iff_mem, Array.mem_iff_getElem, Mem,
    Array.getD_eq_getD_getElem?]
  constructor
  · rintro ⟨i, hi, h⟩
    exact ⟨i, by simp [Array.getElem?_eq_getElem hi, h]⟩
  · rintro ⟨v, h⟩
    by_cases hv : v < (reach adj adj.size).size
    · refine ⟨v, hv, ?_⟩
      simpa [Array.getElem?_eq_getElem hv] using h
    · simp [Array.getElem?_eq_none (Nat.le_of_not_lt hv)] at h

/-! ## Soundness: a reported cycle rules out every bounded ranking -/

theorem rank_ge_of_mem (adj : Array (Array Nat)) (rank : Nat → Nat)
    (hr : ∀ u v, Edge adj u v → rank v < rank u) (k : Nat) :
    ∀ v, Mem (reach adj k) v → k ≤ rank v := by
  induction k with
  | zero => intros; exact Nat.zero_le _
  | succ k ih =>
    intro v h
    obtain ⟨hv, w, hw, hm⟩ := (mem_reach_succ adj k v).1 h
    have := ih w hm
    have := hr v w ⟨hv, mem_reach_lt hm, hw⟩
    omega

/-- Soundness: a graph with a bounded topological ranking is accepted. -/
theorem hasCycle_sound (adj : Array (Array Nat)) (h : TopoRanked adj) : hasCycle adj = false := by
  obtain ⟨rank, hb, hr⟩ := h
  cases hc : hasCycle adj with
  | false => rfl
  | true =>
    obtain ⟨v, hv⟩ := (hasCycle_eq_true_iff adj).1 hc
    have h1 := rank_ge_of_mem adj rank hr _ v hv
    have h2 := hb v (mem_reach_lt hv)
    omega

/-- An accepted graph has a bounded topological ranking: the round in which a node leaves the
refinement sets. -/
theorem ranked_of_reach (adj : Array (Array Nat)) (k : Nat) :
    ∃ rank : Nat → Nat, (∀ u, u < adj.size → ¬ Mem (reach adj k) u → rank u < k) ∧
      ∀ u v, Edge adj u v → ¬ Mem (reach adj k) u → ¬ Mem (reach adj k) v ∧ rank v < rank u := by
  induction k with
  | zero =>
    refine ⟨fun _ => 0, ?_, ?_⟩
    · intro u hu hm
      exact absurd ((mem_reach_zero adj u).2 hu) hm
    · intro u v he hm
      exact absurd ((mem_reach_zero adj u).2 he.1) hm
  | succ k ih =>
    obtain ⟨rank, hb, hr⟩ := ih
    refine ⟨fun u => if Mem (reach adj k) u then k else rank u, ?_, ?_⟩
    · intro u hu _
      by_cases hm : Mem (reach adj k) u
      · simp [hm]
      · have := hb u hu hm
        simp [hm]
        omega
    · intro u v he hm
      have hvk : ¬ Mem (reach adj k) v := by
        by_cases hu : Mem (reach adj k) u
        · intro hv
          exact hm ((mem_reach_succ adj k u).2 ⟨he.1, v, he.2.2, hv⟩)
        · exact (hr u v he hu).1
      refine ⟨fun hv => hvk (reach_antitone adj k v hv), ?_⟩
      by_cases hu : Mem (reach adj k) u
      · have := hb v he.2.1 hvk
        simp [hu, hvk]
        omega
      · simp [hu, hvk, (hr u v he hu).2]

/-- Exactness on the accepting side: every accepted graph has a bounded topological ranking. -/
theorem ranked_of_hasCycle_false (adj : Array (Array Nat)) (h : hasCycle adj = false) :
    TopoRanked adj := by
  obtain ⟨rank, hb, hr⟩ := ranked_of_reach adj adj.size
  have hn : ∀ v, ¬ Mem (reach adj adj.size) v := by
    intro v hv
    have := (hasCycle_eq_true_iff adj).2 ⟨v, hv⟩
    simp [h] at this
  exact ⟨rank, fun v hv => hb v hv (hn v), fun u v he => (hr u v he (hn u)).2⟩

/-- `hasCycle` decides exactly whether the graph has no bounded topological ranking. -/
theorem hasCycle_exact (adj : Array (Array Nat)) : hasCycle adj = true ↔ ¬ TopoRanked adj := by
  constructor
  · intro h hr
    simp [hasCycle_sound adj hr] at h
  · intro h
    cases hc : hasCycle adj with
    | true => rfl
    | false => exact absurd (ranked_of_hasCycle_false adj hc) h

/-- Executable soundness: a checked ranking certificate means the graph is accepted. -/
theorem hasCycle_false_of_isRanking (adj : Array (Array Nat)) (rank : Array Nat)
    (h : isRanking adj rank = true) : hasCycle adj = false := by
  apply hasCycle_sound
  refine ⟨fun v => rank.getD v 0, ?_, ?_⟩
  · intro v hv
    simp only [isRanking, List.all_eq_true, List.mem_range, Bool.and_eq_true,
      decide_eq_true_eq] at h
    exact (h v hv).1
  · intro u v ⟨hu, hv, he⟩
    simp only [isRanking, List.all_eq_true, List.mem_range, Bool.and_eq_true,
      decide_eq_true_eq, Array.all_eq_true', Bool.or_eq_true, Bool.not_eq_true',
      decide_eq_false_iff_not] at h
    rcases (h u hu).2 v he with h' | h'
    · exact absurd hv h'
    · exact h'

/-! ## Completeness: every closed walk is reported -/

theorem isWalk_cons_cons (adj : Array (Array Nat)) (u v : Nat) (rest : List Nat) :
    isWalk adj (u :: v :: rest) = true ↔
      Edge adj u v ∧ isWalk adj (v :: rest) = true := by
  simp only [isWalk, Bool.and_eq_true, decide_eq_true_eq, Array.contains_iff_mem, Edge]
  constructor
  · rintro ⟨⟨⟨hu, hv⟩, he⟩, hw⟩
    exact ⟨⟨hu, hv, he⟩, hw⟩
  · rintro ⟨⟨hu, hv, he⟩, hw⟩
    exact ⟨⟨⟨hu, hv⟩, he⟩, hw⟩

/-- Every node of a walk except the last has an edge to a node of the walk. -/
theorem isWalk_succ (adj : Array (Array Nat)) :
    ∀ q : List Nat, isWalk adj q = true → ∀ x ∈ q.dropLast, ∃ y ∈ q, Edge adj x y
  | [], _ => by simp
  | [_], _ => by simp
  | u :: v :: rest, h => by
    obtain ⟨he, hw⟩ := (isWalk_cons_cons adj u v rest).1 h
    intro x hx
    rw [List.dropLast_cons_cons] at hx  -- `dropLast (u :: v :: rest) = u :: dropLast (v :: rest)`
    rcases List.mem_cons.1 hx with rfl | hx
    · exact ⟨v, by simp, he⟩
    · obtain ⟨y, hy, hxy⟩ := isWalk_succ adj (v :: rest) hw x hx
      exact ⟨y, List.mem_cons_of_mem _ hy, hxy⟩

theorem closed_mem_reach (adj : Array (Array Nat)) (p : List Nat)
    (hp : ∀ x ∈ p, ∃ y ∈ p, Edge adj x y) (k : Nat) : ∀ x ∈ p, Mem (reach adj k) x := by
  induction k with
  | zero =>
    intro x hx
    obtain ⟨y, _, he⟩ := hp x hx
    exact (mem_reach_zero adj x).2 he.1
  | succ k ih =>
    intro x hx
    obtain ⟨y, hy, he⟩ := hp x hx
    exact (mem_reach_succ adj k x).2 ⟨he.1, y, he.2.2, ih y hy⟩

/-- Completeness: every closed walk (a cycle) is reported. -/
theorem hasCycle_complete (adj : Array (Array Nat)) (p : List Nat)
    (h : isClosedWalk adj p = true) : hasCycle adj = true := by
  match p, h with
  | v :: rest, h =>
    have hs := isWalk_succ adj _ h
    rw [List.dropLast_concat] at hs
    have hp : ∀ x ∈ v :: rest, ∃ y ∈ v :: rest, Edge adj x y := by
      intro x hx
      obtain ⟨y, hy, he⟩ := hs x hx
      refine ⟨y, ?_, he⟩
      rcases List.mem_append.1 hy with hy | hy
      · exact hy
      · simp at hy; simp [hy]
    exact (hasCycle_eq_true_iff adj).2 ⟨v, closed_mem_reach adj _ hp _ v (by simp)⟩

/-- A cyclic graph has no bounded topological ranking. -/
theorem not_ranked_of_closedWalk (adj : Array (Array Nat)) (p : List Nat)
    (h : isClosedWalk adj p = true) : ¬ TopoRanked adj :=
  (hasCycle_exact adj).1 (hasCycle_complete adj p h)

theorem hasCycle_empty : hasCycle #[] = false :=
  hasCycle_sound #[] ⟨fun _ => 0, fun _ h => absurd h (Nat.not_lt_zero _),
    fun _ _ he => absurd he.1 (Nat.not_lt_zero _)⟩

theorem hasCycle_self_loop (adj : Array (Array Nat)) (v : Nat) (hv : v < adj.size)
    (h : (adj.getD v #[]).contains v = true) : hasCycle adj = true :=
  have h' : v ∈ adj[v] := by simpa [getD_adj adj hv, Array.contains_iff_mem] using h
  hasCycle_complete adj [v] (by simp [isClosedWalk, isWalk, hv, h'])

theorem hasCycle_edge_back (adj : Array (Array Nat)) (u v : Nat) (hu : u < adj.size)
    (hv : v < adj.size) (huv : (adj.getD u #[]).contains v = true)
    (hvu : (adj.getD v #[]).contains u = true) : hasCycle adj = true :=
  have h1 : v ∈ adj[u] := by simpa [getD_adj adj hu, Array.contains_iff_mem] using huv
  have h2 : u ∈ adj[v] := by simpa [getD_adj adj hv, Array.contains_iff_mem] using hvu
  hasCycle_complete adj [u, v] (by simp [isClosedWalk, isWalk, hu, hv, h1, h2])

/-- A graph without in-range edges is accepted. -/
theorem hasCycle_no_edges (adj : Array (Array Nat))
    (h : adj.all (fun a => a.all fun v => !decide (v < adj.size)) = true) :
    hasCycle adj = false := by
  apply hasCycle_sound
  refine ⟨fun _ => 0, fun v hv => Nat.lt_of_le_of_lt (Nat.zero_le v) hv, ?_⟩
  intro u v ⟨hu, hv, he⟩
  simp only [Array.all_eq_true', Bool.not_eq_true', decide_eq_false_iff_not] at h
  have hu' : adj[u]? = some adj[u] := Array.getElem?_eq_getElem hu
  simp only [Array.getD_eq_getD_getElem?, hu', Option.getD_some] at he
  exact absurd hv (h adj[u] (Array.getElem_mem hu) v he)

/-! ## Walk length bound -/

theorem mem_reach_of_isWalk (adj : Array (Array Nat)) :
    ∀ (v : Nat) (rest : List Nat), isWalk adj (v :: rest) = true → Mem (reach adj rest.length) v
  | v, [], h => by
    simp only [isWalk, decide_eq_true_eq] at h
    exact (mem_reach_zero adj v).2 h
  | v, w :: rest, h => by
    obtain ⟨he, hw⟩ := (isWalk_cons_cons adj v w rest).1 h
    exact (mem_reach_succ adj _ v).2 ⟨he.1, w, he.2.2, mem_reach_of_isWalk adj w rest hw⟩

/-- In an accepted graph every walk has at most `acyclicBound adj` nodes. -/
theorem acyclic_bound (adj : Array (Array Nat)) (p : List Nat) (h : hasCycle adj = false)
    (hp : isWalk adj p = true) : p.length ≤ acyclicBound adj := by
  match p, hp with
  | [], _ => exact Nat.zero_le _
  | v :: rest, hp =>
    simp only [acyclicBound, List.length_cons]
    refine Nat.le_of_not_lt fun hlt => ?_
    have hm := reach_antitone_le adj (by omega : adj.size ≤ rest.length) v
      (mem_reach_of_isWalk adj v rest hp)
    have := (hasCycle_eq_true_iff adj).2 ⟨v, hm⟩
    simp [h] at this

/-- `acyclicBound` is the node count, which bounds the refinement rounds. -/
theorem acyclicBound_eq (adj : Array (Array Nat)) : acyclicBound adj = adj.size := rfl

end Grafir.Cycle
