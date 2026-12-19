-- Cipher 8.38.8: group member-changes history (last 60 days).
--
-- Records joined / left / removed / username_created / username_changed /
-- username_deleted for group conversations only, captured by triggers on
-- the existing tables so every existing path is covered without client
-- changes: cipher_create_conversation, cipher_add_conversation_member,
-- cipher_group_join, cipher_group_approve_join (member INSERT);
-- cipher_group_leave, cipher_group_remove_member, direct member DELETE,
-- account deletion (member DELETE); cipher_set_username /
-- cipher_delete_username and provisioning (profile username UPDATE/INSERT).
--
-- Admin promotion/demotion is deliberately NOT recorded or shown here;
-- it remains a group system message only. There is no UPDATE trigger on
-- cipher_conversation_members, so role changes never enter this history.
--
-- Read access: current group members only (RLS + RPC check). A removed or
-- left user cannot read the history afterwards; they already get the
-- removal notice. Subject/actor ids intentionally have no FK to
-- cipher_profiles/auth.users so history survives account deletion with
-- its name snapshot; conversation_id cascades with the group.

create table if not exists public.cipher_group_member_events (
  id uuid primary key default gen_random_uuid(),
  conversation_id uuid not null
    references public.cipher_conversations(id) on delete cascade,
  target_id uuid not null,
  actor_id uuid,
  event_type text not null check (event_type in (
    'joined', 'left', 'removed',
    'username_created', 'username_changed', 'username_deleted',
    'promoted', 'demoted'
  )),
  target_name text,
  actor_name text,
  old_username text,
  new_username text,
  group_title text,
  via text,
  created_at timestamptz not null default now()
);

create index if not exists cipher_group_member_events_conv_time_idx
  on public.cipher_group_member_events (conversation_id, created_at desc);

alter table public.cipher_group_member_events enable row level security;

-- Members-only direct reads; writes happen only through the
-- security-definer triggers below (no insert/update/delete policies).
drop policy if exists cipher_member_changes_read_member
  on public.cipher_group_member_events;
create policy cipher_member_changes_read_member
  on public.cipher_group_member_events
  for select to authenticated
  using ((select private.is_cipher_conversation_member(conversation_id)) or target_id = (select auth.uid()));

revoke all on public.cipher_group_member_events from public, anon;
grant select on public.cipher_group_member_events to authenticated;

-- Event-time display-name snapshot (display name, else full username).
create or replace function private.cipher_member_change_name(p_user_id uuid)
returns text
language sql
stable security definer
set search_path to ''
as $$
  select coalesce(
    nullif(btrim(p.display_name), ''),
    case
      when p.username is null then null
      when p.discriminator is null or p.discriminator = '' then p.username
      else p.username || '.' || p.discriminator
    end
  )
  from public.cipher_profiles p
  where p.user_id = p_user_id;
$$;
revoke all on function private.cipher_member_change_name(uuid)
  from public, anon, authenticated;

-- Membership insert/delete capture. auth.uid() is the JWT user even
-- inside the existing security-definer RPCs, so actor attribution is:
-- join-by-link / leave = self, add / approve / remove = the admin.
create or replace function private.cipher_capture_member_change()
returns trigger
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_actor uuid := (select auth.uid());
  v_event text;
  v_subject uuid;
begin
  if tg_op = 'INSERT' then
    v_subject := new.user_id;
    v_event := 'joined';
    -- Groups only; also skips rows whose conversation is already gone.
    if not exists (
      select 1 from public.cipher_conversations c
      where c.id = new.conversation_id and c.kind = 'group'
    ) then
      return new;
    end if;
    insert into public.cipher_group_member_events
      (conversation_id, target_id, actor_id, event_type, target_name, actor_name, group_title)
    values (
      new.conversation_id, v_subject, v_actor, v_event,
      private.cipher_member_change_name(v_subject),
      case when v_actor is null then null
           else private.cipher_member_change_name(v_actor) end,
      (select c.title from public.cipher_conversations c where c.id = new.conversation_id)
    );
    return new;
  end if;

  -- DELETE. When the conversation itself is being deleted the parent
  -- row is already gone, so this guard also keeps group deletion from
  -- failing on the history FK / recording a mass "removed".
  v_subject := old.user_id;
  if not exists (
    select 1 from public.cipher_conversations c
    where c.id = old.conversation_id and c.kind = 'group'
  ) then
    return old;
  end if;
  v_event := case when v_actor = v_subject then 'left' else 'removed' end;
  insert into public.cipher_group_member_events
    (conversation_id, target_id, actor_id, event_type, target_name, actor_name, group_title)
  values (
    old.conversation_id, v_subject, v_actor, v_event,
    private.cipher_member_change_name(v_subject),
    case when v_actor is null then null
         else private.cipher_member_change_name(v_actor) end,
    (select c.title from public.cipher_conversations c where c.id = old.conversation_id)
  );
  return old;
