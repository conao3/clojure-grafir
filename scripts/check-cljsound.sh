#!/usr/bin/env bash
set -euo pipefail

tool="${CLJSOUND:-cljsound}"
source_file=examples/contracts/src/leaderboard/player.clj
mkdir -p .claude-dev/scratch
scratch="$(mktemp -d .claude-dev/scratch/cljsound.XXXXXX)"
trap 'rm -rf "$scratch"' EXIT
"$tool" check "$source_file" --output text
sed 's/(:score value)/(:scroe value)/' "$source_file" > "$scratch/typo.clj"
if "$tool" check "$scratch/typo.clj" --output text > "$scratch/log" 2>&1; then
  echo "Expected a diagnostic for :scroe" >&2
  exit 1
fi
cat "$scratch/log"
grep -q 'definite-type-error.*inc.*Nil' "$scratch/log"
