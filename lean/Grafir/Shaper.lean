/-!
# Result shaper

A raw execution result is a flat array of `RawNode`s. Node `i` answers the field `specs[specIdx]`
with an opaque value `valTag` (or `null` when `isNull`), and `children` lists the node indices of
its selection set. `auth[i]` is the authorization decision for node `i` (a missing decision denies).

`shape specs raw auth root` produces one `ShapedNode` per raw node and the GraphQL errors:

- an internal field (`isInternal`) is pruned: it is never visible and emits no error;
- `silentMask` replaces the value with `null` and emits no error;
- `denyError` replaces the value with `null` and emits one error with the node's path;
- an allowed `null` in a Non-Null field emits one error;
- a `null` Non-Null child makes its parent `null` (bubbling), up to `dataNull` at the root.

Child edges are followed only towards larger indices (`i < c`), as in a pre-order layout, so that a
fuel of `raw.size` always suffices and the traversal is exact. `nullAt` computes whether a node's
value ends up `null`, from its subtree only. `walk` traverses from the root, marking the nodes that
appear in the response and collecting the errors.
-/

namespace Grafir.Shaper

inductive AuthDecision
  | allow
  | silentMask
  | denyError
  deriving Repr, DecidableEq, BEq, Inhabited

structure FieldSpec where
  name : String
  isNonNull : Bool
  isInternal : Bool
  deriving Repr, DecidableEq, BEq, Inhabited

structure RawNode where
  specIdx : Nat
  valTag : Nat
  isNull : Bool
  children : Array Nat
  deriving Repr, DecidableEq, BEq, Inhabited

structure ShapeError where
  nodeIdx : Nat
  path : Array String
  deriving Repr, DecidableEq, BEq, Inhabited

structure ShapedNode where
  specIdx : Nat
  valTag : Nat
  isNull : Bool
  visible : Bool
  children : Array Nat
  deriving Repr, DecidableEq, BEq, Inhabited

structure ShapeResult where
  dataNull : Bool
  nodes : Array ShapedNode
  errors : Array ShapeError
  deriving Repr, DecidableEq, BEq, Inhabited

/-- The spec of a missing field: internal, so that it is pruned (fail-closed). -/
def missingSpec : FieldSpec := ⟨"", false, true⟩

/-- The field spec of node `i`. -/
def specAt (specs : Array FieldSpec) (raw : Array RawNode) (i : Nat) : FieldSpec :=
  match raw[i]? with
  | some r => specs.getD r.specIdx missingSpec
  | none => missingSpec

/-- The authorization decision of node `i`; a missing decision denies. -/
def authAt (auth : Array AuthDecision) (i : Nat) : AuthDecision :=
  auth.getD i .denyError

/-- Whether the value of node `i` ends up `null`, with `fuel` levels left. -/
def nullAt (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) :
    Nat → Nat → Bool
  | 0, _ => true
  | fuel + 1, i =>
    match raw[i]? with
    | none => true
    | some r =>
      match authAt auth i with
      | .allow => r.isNull || r.children.any fun c =>
          decide (i < c) && !(specAt specs raw c).isInternal && (specAt specs raw c).isNonNull &&
            nullAt specs raw auth fuel c
      | .silentMask => true
      | .denyError => true

/-- Traverse from node `i` at `path`: the nodes that appear in the response (when `vis`) and the
errors. `n` is the fuel of `nullAt`. -/
def walk (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) (n : Nat) :
    Nat → Nat → Bool → Array String → List Nat × List ShapeError
  | 0, _, _, _ => ([], [])
  | fuel + 1, i, vis, path =>
    match raw[i]? with
    | none => ([], [])
    | some r =>
      let sp := specAt specs raw i
      if sp.isInternal then ([], []) else
      let mark := if vis then [i] else []
      match authAt auth i with
      | .silentMask => (mark, [])
      | .denyError => (mark, [⟨i, path⟩])
      | .allow =>
        if r.isNull then (mark, if sp.isNonNull then [⟨i, path⟩] else [])
        else
          let kidVis := vis && !nullAt specs raw auth n i
          let ws := (r.children.filter fun c => decide (i < c)).toList.map fun c =>
            walk specs raw auth n fuel c kidVis (path.push (specAt specs raw c).name)
          (mark ++ ws.flatMap Prod.fst, ws.flatMap Prod.snd)