end;
$$;
revoke all on function private.cipher_capture_member_change()
  from public, anon, authenticated;

drop trigger if exists cipher_capture_member_change
  on public.cipher_conversation_members;
create trigger cipher_capture_member_change
  after insert or delete on public.cipher_conversation_members
  for each row execute function private.cipher_capture_member_change();

-- Username capture, fanned out to every group the user currently
-- belongs to. Full username is username.discriminator, matching the
-- client's fullUsername(). A discriminator-only change still counts.
create or replace function private.cipher_capture_username_change()
returns trigger
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_old text;
  v_new text;
  v_event text;
begin
  if tg_op = 'UPDATE' then
    v_old := case
      when old.username is null then null
      when old.discriminator is null or old.discriminator = '' then old.username
      else old.username || '.' || old.discriminator
    end;
  end if;
  v_new := case
    when new.username is null then null
    when new.discriminator is null or new.discriminator = '' then new.username
    else new.username || '.' || new.discriminator
  end;

  if v_old is not distinct from v_new then
    return new;
  end if;
  v_event := case
    when v_old is null then 'username_created'
    when v_new is null then 'username_deleted'
    else 'username_changed'
  end;

  insert into public.cipher_group_member_events
    (conversation_id, target_id, actor_id, event_type,
     target_name, actor_name, old_username, new_username, group_title)
  select
    m.conversation_id, new.user_id, new.user_id, v_event,
    private.cipher_member_change_name(new.user_id),
    private.cipher_member_change_name(new.user_id),
    v_old, v_new, c.title
  from public.cipher_conversation_members m
  join public.cipher_conversations c
    on c.id = m.conversation_id and c.kind = 'group'
  where m.user_id = new.user_id;
  return new;
end;
$$;
revoke all on function private.cipher_capture_username_change()
  from public, anon, authenticated;

drop trigger if exists cipher_capture_username_change
  on public.cipher_profiles;
create trigger cipher_capture_username_change
  after insert or update of username, discriminator on public.cipher_profiles
  for each row execute function private.cipher_capture_username_change();

-- Backfill what existing data can prove, nothing more:
--  * joined  from current group members' joined_at (actor unknown, so
--    the UI shows plain "Joined the group", never a guessed "Added by").
--  * removed from cipher_group_notices (member_removed/member_banned),
--    keeping its actor snapshot.
-- Username history has no stored timestamps, so it is not backfilled
-- (profile created_at is not username-creation time). Left/promoted/
-- demoted have no source rows and are not backfilled.
insert into public.cipher_group_member_events
  (conversation_id, target_id, actor_id, event_type, target_name, created_at, via)
select
  m.conversation_id, m.user_id, null, 'joined',
  private.cipher_member_change_name(m.user_id), m.joined_at, 'backfill'
from public.cipher_conversation_members m
join public.cipher_conversations c
  on c.id = m.conversation_id and c.kind = 'group'
where not exists (
  select 1 from public.cipher_group_member_events h
  where h.conversation_id = m.conversation_id
    and h.target_id = m.user_id
    and h.event_type = 'joined'
    and h.created_at = m.joined_at
);

insert into public.cipher_group_member_events
  (conversation_id, target_id, actor_id, event_type,
   target_name, actor_name, created_at, via)
select
  n.conversation_id, n.user_id, n.actor_id, 'removed',
  private.cipher_member_change_name(n.user_id), n.actor_name, n.created_at, 'backfill'
