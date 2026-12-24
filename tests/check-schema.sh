#!/bin/bash
# 로컬 임시 DB 전용. 원격 Supabase나 기존 DB에는 접속하지 않습니다.
set -euo pipefail
export LC_ALL="${LC_ALL:-en_US.UTF-8}"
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
# 새 표에도 데이터를 넣어 재실행이 영수증·숨김 상태·송금·근무 기록을 보존하는지 확인합니다.
"${psql_cmd[@]}" <<'SQL'
insert into public.purchase_receipts (transaction_id, device_id, source, store_label, purchased_at,
  items_total, discount_total, delivery_fee, adjust_total, paid_amount, receipt_key, dismissed_at)
values ('20000000-0000-0000-0000-000000000001', '10000000-0000-0000-0000-000000000001',
  'lottemart', '롯데마트 테스트점', '2026-01-10T18:30:00+09:00', 90480, 21994, 0, -6, 68480,
  repeat('e', 64), '2026-01-10T19:00:00+09:00');
insert into public.purchase_items (transaction_id, line_no, kind, name, amount, applies_to) values
  ('20000000-0000-0000-0000-000000000001', 1, 'item', '테스트 품목 합계', 90480, null),
  ('20000000-0000-0000-0000-000000000001', 2, 'discount', '테스트 할인 합계', -21994, 1),
  ('20000000-0000-0000-0000-000000000001', 3, 'adjust', '단수할인', -6, null);
select public.add_member('two@example.invalid', '둘');
insert into public.transfers (id, sent_on, amount, from_member, to_member, memo, created_by, created_at)
values ('50000000-0000-0000-0000-000000000001', '2026-01-10', 250000,
  '00000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-000000000001',
  '재실행 보존 시험', '00000000-0000-0000-0000-000000000002', '2026-01-10T19:00:00+09:00');
insert into public.work_days (work_date, kind, leaves, read_at, device_id)
values ('2000-01-01', 'none', '[{"all_day":true}]', '2000-01-02T09:00:00+09:00',
  '10000000-0000-0000-0000-000000000001');
-- 이전에 열 단위 권한이 있었더라도 재실행하면 회수해야 합니다.
grant select (leaves), update (start_at) on public.work_days to anon, authenticated;
grant update (memo) on public.transfers to authenticated;
-- 사진 기능이 없던 장부에 열을 추가하는 과정도 시험합니다.
alter table public.purchase_receipts drop column photo_count;
SQL
"${psql_cmd[@]}" -f "$repo_dir/supabase/schema.sql"
"${psql_cmd[@]}" -f "$repo_dir/tests/schema-check.sql"
