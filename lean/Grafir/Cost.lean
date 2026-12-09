/-!
# Static cost upper bound

A cost plan is a flat array of `CostNode`s. Node `i` is a field that costs `selfCost` to visit and
returns at most `maxFactor` items, and every item evaluates the child fields `children`.

`costBound nodes root` evaluates `selfCost + maxFactor * Σ children` from `root`, with the node
count as fuel so that the recursion is structural. `visited nodes lens root` counts the work of an
execution in which node `i` returns `lens[i]` items. `costBound_sound` shows that no execution whose
list lengths respect their limits exceeds the bound, and `costBound_mono` shows that raising a limit
never lowers it.
-/

namespace Grafir.Cost

structure CostNode where
  selfCost : Nat
  maxFactor : Nat
  children : Array Nat
  deriving Repr, DecidableEq, BEq, Inhabited

/-- The cost of node `i` with `fuel` levels left, where node `j` returns `factor j` items. -/
def costWith (nodes : Array CostNode) (factor : Nat → CostNode → Nat) : Nat → Nat → Nat
  | 0, _ => 0
  | fuel + 1, i =>
    match nodes[i]? with
    | none => 0
    | some nd => nd.selfCost + factor i nd * (nd.children.toList.map (costWith nodes factor fuel)).sum

/-- The static cost upper bound from `root`: every list returns `maxFactor` items. -/
def costBound (nodes : Array CostNode) (root : Nat) : Nat :=
  costWith nodes (fun _ nd => nd.maxFactor) nodes.size root

/-- The work of an execution from `root` in which node `i` returns `lens[i]` items. -/
def visited (nodes : Array CostNode) (lens : Array Nat) (root : Nat) : Nat :=
  costWith nodes (fun i _ => lens.getD i 0) nodes.size root

/-- Whether every list length of `lens` respects the limit of its node. -/
def withinLimits (nodes : Array CostNode) (lens : Array Nat) : Bool :=
  (List.range nodes.size).all fun i => decide (lens.getD i 0 ≤ (nodes.getD i default).maxFactor)

/-- The list lengths of `lens` cut down to the limits of `nodes`. -/
def clampLens (nodes : Array CostNode) (lens : Array Nat) : Array Nat :=
  Array.ofFn fun (i : Fin nodes.size) => min (lens.getD i 0) nodes[i].maxFactor

theorem costWith_none (nodes : Array CostNode) (f : Nat → CostNode → Nat) (fuel i : Nat)
    (h : nodes[i]? = none) : costWith nodes f fuel i = 0 := by
  cases fuel <;> simp [costWith, h]

theorem sum_map_le {l : List Nat} {f g : Nat → Nat} (h : ∀ x ∈ l, f x ≤ g x) :
    (l.map f).sum ≤ (l.map g).sum := by
  induction l with
  | nil => simp
  | cons x l ih =>
    simp only [List.map_cons, List.sum_cons]
    exact Nat.add_le_add (h x (by simp)) (ih fun y hy => h y (by simp [hy]))

/-- A pointwise smaller item count never raises the cost. -/
theorem costWith_mono (nodes : Array CostNode) (f g : Nat → CostNode → Nat)
    (h : ∀ i nd, nodes[i]? = some nd → f i nd ≤ g i nd) (fuel : Nat) :
    ∀ i, costWith nodes f fuel i ≤ costWith nodes g fuel i := by
  induction fuel with
  | zero => intro i; simp [costWith]
  | succ fuel ih =>
    intro i
    simp only [costWith]
    cases hi : nodes[i]? with
    | none => simp
    | some nd =>
      simp only
      exact Nat.add_le_add_left (Nat.mul_le_mul (h i nd hi) (sum_map_le fun x _ => ih x)) _

