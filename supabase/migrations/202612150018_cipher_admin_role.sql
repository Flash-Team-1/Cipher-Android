-- Separate Cipher Admin access from the written official-account label.
-- is_verified = blue badge. is_official_label = written official label.
-- is_admin = may sign in to Cipher Admin and use admin RPCs.
-- Only the configured official account (cipher.81) can grant/remove admin;
-- authorized admins cannot grant admin to themselves or anyone else, and
-- the official account always keeps admin access.

alter table public.cipher_profiles
  add column if not exists is_admin boolean not null default false;

update public.cipher_profiles p
set is_admin = true
where p.is_official
   or p.user_id in (
     select official_user_id from public.cipher_official_config where id = true
   );

create or replace function private.is_cipher_admin()
returns boolean
language sql
stable
security definer
set search_path = ''
as $$
  select (select private.is_cipher_official())
      or exists (
        select 1 from public.cipher_profiles
        where user_id = (select auth.uid())
          and is_admin
          and not is_banned
      );
$$;

-- Guard: admin/official flags are owner-only; the other moderation flags
-- require an authorized admin. A direct profile update can never self-grant.
create or replace function private.cipher_guard_profile_flags()
returns trigger
language plpgsql
set search_path = ''
as $$
begin
  if (select auth.uid()) is not null
     and (new.is_admin is distinct from old.is_admin
       or new.is_official is distinct from old.is_official)
     and not (select private.is_cipher_official()) then
    raise exception 'Admin access is controlled by the official Cipher account'
      using errcode = '42501';
  end if;
  if (select auth.uid()) is not null
     and not (select private.is_cipher_admin())
     and (new.is_verified is distinct from old.is_verified
       or new.is_banned is distinct from old.is_banned
       or new.is_official_label is distinct from old.is_official_label) then
    raise exception 'Verification flags are controlled by Cipher' using errcode = '42501';
  end if;
  return new;
end;
$$;

drop trigger if exists cipher_profiles_guard_flags on public.cipher_profiles;
create trigger cipher_profiles_guard_flags
  before update of is_verified, is_banned, is_official, is_official_label, is_admin
  on public.cipher_profiles
  for each row execute function private.cipher_guard_profile_flags();

create or replace function public.cipher_admin_set_admin(p_user_id uuid, p_admin boolean)
returns void
language plpgsql
security definer
set search_path = ''
as $$
declare
  v_official uuid;
begin
  if not (select private.is_cipher_official()) then
    raise exception 'Only the official Cipher account can change Admin access'
      using errcode = '42501';
  end if;
  select official_user_id into v_official
  from public.cipher_official_config where id = true;
  if p_user_id = v_official and not coalesce(p_admin, false) then
    raise exception 'The official Cipher account always keeps Admin access'
      using errcode = '42501';
  end if;
  update public.cipher_profiles
  set is_admin = coalesce(p_admin, false)
  where user_id = p_user_id;
  if not found then raise exception 'Profile not found'; end if;
end;
$$;

revoke all on function public.cipher_admin_set_admin(uuid, boolean) from public, anon;
grant execute on function public.cipher_admin_set_admin(uuid, boolean) to authenticated;

-- Authorized admins use the same moderation RPCs as the official account.
create or replace function public.cipher_admin_set_verified(p_user_id uuid, p_verified boolean)
returns void language plpgsql security definer set search_path = ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  update public.cipher_profiles set is_verified = p_verified where user_id = p_user_id;
  if not found then raise exception 'Profile not found'; end if;
end;
$$;

create or replace function public.cipher_admin_set_official_label(p_user_id uuid, p_label boolean)
returns void language plpgsql security definer set search_path = ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  update public.cipher_profiles set is_official_label = p_label where user_id = p_user_id;
  if not found then raise exception 'Profile not found'; end if;
end;
$$;

create or replace function public.cipher_admin_set_banned(p_user_id uuid, p_banned boolean)
returns void language plpgsql security definer set search_path = ''
as $$
declare v_official uuid;
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  select official_user_id into v_official
  from public.cipher_official_config where id = true;
  if p_user_id = v_official then
    raise exception 'The official Cipher account cannot be banned' using errcode = '42501';
  end if;
  update public.cipher_profiles set is_banned = p_banned where user_id = p_user_id;
  if not found then raise exception 'Profile not found'; end if;
end;
$$;

create or replace function public.cipher_admin_set_can_contact_official(p_user_id uuid, p_allowed boolean)
returns void language plpgsql security definer set search_path = ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  update public.cipher_profiles set can_contact_official = p_allowed where user_id = p_user_id;
  if not found then raise exception 'Profile not found'; end if;
end;
$$;

create or replace function public.cipher_admin_set_report_status(p_report_id uuid, p_status text)
returns void language plpgsql security definer set search_path = ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  if p_status not in ('open', 'dismissed', 'actioned') then
    raise exception 'Invalid status';
  end if;
  update public.cipher_reports set status = p_status where id = p_report_id;
end;
$$;

-- Announcements still arrive from the official account; an authorized
-- admin may compose/send them from Cipher Admin.
create or replace function public.cipher_official_announce(p_text text)
returns integer
language plpgsql
security definer
set search_path = ''
as $$
declare
  v_official uuid;
  v_count integer := 0;
  v_conv record;
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  select official_user_id into v_official
  from public.cipher_official_config where id = true;
  if v_official is null then raise exception 'Official account is not configured'; end if;
  if p_text is null or length(trim(p_text)) = 0 then raise exception 'Empty announcement'; end if;
  for v_conv in
    select c.id from public.cipher_conversations c
    join public.cipher_conversation_members m
      on m.conversation_id = c.id and m.user_id = v_official
    where c.kind = 'direct'
  loop
    insert into public.cipher_messages(
      conversation_id, sender_id, sender_device_id, client_message_id,
      ciphertext, protocol_version, kind)
    values (
      v_conv.id, v_official, 1, 'announce-' || gen_random_uuid()::text,
      encode(convert_to(
        jsonb_build_object('cipher_welcome', true, 'text', p_text)::text, 'utf8'), 'base64'),
      2, 'welcome');
    v_count := v_count + 1;
  end loop;
  return v_count;
