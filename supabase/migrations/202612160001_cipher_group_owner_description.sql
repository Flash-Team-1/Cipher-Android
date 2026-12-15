-- Cipher group owner protection + description upgrade (8.37.26).
-- Creator identity is the authoritative cipher_conversations.created_by /
-- created_at pair. The creator is always the group Owner while a member:
-- nobody can demote, remove, or ban them (RPCs already guarded this; the
-- triggers below close direct-table writes from old app versions too).
-- Voluntary leave / account deletion transfers ownership to the
-- longest-standing admin, else the longest-standing member.
-- Description: max 2048 characters, group name max 100 characters.
-- Counting is Unicode code points (Postgres char_length), matching the
-- client's Character.codePointCount: letters, spaces and emoji all count.
-- Formatting ranges are stored as JSONB in code-point offsets.

alter table public.cipher_conversations
  add column if not exists description_formatting jsonb not null default '[]'::jsonb;

-- Backfill: the creator's member row is the Owner row. Groups whose
-- creator already left (no member row) keep their created_by record as-is.
update public.cipher_conversation_members m
set role = 'owner'
from public.cipher_conversations c
where c.id = m.conversation_id
  and c.kind = 'group'
  and m.user_id = c.created_by
  and m.role <> 'owner';

do $$
begin
  if not exists (select 1 from pg_constraint where conname = 'cipher_group_title_max_100') then
    alter table public.cipher_conversations
      add constraint cipher_group_title_max_100
      check (kind <> 'group' or title is null or char_length(title) <= 100);
  end if;
  if not exists (select 1 from pg_constraint where conname = 'cipher_group_description_max_2048') then
    alter table public.cipher_conversations
      add constraint cipher_group_description_max_2048
      check (description is null or char_length(description) <= 2048);
  end if;
  if not exists (select 1 from pg_constraint where conname = 'cipher_description_formatting_shape') then
    alter table public.cipher_conversations
      add constraint cipher_description_formatting_shape
      check (jsonb_typeof(description_formatting) = 'array'
             and jsonb_array_length(description_formatting) <= 512
             and pg_column_size(description_formatting) <= 65536);
  end if;
end $$;

create or replace function private.cipher_validate_description_formatting(
  p_formatting jsonb, p_description text
) returns boolean
language plpgsql immutable
set search_path to ''
as $$
declare
  v_item jsonb;
  v_len int := char_length(coalesce(p_description, ''));
begin
  if p_formatting is null or jsonb_typeof(p_formatting) <> 'array' then
    return false;
  end if;
  if jsonb_array_length(p_formatting) > 512 then
    return false;
  end if;
  for v_item in select value from jsonb_array_elements(p_formatting) loop
    if jsonb_typeof(v_item) <> 'object'
       or coalesce(v_item->>'type', '') not in
          ('bold', 'italic', 'strike', 'mono', 'link', 'bullet', 'numbered')
       or coalesce(v_item->>'start', '') !~ '^[0-9]+$'
       or coalesce(v_item->>'length', '') !~ '^[0-9]+$'
       or (v_item->>'length')::int <= 0
       or (v_item->>'start')::int + (v_item->>'length')::int > v_len then
      return false;
    end if;
    if v_item->>'type' = 'link'
       and (coalesce(v_item->>'url', '') !~ '^https?://'
            or char_length(v_item->>'url') > 2048) then
      return false;
    end if;
  end loop;
  return true;
end $$;

-- Member-row guard: creator cannot be demoted/removed by anyone else,
-- and only the creator can hold the owner role.
create or replace function private.cipher_guard_group_owner_member()
returns trigger
language plpgsql security definer
set search_path to 'public', 'private'
as $$
declare
  v_creator uuid;
  v_kind text;
begin
  select created_by, kind into v_creator, v_kind
    from public.cipher_conversations
   where id = coalesce(new.conversation_id, old.conversation_id);
  if v_kind is distinct from 'group' then
    return coalesce(new, old);
  end if;

  if tg_op = 'INSERT' then
    if new.role = 'owner' and new.user_id <> v_creator then
      raise exception 'Only the group creator can be the owner' using errcode = '42501';
    end if;
    return new;
  end if;

  if tg_op = 'UPDATE' then
    if new.role = 'owner' and new.user_id <> v_creator then
      raise exception 'Only the group creator can be the owner' using errcode = '42501';
    end if;
    if old.user_id = v_creator and new.role <> 'owner' then
      raise exception 'The group creator cannot be demoted' using errcode = '42501';
    end if;
    return new;
  end if;

  -- DELETE: only the creator themself may remove their own member row
  -- (voluntary leave / account deletion). Service-role maintenance
  -- (auth.uid() null) is not an app user and stays possible.
  if old.user_id = v_creator
     and (select auth.uid()) is not null
     and (select auth.uid()) <> old.user_id then
    raise exception 'The group creator cannot be removed' using errcode = '42501';
  end if;
  return old;
