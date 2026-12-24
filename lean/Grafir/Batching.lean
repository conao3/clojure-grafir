import Grafir.Shaper

/-! A model of one read group after authorization, at fixed resolver, arguments, and context.
Each occurrence may carry its own path and metadata. Only the inputs to the loader are deduplicated. -/
namespace Grafir.Batching
inductive Reply (Key Value : Type) where
  | missing
  | keyed (entries : List (Key × Option Value))
  | positional (values : List (Option Value))
  deriving Repr, DecidableEq

/-- Normalize the three accepted reply forms. A positional reply with the wrong length is a
group failure, as is an exception raised by the loader before it returns a reply. -/
def normalize (mismatch : Error) (keys : List Key) (reply : Reply Key Value) :
    Except Error (List (Key × Option Value)) :=
  match reply with
  | .missing => .ok []
  | .keyed entries => .ok entries
  | .positional values =>
    if values.length = keys.length then .ok (keys.zip values) else .error mismatch

/-- Model `distinct` followed by one loader call and a lookup at every original occurrence.
An absent entry and an explicit missing value both yield `ok none`. -/
def resolveBatch [BEq Key] (key : Slot → Key) (mismatch : Error)
    (load : List Key → Except Error (Reply Key Value)) (slots : List Slot) :
    List (Except Error (Option Value)) :=
  let keys := (slots.map key).eraseDups
  match (load keys).bind (normalize mismatch keys) with
  | .error err => slots.map fun _ => .error err
  | .ok entries =>
    slots.map fun slot =>
      match entries.lookup (key slot) with
      | some value => .ok value
      | none => .ok none

/-- Contract on the loader's raw reply, for the exact keys it receives. Positional values must
correspond to those keys in request order. A group failure is equivalent only if every requested
key would produce that same error. A malformed reply is outside this contract. -/
def Agrees [BEq Key] (resolve : Key → Except Error (Option Value)) (keys : List Key) :
    Except Error (Reply Key Value) → Prop
  | .error err => ∀ k ∈ keys, resolve k = .error err
  | .ok .missing => ∀ k ∈ keys, resolve k = .ok none
  | .ok (.keyed entries) => ∀ k ∈ keys, resolve k = .ok ((entries.lookup k).getD none)
  | .ok (.positional values) =>
    ∃ read : Key → Option Value, values = keys.map read ∧
      ∀ k ∈ keys, resolve k = .ok (read k)

private theorem lookup_zip_map [BEq Key] [LawfulBEq Key] (read : Key → Option Value)
    {keys : List Key} {k : Key} (member : k ∈ keys) :
    (keys.zip (keys.map read)).lookup k = some (read k) := by
  induction keys with
  | nil => simp at member
  | cons first rest ih =>
    by_cases same : k = first
    · subst first
      simp
    · have inRest : k ∈ rest := (List.mem_cons.mp member).resolve_left same
      have different : (k == first) = false := by simpa using same
      simp [List.lookup_cons, different, ih inRest]

/-- Equality is pointwise in the original occurrence list, including repeated keys, missing
values, and failures. The contract is required only for the loader call this group makes. -/
theorem resolveBatch_eq [BEq Key] [LawfulBEq Key] (key : Slot → Key) (mismatch : Error)
    (load : List Key → Except Error (Reply Key Value)) (slots : List Slot)
    (resolve : Key → Except Error (Option Value))
    (agrees : Agrees resolve (slots.map key).eraseDups (load (slots.map key).eraseDups)) :
    resolveBatch key mismatch load slots = slots.map (resolve ∘ key) := by
  unfold resolveBatch
  dsimp only
  have requested : ∀ slot ∈ slots, key slot ∈ (slots.map key).eraseDups :=
    fun _ member => List.mem_eraseDups.mpr (List.mem_map_of_mem member)
  cases response : load (slots.map key).eraseDups <;> rw [response] at agrees
  case error err =>
    exact List.map_congr_left fun slot member => (agrees (key slot) (requested slot member)).symm
  case ok reply =>
    cases reply with
    | missing =>
      exact List.map_congr_left fun slot member => (agrees (key slot) (requested slot member)).symm
    | keyed entries =>
      apply List.map_congr_left
      intro slot member
      have agreed := agrees (key slot) (requested slot member)
      cases found : entries.lookup (key slot) <;> rw [found] at agreed <;> exact agreed.symm
    | positional values =>
      obtain ⟨read, rfl, pointwise⟩ := agrees
      simp only [normalize, List.length_map, ↓reduceIte, Except.bind]
      apply List.map_congr_left
      intro slot member
      rw [lookup_zip_map read (requested slot member)]
      exact (pointwise (key slot) (requested slot member)).symm

/-! Executable instance over natural-number keys, values, and error codes. `leanfran` generates it
for the JVM test suite, which compares the executor's batch path against this model. -/

/-- The keys one batch call requests: the distinct slot keys in first-seen order. -/
def requestKeys (slots : List Nat) : List Nat :=
  slots.eraseDups

