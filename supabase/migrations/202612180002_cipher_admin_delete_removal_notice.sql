-- Cipher 8.38.5 gaps part 1:
--  * Admin remove+delete a group message (original DeleteDialog flow),
--    server-enforced: only group owner/admin, creator's messages are
--    protected, an admin cannot delete the owner's or another admin's
--    message, own messages keep using delete-for-everyone. A tombstone
--    row + a system message row (kind='admin_delete') reach every member.
--  * Removal-from-group notice: remaining members get a system message
--    row (kind='group_notice'); the removed user (who loses message RLS
--    access with membership) gets a cipher_group_notices row readable
--    only by them.
-- System rows carry only ids/names (no message bodies), like the existing
-- 'welcome' rows. Direct client inserts of these kinds are rejected by
-- trigger; only the security-definer RPCs below may create them.

create table if not exists public.cipher_message_tombstones (
  target_message_id uuid primary key references public.cipher_messages(id) on delete cascade,
  conversation_id uuid not null references public.cipher_conversations(id) on delete cascade,
  deleted_by uuid not null references public.cipher_profiles(user_id) on delete cascade,
  tombstone_message_id uuid references public.cipher_messages(id) on delete set null,
  created_at timestamptz not null default now()
);
create index if not exists cipher_message_tombstones_conv_idx
  on public.cipher_message_tombstones(conversation_id, created_at desc);
alter table public.cipher_message_tombstones enable row level security;
drop policy if exists cipher_message_tombstones_read_member on public.cipher_message_tombstones;
create policy cipher_message_tombstones_read_member on public.cipher_message_tombstones
  for select to authenticated
  using ((select private.is_cipher_conversation_member(conversation_id)));
-- No insert/update/delete policies: writes happen only inside the
-- security-definer RPC below.

create table if not exists public.cipher_group_notices (
  id uuid primary key default gen_random_uuid(),
  conversation_id uuid not null references public.cipher_conversations(id) on delete cascade,
  user_id uuid not null references public.cipher_profiles(user_id) on delete cascade,
  actor_id uuid references public.cipher_profiles(user_id) on delete set null,
  event text not null check (event in ('member_removed','member_banned')),
  group_title text,
  actor_name text,
  created_at timestamptz not null default now(),
  acknowledged_at timestamptz
);
create index if not exists cipher_group_notices_user_idx
  on public.cipher_group_notices(user_id, acknowledged_at, created_at desc);
alter table public.cipher_group_notices enable row level security;
drop policy if exists cipher_group_notices_read_own on public.cipher_group_notices;
create policy cipher_group_notices_read_own on public.cipher_group_notices
  for select to authenticated
  using (user_id = (select auth.uid()));
drop policy if exists cipher_group_notices_ack_own on public.cipher_group_notices;
create policy cipher_group_notices_ack_own on public.cipher_group_notices
  for update to authenticated
  using (user_id = (select auth.uid()))
  with check (user_id = (select auth.uid()));
-- No insert/delete policies: created only by the remove-member RPC.

do $$
declare t text;
begin
  foreach t in array array['cipher_message_tombstones','cipher_group_notices'] loop
    if not exists (select 1 from pg_publication_tables
      where pubname='supabase_realtime' and schemaname='public' and tablename=t) then
      execute format('alter publication supabase_realtime add table public.%I', t);
    end if;
    execute format('alter table public.%I replica identity full', t);
  end loop;
end $$;

-- Anti-forge: clients must not insert system rows directly. The RPCs set
-- a transaction-local flag that PostgREST clients cannot set.
create or replace function private.cipher_guard_system_message()
returns trigger language plpgsql security definer
set search_path to 'public','private'
as $function$
begin
  if new.kind in ('admin_delete','group_notice')
     and coalesce(current_setting('cipher.system_insert', true), '') <> '1' then
    raise exception 'System message kind cannot be sent directly' using errcode='42501';
  end if;
  return new;
end $function$;

drop trigger if exists cipher_guard_system_message on public.cipher_messages;
create trigger cipher_guard_system_message
  before insert on public.cipher_messages
  for each row execute function private.cipher_guard_system_message();

create or replace function public.cipher_group_admin_delete_message(
  p_conversation_id uuid, p_target_message_id uuid)
returns uuid language plpgsql security definer set search_path to 'public','private'
as $function$
declare
  v_uid uuid := (select auth.uid());
  v_caller_role text;
  v_creator uuid;
  v_target record;
  v_target_role text;
  v_existing uuid;
  v_row_id uuid;