from public.cipher_group_notices n
join public.cipher_conversations c
  on c.id = n.conversation_id and c.kind = 'group'
where n.event in ('member_removed', 'member_banned')
  and not exists (
    select 1 from public.cipher_group_member_events h
    where h.conversation_id = n.conversation_id
      and h.target_id = n.user_id
      and h.event_type = 'removed'
      and h.created_at = n.created_at
  );

-- Read RPC: current members only, last 60 days, newest first.
-- Returns the event snapshots plus the subject's current profile for
-- the original avatar row; avatar_path is masked by the same photo
-- privacy rule as every other surface (private.cipher_can_view_avatar),
-- so a "nobody" photo never appears here. Profile is null after the
-- account is deleted; the snapshot name still renders.
create or replace function public.cipher_group_member_changes(
  p_conversation_id uuid
)
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_uid uuid := (select auth.uid());
begin
  if v_uid is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if not exists (
    select 1 from public.cipher_conversations c
    where c.id = p_conversation_id and c.kind = 'group'
  ) or not (select private.is_cipher_conversation_member(p_conversation_id)) then
    raise exception 'You are not a member of this group' using errcode = '42501';
  end if;

  return coalesce((
    select jsonb_agg(to_jsonb(x) order by x.created_at desc, x.id desc)
    from (
      select
        h.id,
        h.event_type as event,
        h.target_id,
        h.actor_id,
        h.target_name as subject_name,
        h.actor_name,
        h.old_username,
        h.new_username,
        h.created_at,
        case when p.user_id is null then null else jsonb_build_object(
          'user_id', p.user_id,
          'username', p.username,
          'discriminator', p.discriminator,
          'display_name', p.display_name,
          'about', p.about,
          'avatar_path', case
            when private.cipher_can_view_avatar(p.user_id)
            then p.avatar_path end,
          'avatar_visibility', p.avatar_visibility,
          'is_official', p.is_official,
          'is_verified', p.is_verified,
          'verified_expires_at', p.verified_expires_at,
          'is_official_label', p.is_official_label,
          'is_banned', p.is_banned
        ) end as profile
      from public.cipher_group_member_events h
      left join public.cipher_profiles p on p.user_id = h.target_id
      where h.conversation_id = p_conversation_id
        and h.event_type not in ('promoted', 'demoted')
        and h.created_at >= now() - interval '60 days'
      order by h.created_at desc, h.id desc
      limit 1000
    ) x
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_group_member_changes(uuid)
  from public, anon;
grant execute on function public.cipher_group_member_changes(uuid)
  to authenticated;

-- Admin promotion/demotion: recorded ONLY so clients materialize the
-- original group system message. The member-changes RPC above filters
-- these out; they never appear in the Member changes list.
create or replace function private.cipher_capture_role_change()
returns trigger language plpgsql security definer set search_path to '' as $$
declare v_actor uuid := (select auth.uid()); v_event text;
begin
  if old.role is not distinct from new.role then return new; end if;
  if not exists (select 1 from public.cipher_conversations c
    where c.id = new.conversation_id and c.kind = 'group') then return new; end if;
  v_event := case
    when old.role = 'member' and new.role in ('admin','owner') then 'promoted'
    when old.role in ('admin','owner') and new.role = 'member' then 'demoted'
    else null end;
  if v_event is null then return new; end if;
  insert into public.cipher_group_member_events
    (conversation_id, target_id, actor_id, event_type, target_name, actor_name, group_title)
  values (new.conversation_id, new.user_id, v_actor, v_event,
    private.cipher_member_change_name(new.user_id),
    case when v_actor is null then null else private.cipher_member_change_name(v_actor) end,
    (select c.title from public.cipher_conversations c where c.id = new.conversation_id));
  return new;
end; $$;
revoke all on function private.cipher_capture_role_change() from public, anon, authenticated;
drop trigger if exists cipher_capture_role_change on public.cipher_conversation_members;
create trigger cipher_capture_role_change
  after update of role on public.cipher_conversation_members
  for each row execute function private.cipher_capture_role_change();

alter table public.cipher_group_notices add column if not exists event_id uuid;

do $$ begin
  alter publication supabase_realtime add table public.cipher_group_member_events;
exception when duplicate_object then null; end $$;
