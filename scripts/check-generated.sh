#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$repo_root"

# Runtime code under src and the test-only batching model under test.
generated_dirs=(
  modules/grafir/src/grafir/generated
  modules/grafir/test/grafir/generated
)

# The generated code links against leanfran.runtime, so the runtime release in
# modules/grafir/deps.edn must be the release of the generator that the
# development shell (flake.lock) provides.
generator_version="$(leanfran --version | sed -n 's/^leanfran \([0-9][0-9.]*\).*/\1/p')"
runtime_version="$(sed -n 's/.*io\.github\.conao3\/leanfran {:mvn\/version "\([0-9][0-9.]*\)"}.*/\1/p' modules/grafir/deps.edn)"
if [ -z "$generator_version" ] || [ -z "$runtime_version" ]; then
  echo "check-generated: cannot read the leanfran generator or runtime version" >&2
  exit 1
fi
if [ "$generator_version" != "$runtime_version" ]; then
  echo "check-generated: leanfran generator $generator_version does not match runtime $runtime_version in modules/grafir/deps.edn" >&2
  exit 1
fi

tmp_dir="$(mktemp -d)"
trap 'rm -rf "$tmp_dir"' EXIT

sed \
  -e "s|output-dir = \"modules/|output-dir = \"$tmp_dir/modules/|" \
  -e "s|lake-dir = \"lean\"|lake-dir = \"$repo_root/lean\"|" \
  leanfran.toml > "$tmp_dir/leanfran.toml"

leanfran generate --dir "$tmp_dir" >/dev/null

for dir in "${generated_dirs[@]}"; do
  diff -ruN "$repo_root/$dir" "$tmp_dir/$dir"
  git diff --exit-code -- "$dir"
  test -z "$(git ls-files --others --exclude-standard -- "$dir")"
done