begin
  if v_uid is null then
    raise exception 'Authentication required' using errcode='42501';
  end if;
  select role into v_caller_role from public.cipher_conversation_members
   where conversation_id = p_conversation_id and user_id = v_uid;
  if v_caller_role is null or v_caller_role not in ('owner','admin') then
    raise exception 'Only group admins can delete messages for everyone' using errcode='42501';
  end if;
  if not exists (select 1 from public.cipher_conversations
                  where id = p_conversation_id and kind = 'group') then
    raise exception 'Group not found';
  end if;
  -- Idempotent: a second admin (or a retry) gets the same tombstone.
  select tombstone_message_id into v_existing
    from public.cipher_message_tombstones
   where target_message_id = p_target_message_id
     and conversation_id = p_conversation_id;
  if found then
    return v_existing;
  end if;
  select id, sender_id, kind into v_target from public.cipher_messages
   where id = p_target_message_id and conversation_id = p_conversation_id;
  if not found then
    raise exception 'Message not found in this group';
  end if;
  if v_target.kind in ('admin_delete','group_notice','delete','welcome') then
    raise exception 'This message cannot be deleted by an admin' using errcode='42501';
  end if;
  if v_target.sender_id = v_uid then
    raise exception 'Use delete for everyone for your own message' using errcode='42501';
  end if;
  select created_by into v_creator from public.cipher_conversations
   where id = p_conversation_id;
  if v_target.sender_id = v_creator then
    raise exception 'The group creator''s messages cannot be deleted by an admin' using errcode='42501';
  end if;
  select role into v_target_role from public.cipher_conversation_members
   where conversation_id = p_conversation_id and user_id = v_target.sender_id;
  if v_target_role = 'owner' then
    raise exception 'The group owner''s messages cannot be deleted by an admin' using errcode='42501';
  end if;
  if v_target_role = 'admin' and v_caller_role <> 'owner' then
    raise exception 'Only the group owner can delete an admin''s message' using errcode='42501';
  end if;

  insert into public.cipher_message_tombstones
    (target_message_id, conversation_id, deleted_by)
  values (p_target_message_id, p_conversation_id, v_uid);

  perform set_config('cipher.system_insert', '1', true);
  insert into public.cipher_messages
    (conversation_id, sender_id, sender_device_id, client_message_id,
     ciphertext, protocol_version, kind)
  values (
    p_conversation_id, v_uid, 1,
    'admin-delete-' || p_target_message_id::text,
    encode(convert_to(jsonb_build_object(
      'cipher_admin_delete', true,
      'target', p_target_message_id,
      'deleted_by', v_uid,
      'target_sender', v_target.sender_id)::text, 'utf8'), 'base64'),
    2, 'admin_delete')
  returning id into v_row_id;
  perform set_config('cipher.system_insert', '', true);

  update public.cipher_message_tombstones
     set tombstone_message_id = v_row_id
   where target_message_id = p_target_message_id;
  return v_row_id;
end $function$;

revoke all on function public.cipher_group_admin_delete_message(uuid, uuid) from public, anon;
grant execute on function public.cipher_group_admin_delete_message(uuid, uuid) to authenticated;

-- Removal notice: same checks as before, plus a notice row for the
-- removed user and a system row for the remaining members. Notice
-- creation must never block the removal itself (terminated/suspended
-- groups reject message inserts), so the system row is best-effort.
create or replace function public.cipher_group_remove_member(
  p_conversation_id uuid, p_user_id uuid, p_ban boolean default false)
returns void language plpgsql security definer set search_path to 'public','private'
as $function$
declare
  v_uid uuid := (select auth.uid());
  v_role text;
  v_creator uuid;
  v_title text;
  v_actor_name text;
  v_removed_name text;
begin
  if not private.cipher_is_group_admin(p_conversation_id, v_uid) then
    raise exception 'Only group admins can remove members' using errcode='42501';
  end if;
  if p_user_id = v_uid then
    raise exception 'Use leave group instead' using errcode='42501';
  end if;
  select role into v_role from public.cipher_conversation_members
   where conversation_id=p_conversation_id and user_id=p_user_id;
  if not found then
    -- Preserve previous behaviour: banning someone already out of the
    -- group still records the ban; no removal notice is created.
    if p_ban then
      insert into public.cipher_group_bans(conversation_id,user_id,banned_by)
      values (p_conversation_id,p_user_id,v_uid)
      on conflict (conversation_id,user_id) do nothing;
    end if;
    return;
  end if;
  select created_by, title into v_creator, v_title
    from public.cipher_conversations where id=p_conversation_id;
  if v_role='owner' or p_user_id=v_creator then
    raise exception 'The group creator cannot be removed' using errcode='42501';
  end if;
  select display_name into v_actor_name from public.cipher_profiles where user_id=v_uid;
  select display_name into v_removed_name from public.cipher_profiles where user_id=p_user_id;

  delete from public.cipher_conversation_members
   where conversation_id=p_conversation_id and user_id=p_user_id;
  delete from public.cipher_group_join_requests
   where conversation_id=p_conversation_id and user_id=p_user_id;
  if p_ban then
    insert into public.cipher_group_bans(conversation_id,user_id,banned_by)
    values (p_conversation_id,p_user_id,v_uid)
    on conflict (conversation_id,user_id) do nothing;
  end if;

  insert into public.cipher_group_notices
    (conversation_id, user_id, actor_id, event, group_title, actor_name)
  values (
    p_conversation_id, p_user_id, v_uid,
    case when p_ban then 'member_banned' else 'member_removed' end,
    v_title, v_actor_name);

  begin
    perform set_config('cipher.system_insert', '1', true);
    insert into public.cipher_messages
      (conversation_id, sender_id, sender_device_id, client_message_id,
       ciphertext, protocol_version, kind)
    values (
      p_conversation_id, v_uid, 1,
      'group-notice-remove-' || gen_random_uuid()::text,
      encode(convert_to(jsonb_build_object(
        'cipher_group_notice', true,
        'event', case when p_ban then 'member_banned' else 'member_removed' end,
        'actor_id', v_uid,
        'actor_name', coalesce(v_actor_name, ''),
        'removed_user_id', p_user_id,
        'removed_name', coalesce(v_removed_name, ''))::text, 'utf8'), 'base64'),
      2, 'group_notice');
    perform set_config('cipher.system_insert', '', true);
  exception when others then
    perform set_config('cipher.system_insert', '', true);
  end;
end $function$;
