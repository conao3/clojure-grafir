#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$repo_root"

tmp_dir="$(mktemp -d /tmp/grafir-pg-XXXXXX)"
pg_data="$tmp_dir/pgdata"
pg_sock="$tmp_dir/sock"
mkdir -p "$pg_sock"

cleanup() {
  if [ -d "$pg_data" ]; then
    pg_ctl -D "$pg_data" -m immediate stop >/dev/null 2>&1 || true
  fi
  rm -rf "$tmp_dir"
}
trap cleanup EXIT

pg_port="$(node -e "const s = require('net').createServer().listen(0, '127.0.0.1', () => { console.log(s.address().port); s.close(); });")"

initdb -D "$pg_data" -U postgres --auth=trust --no-locale --encoding=UTF8 >/dev/null
pg_ctl -D "$pg_data" -l "$tmp_dir/postgres.log" -o "-p $pg_port -k $pg_sock -c listen_addresses=127.0.0.1" start >/dev/null

createdb -h 127.0.0.1 -p "$pg_port" -U postgres grafir_test

export GRAFIR_PG_HOST=127.0.0.1
export GRAFIR_PG_PORT="$pg_port"
export GRAFIR_PG_DB=grafir_test
export GRAFIR_PG_USER=postgres
export GRAFIR_PG_PASSWORD=""

clojure -M:test-pg
