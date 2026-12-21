import Leanassay
import Grafir.Shaper

open Plausible Grafir.Shaper

/-! Generators of well-formed shaper inputs: raw nodes form a tree rooted at node 0 whose
children have larger indices, specs are mostly non-internal, and most decisions allow. -/

def pick (hi : Nat) : Gen Nat := do
  let x ← Gen.choose Nat 0 hi (Nat.zero_le _)
  pure x.val

def genFieldSpec : Gen FieldSpec := do
  let name ← Gen.elements ["a", "b", ""] (by decide)
  let isNonNull ← Gen.elements [true, false] (by decide)
  let isInternal ← Gen.elements [false, false, false, false, false, true] (by decide)
  pure ⟨name, isNonNull, isInternal⟩

def genRawNodes : Gen (Array RawNode) := do
  let n ← pick 6
  let mut nodes : Array RawNode := #[]
  for _ in [0:n+1] do
    let specIdx ← pick 4
    let valTag ← pick 5
    let isNull ← Gen.elements [false, false, false, false, true] (by decide)
    nodes := nodes.push ⟨specIdx, valTag, isNull, #[]⟩
  for j in [1:n+1] do
    let p ← pick (j - 1)
    nodes := nodes.modify p fun r => { r with children := r.children.push j }
  pure nodes

def genFieldSpecs : Gen (Array FieldSpec) := do
  let k ← pick 5
  let mut specs : Array FieldSpec := #[]
  for _ in [0:k+1] do
    specs := specs.push (← genFieldSpec)
  pure specs

def genAuth : Gen (Array AuthDecision) := do
  let k ← pick 8
  let mut auth : Array AuthDecision := #[]
  for _ in [0:k] do
    auth := auth.push (← Gen.elements [.allow, .allow, .allow, .silentMask, .denyError] (by decide))
  pure auth

@[instance_reducible] def noShrink {α : Type} : Shrinkable α := ⟨fun _ => []⟩

/- `Array.sampleableExt` takes precedence over an `Arbitrary (Array α)` instance, so the array
generators are `SampleableExt` instances. -/
set_option linter.deprecated false in
instance (priority := high) : SampleableExt (Array FieldSpec) :=
  @SampleableExt.mkSelfContained _ _ noShrink genFieldSpecs
set_option linter.deprecated false in
instance (priority := high) : SampleableExt (Array RawNode) :=
  @SampleableExt.mkSelfContained _ _ noShrink genRawNodes
set_option linter.deprecated false in
instance (priority := high) : SampleableExt (Array AuthDecision) :=
  @SampleableExt.mkSelfContained _ _ noShrink genAuth

instance (priority := high) : Arbitrary String := ⟨Gen.elements ["a", "b", ""] (by decide)⟩

-- leanassay shares one deadline across all laws for a mutant. Check the laws over the
-- whole result before laws whose premises require many draws.
set_option assay.maxSize 6 in
#assay Grafir.Shaper.shape Grafir.Shaper.nullTable Grafir.Shaper.fillNull Grafir.Shaper.nullStep
  Grafir.Shaper.walkAcc Grafir.Shaper.mkNodeFast using
  Grafir.Shaper.shape_nodes_size Grafir.Shaper.shape_dataNull
  Grafir.Shaper.shape_null_iff Grafir.Shaper.shape_visible_iff Grafir.Shaper.shape_children
  Grafir.Shaper.shape_error_recording Grafir.Shaper.shape_root_denied
  Grafir.Shaper.shape_denyError_records_error Grafir.Shaper.shape_silentMask_no_error
  Grafir.Shaper.shape_null_valTag Grafir.Shaper.shape_allow_value Grafir.Shaper.shape_root_visible
  Grafir.Shaper.shape_non_interference Grafir.Shaper.shape_internal_pruned
  Grafir.Shaper.shape_bubbling Grafir.Shaper.shape_non_null_records_error
  Grafir.Shaper.shape_non_null_invariant