/-- The shaped node `k`, given the nodes `marks` that appear in the response. -/
def mkNode (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision)
    (marks : List Nat) (k : Nat) : ShapedNode :=
  match raw[k]? with
  | none => ⟨0, 0, true, false, #[]⟩
  | some r =>
    let isNull := nullAt specs raw auth raw.size k
    { specIdx := r.specIdx
      valTag := if isNull then 0 else r.valTag
      isNull := isNull
      visible := marks.contains k
      children := if isNull then #[] else r.children.filter fun c => decide (k < c) && marks.contains c }

/-- Shape the raw result from `root`. -/
def shape (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) (root : Nat) :
    ShapeResult :=
  let w := walk specs raw auth raw.size raw.size root true #[]
  { dataNull := !(w.1.contains root) || nullAt specs raw auth raw.size root
    nodes := Array.ofFn fun (k : Fin raw.size) => mkNode specs raw auth w.1 k
    errors := w.2.toArray }

/-- The shaped node `k` of a result. -/
def ShapeResult.node (res : ShapeResult) (k : Nat) : ShapedNode :=
  res.nodes.getD k default

/-- Overwrite the raw value of node `j`. -/
def setValue (raw : Array RawNode) (j valTag : Nat) (isNull : Bool) : Array RawNode :=
  raw.modify j fun r => { r with valTag := valTag, isNull := isNull }

/-! ## Basic facts -/

theorem specAt_of_some {specs : Array FieldSpec} {raw : Array RawNode} {i : Nat} {r : RawNode}
    (h : raw[i]? = some r) : specAt specs raw i = specs.getD r.specIdx missingSpec := by
  simp [specAt, h]

theorem lt_of_some {raw : Array RawNode} {i : Nat} {r : RawNode} (h : raw[i]? = some r) :
    i < raw.size :=
  (Array.getElem?_eq_some_iff.1 h).1

theorem any_false_of_mem {a : Array Nat} {p : Nat → Bool} (h : a.any p = false) {c : Nat}
    (hc : c ∈ a) : p c = false := by
  cases hp : p c with
  | false => rfl
  | true =>
    have := Array.any_eq_true'.2 ⟨c, hc, hp⟩
    rw [h] at this
    contradiction

theorem any_true_of_mem {a : Array Nat} {p : Nat → Bool} {c : Nat} (hc : c ∈ a)
    (hp : p c = true) : a.any p = true :=
  Array.any_eq_true'.2 ⟨c, hc, hp⟩

theorem any_false_mono {a : Array Nat} {p q : Nat → Bool}
    (h : ∀ c ∈ a, q c = true → p c = true) (hp : a.any p = false) : a.any q = false := by
  cases hq : a.any q with
  | false => rfl
  | true =>
    obtain ⟨c, hc, hqc⟩ := Array.any_eq_true'.1 hq
    have := h c hc hqc
    rw [any_false_of_mem hp hc] at this
    exact absurd this (by simp)

theorem shape_nodes_size (specs : Array FieldSpec) (raw : Array RawNode)
    (auth : Array AuthDecision) (root : Nat) : (shape specs raw auth root).nodes.size = raw.size := by
  simp [shape]

theorem node_shape (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision)
    (root k : Nat) (hk : k < raw.size) :
    (shape specs raw auth root).node k =
      mkNode specs raw auth (walk specs raw auth raw.size raw.size root true #[]).1 k := by
  simp [shape, ShapeResult.node, Array.getD_eq_getD_getElem?, hk]

theorem nullAt_succ (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision)
    (fuel i : Nat) : nullAt specs raw auth (fuel + 1) i =
      match raw[i]? with
      | none => true
      | some r =>
        match authAt auth i with
        | .allow => r.isNull || r.children.any fun c =>
            decide (i < c) && !(specAt specs raw c).isInternal && (specAt specs raw c).isNonNull &&
              nullAt specs raw auth fuel c
        | .silentMask => true
        | .denyError => true := rfl

theorem nullAt_not_allow (specs : Array FieldSpec) (raw : Array RawNode)
    (auth : Array AuthDecision) (fuel i : Nat) (h : authAt auth i ≠ .allow) :
    nullAt specs raw auth fuel i = true := by
  cases fuel with
  | zero => simp [nullAt]
  | succ fuel =>
    simp only [nullAt]
    cases raw[i]? with
    | none => rfl
    | some r =>
      simp only
      cases ha : authAt auth i with
      | allow => exact absurd ha h
      | silentMask => rfl
      | denyError => rfl

/-- More fuel never turns a non-null value into `null`. -/
theorem nullAt_succ_of_false (specs : Array FieldSpec) (raw : Array RawNode)
    (auth : Array AuthDecision) (fuel : Nat) :
    ∀ i, nullAt specs raw auth fuel i = false → nullAt specs raw auth (fuel + 1) i = false := by
  induction fuel with
  | zero => intro i h; simp [nullAt] at h
  | succ fuel ih =>
    intro i h
    rw [nullAt_succ] at h ⊢
    cases hr : raw[i]? with
    | none => simp [hr] at h
    | some r =>
      simp only [hr] at h ⊢
      cases ha : authAt auth i with
      | silentMask => simp [ha] at h
      | denyError => simp [ha] at h
      | allow =>
        simp only [ha, Bool.or_eq_false_iff] at h ⊢
        refine ⟨h.1, any_false_mono (fun c _ hq => ?_) h.2⟩
        simp only [Bool.and_eq_true] at hq ⊢
        refine ⟨hq.1, ?_⟩
        cases hz : nullAt specs raw auth fuel c with
        | true => rfl
        | false => rw [ih c hz] at hq; exact absurd hq.2 (by simp)

theorem nullAt_true_of_succ (specs : Array FieldSpec) (raw : Array RawNode)
    (auth : Array AuthDecision) (fuel i : Nat) (h : nullAt specs raw auth (fuel + 1) i = true) :
    nullAt specs raw auth fuel i = true := by
  cases hc : nullAt specs raw auth fuel i with
  | true => rfl
  | false => simp [nullAt_succ_of_false specs raw auth fuel i hc] at h

theorem any_congr_mem {a : Array Nat} {p q : Nat → Bool} (h : ∀ c ∈ a, p c = q c) :
    a.any p = a.any q := by
  cases hp : a.any p <;> cases hq : a.any q
  · rfl
  · obtain ⟨c, hc, hqc⟩ := Array.any_eq_true'.1 hq
    rw [← h c hc, any_false_of_mem hp hc] at hqc
    cases hqc
  · obtain ⟨c, hc, hpc⟩ := Array.any_eq_true'.1 hp
    rw [h c hc, any_false_of_mem hq hc] at hpc
    cases hpc
  · rfl

/-- Exactness: once `k + fuel` reaches `raw.size`, more fuel changes nothing. -/
theorem nullAt_fuel_succ (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) (f : Nat) :
    ∀ k, raw.size ≤ k + f → nullAt specs raw auth (f + 1) k = nullAt specs raw auth f k := by
  induction f with
  | zero =>
    intro k hk
    have : raw[k]? = none := Array.getElem?_eq_none (by omega)
    simp [nullAt, this]
  | succ f ih =>
    intro k hk
    rw [nullAt_succ, nullAt_succ]
    cases raw[k]? with
    | none => rfl
    | some r =>
      simp only
      cases authAt auth k with
      | silentMask => rfl
      | denyError => rfl
      | allow =>
        simp only
        congr 1
        apply any_congr_mem
        intro c _
        by_cases hkc : k < c
        · rw [ih c (by omega)]
        · simp [hkc]

/-! ## Traversal invariants -/

theorem walk_marks (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision)
    (n fuel : Nat) : ∀ i vis path k, k ∈ (walk specs raw auth n fuel i vis path).1 →
      k < raw.size ∧ (specAt specs raw k).isInternal = false := by
  induction fuel with
  | zero => intro i vis path k h; simp [walk] at h
  | succ fuel ih =>
    intro i vis path k h
    simp only [walk] at h
    cases hr : raw[i]? with
    | none => simp [hr] at h
    | some r =>
      simp only [hr] at h
      by_cases hi : (specAt specs raw i).isInternal = true
      · simp [hi] at h
      · simp only [hi, Bool.false_eq_true, ite_false] at h
        have hmark : k ∈ (if vis then [i] else []) →
            k < raw.size ∧ (specAt specs raw k).isInternal = false := by
          intro hk
          split at hk
          · simp at hk; subst hk; exact ⟨lt_of_some hr, by simpa using hi⟩
          · simp at hk
        split at h
        · exact hmark h
        · exact hmark h
        · split at h
          · exact hmark h
          · simp only [List.mem_append, List.mem_flatMap, List.mem_map] at h
            rcases h with h | ⟨_, ⟨c, _, rfl⟩, h⟩
            · exact hmark h
            · exact ih _ _ _ k h

/-- The kind of node that records an error: a denied node, or an allowed `null` in a Non-Null
field. -/
def Recorded (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) (k : Nat) :
    Prop :=
  authAt auth k = .denyError ∨
    (authAt auth k = .allow ∧ (raw.getD k default).isNull = true ∧
      (specAt specs raw k).isNonNull = true)

theorem getD_of_some {raw : Array RawNode} {i : Nat} {r : RawNode} (h : raw[i]? = some r) :
    raw.getD i default = r := by
  simp [Array.getD_eq_getD_getElem?, h]

theorem walk_errors (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision)
    (n fuel : Nat) : ∀ i vis path e, e ∈ (walk specs raw auth n fuel i vis path).2 →
      (specAt specs raw e.nodeIdx).isInternal = false ∧ Recorded specs raw auth e.nodeIdx := by
  induction fuel with
  | zero => intro i vis path e h; simp [walk] at h
  | succ fuel ih =>
    intro i vis path e h
    simp only [walk] at h
    cases hr : raw[i]? with
    | none => simp [hr] at h
    | some r =>
      simp only [hr] at h
      by_cases hi : (specAt specs raw i).isInternal = true
      · simp [hi] at h
      · simp only [hi, Bool.false_eq_true, ite_false] at h
        have hint : (specAt specs raw i).isInternal = false := by simpa using hi
        cases ha : authAt auth i with
        | silentMask => simp [ha] at h
        | denyError =>
          simp only [ha] at h
          simp at h
          subst h
          exact ⟨hint, Or.inl ha⟩
        | allow =>
          simp only [ha] at h
          by_cases hn : r.isNull = true
          · simp only [hn, ite_true] at h
            by_cases hnn : (specAt specs raw i).isNonNull = true
            · simp only [hnn, ite_true, List.mem_singleton] at h
              subst h
              exact ⟨hint, Or.inr ⟨ha, by rw [getD_of_some hr]; exact hn, hnn⟩⟩
            · simp [hnn] at h
          · simp only [hn, Bool.false_eq_true, ite_false] at h
            simp only [List.mem_flatMap, List.mem_map] at h
            obtain ⟨_, ⟨c, _, rfl⟩, h⟩ := h
            exact ih _ _ _ e h

theorem walk_records (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision)
    (n fuel : Nat) : ∀ i vis path k, k ∈ (walk specs raw auth n fuel i vis path).1 →
      Recorded specs raw auth k → ∃ e ∈ (walk specs raw auth n fuel i vis path).2, e.nodeIdx = k := by
  induction fuel with
  | zero => intro i vis path k h; simp [walk] at h
  | succ fuel ih =>
    intro i vis path k h hk
    simp only [walk] at h ⊢
    cases hr : raw[i]? with
    | none => simp [hr] at h
    | some r =>
      simp only [hr] at h ⊢
      by_cases hi : (specAt specs raw i).isInternal = true
      · simp [hi] at h
      · simp only [hi, Bool.false_eq_true, ite_false] at h ⊢
        have hki : k ∈ (if vis then [i] else []) → k = i := by
          intro hm; split at hm <;> simp at hm; exact hm
        have hgi : raw.getD i default = r := getD_of_some hr
        cases ha : authAt auth i with
        | silentMask =>
          simp only [ha] at h
          have := hki h
          subst this
          rcases hk with hk | ⟨hk, _⟩ <;> rw [ha] at hk <;> cases hk
        | denyError =>
          simp only [ha] at h ⊢
          exact ⟨⟨i, path⟩, by simp, (hki h).symm⟩
        | allow =>
          simp only [ha] at h ⊢
          by_cases hn : r.isNull = true
          · simp only [hn, ite_true] at h ⊢
            have := hki h
            subst this
            rcases hk with hk | ⟨_, _, hnn⟩
            · rw [ha] at hk; cases hk
            · exact ⟨⟨k, path⟩, by simp [hnn], rfl⟩
          · simp only [hn, Bool.false_eq_true, ite_false] at h ⊢
            simp only [List.mem_append, List.mem_flatMap, List.mem_map] at h
            rcases h with h | ⟨_, ⟨c, hc, rfl⟩, h⟩
            · have := hki h
              subst this
              rcases hk with hk | ⟨_, hk, _⟩
              · rw [ha] at hk; cases hk
              · rw [hgi] at hk; exact absurd hk hn
            · obtain ⟨e, he, hek⟩ := ih _ _ _ k h hk
              refine ⟨e, ?_, hek⟩
              simp only [List.mem_flatMap, List.mem_map]
              exact ⟨_, ⟨c, hc, rfl⟩, he⟩

theorem walk_self_marked (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) (n g i : Nat) (path : Array String)
    {r : RawNode} (hr : raw[i]? = some r) (hi : (specAt specs raw i).isInternal = false) :
    i ∈ (walk specs raw auth n (g + 1) i true path).1 := by
  simp only [walk, hr, hi, Bool.false_eq_true, ite_false, ite_true]
  cases authAt auth i with
  | silentMask => simp
  | denyError => simp
  | allow => by_cases hn : r.isNull = true <;> simp [hn]

theorem nullAt_of_raw_null (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) {i : Nat} {r : RawNode}
    (hr : raw[i]? = some r) (hn : r.isNull = true) (f : Nat) : nullAt specs raw auth f i = true := by
  cases f with
  | zero => rfl
  | succ f =>
    rw [nullAt_succ]
    simp only [hr]
    cases authAt auth i <;> simp [hn]

/-- Every marked node other than the start is a child of a marked non-null node with a smaller
index. -/
theorem walk_marks_parent (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision)
    (n fuel : Nat) : ∀ i vis path k, k ∈ (walk specs raw auth n fuel i vis path).1 →
      (k = i ∧ vis = true) ∨ ∃ p ∈ (walk specs raw auth n fuel i vis path).1,
        p < k ∧ k ∈ (raw.getD p default).children ∧ nullAt specs raw auth n p = false := by
  induction fuel with
  | zero => intro i vis path k h; simp [walk] at h
  | succ fuel ih =>
    intro i vis path k h
    simp only [walk] at h ⊢
    cases hr : raw[i]? with
    | none => simp [hr] at h
    | some r =>
      simp only [hr] at h ⊢
      by_cases hi : (specAt specs raw i).isInternal = true
      · simp [hi] at h
      · simp only [hi, Bool.false_eq_true, ite_false] at h ⊢
        have hmark : k ∈ (if vis then [i] else []) → k = i ∧ vis = true := by
          intro hm; split at hm <;> simp_all
        cases ha : authAt auth i with
        | silentMask => simp only [ha] at h ⊢; exact Or.inl (hmark h)
        | denyError => simp only [ha] at h ⊢; exact Or.inl (hmark h)
        | allow =>
          simp only [ha] at h ⊢
          by_cases hn : r.isNull = true
          · simp only [hn, ite_true] at h ⊢; exact Or.inl (hmark h)
          · simp only [hn, Bool.false_eq_true, ite_false] at h ⊢
            simp only [List.mem_append, List.mem_flatMap, List.mem_map] at h
            rcases h with h | ⟨_, ⟨c, hc, rfl⟩, h⟩
            · exact Or.inl (hmark h)
            · right
              rcases ih _ _ _ k h with ⟨rfl, hv⟩ | ⟨p, hp, hpk, hkp, hpn⟩
              · simp only [Bool.and_eq_true, Bool.not_eq_true'] at hv
                simp only [Array.mem_toList_iff, Array.mem_filter, decide_eq_true_eq] at hc
                refine ⟨i, ?_, hc.2, ?_, hv.2⟩
                · simp [hv.1]
                · rw [getD_of_some hr]; exact hc.1
              · refine ⟨p, ?_, hpk, hkp, hpn⟩
                simp only [List.mem_append, List.mem_flatMap, List.mem_map]
                exact Or.inr ⟨_, ⟨c, hc, rfl⟩, hp⟩

theorem specAt_internal_of_ge (specs : Array FieldSpec) (raw : Array RawNode) {c : Nat}
    (h : raw.size ≤ c) : (specAt specs raw c).isInternal = true := by
  simp [specAt, Array.getElem?_eq_none h, missingSpec]

/-- A marked non-null node marks its non-internal children: the fuel always suffices. -/
theorem walk_closure (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) (fuel : Nat) :
    ∀ i vis path, raw.size ≤ i + fuel →
      ∀ p ∈ (walk specs raw auth raw.size fuel i vis path).1, ∀ c, p < c →
        c ∈ (raw.getD p default).children → (specAt specs raw c).isInternal = false →
        nullAt specs raw auth raw.size p = false →
        c ∈ (walk specs raw auth raw.size fuel i vis path).1 := by
  induction fuel with
  | zero => intro i vis path _ p hp; simp [walk] at hp
  | succ fuel ih =>
    intro i vis path hf p hp c hpc hc hci hpn
    simp only [walk] at hp ⊢
    cases hr : raw[i]? with
    | none => simp [hr] at hp
    | some r =>
      simp only [hr] at hp ⊢
      by_cases hi : (specAt specs raw i).isInternal = true
      · simp [hi] at hp
      · simp only [hi, Bool.false_eq_true, ite_false] at hp ⊢
        have hmark : p ∈ (if vis then [i] else []) → p = i ∧ vis = true := by
          intro hm; split at hm <;> simp_all
        cases ha : authAt auth i with
        | silentMask =>
          simp only [ha] at hp
          obtain ⟨rfl, _⟩ := hmark hp
          rw [nullAt_not_allow _ _ _ _ _ (by simp [ha])] at hpn
          cases hpn
        | denyError =>
          simp only [ha] at hp
          obtain ⟨rfl, _⟩ := hmark hp
          rw [nullAt_not_allow _ _ _ _ _ (by simp [ha])] at hpn
          cases hpn
        | allow =>
          simp only [ha] at hp ⊢
          by_cases hn : r.isNull = true
          · simp only [hn, ite_true] at hp
            obtain ⟨rfl, _⟩ := hmark hp
            rw [nullAt_of_raw_null _ _ _ hr hn] at hpn
            cases hpn
          · simp only [hn, Bool.false_eq_true, ite_false] at hp ⊢
            simp only [List.mem_append, List.mem_flatMap, List.mem_map] at hp ⊢
            rcases hp with hp | ⟨_, ⟨c', hc', rfl⟩, hp⟩
            · obtain ⟨rfl, hv⟩ := hmark hp
              right
              have hcn : c < raw.size := by
                by_cases h : c < raw.size
                · exact h
                · rw [specAt_internal_of_ge _ _ (Nat.le_of_not_lt h)] at hci; cases hci
              rw [getD_of_some hr] at hc
              refine ⟨_, ⟨c, ?_, rfl⟩, ?_⟩
              · simp [hc, hpc]
              · obtain ⟨g, hg⟩ : ∃ g, fuel = g + 1 := ⟨fuel - 1, by omega⟩
                subst hg
                rw [hv, hpn]
                exact walk_self_marked _ _ _ _ _ _ _ (Array.getElem?_eq_getElem hcn) hci
            · right
              simp only [Array.mem_toList_iff, Array.mem_filter, decide_eq_true_eq] at hc'
              exact ⟨_, ⟨c', by simp [hc'.1, hc'.2], rfl⟩,
                ih _ _ _ (by omega) p hp c hpc hc hci hpn⟩

/-! ## Non-interference -/

section NonInterference

variable (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision)
  (j t : Nat) (b : Bool)

theorem getElem?_setValue (i : Nat) :
    (setValue raw j t b)[i]? =
      if j = i then raw[i]?.map (fun r => { r with valTag := t, isNull := b }) else raw[i]? := by
  simp [setValue, Array.getElem?_modify]

theorem size_setValue : (setValue raw j t b).size = raw.size := by
  simp [setValue]

theorem specAt_setValue (i : Nat) : specAt specs (setValue raw j t b) i = specAt specs raw i := by
  unfold specAt
  rw [getElem?_setValue]
  by_cases h : j = i <;> simp only [h, ↓reduceIte]
  cases raw[i]? <;> rfl

variable {auth j} in
theorem nullAt_setValue (hj : authAt auth j ≠ .allow) (fuel : Nat) :
    ∀ i, nullAt specs (setValue raw j t b) auth fuel i = nullAt specs raw auth fuel i := by
  induction fuel with
  | zero => intro i; rfl
  | succ fuel ih =>
    intro i
    by_cases hji : j = i
    · subst hji
      rw [nullAt_not_allow _ _ _ _ _ hj, nullAt_not_allow _ _ _ _ _ hj]
    · simp only [nullAt, getElem?_setValue, hji, ↓reduceIte, specAt_setValue, ih]

variable {auth j} in
theorem walk_setValue (hj : authAt auth j ≠ .allow) (n fuel : Nat) :
    ∀ i vis path, walk specs (setValue raw j t b) auth n fuel i vis path =
      walk specs raw auth n fuel i vis path := by
  induction fuel with
  | zero => intro i vis path; rfl
  | succ fuel ih =>
    intro i vis path
    by_cases hji : j = i
    · subst hji
      simp only [walk, getElem?_setValue, ↓reduceIte, specAt_setValue]
      cases raw[j]? with
      | none => rfl
      | some r =>
        simp only [Option.map_some]
        split
        · rfl
        · cases ha : authAt auth j with
          | allow => exact absurd ha hj
          | silentMask => rfl
          | denyError => rfl
    · simp only [walk, getElem?_setValue, hji, ↓reduceIte, specAt_setValue, ih,
        nullAt_setValue specs raw t b hj]

end NonInterference

/-- Non-interference: overwriting the raw value of a masked or denied node never changes the
shaped result. -/
theorem shape_non_interference (specs : Array FieldSpec) (raw : Array RawNode)
    (auth : Array AuthDecision) (root j t : Nat) (b : Bool)
    (h : authAt auth j = .silentMask ∨ authAt auth j = .denyError) :
    shape specs (setValue raw j t b) auth root = shape specs raw auth root := by
  have hj : authAt auth j ≠ .allow := by rcases h with h | h <;> simp [h]
  have hs := size_setValue raw j t b
  have hw := walk_setValue specs raw t b hj
  have hn := nullAt_setValue specs raw t b hj
  simp only [shape, hs, hw, hn, ShapeResult.mk.injEq, true_and, and_true]
  apply Array.ext
  · simp [hs]
  · intro k h1 h2
    simp only [Array.getElem_ofFn, mkNode, getElem?_setValue, hs, hn]
    by_cases hjk : j = k
    · subst hjk
      simp only [↓reduceIte]
      cases raw[j]? with
      | none => rfl
      | some r =>
        simp [nullAt_not_allow _ _ _ _ _ hj]
    · simp [hjk]

/-! ## Pruning, Non-Null and error properties -/

/-- Internal fields are never visible. -/
theorem shape_internal_pruned (specs : Array FieldSpec) (raw : Array RawNode)
    (auth : Array AuthDecision) (root : Nat) :
    ∀ k ∈ List.range raw.size, (specAt specs raw k).isInternal = true →
      ((shape specs raw auth root).node k).visible = false := by
  intro k hk hi
  rw [List.mem_range] at hk
  rw [node_shape _ _ _ _ _ hk]
  cases hr : raw[k]? with
  | none => simp [mkNode, hr]
  | some r =>
    simp only [mkNode, hr]
    cases hc : (walk specs raw auth raw.size raw.size root true #[]).1.contains k with
    | false => rfl
    | true =>
      have := (walk_marks _ _ _ _ _ _ _ _ k (List.contains_iff_mem.1 hc)).2
      simp [hi] at this

/-- The Non-Null invariant: a visible non-null node lists only visible children, and none of its
Non-Null children is `null`. -/
theorem shape_non_null_invariant (specs : Array FieldSpec) (raw : Array RawNode)
    (auth : Array AuthDecision) (root : Nat) :
    ∀ k ∈ List.range raw.size, ((shape specs raw auth root).node k).visible = true →
      ((shape specs raw auth root).node k).isNull = false →
      ∀ c ∈ ((shape specs raw auth root).node k).children.toList,
        ((shape specs raw auth root).node c).visible = true ∧
        ((specAt specs raw c).isNonNull = true →
          ((shape specs raw auth root).node c).isNull = false) := by
  intro k hk hv hnull c hc
  rw [List.mem_range] at hk
  rw [node_shape _ _ _ _ _ hk] at hv hnull hc
  cases hr : raw[k]? with
  | none => simp [mkNode, hr] at hv
  | some r =>
    simp only [mkNode, hr] at hnull hc
    simp only [hnull, Bool.false_eq_true, ↓reduceIte, Array.mem_toList_iff, Array.mem_filter,
      Bool.and_eq_true, decide_eq_true_eq, List.contains_iff_mem] at hc
    obtain ⟨hcr, hkc, hcm⟩ := hc
    have ⟨hclt, hcint⟩ := walk_marks _ _ _ _ _ _ _ _ c hcm
    rw [node_shape _ _ _ _ _ hclt]
    obtain ⟨m, hm⟩ : ∃ m, raw.size = m + 1 := ⟨raw.size - 1, by omega⟩
    cases hcr' : raw[c]? with
    | none => exact absurd hcr' (by simp [hclt])
    | some rc =>
      simp only [mkNode, hcr', List.contains_iff_mem.2 hcm]
      refine ⟨by simp, fun hnn => ?_⟩
      rw [hm, nullAt_succ] at hnull
      rw [hm]
      simp only [hr] at hnull
      cases ha : authAt auth k with
      | silentMask => simp [ha] at hnull
      | denyError => simp [ha] at hnull
      | allow =>
        simp only [ha, Bool.or_eq_false_iff] at hnull
        apply nullAt_succ_of_false
        have := any_false_of_mem hnull.2 hcr
        cases hz : nullAt specs raw auth m c with
        | false => rfl
        | true => simp [hkc, hcint, hnn, hz] at this

/-- Bubbling: a Non-Null child whose value is `null` makes its parent `null`. -/
theorem shape_bubbling (specs : Array FieldSpec) (raw : Array RawNode)
    (auth : Array AuthDecision) (root : Nat) :
    ∀ k ∈ List.range raw.size, ∀ c ∈ (raw.getD k default).children.toList,
      k < c → c < raw.size → (specAt specs raw c).isInternal = false →
      (specAt specs raw c).isNonNull = true → ((shape specs raw auth root).node c).isNull = true →
      ((shape specs raw auth root).node k).isNull = true := by
  intro k hk c hc hkc hclt hci hcn hcnull
  rw [List.mem_range] at hk
  rw [node_shape _ _ _ _ _ hk]
  rw [node_shape _ _ _ _ _ hclt] at hcnull
  obtain ⟨m, hm⟩ : ∃ m, raw.size = m + 1 := ⟨raw.size - 1, by omega⟩
  have hr : raw[k]? = some raw[k] := Array.getElem?_eq_getElem hk
  have hcr : raw[c]? = some raw[c] := Array.getElem?_eq_getElem hclt
  simp only [Array.getD_eq_getD_getElem?, hr, Option.getD_some] at hc
  simp only [mkNode, hcr] at hcnull
  simp only [mkNode, hr]
  rw [hm] at hcnull ⊢
  have hz := nullAt_true_of_succ _ _ _ _ _ hcnull
  simp only [nullAt, hr]
  cases ha : authAt auth k with
  | silentMask => rfl
  | denyError => rfl
  | allow =>
    simp only [Bool.or_eq_true, Array.any_eq_true']
    exact Or.inr ⟨c, by simpa using hc, by simp [hkc, hci, hcn, hz]⟩

/-- Error recording: every error belongs to a non-internal node that is denied, or allowed with a
`null` raw value in a Non-Null field. -/
theorem shape_error_recording (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) (root : Nat) :
    (shape specs raw auth root).errors.all (fun e =>
      !(specAt specs raw e.nodeIdx).isInternal &&
        (decide (authAt auth e.nodeIdx = .denyError) ||
          (decide (authAt auth e.nodeIdx = .allow) && (raw.getD e.nodeIdx default).isNull &&
            (specAt specs raw e.nodeIdx).isNonNull))) = true := by
  rw [Array.all_eq_true']
  intro e he
  simp only [shape, List.mem_toArray] at he
  obtain ⟨hi, hrec⟩ := walk_errors _ _ _ _ _ _ _ _ e he
  rcases hrec with h | ⟨h1, h2, h3⟩
  · simp [hi, h]
  · simp only [Array.getD_eq_getD_getElem?] at h2
    simp [hi, h1, h2, h3]

/-- A masked node emits no error. -/
theorem shape_silentMask_no_error (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) (root j : Nat)
    (h : authAt auth j = .silentMask) :
    (shape specs raw auth root).errors.all (fun e => decide (e.nodeIdx ≠ j)) = true := by
  rw [Array.all_eq_true']
  intro e he
  simp only [shape, List.mem_toArray] at he
  have := (walk_errors _ _ _ _ _ _ _ _ e he).2
  simp only [decide_eq_true_eq]
  intro hej
  rw [hej, Recorded, h] at this
  rcases this with h' | ⟨h', _⟩ <;> cases h'

/-- A visible denied node records an error. -/
theorem shape_denyError_records_error (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) (root : Nat) :
    ∀ k ∈ List.range raw.size, authAt auth k = .denyError →
      ((shape specs raw auth root).node k).visible = true →
      ∃ e, e ∈ (shape specs raw auth root).errors.toList ∧ e.nodeIdx = k := by
  intro k hk ha hv
  rw [List.mem_range] at hk
  rw [node_shape _ _ _ _ _ hk] at hv
  cases hr : raw[k]? with
  | none => simp [mkNode, hr] at hv
  | some r =>
    simp only [mkNode, hr, List.contains_iff_mem] at hv
    obtain ⟨e, he, hek⟩ := walk_records _ _ _ _ _ _ _ _ k hv (Or.inl ha)
    exact ⟨e, by simpa [shape] using he, hek⟩

/-- A visible allowed `null` in a Non-Null field records an error. -/
theorem shape_non_null_records_error (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) (root : Nat) :
    ∀ k ∈ List.range raw.size, authAt auth k = .allow → (raw.getD k default).isNull = true →
      (specAt specs raw k).isNonNull = true →
      ((shape specs raw auth root).node k).visible = true →
      ∃ e, e ∈ (shape specs raw auth root).errors.toList ∧ e.nodeIdx = k := by
  intro k hk ha hn hnn hv
  rw [List.mem_range] at hk
  rw [node_shape _ _ _ _ _ hk] at hv
  cases hr : raw[k]? with
  | none => simp [mkNode, hr] at hv
  | some r =>
    simp only [mkNode, hr, List.contains_iff_mem] at hv
    obtain ⟨e, he, hek⟩ := walk_records _ _ _ _ _ _ _ _ k hv (Or.inr ⟨ha, hn, hnn⟩)
    exact ⟨e, by simpa [shape] using he, hek⟩

/-- The `null` values: a node is `null` exactly when it is not allowed, its raw value is `null`,
or a non-internal Non-Null child is `null` (bubbling). -/
theorem shape_null_iff (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) (root : Nat) :
    ∀ k ∈ List.range raw.size, ((shape specs raw auth root).node k).isNull =
      (decide (authAt auth k ≠ .allow) || (raw.getD k default).isNull ||
        (raw.getD k default).children.any fun c =>
          decide (k < c) && !(specAt specs raw c).isInternal && (specAt specs raw c).isNonNull &&
            ((shape specs raw auth root).node c).isNull) := by
  intro k hk
  rw [List.mem_range] at hk
  obtain ⟨m, hm⟩ : ∃ m, raw.size = m + 1 := ⟨raw.size - 1, by omega⟩
  have hr : raw[k]? = some raw[k] := Array.getElem?_eq_getElem hk
  rw [node_shape _ _ _ _ _ hk, getD_of_some hr]
  simp only [mkNode, hr]
  have e : nullAt specs raw auth raw.size k = nullAt specs raw auth (m + 1) k := by rw [hm]
  rw [e, nullAt_succ]
  simp only [hr]
  cases ha : authAt auth k with
  | silentMask => simp
  | denyError => simp
  | allow =>
    simp only [ne_eq, not_true_eq_false, decide_false, Bool.false_or]
    congr 1
    apply any_congr_mem
    intro c _
    by_cases hkc : k < c
    · by_cases hcn : c < raw.size
      · rw [node_shape _ _ _ _ _ hcn]
        have hcr : raw[c]? = some raw[c] := Array.getElem?_eq_getElem hcn
        simp only [mkNode, hcr]
        have e2 : nullAt specs raw auth raw.size c = nullAt specs raw auth (m + 1) c := by rw [hm]
        rw [e2, nullAt_fuel_succ _ _ _ m c (by omega)]
      · simp [specAt_internal_of_ge _ _ (Nat.le_of_not_lt hcn)]
    · simp [hkc]

/-- The visible nodes: a non-internal node is visible exactly when it is the root, or a child of a
visible non-null node with a smaller index. -/
theorem shape_visible_iff (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision) (root : Nat) :
    ∀ k ∈ List.range raw.size, ((shape specs raw auth root).node k).visible =
      (!(specAt specs raw k).isInternal &&
        (decide (k = root) || (List.range k).any fun p =>
          (raw.getD p default).children.contains k &&
            ((shape specs raw auth root).node p).visible &&
            !((shape specs raw auth root).node p).isNull)) := by
  intro k hk
  rw [List.mem_range] at hk
  have hr : raw[k]? = some raw[k] := Array.getElem?_eq_getElem hk
  obtain ⟨m, hm⟩ : ∃ m, raw.size = m + 1 := ⟨raw.size - 1, by omega⟩
  rw [node_shape _ _ _ _ _ hk]
  simp only [mkNode, hr]
  apply Bool.eq_iff_iff.2
  simp only [List.contains_iff_mem, Bool.and_eq_true, Bool.not_eq_true', Bool.or_eq_true,
    decide_eq_true_eq, List.any_eq_true, List.mem_range]
  constructor
  · intro hmk
    refine ⟨(walk_marks _ _ _ _ _ _ _ _ k hmk).2, ?_⟩
    rcases walk_marks_parent _ _ _ _ _ _ _ _ k hmk with ⟨h, _⟩ | ⟨p, hp, hpk, hkp, hpn⟩
    · exact Or.inl h
    · right
      have hpl := (walk_marks _ _ _ _ _ _ _ _ p hp).1
      refine ⟨p, hpk, ?_⟩
      rw [node_shape _ _ _ _ _ hpl]
      simp only [mkNode, Array.getElem?_eq_getElem hpl]
      simp only [Array.getD_eq_getD_getElem?] at hkp
      simp [hpn]
      exact ⟨hkp, hp⟩
  · rintro ⟨hki, h | ⟨p, hpk, h⟩⟩
    · subst h
      have e : walk specs raw auth raw.size raw.size k true #[] =
          walk specs raw auth raw.size (m + 1) k true #[] := by rw [← hm]
      rw [e]
      exact walk_self_marked _ _ _ _ _ _ _ hr hki
    · have hpl : p < raw.size := by omega
      rw [node_shape _ _ _ _ _ hpl] at h
      simp only [mkNode, Array.getElem?_eq_getElem hpl, Array.contains_iff_mem,
        List.contains_iff_mem] at h
      obtain ⟨⟨hkp, hpm⟩, hpn⟩ := h
      exact walk_closure _ _ _ _ _ _ _ (by omega) p hpm k hpk
        (by simpa [Array.getD_eq_getD_getElem?, Array.getElem?_eq_getElem hpl] using hkp) hki hpn

/-- The children of a shaped node: the visible children with a larger index, or none when the node
is `null`. -/
theorem shape_children (specs : Array FieldSpec) (raw : Array RawNode) (auth : Array AuthDecision)
    (root : Nat) :
    ∀ k ∈ List.range raw.size, ((shape specs raw auth root).node k).children =
      if ((shape specs raw auth root).node k).isNull then #[]
      else (raw.getD k default).children.filter fun c =>
        decide (k < c) && ((shape specs raw auth root).node c).visible := by
  intro k hk
  rw [List.mem_range] at hk
  have hr : raw[k]? = some raw[k] := Array.getElem?_eq_getElem hk
  rw [node_shape _ _ _ _ _ hk, getD_of_some hr]
  simp only [mkNode, hr]
  split
  · rfl
  · congr 1
    funext c
    by_cases hc : c < raw.size
    · rw [node_shape _ _ _ _ _ hc]
      simp [mkNode, Array.getElem?_eq_getElem hc]
    · have : c ∉ (walk specs raw auth raw.size raw.size root true #[]).1 :=
        fun h => hc (walk_marks _ _ _ _ _ _ _ _ c h).1
      simp only [ShapeResult.node, shape, Array.getD_eq_getD_getElem?, Array.getElem?_ofFn, hc,
        dite_false, Option.getD_none]
      simp [this]
      intro _
      rfl

/-- A `null` value carries no raw value. -/
theorem shape_null_valTag (specs : Array FieldSpec) (raw : Array RawNode)
    (auth : Array AuthDecision) (root : Nat) :
    ∀ k ∈ List.range raw.size, ((shape specs raw auth root).node k).isNull = true →
      ((shape specs raw auth root).node k).valTag = 0 ∧
        ((shape specs raw auth root).node k).children = #[] := by
  intro k hk h
  rw [List.mem_range] at hk
  rw [node_shape _ _ _ _ _ hk] at h ⊢
  cases hr : raw[k]? with
  | none => simp [mkNode, hr]
  | some r =>
    simp only [mkNode, hr] at h ⊢
    simp [h]

/-- An allowed non-null node keeps its raw value. -/
theorem shape_allow_value (specs : Array FieldSpec) (raw : Array RawNode)
    (auth : Array AuthDecision) (root : Nat) :
    ∀ k ∈ List.range raw.size, ((shape specs raw auth root).node k).isNull = false →
      ((shape specs raw auth root).node k).valTag = (raw.getD k default).valTag ∧
        ((shape specs raw auth root).node k).specIdx = (raw.getD k default).specIdx := by
  intro k hk h
  rw [List.mem_range] at hk
  rw [node_shape _ _ _ _ _ hk] at h ⊢
  have hr : raw[k]? = some raw[k] := Array.getElem?_eq_getElem hk
  simp only [mkNode, hr] at h ⊢
  simp [h, Array.getD_eq_getD_getElem?, hr]

/-- `data` is `null` exactly when the root is hidden or `null`. -/
theorem shape_dataNull (specs : Array FieldSpec) (raw : Array RawNode)
    (auth : Array AuthDecision) (root : Nat) :
    (shape specs raw auth root).dataNull =
      (!((shape specs raw auth root).node root).visible ||
        ((shape specs raw auth root).node root).isNull) := by
  by_cases hk : root < raw.size
  · rw [node_shape _ _ _ _ _ hk]
    have hr : raw[root]? = some raw[root] := Array.getElem?_eq_getElem hk
    simp [shape, mkNode, hr]
  · have hn : ¬ root ∈ (walk specs raw auth raw.size raw.size root true #[]).1 :=
      fun hm => hk (walk_marks _ _ _ _ _ _ _ _ _ hm).1
    simp [shape, ShapeResult.node, Array.getD_eq_getD_getElem?, hk, hn]
    exact Or.inl rfl

/-- A non-internal root is visible. -/
theorem shape_root_visible (specs : Array FieldSpec) (raw : Array RawNode)
    (auth : Array AuthDecision) (root : Nat) (hk : root < raw.size)
    (hi : (specAt specs raw root).isInternal = false) :
    ((shape specs raw auth root).node root).visible = true := by
  rw [node_shape _ _ _ _ _ hk]
  have hr : raw[root]? = some raw[root] := Array.getElem?_eq_getElem hk
  obtain ⟨m, hm⟩ : ∃ m, raw.size = m + 1 := ⟨raw.size - 1, by omega⟩
  simp only [mkNode, hr]
  apply List.contains_iff_mem.2
  rw [hm]
  simp only [walk, hr, hi, Bool.false_eq_true, ↓reduceIte]
  cases authAt auth root with
  | silentMask => simp
  | denyError => simp
  | allow => by_cases hn : raw[root].isNull = true <;> simp [hn]

/-- A denied non-internal root records an error at the empty path. -/
theorem shape_root_denied (specs : Array FieldSpec) (raw : Array RawNode)
    (auth : Array AuthDecision) (root : Nat) (hk : root < raw.size)
    (hi : (specAt specs raw root).isInternal = false) (ha : authAt auth root = .denyError) :
    (shape specs raw auth root).dataNull = true ∧
      (shape specs raw auth root).errors = #[⟨root, #[]⟩] := by
  have hr : raw[root]? = some raw[root] := Array.getElem?_eq_getElem hk
  obtain ⟨m, hm⟩ : ∃ m, raw.size = m + 1 := ⟨raw.size - 1, by omega⟩
  refine ⟨?_, ?_⟩
  · simp [shape, nullAt_not_allow _ _ _ _ _ (by simp [ha] : authAt auth root ≠ .allow)]
  · simp only [shape, hm, walk, hr, hi, ha]
    simp

end Grafir.Shaper
