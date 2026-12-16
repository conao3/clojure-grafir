import Assay
import Grafir.Batching

open Plausible Grafir.Batching

/-! Executable laws exercise the reply forms, including malformed sequences outside the loader
contract, and a loader whose output depends on first-occurrence order. -/
namespace Audit.Batching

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

end Audit.Batching

open Audit.Batching

-- The missing-reply and group-error laws are proved above. The generated mutants
-- exercise the keyed and positional replies and the distribution of successful results.
set_option assay.failOnHole true in
#assay Grafir.Batching.normalize Grafir.Batching.resolveBatch using
  normalize_keyed normalize_positional normalize_wrong_length
  resolve_stable_order_and_duplicates resolve_keyed_missing resolve_wrong_length