end;
$$;

-- Patch announce_v2's guard in place (body otherwise unchanged).
do $$
declare v_def text;
begin
  select pg_get_functiondef(oid) into v_def
  from pg_proc
  where pronamespace = 'public'::regnamespace
    and proname = 'cipher_official_announce_v2';
  if v_def is not null then
    v_def := replace(
      v_def,
      'if v_official is null or (select auth.uid())<>v_official then',
      'if v_official is null or not (select private.is_cipher_admin()) then');
    v_def := replace(
      v_def,
      'raise exception ''Only the official Cipher account can announce''',
      'raise exception ''Cipher Admin access required''');
    execute v_def;
  end if;
end $$;

-- RLS: reports + sticker moderation follow Admin access, not the label.
drop policy if exists cipher_reports_read_official on public.cipher_reports;
create policy cipher_reports_read_admin on public.cipher_reports
  for select to authenticated using ((select private.is_cipher_admin()));
drop policy if exists cipher_reports_update_official on public.cipher_reports;
create policy cipher_reports_update_admin on public.cipher_reports
  for update to authenticated
  using ((select private.is_cipher_admin()))
  with check ((select private.is_cipher_admin()));

drop policy if exists cipher_sticker_reports_read_official on public.cipher_sticker_reports;
create policy cipher_sticker_reports_read_admin on public.cipher_sticker_reports
  for select to authenticated using ((select private.is_cipher_admin()));

drop policy if exists cipher_sticker_packs_read on public.cipher_sticker_packs;
create policy cipher_sticker_packs_read on public.cipher_sticker_packs
  for select to authenticated
  using (is_published or (select private.is_cipher_admin()));
drop policy if exists cipher_sticker_packs_write_own on public.cipher_sticker_packs;
create policy cipher_sticker_packs_write_own on public.cipher_sticker_packs
  for all to authenticated
  using (created_by = (select auth.uid()) or (select private.is_cipher_admin()))
  with check (created_by = (select auth.uid()) or (select private.is_cipher_admin()));

drop policy if exists cipher_stickers_read on public.cipher_stickers;
create policy cipher_stickers_read on public.cipher_stickers
  for select to authenticated
  using (exists (
    select 1 from public.cipher_sticker_packs p
    where p.id = cipher_stickers.pack_id
      and (p.is_published or (select private.is_cipher_admin()))
  ));
drop policy if exists cipher_stickers_write_pack_owner on public.cipher_stickers;
create policy cipher_stickers_write_pack_owner on public.cipher_stickers
  for all to authenticated
  using (exists (
    select 1 from public.cipher_sticker_packs p
    where p.id = cipher_stickers.pack_id
      and (p.created_by = (select auth.uid()) or (select private.is_cipher_admin()))
  ))
  with check (exists (
    select 1 from public.cipher_sticker_packs p
    where p.id = cipher_stickers.pack_id
      and (p.created_by = (select auth.uid()) or (select private.is_cipher_admin()))
  ));

drop policy if exists cipher_stickers_owner_write on storage.objects;
create policy cipher_stickers_owner_write on storage.objects
  for all to authenticated
  using (bucket_id = 'cipher-stickers' and (
    (storage.foldername(name))[1] = (select auth.uid())::text
    or (select private.is_cipher_admin())))
  with check (bucket_id = 'cipher-stickers' and (
    (storage.foldername(name))[1] = (select auth.uid())::text
    or (select private.is_cipher_admin())));

drop policy if exists cipher_announcements_write on storage.objects;
create policy cipher_announcements_write on storage.objects
  for insert to authenticated
  with check (bucket_id = 'cipher-announcements'
    and (select private.is_cipher_admin()));
drop policy if exists cipher_announcements_update on storage.objects;
create policy cipher_announcements_update on storage.objects
  for update to authenticated
  using (bucket_id = 'cipher-announcements'
    and (select private.is_cipher_admin()))
  with check (bucket_id = 'cipher-announcements'
    and (select private.is_cipher_admin()));
drop policy if exists cipher_announcements_delete on storage.objects;
create policy cipher_announcements_delete on storage.objects
  for delete to authenticated
  using (bucket_id = 'cipher-announcements'
    and (select private.is_cipher_admin()));

-- Corrective: cipher_conversations.created_by is NOT NULL, so account
-- deletion transfers creator attribution instead of nulling it.
do $$
declare v_def text;
begin
  select pg_get_functiondef(oid) into v_def
  from pg_proc
  where pronamespace = 'public'::regnamespace
    and proname = 'cipher_delete_my_account';
  if v_def is not null then
    v_def := replace(
      v_def,
      'update public.cipher_conversations set created_by = null
  where created_by = v_uid;',
      'update public.cipher_conversations c
  set created_by = coalesce(
    (select m.user_id from public.cipher_conversation_members m
     where m.conversation_id = c.id and m.user_id <> v_uid
     order by m.joined_at asc limit 1),
    v_official,
    c.created_by)
  where c.created_by = v_uid;');
    execute v_def;
  end if;
end $$;
