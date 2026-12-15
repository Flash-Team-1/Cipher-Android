-- Cipher presence + self-service account deletion.
-- Presence is internal connectivity state (the original UI has no invented
-- online screen); it lets peers/server know a device is reachable and when
-- it was last seen. Account deletion is server-side and idempotent: the
-- original Delete account screen calls cipher_delete_my_account(), which
-- removes the caller's Cipher data, releases the username and deletes the
-- Supabase Auth user. Other members keep their own copies of shared chats.

-- Repair literal "null" text leaked by older clients from JSON nulls.
update public.cipher_profiles
set display_name = nullif(btrim(display_name), 'null'),
    about = nullif(btrim(about), 'null'),
    username = nullif(btrim(username), 'null')
where btrim(coalesce(display_name, '')) = 'null'
   or btrim(coalesce(about, '')) = 'null'
   or btrim(coalesce(username, '')) = 'null';

create table if not exists public.cipher_presence (
  user_id uuid primary key references public.cipher_profiles(user_id) on delete cascade,
  online boolean not null default false,
  last_seen_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

alter table public.cipher_presence enable row level security;

drop policy if exists cipher_presence_select_peers on public.cipher_presence;
create policy cipher_presence_select_peers
  on public.cipher_presence for select to authenticated
  using (
    user_id = (select auth.uid())
    or exists (
      select 1
      from public.cipher_conversation_members mine
      join public.cipher_conversation_members theirs
        on theirs.conversation_id = mine.conversation_id
      where mine.user_id = (select auth.uid())
        and theirs.user_id = cipher_presence.user_id
    )
    or exists (
      select 1 from public.cipher_profiles p
      where p.user_id = cipher_presence.user_id and p.is_official
    )
  );

drop policy if exists cipher_presence_insert_own on public.cipher_presence;
create policy cipher_presence_insert_own
  on public.cipher_presence for insert to authenticated
  with check (user_id = (select auth.uid()));

drop policy if exists cipher_presence_update_own on public.cipher_presence;
create policy cipher_presence_update_own
  on public.cipher_presence for update to authenticated
  using (user_id = (select auth.uid()))
  with check (user_id = (select auth.uid()));

create or replace function public.cipher_touch_presence(p_online boolean default true)
returns timestamptz
language plpgsql
security definer
set search_path = ''
as $$
declare
  v_uid uuid := (select auth.uid());
  v_now timestamptz := now();
begin
  if v_uid is null then
    raise exception 'not authenticated' using errcode = '42501';
  end if;
  if not exists (select 1 from public.cipher_profiles where user_id = v_uid) then
    return v_now;
  end if;
  insert into public.cipher_presence (user_id, online, last_seen_at, updated_at)
  values (v_uid, coalesce(p_online, true), v_now, v_now)
  on conflict (user_id) do update
    set online = excluded.online,
        last_seen_at = case when excluded.online then excluded.last_seen_at
                            else public.cipher_presence.last_seen_at end,
        updated_at = excluded.updated_at;
  return v_now;
end;
$$;

revoke all on function public.cipher_touch_presence(boolean) from public, anon;
grant execute on function public.cipher_touch_presence(boolean) to authenticated;

do $$
begin
  if not exists (
    select 1 from pg_publication_tables
    where pubname = 'supabase_realtime'
      and schemaname = 'public' and tablename = 'cipher_presence'
  ) then
    alter publication supabase_realtime add table public.cipher_presence;
  end if;
end $$;

create or replace function public.cipher_delete_my_account()
returns boolean
language plpgsql
security definer
set search_path = ''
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

  -- Idempotent: a retry after the Auth user is already gone is a no-op
  -- success for the client, but an unknown uid with no profile is not.
  if not exists (select 1 from auth.users where id = v_uid)
     and not exists (select 1 from public.cipher_profiles where user_id = v_uid) then
    return false;
  end if;

  -- Leave groups without orphaning administration: if the departing user
  -- was the only owner/admin, promote the longest-standing remaining member.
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

  -- Bans this user issued stay in force; attribute them to the official
  -- account instead of silently unbanning people (or drop them if there
  -- is no official account configured).
  if v_official is not null and v_official <> v_uid then
    update public.cipher_group_bans set banned_by = v_official
    where banned_by = v_uid;
  else
    delete from public.cipher_group_bans where banned_by = v_uid;
  end if;

  update public.cipher_conversations set created_by = null
  where created_by = v_uid;

  delete from public.cipher_conversation_members where user_id = v_uid;

  -- Conversations nobody remains in (solo groups / both sides gone) go
  -- with their messages; shared chats stay for the remaining members.
  delete from public.cipher_conversations c
  where not exists (
    select 1 from public.cipher_conversation_members m
    where m.conversation_id = c.id
  );

  -- Profile deletion releases the username + discriminator.
  delete from public.cipher_profiles where user_id = v_uid;

  -- Auth user last: sessions/identities/factors cascade from here.
  delete from auth.users where id = v_uid;

  return true;
end;
$$;

revoke all on function public.cipher_delete_my_account() from public, anon;
grant execute on function public.cipher_delete_my_account() to authenticated;
