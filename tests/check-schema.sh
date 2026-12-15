#!/bin/bash
# 로컬 임시 DB 전용. 원격 Supabase나 기존 DB에는 접속하지 않습니다.
set -euo pipefail
repo_dir="$(cd "$(dirname "$0")/.." && pwd)"
pg_bin=/opt/homebrew/bin
for program in initdb pg_ctl psql; do
  if [ ! -x "$pg_bin/$program" ]; then
    echo "필요한 로컬 실행 파일이 없습니다: $pg_bin/$program" >&2
    exit 1
  fi
done
scratch="$(mktemp -d "$repo_dir/tests/.postgres-check.XXXXXX")"
cleanup() {
  if [ -f "$scratch/data/postmaster.pid" ]; then
    if ! "$pg_bin/pg_ctl" -D "$scratch/data" -m immediate -w stop; then
      echo "임시 PostgreSQL 종료 실패: $scratch/data" >&2
      return 1
    fi
  fi
  rm -rf -- "$scratch"
}
trap cleanup EXIT
"$pg_bin/initdb" -D "$scratch/data" -U postgres --auth=trust --no-locale -E UTF8
if ! "$pg_bin/pg_ctl" -D "$scratch/data" -l "$scratch/postgres.log" \
  -o "-h 127.0.0.1 -p 55439 -c unix_socket_directories='' -c wal_level=logical" -w start; then
  cat "$scratch/postgres.log"
  exit 1
fi
psql_cmd=("$pg_bin/psql" -X -h 127.0.0.1 -p 55439 -U postgres -d postgres -v ON_ERROR_STOP=1)
"${psql_cmd[@]}" -f "$repo_dir/tests/schema-bootstrap.sql"
"${psql_cmd[@]}" -f "$repo_dir/supabase/schema.sql"
"${psql_cmd[@]}" -f "$repo_dir/supabase/schema.sql"
"${psql_cmd[@]}" -f "$repo_dir/tests/schema-check.sql"
