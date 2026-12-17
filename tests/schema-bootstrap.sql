-- tests/check-schema.sh가 만든 빈 로컬 클러스터에서만 실행합니다.
create role anon nologin;
create role authenticated nologin;
create role service_role nologin bypassrls;
create schema auth;
create schema extensions;
create extension pgcrypto with schema extensions;
create table auth.users (id uuid primary key, email text unique not null);
create function auth.uid() returns uuid language sql stable as $$
  select nullif(current_setting('request.jwt.claim.sub', true), '')::uuid;
$$;
grant usage on schema auth to anon, authenticated;
-- Supabase와 마찬가지로 기본 권한이 넓어도 schema.sql이 제한하는지 확인합니다.
alter default privileges in schema public grant all on tables to anon, authenticated, service_role;
alter default privileges in schema public grant all on functions to anon, authenticated, service_role;
create publication supabase_realtime;
insert into auth.users (id, email) values
  ('00000000-0000-0000-0000-000000000001', 'one@example.invalid'),
  ('00000000-0000-0000-0000-000000000002', 'two@example.invalid'),
  ('00000000-0000-0000-0000-000000000003', 'outsider@example.invalid');

-- 수집기 도입 전 스키마와 가짜 데이터를 먼저 만들어 실제 열 추가도 검사합니다.
create table public.members (
  user_id uuid primary key references auth.users(id),
  display_name text not null check (char_length(btrim(display_name)) between 1 and 100),
  created_at timestamptz not null default now()
);
create table public.devices (
  id uuid primary key default gen_random_uuid(),
  member_id uuid not null references public.members(user_id),
  label text not null check (char_length(btrim(label)) between 1 and 100),
  token_hash text not null unique,
  created_at timestamptz not null default now(),
  last_used_at timestamptz,
  revoked_at timestamptz
);
create table public.transactions (
  id uuid primary key default gen_random_uuid(),
  paid_on date not null,
  amount integer not null check (amount <> 0),
  merchant text not null default '' check (char_length(merchant) <= 100),
  category text not null check (category in ('grocery', 'other')),
  payer_id uuid not null references public.members(user_id),
  source text not null default 'manual' check (source in ('auto', 'manual')),
  device_id uuid references public.devices(id) on delete set null,
  external_id text,
  created_by uuid default auth.uid() references auth.users(id),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (device_id, external_id)
);
create function public.create_device(p_label text) returns text language sql as $$
  select 'obsolete-test-function'::text;
$$;
insert into public.members (user_id, display_name)
  values ('00000000-0000-0000-0000-000000000001', '하나');
insert into public.devices (id, member_id, label, token_hash) values
  ('10000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000001',
   '기존 테스트 폰', 'pre-collector-test-hash');
insert into public.transactions (id, paid_on, amount, merchant, category, payer_id, source, device_id, external_id) values
  ('20000000-0000-0000-0000-000000000001', '2026-01-10', 71290, '롯데마트 테스트점', 'grocery',
   '00000000-0000-0000-0000-000000000001', 'auto', '10000000-0000-0000-0000-000000000001', 'migration-test');
