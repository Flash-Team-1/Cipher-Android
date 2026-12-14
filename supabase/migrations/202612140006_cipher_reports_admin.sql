-- Cipher reports + admin moderation (additive). Cipher Supabase only.
-- Reports reach the owner via admin inbox in-app (official account).
-- No email/push notification infra yet: owner checks inbox / realtime.

alter table public.cipher_profiles
  add column if not exists is_banned boolean not null default false;

create table if not exists public.cipher_reports (
  id uuid primary key default gen_random_uuid(),
  reporter_id uuid not null references auth.users(id) on delete cascade,
  target_type text not null check (target_type in ('user','message','sticker_pack','group')),
  target_id text not null,
  reason text,
  status text not null default 'open' check (status in ('open','dismissed','actioned')),
  created_at timestamptz not null default now(),
  unique (reporter_id, target_type, target_id)
);
create index if not exists cipher_reports_status_idx on public.cipher_reports(status, created_at desc);
alter table public.cipher_reports enable row level security;
drop policy if exists cipher_reports_insert_own on public.cipher_reports;
create policy cipher_reports_insert_own on public.cipher_reports
  for insert to authenticated with check (reporter_id = (select auth.uid()));
drop policy if exists cipher_reports_read_official on public.cipher_reports;
create policy cipher_reports_read_official on public.cipher_reports
  for select to authenticated using ((select private.is_cipher_official()));
drop policy if exists cipher_reports_update_official on public.cipher_reports;
create policy cipher_reports_update_official on public.cipher_reports
  for update to authenticated
  using ((select private.is_cipher_official()))
  with check ((select private.is_cipher_official()));
grant select, insert, update on public.cipher_reports to authenticated;

-- Banned users cannot send messages (enforced in RLS send policy).
drop policy if exists cipher_messages_send_member on public.cipher_messages;
create policy cipher_messages_send_member on public.cipher_messages
  for insert to authenticated with check (
    sender_id = (select auth.uid())
    and (select private.is_cipher_conversation_member(conversation_id))
    and not exists (
      select 1 from public.cipher_profiles p
      where p.user_id = (select auth.uid()) and p.is_banned
    )
    and (
      sender_id = (select official_user_id from public.cipher_official_config where id = true)
      or not exists (
        select 1 from public.cipher_conversation_members m
        where m.conversation_id = cipher_messages.conversation_id
          and m.user_id = (select official_user_id from public.cipher_official_config where id = true)
      )
    )
  );

-- Admin actions (official account only).
create or replace function public.cipher_admin_set_banned(p_user_id uuid, p_banned boolean)
returns void language plpgsql security definer set search_path = ''
as $$
begin
  if not (select private.is_cipher_official()) then
    raise exception 'Only the official Cipher account can moderate' using errcode = '42501';
  end if;
  update public.cipher_profiles set is_banned = p_banned where user_id = p_user_id;
end;
$$;
revoke all on function public.cipher_admin_set_banned(uuid, boolean) from public, anon;
grant execute on function public.cipher_admin_set_banned(uuid, boolean) to authenticated;

create or replace function public.cipher_admin_set_report_status(p_report_id uuid, p_status text)
returns void language plpgsql security definer set search_path = ''
as $$
begin
  if not (select private.is_cipher_official()) then
    raise exception 'Only the official Cipher account can moderate' using errcode = '42501';
  end if;
  if p_status not in ('open','dismissed','actioned') then raise exception 'Invalid status'; end if;
  update public.cipher_reports set status = p_status where id = p_report_id;
end;
$$;
revoke all on function public.cipher_admin_set_report_status(uuid, text) from public, anon;
grant execute on function public.cipher_admin_set_report_status(uuid, text) to authenticated;

-- Realtime so the admin inbox can update live.
do $$
begin
  if not exists (select 1 from pg_publication_tables where pubname='supabase_realtime' and schemaname='public' and tablename='cipher_reports') then
    alter publication supabase_realtime add table public.cipher_reports;
  end if;
end $$;