/-- Soundness: an execution whose list lengths respect their limits does at most `costBound`
work. -/
theorem costBound_sound (nodes : Array CostNode) (lens : Array Nat) (root : Nat)
    (h : withinLimits nodes lens = true) : visited nodes lens root ≤ costBound nodes root := by
  apply costWith_mono
  intro i nd hi
  have hlt : i < nodes.size := (Array.getElem?_eq_some_iff.1 hi).1
  simp only [withinLimits, List.all_eq_true, List.mem_range, decide_eq_true_eq] at h
  have := h i hlt
  simp only [Array.getD_eq_getD_getElem?, hi, Option.getD_some] at this ⊢
  exact this

theorem withinLimits_clampLens (nodes : Array CostNode) (lens : Array Nat) :
    withinLimits nodes (clampLens nodes lens) = true := by
  simp only [withinLimits, List.all_eq_true, List.mem_range, decide_eq_true_eq]
  intro i hi
  simp [clampLens, Array.getD_eq_getD_getElem?, hi]
  exact Nat.min_le_right _ _

/-- Soundness for arbitrary list lengths cut down to their limits. -/
theorem costBound_sound_clamp (nodes : Array CostNode) (lens : Array Nat) (root : Nat) :
    visited nodes (clampLens nodes lens) root ≤ costBound nodes root :=
  costBound_sound nodes _ root (withinLimits_clampLens nodes lens)

/-- An execution in which every list returns its limit attains the bound. -/
theorem costBound_attained (nodes : Array CostNode) (root : Nat) :
    visited nodes (nodes.map (·.maxFactor)) root = costBound nodes root := by
  apply Nat.le_antisymm <;> apply costWith_mono <;> intro i nd hi <;>
    simp [Array.getD_eq_getD_getElem?, hi]

/-- The bound covers the cost of the root itself. -/
theorem costBound_ge_self (nodes : Array CostNode) (root : Nat) :
    (nodes.getD root default).selfCost ≤ costBound nodes root := by
  simp only [costBound, Array.getD_eq_getD_getElem?]
  cases hr : nodes[root]? with
  | none => exact Nat.zero_le _
  | some nd =>
    have hlt : root < nodes.size := (Array.getElem?_eq_some_iff.1 hr).1
    obtain ⟨n, hn⟩ : ∃ n, nodes.size = n + 1 := ⟨nodes.size - 1, by omega⟩
    rw [hn]
    simp [costWith, hr]

/-- Raising the limit of node `j` never lowers the bound. -/
theorem costBound_mono (nodes : Array CostNode) (root j d : Nat) :
    costBound nodes root ≤
      costBound (nodes.modify j fun nd => { nd with maxFactor := nd.maxFactor + d }) root := by
  unfold costBound
  rw [Array.size_modify]
  generalize nodes.size = fuel
  induction fuel generalizing root with
  | zero => simp [costWith]
  | succ fuel ih =>
    simp only [costWith, Array.getElem?_modify]
    cases hr : nodes[root]? with
    | none => simp
    | some nd =>
      by_cases hj : j = root
      · rw [ite_eq_left hj, Option.map_some]
        simp only
        exact Nat.add_le_add_left (Nat.mul_le_mul (Nat.le_add_right _ _)
          (sum_map_le fun x _ => ih x)) _
      · rw [ite_eq_right hj]
        simp only
        exact Nat.add_le_add_left (Nat.mul_le_mul (Nat.le_refl _)
          (sum_map_le fun x _ => ih x)) _

/-- A leaf (no children) costs exactly its own cost. -/
theorem costBound_leaf (nodes : Array CostNode) (root : Nat)
    (h : (nodes.getD root default).children = #[]) :
    costBound nodes root = (nodes.getD root default).selfCost := by
  simp only [costBound, Array.getD_eq_getD_getElem?] at h ⊢
  cases hr : nodes[root]? with
  | none => exact costWith_none nodes _ _ root hr
  | some nd =>
    have hlt : root < nodes.size := (Array.getElem?_eq_some_iff.1 hr).1
    obtain ⟨n, hn⟩ : ∃ n, nodes.size = n + 1 := ⟨nodes.size - 1, by omega⟩
    rw [hr] at h
    simp only [Option.getD_some] at h
    rw [hn]
    simp [costWith, hr, h]

end Grafir.Cost
