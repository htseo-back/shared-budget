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