/-- `resolveBatch` for a loader that has already answered `requestKeys slots` with `reply`. -/
def resolveReply (mismatch : Nat) (reply : Except Nat (Reply Nat Nat)) (slots : List Nat) :
    List (Except Nat (Option Nat)) :=
  resolveBatch id mismatch (fun _ => reply) slots

/-- The executable instance is `resolveBatch` at the identity key function. -/
theorem resolveReply_eq (mismatch : Nat) (load : List Nat → Except Nat (Reply Nat Nat))
    (slots : List Nat) :
    resolveReply mismatch (load (requestKeys slots)) slots = resolveBatch id mismatch load slots := by
  simp [resolveReply, requestKeys, resolveBatch]

/-- Inputs to the actual Lean shaper and the executor's separate field-error side channel. -/
structure ShapeInput (FieldErrors : Type) where
  specs : Array Shaper.FieldSpec
  raw : Array Shaper.RawNode
  auth : Array Shaper.AuthDecision
  root : Nat
  fieldErrors : FieldErrors

/-- Both strategies feed the same occurrence list and results to the same deterministic
assembler. It can check list limits per occurrence, attach paths to errors, and lower the raw
tree. Equality includes the shaper's visibility, bubbling and errors, plus the side channel. -/
theorem shape_resolveBatch_eq [BEq Key] [LawfulBEq Key] (key : Slot → Key) (mismatch : Error)
    (load : List Key → Except Error (Reply Key Value)) (slots : List Slot)
    (resolve : Key → Except Error (Option Value))
    (agrees : Agrees resolve (slots.map key).eraseDups (load (slots.map key).eraseDups))
    (assemble : List Slot → List (Except Error (Option Value)) → ShapeInput FieldErrors) :
    let observe := fun input : ShapeInput FieldErrors =>
      (Shaper.shape input.specs input.raw input.auth input.root, input.fieldErrors)
    observe (assemble slots (resolveBatch key mismatch load slots)) =
      observe (assemble slots (slots.map (resolve ∘ key))) := by
  rw [resolveBatch_eq key mismatch load slots resolve agrees]

/-! Executable laws exercise the reply forms, including malformed sequences outside the loader
contract, and a loader whose output depends on first-occurrence order. -/

theorem normalize_missing (keys : List Nat) :
    normalize 1 keys (.missing : Reply Nat Nat) = .ok [] := rfl

theorem normalize_keyed (keys : List Nat) (entries : List (Nat × Option Nat)) :
    normalize 1 keys (.keyed entries) = .ok entries := rfl

theorem normalize_positional (keys : List Nat) (value : Option Nat) :
    normalize 1 keys (.positional (keys.map fun _ => value)) =
      .ok (keys.zip (keys.map fun _ => value)) := by
  simp [normalize]

theorem normalize_wrong_length (keys : List Nat) (value : Option Nat) :
    normalize 1 keys (.positional (value :: keys.map fun _ => value)) = .error 1 := by
  simp [normalize]

theorem resolve_stable_order_and_duplicates (value : Nat) :
    resolveBatch id 1
      (fun keys =>
        if keys = [3, 1, 2] then .ok (.positional [some value, none, some (value + 1)])
        else .error 2)
      [3, 1, 3, 2, 1] =
      [.ok (some value), .ok none, .ok (some value), .ok (some (value + 1)), .ok none] := rfl

theorem resolve_keyed_missing (value : Nat) :
    resolveBatch id 1
      (fun _ => .ok (.keyed [(3, none), (2, some value)])) [1, 2, 3, 2] =
      [.ok none, .ok (some value), .ok none, .ok (some value)] := rfl

theorem resolve_group_error (err : Nat) :
    resolveBatch id 1
      (fun _ => (.error err : Except Nat (Reply Nat Nat))) [3, 1, 3] =
      [.error err, .error err, .error err] := rfl

theorem resolve_wrong_length (err : Nat) :
    resolveBatch id err
      (fun _ => .ok (.positional [none] : Reply Nat Nat)) [3, 1, 3] =
      [.error err, .error err, .error err] := rfl

theorem requestKeys_first_seen :
    requestKeys [3, 1, 3, 2, 1] = [3, 1, 2] := rfl

theorem resolveReply_positional (value : Nat) :
    resolveReply 1 (.ok (.positional [some value, none, some (value + 1)])) [3, 1, 3, 2, 1] =
      [.ok (some value), .ok none, .ok (some value), .ok (some (value + 1)), .ok none] := rfl

theorem resolveReply_keyed (value : Nat) :
    resolveReply 1 (.ok (.keyed [(3, none), (2, some value)])) [1, 2, 3, 2] =
      [.ok none, .ok (some value), .ok none, .ok (some value)] := rfl

theorem resolveReply_wrong_length (err : Nat) :
    resolveReply err (.ok (.positional [none])) [3, 1, 3] =
      [.error err, .error err, .error err] := rfl

theorem resolveReply_group_error (err : Nat) :
    resolveReply 1 (.error err) [3, 1, 3] = [.error err, .error err, .error err] := rfl

end Grafir.Batching