end $$;

drop trigger if exists cipher_guard_group_owner_member on public.cipher_conversation_members;
create trigger cipher_guard_group_owner_member
  before insert or update or delete on public.cipher_conversation_members
  for each row execute function private.cipher_guard_group_owner_member();

-- Conversation guard: creator identity/date are server-authoritative.
-- created_by may only change by the current creator (voluntary transfer
-- on leave / account deletion) or service-role maintenance.
create or replace function private.cipher_guard_group_creator()
returns trigger
language plpgsql security definer
set search_path to 'public', 'private'
as $$
begin
  if new.created_at is distinct from old.created_at then
    raise exception 'Group creation date cannot be changed' using errcode = '42501';
  end if;
  if new.created_by is distinct from old.created_by
     and (select auth.uid()) is not null
     and (select auth.uid()) <> old.created_by then
    raise exception 'Only the group creator can transfer ownership' using errcode = '42501';
  end if;
  return new;
end $$;

drop trigger if exists cipher_guard_group_creator on public.cipher_conversations;
create trigger cipher_guard_group_creator
  before update on public.cipher_conversations
  for each row execute function private.cipher_guard_group_creator();

-- Ban guard: the creator can never be banned from their own group.
create or replace function private.cipher_guard_group_owner_ban()
returns trigger
language plpgsql security definer
set search_path to 'public', 'private'
as $$
begin
  if exists (
    select 1 from public.cipher_conversations c
     where c.id = new.conversation_id
       and c.kind = 'group'
       and c.created_by = new.user_id
  ) then
    raise exception 'The group creator cannot be banned' using errcode = '42501';
  end if;
  return new;
end $$;

drop trigger if exists cipher_guard_group_owner_ban on public.cipher_group_bans;
create trigger cipher_guard_group_owner_ban
  before insert on public.cipher_group_bans
  for each row execute function private.cipher_guard_group_owner_ban();

-- Voluntary leave: never trap the creator. Ownership passes to the
-- longest-standing admin, else the longest-standing member; a solo
-- creator simply leaves and the created_by record remains.
create or replace function public.cipher_group_leave(p_conversation_id uuid)
returns void
language plpgsql security definer
set search_path to 'public', 'private'
as $$
declare
  v_uid uuid := (select auth.uid());
  v_creator uuid;
  v_kind text;
  v_successor uuid;
begin
  select created_by, kind into v_creator, v_kind
    from public.cipher_conversations where id = p_conversation_id;

  if v_kind = 'group' and v_creator = v_uid then
    select user_id into v_successor
      from public.cipher_conversation_members
     where conversation_id = p_conversation_id and user_id <> v_uid
     order by (role in ('admin', 'owner')) desc, joined_at asc
     limit 1;
    if v_successor is not null then
      update public.cipher_conversations
         set created_by = v_successor
       where id = p_conversation_id;
      update public.cipher_conversation_members
         set role = 'owner'
       where conversation_id = p_conversation_id and user_id = v_successor;
    end if;
  end if;

  delete from public.cipher_conversation_members
   where conversation_id = p_conversation_id and user_id = v_uid;
  delete from public.cipher_typing
   where conversation_id = p_conversation_id and user_id = v_uid;
end $$;

-- Group details with formatting. v1 stays for old app versions; the
-- length constraints above still bind it.
create or replace function public.cipher_set_group_details(
  p_conversation_id uuid, p_title text, p_description text,
  p_avatar_path text default null, p_clear_avatar boolean default false
) returns void
language plpgsql security definer
set search_path to 'public', 'private'
as $$
declare
  v_access text;
begin
  select attributes_access into v_access
    from public.cipher_conversations where id = p_conversation_id;
  if v_access is null then
    raise exception 'Conversation not found';
  end if;
  if not private.is_cipher_conversation_member(p_conversation_id) then
    raise exception 'Not a group member' using errcode = '42501';
  end if;
  if v_access = 'unsatisfiable'
     or (v_access = 'administrator'
         and not private.cipher_is_group_admin(p_conversation_id, (select auth.uid()))) then
    raise exception 'Only group admins can edit group info' using errcode = '42501';
  end if;
  if char_length(coalesce(p_title, '')) > 100 then
    raise exception 'Group name is too long (max 100 characters)' using errcode = '22001';
  end if;
  if char_length(coalesce(p_description, '')) > 2048 then
    raise exception 'Group description is too long (max 2048 characters)' using errcode = '22001';
  end if;
  update public.cipher_conversations
    set title = coalesce(nullif(p_title, ''), title),
        description = p_description,
        description_formatting = case
          when description is distinct from p_description then '[]'::jsonb
          else description_formatting end,
        avatar_path = case
          when p_clear_avatar then null
          when p_avatar_path is not null then p_avatar_path
          else avatar_path
        end
    where id = p_conversation_id;
