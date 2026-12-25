# AGENTS.md

## Design documents

Read both before changing code:

- [CHARTER.md](CHARTER.md) defines the product purpose and invariants.
- [REQUIREMENTS.md](REQUIREMENTS.md) defines the user-facing behavior the packages must satisfy.

Choose the internal structure, IR shapes, and where to use Lean proofs or Clojure tests. Preserve the Charter invariants, satisfy the Requirements, and pass `make check`. [docs/architecture.md](docs/architecture.md) describes the current implementation.

## Conventions

- Documentation, code comments, test names, and commit messages are in English.
- Do not use em dashes or middle dots in prose, code comments, or documentation; separate prose clauses with commas, colons, parentheses, or `/`.
- Target platform is JVM Clojure 1.12.x on JDK 25 with `deps.edn`, `kaocha`, `clj-kondo`, and `cljstyle`. Nix (`flake.nix`) provides the development shell and formatters.
- The stable API is `grafir.core`, `grafir.auth`, `grafir.adapter`, `grafir.http`, and `grafir.pg.core`. The `api-test` snapshots pin it. Update the snapshot and add a `CHANGELOG.md` entry when it changes; mark other new namespaces `^:no-doc`.
- Add public error codes and `:grafir/error` keywords to `grafir.error` and `docs/errors.md` together; `grafir.error-test` compares them.
- Keep `modules/grafir/` completely free of JDBC or PostgreSQL dependencies; database logic belongs exclusively in `modules/grafir-pg/`.
- Commit directly to `master` in verified logical units after `make check` passes.

## Lean, `leanfran`, and `audit/`

- Core verified decision logic lives in the Lake package `lean/` (package `grafir`, modules `Grafir.*`) and uses flat integer-indexed arrays (`Array` + `Nat` IDs) so `deriving DecidableEq`, structural termination proofs, and full `leanassay` mutant coverage work cleanly.
- `leanfran.toml` compiles the Lean modules into `modules/grafir/src/grafir/generated/`, and the test-only batching model into `modules/grafir/test/grafir/generated/`, via `leanfran generate`. Generated files are committed and never edited by hand. `make check-generated` regenerates them in a temporary directory and verifies zero diff and zero untracked files. It also requires the `io.github.conao3/leanfran` runtime version in `modules/grafir/deps.edn` to equal the generator version, so update both together. Run `make generate` to update them.
- `audit/` is a separate Lake package requiring `../lean` by path and `lean-leanassay` by commit. Every generated function called from Clojure has a `#assay` audit entry in `audit/Audit/*.lean` with zero `HOLE` findings. Any change to a Lean function or theorem updates its `#assay` audit and runs `make audit`.

| Function | Called from | Theorems | `#assay` |
|---|---|---|---|
| `Grafir.Cycle.hasCycle`, `acyclicBound`, `step`, `reach` | `grafir.kernel` (fragment & input-object validation) | `hasCycle_sound`, `hasCycle_complete`, `hasCycle_exact`, `acyclic_bound`, `hasCycle_empty`, `hasCycle_self_loop`, `hasCycle_edge_back`, `hasCycle_no_edges` | `audit/Audit/Cycle.lean`: 15 mutants, 10 killed, 0 holes, 0 untested, 5 stillborn |
| `Grafir.Cost.costBound`, `costWith` | `grafir.kernel` (`grafir.plan`) | `costBound_sound`, `costBound_attained`, `costBound_mono`, `costBound_ge_self`, `costBound_leaf` | `audit/Audit/Cost.lean`: 19 mutants, 13 killed, 0 holes, 0 untested, 6 stillborn |
| `Grafir.Shaper.shape`, `nullTable`, `fillNull`, `nullStep`, `walkAcc`, `mkNodeFast` | `grafir.kernel` (`grafir.exec`) | `shape_eq` (`shape = shapeSpec`, the specification built from `nullAt`, `walk`, `mkNode`), `shape_non_interference`, `shape_internal_pruned`, `shape_non_null_invariant`, `shape_bubbling`, `shape_error_recording`, `shape_null_iff`, `shape_visible_iff`, `shape_children`, `shape_silentMask_no_error`, `shape_denyError_records_error`, `shape_non_null_records_error`, `shape_dataNull`, `shape_root_visible`, `shape_root_denied` | `audit/Audit/Shaper.lean`: 63 mutants, 45 killed, 0 holes, 0 untested, 5 equivalent, 0 timed out, 13 stillborn |
| `Grafir.Batching.normalize`, `resolveBatch` | Lean model of `grafir.exec` read batching | `resolveBatch_eq`, `shape_resolveBatch_eq` | `audit/Audit/Batching.lean`: 12 mutants, 5 killed, 0 holes, 0 untested, 7 stillborn |
| `Grafir.Batching.requestKeys`, `resolveReply` | `grafir.batching-model-test` (test classpath only) | `resolveReply_eq` and its executable laws | `audit/Audit/Batching.lean`: 7 mutants, 7 killed, 0 holes, 0 untested |

`resolveReply` is the monomorphic form of `resolveBatch` that `leanfran` can generate. The property test compares it with the batch path of `grafir.exec`. The loader contract is described in [docs/optimization.md](docs/optimization.md).

## Commands

- `nix develop`: development shell with JDK 25, Clojure, `clj-kondo`, `cljstyle`, Lean 4, `leanfran`, `leankeel`, PostgreSQL, and Node.js.
- `make check-fast`: `nix fmt -- --ci`, `lake -d lean build --wfail`, `leankeel` proof-hygiene checks for `lean/` using `lean/leankeel.toml`, `make check-generated`, `clj-kondo`, `cljstyle check`, and `kaocha` unit + `test.check` suites for `grafir` and `grafir-pg` (unit).
- `make check` runs `make check-fast`, `make test-oracle`, `make test-pg`, `make check-examples`, and `make test-otel`. CI runs `nix develop -c make check`, `nix develop -c make audit`, `nix develop -c make check-contracts`, and `nix develop -c make jar`.
- `make check-contracts`: runs the Clantic integration contract suite in `examples/contracts/`.
- `make check-cljsound`: runs optional static type checks with `cljsound` against `examples/contracts/`.
- `make playground`: starts the local loopback Playground server (`playground/server.clj`).
- `make jar`: builds library JARs for `grafir` and `grafir-pg` via `tools.build`.
- `make generate`: rebuilds `lean/` and runs `leanfran generate`.
- `make audit`: runs `lake -d audit build --wfail` (`leanassay` mutation audit).
- `make test-pg`: runs PostgreSQL integration tests against an ephemeral local PostgreSQL instance.
- `make test-oracle`: runs differential tests comparing `grafir` against `graphql-js` (`test-oracle/`).
- `make format`: runs `nix fmt` and `cljstyle fix` (excluding generated Lean output).

## Release

Rename the `Unreleased` heading of `CHANGELOG.md` to the next version, then dispatch the Release workflow from `master`. It bumps the version, runs the checks, pushes the commit and tag, deploys both JARs to Clojars, and creates the GitHub Release.

If a job fails after the tag was pushed, choose **Re-run failed jobs** on that workflow run and do not dispatch a new one, which would bump the version again. `make deploy` skips an artifact whose version Clojars already serves, so a run that published only `grafir` continues with `grafir-pg`, and the last job keeps an existing GitHub Release. `clojure -T:build unpublished` prints the artifacts that are still missing. If the tagged source itself is broken, fix it on `master` and release the next version, because Clojars versions and tags are immutable.
