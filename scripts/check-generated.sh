#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$repo_root"

tmp_dir="$(mktemp -d)"
trap 'rm -rf "$tmp_dir"' EXIT

sed "s|output-dir = \"modules/grafir/src\"|output-dir = \"$tmp_dir/src\"|" leanfran.toml > "$tmp_dir/leanfran.toml"
sed -i "s|lake-dir = \"lean\"|lake-dir = \"$repo_root/lean\"|" "$tmp_dir/leanfran.toml"

leanfran generate --dir "$tmp_dir" >/dev/null

diff -ruN "$repo_root/modules/grafir/src/grafir/generated" "$tmp_dir/src/grafir/generated"

git diff --exit-code -- modules/grafir/src/grafir/generated
test -z "$(git ls-files --others --exclude-standard -- modules/grafir/src/grafir/generated)"