end $$;

create or replace function public.cipher_set_group_details_v2(
  p_conversation_id uuid, p_title text, p_description text,
  p_description_formatting jsonb default '[]'::jsonb,
  p_avatar_path text default null, p_clear_avatar boolean default false
) returns void
language plpgsql security definer
set search_path to 'public', 'private'
as $$
declare
  v_access text;
begin
  select attributes_access into v_access
    from public.cipher_conversations where id = p_conversation_id;
  if v_access is null then
    raise exception 'Conversation not found';
  end if;
  if not private.is_cipher_conversation_member(p_conversation_id) then
    raise exception 'Not a group member' using errcode = '42501';
  end if;
  if v_access = 'unsatisfiable'
     or (v_access = 'administrator'
         and not private.cipher_is_group_admin(p_conversation_id, (select auth.uid()))) then
    raise exception 'Only group admins can edit group info' using errcode = '42501';
  end if;
  if char_length(coalesce(p_title, '')) > 100 then
    raise exception 'Group name is too long (max 100 characters)' using errcode = '22001';
  end if;
  if char_length(coalesce(p_description, '')) > 2048 then
    raise exception 'Group description is too long (max 2048 characters)' using errcode = '22001';
  end if;
  if not private.cipher_validate_description_formatting(
       coalesce(p_description_formatting, '[]'::jsonb), p_description) then
    raise exception 'Invalid description formatting' using errcode = '22001';
  end if;
  update public.cipher_conversations
    set title = coalesce(nullif(p_title, ''), title),
        description = p_description,
        description_formatting = coalesce(p_description_formatting, '[]'::jsonb),
        avatar_path = case
          when p_clear_avatar then null
          when p_avatar_path is not null then p_avatar_path
          else avatar_path
        end
    where id = p_conversation_id;
end $$;

revoke all on function public.cipher_set_group_details_v2(uuid, text, text, jsonb, text, boolean) from public;
grant execute on function public.cipher_set_group_details_v2(uuid, text, text, jsonb, text, boolean) to authenticated;

-- Creation enforces the same limits with a clear error.
create or replace function public.cipher_create_conversation(
  p_kind text, p_title text default null, p_member_ids uuid[] default '{}'::uuid[],
  p_client_create_id uuid default null, p_description text default null,
  p_disappearing_timer integer default 0
) returns uuid
language plpgsql security definer
set search_path to ''
as $$
declare
  v_user uuid := (select auth.uid());
  v_conversation_id uuid;
  v_members uuid[];
  v_member uuid;
begin
  if v_user is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if p_kind not in ('direct', 'group') then
    raise exception 'Invalid conversation kind';
  end if;
  if p_kind = 'group' and char_length(coalesce(p_title, '')) > 100 then
    raise exception 'Group name is too long (max 100 characters)' using errcode = '22001';
  end if;
  if char_length(coalesce(p_description, '')) > 2048 then
    raise exception 'Group description is too long (max 2048 characters)' using errcode = '22001';
  end if;

  if p_client_create_id is not null then
    select id into v_conversation_id
      from public.cipher_conversations
     where created_by = v_user and client_create_id = p_client_create_id;
    if found then
      return v_conversation_id;
    end if;
  end if;

  select coalesce(array_agg(distinct p.user_id), '{}'::uuid[])
    into v_members
  from public.cipher_profiles p
  where p.user_id = any (coalesce(p_member_ids, '{}'::uuid[]))
    and p.user_id <> v_user
    and not p.is_banned;

  if p_kind = 'direct' and coalesce(array_length(v_members, 1), 0) <> 1 then
    raise exception 'A direct conversation must have exactly one other Cipher participant';
  end if;

  insert into public.cipher_conversations
    (kind, created_by, title, description, disappearing_timer, client_create_id)
  values (
    p_kind, v_user, nullif(trim(p_title), ''),
    nullif(trim(coalesce(p_description, '')), ''),
    greatest(coalesce(p_disappearing_timer, 0), 0),
    p_client_create_id
  )
  on conflict (created_by, client_create_id) where client_create_id is not null
  do nothing
  returning id into v_conversation_id;

  if v_conversation_id is null then
    select id into v_conversation_id
      from public.cipher_conversations
     where created_by = v_user and client_create_id = p_client_create_id;
    return v_conversation_id;
  end if;

  insert into public.cipher_conversation_members (conversation_id, user_id, role)
  values (v_conversation_id, v_user, 'owner')
  on conflict do nothing;

  foreach v_member in array v_members loop
    insert into public.cipher_conversation_members (conversation_id, user_id, role)
    values (v_conversation_id, v_member, 'member')
    on conflict do nothing;
  end loop;

  return v_conversation_id;
end $$;

-- Account deletion: ownership (created_by + owner role) transfers to the
-- longest-standing remaining member, consistent with voluntary leave.
create or replace function public.cipher_delete_my_account()
returns boolean
language plpgsql security definer
set search_path to ''
as $$
declare
  v_uid uuid := (select auth.uid());
  v_official uuid;
begin
  if v_uid is null then
    raise exception 'not authenticated' using errcode = '42501';
  end if;

  select official_user_id into v_official
  from public.cipher_official_config limit 1;

  if v_uid = v_official or exists (
    select 1 from public.cipher_profiles
    where user_id = v_uid and is_official
  ) then
    raise exception 'official account cannot be deleted here' using errcode = '42501';
  end if;

  if not exists (select 1 from auth.users where id = v_uid)
     and not exists (select 1 from public.cipher_profiles where user_id = v_uid) then
    return false;
  end if;

  update public.cipher_conversation_members m
  set role = 'admin'
  where m.user_id = (
    select other.user_id
    from public.cipher_conversation_members other
    where other.conversation_id = m.conversation_id
      and other.user_id <> v_uid
    order by other.joined_at asc
    limit 1
  )
  and m.conversation_id in (
    select mine.conversation_id
    from public.cipher_conversation_members mine
    join public.cipher_conversations c on c.id = mine.conversation_id
    where mine.user_id = v_uid
      and c.kind = 'group'
      and mine.role in ('owner', 'admin')
      and not exists (
        select 1 from public.cipher_conversation_members rest
        where rest.conversation_id = mine.conversation_id
          and rest.user_id <> v_uid
          and rest.role in ('owner', 'admin')
      )
  );

  delete from public.cipher_presence where user_id = v_uid;
  delete from public.cipher_typing where user_id = v_uid;
  delete from public.cipher_deleted_items where user_id = v_uid;
  delete from public.cipher_message_receipts where user_id = v_uid;
  delete from public.cipher_message_resend_requests where requester_id = v_uid;
  delete from public.cipher_push_tokens where user_id = v_uid;
  delete from public.cipher_story_views where viewer_id = v_uid;
  delete from public.cipher_stories where author_id = v_uid;
  delete from public.cipher_sticker_installs where user_id = v_uid;
  delete from public.cipher_sticker_reports where reporter_id = v_uid;
  delete from public.cipher_reports where reporter_id = v_uid;
  delete from public.cipher_sticker_packs where created_by = v_uid;
  delete from public.cipher_attachments where uploaded_by = v_uid;
  delete from public.cipher_devices where user_id = v_uid;
  delete from public.cipher_group_join_requests where user_id = v_uid;
  delete from public.cipher_group_bans where user_id = v_uid;

  if v_official is not null and v_official <> v_uid then
    update public.cipher_group_bans set banned_by = v_official
    where banned_by = v_uid;
  else
    delete from public.cipher_group_bans where banned_by = v_uid;
  end if;

  update public.cipher_conversations c
  set created_by = coalesce(
    (select m.user_id from public.cipher_conversation_members m
     where m.conversation_id = c.id and m.user_id <> v_uid
     order by (m.role in ('admin', 'owner')) desc, m.joined_at asc limit 1),
    v_official,
    c.created_by)
  where c.created_by = v_uid;

  update public.cipher_conversation_members m
  set role = 'owner'
  from public.cipher_conversations c
  where c.id = m.conversation_id
    and c.kind = 'group'
    and m.user_id = c.created_by
    and m.user_id <> v_uid
    and m.role <> 'owner';

  delete from public.cipher_conversation_members where user_id = v_uid;

  delete from public.cipher_conversations c
  where not exists (
    select 1 from public.cipher_conversation_members m
    where m.conversation_id = c.id
  );

  delete from public.cipher_profiles where user_id = v_uid;
  delete from auth.users where id = v_uid;

  return true;
end $$;
