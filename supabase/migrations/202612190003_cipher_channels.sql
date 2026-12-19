-- Cipher Channels (Beta-only): WhatsApp-like one-way channels, visible
-- ONLY to admin-accepted beta subscribers (migration 202612190002).
-- NOT applied by the preparation round; apply after 202612190002 and
-- before/with the Channels client. Depends on:
--   private.cipher_is_beta_subscriber(uuid), private.is_cipher_admin(),
--   public.cipher_profiles(user_id, username, discriminator,
--   display_name, avatar_path, is_official, is_verified,
--   is_official_label, is_banned).
--
-- Gating design (defense in depth, server is authoritative):
-- * Every channel table has RLS enabled and NO client policies at all,
--   and no grants to authenticated: direct PostgREST reads/writes are
--   impossible for everyone, beta or not. All access is through the
--   security-definer RPCs below.
-- * Every user RPC first calls private.cipher_require_beta(), which
--   raises 42501 unless the caller is signed in, not banned, and has
--   cipher_beta_subscribers.status = 'accepted'. Pending / rejected /
--   removed / never-requested users get exactly the same error as a
--   signed-out caller, on reads and writes alike. Admin moderation RPCs
--   require private.is_cipher_admin() instead (Admin app only; the
--   main-app channel RPCs do NOT accept admins who are not accepted
--   beta subscribers).
-- * Channel media lives in the PRIVATE bucket 'cipher-channels' (never
--   a public bucket): storage SELECT requires accepted-beta, INSERT
--   requires accepted-beta and the caller's own uid as first folder.
--   A leaked object path is useless to a non-beta account.
-- * A feature flag 'channels' (audience 'beta') is seeded as a kill
--   switch for the client UI; the RPC gate above does not depend on it.
--
-- Content model: channels are broadcast (owner posts, followers read /
-- react / vote), so posts are stored server-readable like announcements
-- and stories, NOT end-to-end encrypted. Do not present them as E2E.
--
-- Post kinds: text | photo | video | poll | quiz | question.
-- Quiz = poll options + one correct option (hidden until the follower
-- answers; answers are final). Question = open question followers
-- answer in text; ONLY the channel owner can list/manage responses.
-- PRIVACY (server-enforced, applies to question responses AND every
-- member list): people are exposed as display name + avatar ONLY —
-- never phone number, username, email, user_id, or any contact field.
-- Member rows carry an opaque row reference (follow/admin row id) so
-- the owner can promote/remove admins without learning a user_id.
-- Followers list shows only the caller's contacts + channel admins
-- (WhatsApp rule); the caller's own row is not listed there.
-- PRIVACY (server-enforced): a question response is exposed to the
-- owner as display name + avatar ONLY. The response JSON never carries
-- user_id, username, discriminator, email, phone, or any contact
-- field, search matches display name / answer text only (never
-- username), and the avatar is masked by the responder's own
-- avatar_visibility (private.cipher_can_view_avatar). Followers see
-- only their own answer (+ the owner's reply to them) and never the
-- response count or anyone else's answer.

create table if not exists public.cipher_channels (
  id uuid primary key default gen_random_uuid(),
  owner_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  handle text not null unique
    check (handle ~ '^[a-z][a-z0-9_]{2,31}$'),
  name text not null check (length(trim(name)) between 1 and 80),
  description text check (description is null or length(description) <= 500),
  avatar_path text check (avatar_path is null or length(avatar_path) <= 300),
  status text not null default 'active'
    check (status in ('active', 'suspended', 'removed')),
  suspended_until timestamptz,
  suspension_reason text check (suspension_reason is null or length(suspension_reason) <= 500),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index if not exists cipher_channels_owner_idx
  on public.cipher_channels (owner_id, created_at desc);
create index if not exists cipher_channels_status_idx
  on public.cipher_channels (status, created_at desc);

create table if not exists public.cipher_channel_follows (
  -- Opaque row reference handed to clients instead of user_id.
  id uuid not null default gen_random_uuid() unique,
  channel_id uuid not null
    references public.cipher_channels(id) on delete cascade,
  user_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  -- Notifications are opt-in per channel (WhatsApp default is muted
  -- until the follower turns the bell on).
  notify boolean not null default false,
  created_at timestamptz not null default now(),
  primary key (channel_id, user_id)
);
create index if not exists cipher_channel_follows_user_idx
  on public.cipher_channel_follows (user_id, created_at desc);

-- Channel admins (owner is implicit in cipher_channels.owner_id and
-- is never a row here). Admins can post, edit channel info, moderate
-- posts, and manage question responses; only the owner deletes the
-- channel or adds/removes admins. An admin can dismiss themselves.
create table if not exists public.cipher_channel_admins (
  id uuid primary key default gen_random_uuid(),
  channel_id uuid not null
    references public.cipher_channels(id) on delete cascade,
  user_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  added_by uuid references public.cipher_profiles(user_id) on delete set null,
  created_at timestamptz not null default now(),
  unique (channel_id, user_id)
);
create index if not exists cipher_channel_admins_user_idx
  on public.cipher_channel_admins (user_id);

-- Follow/unfollow history so Insights can report NET follows (30d);
-- the follows table alone cannot, since unfollow deletes the row.
create table if not exists public.cipher_channel_follow_events (
  id uuid primary key default gen_random_uuid(),
  channel_id uuid not null
    references public.cipher_channels(id) on delete cascade,
  user_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  action text not null check (action in ('follow', 'unfollow')),
  created_at timestamptz not null default now()
);
create index if not exists cipher_channel_follow_events_idx
  on public.cipher_channel_follow_events (channel_id, created_at desc);

create table if not exists public.cipher_channel_posts (
  id uuid primary key default gen_random_uuid(),
  channel_id uuid not null
    references public.cipher_channels(id) on delete cascade,
  author_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  kind text not null check (kind in ('text', 'photo', 'video', 'poll', 'quiz', 'question')),
  body text check (body is null or length(body) <= 4000),
  media_path text check (media_path is null or length(media_path) <= 300),
  media_mime text,
  media_size bigint check (media_size is null or media_size > 0),
  media_width integer,
  media_height integer,
  status text not null default 'active'
    check (status in ('active', 'removed')),
  view_count bigint not null default 0,
  forward_count bigint not null default 0,
  client_post_id text,
  -- Quiz only: index (position) of the correct poll option.
  quiz_correct_position integer
    check (quiz_correct_position is null
           or quiz_correct_position between 0 and 9),
  created_at timestamptz not null default now(),
  check ((kind in ('photo', 'video')) = (media_path is not null)),
  check (kind not in ('text', 'question', 'quiz')
         or length(trim(coalesce(body, ''))) > 0),
  check ((kind = 'quiz') = (quiz_correct_position is not null))
);
create unique index if not exists cipher_channel_posts_client_idx
  on public.cipher_channel_posts (channel_id, client_post_id)
  where client_post_id is not null;
create index if not exists cipher_channel_posts_channel_idx
  on public.cipher_channel_posts (channel_id, created_at desc);

create table if not exists public.cipher_channel_post_forwards (
  id uuid primary key default gen_random_uuid(),
  post_id uuid not null
    references public.cipher_channel_posts(id) on delete cascade,
  user_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  created_at timestamptz not null default now()
);
create index if not exists cipher_channel_forwards_idx
  on public.cipher_channel_post_forwards (user_id, created_at desc);

create table if not exists public.cipher_channel_post_views (
  post_id uuid not null
    references public.cipher_channel_posts(id) on delete cascade,
  user_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  viewed_at timestamptz not null default now(),
  primary key (post_id, user_id)
);

create table if not exists public.cipher_channel_reactions (
  post_id uuid not null
    references public.cipher_channel_posts(id) on delete cascade,
  user_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  emoji text not null check (length(emoji) between 1 and 16),
  created_at timestamptz not null default now(),
  primary key (post_id, user_id)
);

create table if not exists public.cipher_channel_poll_options (
  id uuid primary key default gen_random_uuid(),
  post_id uuid not null
    references public.cipher_channel_posts(id) on delete cascade,
  position integer not null check (position between 0 and 9),
  text text not null check (length(trim(text)) between 1 and 200),
  unique (post_id, position)
);

create table if not exists public.cipher_channel_poll_votes (
  post_id uuid not null
    references public.cipher_channel_posts(id) on delete cascade,
  option_id uuid not null
    references public.cipher_channel_poll_options(id) on delete cascade,
  user_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  created_at timestamptz not null default now(),
  primary key (post_id, user_id)
);

-- One text answer per follower per question post. starred / owner_reply
-- are the owner's management state; only owner RPCs can read or change
-- them. No client policies/grants (RPC-only, like every channel table).
create table if not exists public.cipher_channel_question_responses (
  id uuid primary key default gen_random_uuid(),
  post_id uuid not null
    references public.cipher_channel_posts(id) on delete cascade,
  user_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  body text not null check (length(trim(body)) between 1 and 1000),
  starred boolean not null default false,
  owner_reply text check (owner_reply is null
                          or length(trim(owner_reply)) between 1 and 1000),
  owner_reply_at timestamptz,
  status text not null default 'active'
    check (status in ('active', 'removed')),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (post_id, user_id)
);
create index if not exists cipher_channel_qresp_post_idx
  on public.cipher_channel_question_responses (post_id, created_at desc);
create index if not exists cipher_channel_qresp_starred_idx
  on public.cipher_channel_question_responses (post_id)
  where starred and status = 'active';

create table if not exists public.cipher_channel_reports (
  id uuid primary key default gen_random_uuid(),
  reporter_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  channel_id uuid not null
    references public.cipher_channels(id) on delete cascade,
  post_id uuid references public.cipher_channel_posts(id) on delete set null,
  reason text not null check (length(trim(reason)) between 1 and 500),
  status text not null default 'open'
    check (status in ('open', 'resolved', 'dismissed')),
  created_at timestamptz not null default now(),
  resolved_at timestamptz,
  resolved_by uuid
);
create index if not exists cipher_channel_reports_status_idx
  on public.cipher_channel_reports (status, created_at desc);

-- Push queue for opted-in followers. Drained by the cipher-push sender
-- (service_role); no client access at all. Rows are only created for
-- followers who are still accepted-beta and not banned at post time.
create table if not exists public.cipher_channel_notification_outbox (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  channel_id uuid not null
    references public.cipher_channels(id) on delete cascade,
  post_id uuid not null
    references public.cipher_channel_posts(id) on delete cascade,
  created_at timestamptz not null default now(),
  sent_at timestamptz,
  unique (user_id, post_id)
);
create index if not exists cipher_channel_notif_pending_idx
  on public.cipher_channel_notification_outbox (created_at)
  where sent_at is null;

-- RPC-only: no policies, no client grants on any channel table.
do $$
declare t text;
begin
  foreach t in array array[
    'cipher_channels', 'cipher_channel_follows', 'cipher_channel_admins',
    'cipher_channel_follow_events', 'cipher_channel_posts',
    'cipher_channel_post_views', 'cipher_channel_post_forwards',
    'cipher_channel_reactions',
    'cipher_channel_poll_options', 'cipher_channel_poll_votes',
    'cipher_channel_question_responses',
    'cipher_channel_reports', 'cipher_channel_notification_outbox']
  loop
    execute format('alter table public.%I enable row level security', t);
    execute format('revoke all on public.%I from public, anon, authenticated', t);
  end loop;
end $$;

-- Private media bucket. Path shape: {owner_uid}/{channel_id}/{file}.
insert into storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
values ('cipher-channels', 'cipher-channels', false, 52428800,
        array['image/jpeg', 'image/png', 'image/webp', 'image/gif',
              'video/mp4', 'video/quicktime', 'video/webm'])
on conflict (id) do nothing;

drop policy if exists cipher_channels_media_read_beta on storage.objects;
create policy cipher_channels_media_read_beta on storage.objects
  for select to authenticated
  using (bucket_id = 'cipher-channels'
         and private.cipher_is_beta_subscriber((select auth.uid()))
         and not exists (select 1 from public.cipher_profiles p
                         where p.user_id = (select auth.uid()) and p.is_banned));

drop policy if exists cipher_channels_media_write_own on storage.objects;
create policy cipher_channels_media_write_own on storage.objects
  for insert to authenticated
  with check (bucket_id = 'cipher-channels'
              and (storage.foldername(name))[1] = (select auth.uid())::text
              and private.cipher_is_beta_subscriber((select auth.uid()))
              and not exists (select 1 from public.cipher_profiles p
                              where p.user_id = (select auth.uid()) and p.is_banned));

drop policy if exists cipher_channels_media_delete_own on storage.objects;
create policy cipher_channels_media_delete_own on storage.objects
  for delete to authenticated
  using (bucket_id = 'cipher-channels'
         and (storage.foldername(name))[1] = (select auth.uid())::text);

-- Kill switch for the client UI (server RPC gate does not depend on it).
insert into public.cipher_feature_flags (flag_key, title, description, audience)
values ('channels', 'Channels (Beta)',
        'WhatsApp-like channels, accepted beta subscribers only', 'beta')
on conflict (flag_key) do nothing;

-- The one gate every user-facing channel RPC calls first.
create or replace function private.cipher_require_beta()
returns uuid
language plpgsql
stable security definer
set search_path to ''
as $$
declare v_user uuid := (select auth.uid());
begin
  if v_user is null
     or not private.cipher_is_beta_subscriber(v_user)
     or exists (select 1 from public.cipher_profiles
                where user_id = v_user and is_banned) then
    raise exception 'Channels are available to accepted beta subscribers only'
      using errcode = '42501';
  end if;
  return v_user;
end;
$$;
revoke all on function private.cipher_require_beta()
  from public, anon, authenticated;

-- Owner or appointed admin of a channel (posting / settings /
-- response management). Owner-only actions check owner_id directly.
create or replace function private.cipher_is_channel_admin(
  p_channel_id uuid, p_user uuid
) returns boolean
language sql
stable security definer
set search_path to ''
as $$
  select exists (select 1 from public.cipher_channels c
                 where c.id = p_channel_id and c.owner_id = p_user)
      or exists (select 1 from public.cipher_channel_admins a
                 where a.channel_id = p_channel_id and a.user_id = p_user);
$$;
revoke all on function private.cipher_is_channel_admin(uuid, uuid)
  from public, anon, authenticated;

-- Shared channel JSON shape (caller-relative: following / notify / mine).
create or replace function private.cipher_channel_json(
  p_channel public.cipher_channels, p_user uuid
) returns jsonb
language sql
stable security definer
set search_path to ''
as $$
  select jsonb_build_object(
    'id', p_channel.id,
    'handle', p_channel.handle,
    'name', p_channel.name,
    'description', p_channel.description,
    'avatar_path', p_channel.avatar_path,
    'status', case when p_channel.status = 'suspended'
                   and p_channel.suspended_until is not null
                   and p_channel.suspended_until <= now()
                 then 'active' else p_channel.status end,
    'suspended_until', p_channel.suspended_until,
    'owner_id', p_channel.owner_id,
    -- Display name only: no owner username/contact field is exposed.
    'owner_name', (select nullif(trim(p.display_name), '')
                   from public.cipher_profiles p
                   where p.user_id = p_channel.owner_id),
    'owner_is_verified', (select p.is_verified from public.cipher_profiles p
                          where p.user_id = p_channel.owner_id),
    'owner_is_official_label', (select p.is_official_label
                                from public.cipher_profiles p
                                where p.user_id = p_channel.owner_id),
    'is_mine', p_channel.owner_id = p_user,
    'is_admin', private.cipher_is_channel_admin(p_channel.id, p_user),
    'admin_count', 1 + (select count(*) from public.cipher_channel_admins a
                        where a.channel_id = p_channel.id),
    'follower_count', (select count(*) from public.cipher_channel_follows f
                       where f.channel_id = p_channel.id),
    'following', exists (select 1 from public.cipher_channel_follows f
                         where f.channel_id = p_channel.id and f.user_id = p_user),
    'notify', coalesce((select f.notify from public.cipher_channel_follows f
                        where f.channel_id = p_channel.id and f.user_id = p_user), false),
    'last_post_at', (select max(po.created_at) from public.cipher_channel_posts po
                     where po.channel_id = p_channel.id and po.status = 'active'),
    'created_at', p_channel.created_at
  );
$$;
revoke all on function private.cipher_channel_json(public.cipher_channels, uuid)
  from public, anon, authenticated;

-- ---- User RPCs (accepted beta only, every one) ----

create or replace function public.cipher_create_channel(
  p_handle text, p_name text, p_description text default null,
  p_avatar_path text default null
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_handle text := lower(trim(coalesce(p_handle, '')));
  v_channel public.cipher_channels%rowtype;
begin
  if v_handle !~ '^[a-z][a-z0-9_]{2,31}$' then
    raise exception 'Invalid channel handle (3-32 lowercase letters, digits, underscore)';
  end if;
  if length(trim(coalesce(p_name, ''))) not between 1 and 80 then
    raise exception 'Invalid channel name';
  end if;
  if length(coalesce(p_description, '')) > 500 then
    raise exception 'Channel description is too long';
  end if;
  if p_avatar_path is not null
     and p_avatar_path not like v_user::text || '/%' then
    raise exception 'Invalid channel avatar';
  end if;
  if (select count(*) from public.cipher_channels
      where owner_id = v_user and status <> 'removed') >= 5 then
    raise exception 'Channel limit reached (5)';
  end if;
  insert into public.cipher_channels (owner_id, handle, name, description, avatar_path)
  values (v_user, v_handle, trim(p_name),
          nullif(trim(coalesce(p_description, '')), ''), p_avatar_path)
  returning * into v_channel;
  -- Owner follows own channel (notify off: owners are not notified).
  insert into public.cipher_channel_follows (channel_id, user_id)
  values (v_channel.id, v_user) on conflict do nothing;
  return private.cipher_channel_json(v_channel, v_user);
exception when unique_violation then
  raise exception 'That channel handle is taken';
end;
$$;
revoke all on function public.cipher_create_channel(text, text, text, text) from public, anon;
grant execute on function public.cipher_create_channel(text, text, text, text) to authenticated;

create or replace function public.cipher_update_channel(
  p_channel_id uuid, p_name text, p_description text default null,
  p_avatar_path text default null
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_channel public.cipher_channels%rowtype;
begin
  if length(trim(coalesce(p_name, ''))) not between 1 and 80 then
    raise exception 'Invalid channel name';
  end if;
  if p_avatar_path is not null
     and p_avatar_path not like v_user::text || '/%' then
    raise exception 'Invalid channel avatar';
  end if;
  update public.cipher_channels
  set name = trim(p_name),
      description = nullif(trim(coalesce(p_description, '')), ''),
      avatar_path = coalesce(p_avatar_path, avatar_path),
      updated_at = now()
  where id = p_channel_id and status <> 'removed'
    and private.cipher_is_channel_admin(p_channel_id, v_user)
  returning * into v_channel;
  if not found then raise exception 'Channel not found'; end if;
  return private.cipher_channel_json(v_channel, v_user);
end;
$$;
revoke all on function public.cipher_update_channel(uuid, text, text, text) from public, anon;
grant execute on function public.cipher_update_channel(uuid, text, text, text) to authenticated;

-- Owner deletes own channel (soft remove: posts/follows stop resolving
-- for every user RPC; rows remain for admin/audit).
create or replace function public.cipher_delete_channel(p_channel_id uuid)
returns void
language plpgsql
security definer
set search_path to ''
as $$
declare v_user uuid := private.cipher_require_beta();
begin
  update public.cipher_channels
  set status = 'removed', updated_at = now()
  where id = p_channel_id and owner_id = v_user and status <> 'removed';
  if not found then raise exception 'Channel not found'; end if;
end;
$$;
revoke all on function public.cipher_delete_channel(uuid) from public, anon;
grant execute on function public.cipher_delete_channel(uuid) to authenticated;

-- Channels the caller follows (including own), newest activity first.
create or replace function public.cipher_my_channels()
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare v_user uuid := private.cipher_require_beta();
begin
  return coalesce((
    select jsonb_agg(private.cipher_channel_json(c, v_user)
                     order by coalesce(
                       (select max(po.created_at) from public.cipher_channel_posts po
                        where po.channel_id = c.id and po.status = 'active'),
                       c.created_at) desc)
    from public.cipher_channels c
    join public.cipher_channel_follows f
      on f.channel_id = c.id and f.user_id = v_user
    where c.status <> 'removed'
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_my_channels() from public, anon;
grant execute on function public.cipher_my_channels() to authenticated;

-- Discover/search: active channels only, most followed first. Suspended
-- and removed channels never appear here.
create or replace function public.cipher_discover_channels(
  p_query text default null, p_limit integer default 50,
  p_offset integer default 0
) returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_q text := nullif(trim(coalesce(p_query, '')), '');
begin
  return coalesce((
    select jsonb_agg(x.j order by x.followers desc, x.created_at desc)
    from (
      select private.cipher_channel_json(c, v_user) as j,
             (select count(*) from public.cipher_channel_follows f
              where f.channel_id = c.id) as followers,
             c.created_at
      from public.cipher_channels c
      where (c.status = 'active'
             or (c.status = 'suspended' and c.suspended_until <= now()))
        and (v_q is null
             or c.name ilike '%' || v_q || '%'
             or c.handle ilike '%' || lower(v_q) || '%'
             or coalesce(c.description, '') ilike '%' || v_q || '%')
      order by followers desc, c.created_at desc
      limit least(greatest(coalesce(p_limit, 50), 1), 100)
      offset greatest(coalesce(p_offset, 0), 0)
    ) x
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_discover_channels(text, integer, integer) from public, anon;
grant execute on function public.cipher_discover_channels(text, integer, integer) to authenticated;

create or replace function public.cipher_get_channel(
  p_channel_id uuid default null, p_handle text default null
) returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_channel public.cipher_channels%rowtype;
begin
  select * into v_channel from public.cipher_channels
  where status <> 'removed'
    and ((p_channel_id is not null and id = p_channel_id)
         or (p_channel_id is null and handle = lower(trim(coalesce(p_handle, '')))));
  if not found then raise exception 'Channel not found'; end if;
  -- A suspended channel is visible only to its owner (so they see why);
  -- everyone else gets the same not-found as a removed channel.
  if v_channel.status = 'suspended'
     and (v_channel.suspended_until is null or v_channel.suspended_until > now())
     and not private.cipher_is_channel_admin(v_channel.id, v_user) then
    raise exception 'Channel not found';
  end if;
  return private.cipher_channel_json(v_channel, v_user);
end;
$$;
revoke all on function public.cipher_get_channel(uuid, text) from public, anon;
grant execute on function public.cipher_get_channel(uuid, text) to authenticated;

create or replace function public.cipher_follow_channel(p_channel_id uuid)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_channel public.cipher_channels%rowtype;
begin
  select * into v_channel from public.cipher_channels
  where id = p_channel_id
    and (status = 'active'
         or (status = 'suspended' and suspended_until <= now()));
  if not found then raise exception 'Channel not found'; end if;
  insert into public.cipher_channel_follows (channel_id, user_id)
  values (p_channel_id, v_user) on conflict do nothing;
  if found and v_channel.owner_id <> v_user then
    insert into public.cipher_channel_follow_events (channel_id, user_id, action)
    values (p_channel_id, v_user, 'follow');
  end if;
  return private.cipher_channel_json(v_channel, v_user);
end;
$$;
revoke all on function public.cipher_follow_channel(uuid) from public, anon;
grant execute on function public.cipher_follow_channel(uuid) to authenticated;

create or replace function public.cipher_unfollow_channel(p_channel_id uuid)
returns void
language plpgsql
security definer
set search_path to ''
as $$
declare v_user uuid := private.cipher_require_beta();
begin
  -- Owners cannot unfollow their own channel (delete it instead).
  delete from public.cipher_channel_follows f
  using public.cipher_channels c
  where f.channel_id = p_channel_id and f.user_id = v_user
    and c.id = f.channel_id and c.owner_id <> v_user;
  if found then
    insert into public.cipher_channel_follow_events (channel_id, user_id, action)
    values (p_channel_id, v_user, 'unfollow');
    -- Leaving the channel also ends an admin appointment.
    delete from public.cipher_channel_admins
    where channel_id = p_channel_id and user_id = v_user;
  end if;
end;
$$;
revoke all on function public.cipher_unfollow_channel(uuid) from public, anon;
grant execute on function public.cipher_unfollow_channel(uuid) to authenticated;

create or replace function public.cipher_set_channel_notify(
  p_channel_id uuid, p_notify boolean
) returns void
language plpgsql
security definer
set search_path to ''
as $$
declare v_user uuid := private.cipher_require_beta();
begin
  update public.cipher_channel_follows
  set notify = coalesce(p_notify, false)
  where channel_id = p_channel_id and user_id = v_user;
  if not found then raise exception 'Follow the channel first'; end if;
end;
$$;
revoke all on function public.cipher_set_channel_notify(uuid, boolean) from public, anon;
grant execute on function public.cipher_set_channel_notify(uuid, boolean) to authenticated;

-- Shared post JSON: reactions summary + my reaction, poll options with
-- counts + my vote, view count. Caller-relative fields only.
create or replace function private.cipher_channel_post_json(
  p_post public.cipher_channel_posts, p_user uuid
) returns jsonb
language sql
stable security definer
set search_path to ''
as $$
  select jsonb_build_object(
    'id', p_post.id,
    'channel_id', p_post.channel_id,
    'author_id', p_post.author_id,
    'kind', p_post.kind,
    'body', p_post.body,
    'media_path', p_post.media_path,
    'media_mime', p_post.media_mime,
    'media_size', p_post.media_size,
    'media_width', p_post.media_width,
    'media_height', p_post.media_height,
    'view_count', p_post.view_count,
    'forward_count', p_post.forward_count,
    'created_at', p_post.created_at,
    'reactions', coalesce((
      select jsonb_agg(jsonb_build_object('emoji', r.emoji, 'count', r.n)
                       order by r.n desc)
      from (select emoji, count(*) as n
            from public.cipher_channel_reactions
            where post_id = p_post.id group by emoji) r), '[]'::jsonb),
    'my_reaction', (select emoji from public.cipher_channel_reactions
                    where post_id = p_post.id and user_id = p_user),
    'poll_options', case when p_post.kind in ('poll', 'quiz') then coalesce((
      select jsonb_agg(jsonb_build_object(
               'id', o.id, 'text', o.text,
               'votes', (select count(*) from public.cipher_channel_poll_votes v
                         where v.option_id = o.id))
             order by o.position)
      from public.cipher_channel_poll_options o
      where o.post_id = p_post.id), '[]'::jsonb) end,
    'my_vote', (select option_id from public.cipher_channel_poll_votes
                where post_id = p_post.id and user_id = p_user),
    -- Quiz answer key: owner always, followers only after answering.
    'quiz_correct_position', case
      when p_post.kind = 'quiz' and (p_post.author_id = p_user or exists (
             select 1 from public.cipher_channel_poll_votes v
             where v.post_id = p_post.id and v.user_id = p_user))
      then p_post.quiz_correct_position end,
    -- Question: count is owner-only; a follower gets only their own
    -- answer and the owner's reply to them, nothing about anyone else.
    'response_count', case
      when p_post.kind = 'question' and p_post.author_id = p_user then (
        select count(*) from public.cipher_channel_question_responses r
        where r.post_id = p_post.id and r.status = 'active') end,
    'my_response', (select r.body
                    from public.cipher_channel_question_responses r
                    where r.post_id = p_post.id and r.user_id = p_user
                      and r.status = 'active'),
    'my_response_owner_reply', (select r.owner_reply
                    from public.cipher_channel_question_responses r
                    where r.post_id = p_post.id and r.user_id = p_user
                      and r.status = 'active')
  );
$$;
revoke all on function private.cipher_channel_post_json(public.cipher_channel_posts, uuid)
  from public, anon, authenticated;

-- Posts of a channel, newest first, cursor by created_at. Suspended
-- channels serve posts to the owner only.
create or replace function public.cipher_list_channel_posts(
  p_channel_id uuid, p_before timestamptz default null,
  p_limit integer default 50, p_query text default null
) returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_channel public.cipher_channels%rowtype;
begin
  select * into v_channel from public.cipher_channels
  where id = p_channel_id and status <> 'removed';
  if not found
     or (v_channel.status = 'suspended'
         and (v_channel.suspended_until is null or v_channel.suspended_until > now())
         and not private.cipher_is_channel_admin(v_channel.id, v_user)) then
    raise exception 'Channel not found';
  end if;
  return coalesce((
    select jsonb_agg(private.cipher_channel_post_json(po, v_user)
                     order by po.created_at desc)
    from (
      select * from public.cipher_channel_posts
      where channel_id = p_channel_id and status = 'active'
        and (p_before is null or created_at < p_before)
        and (nullif(trim(coalesce(p_query, '')), '') is null
             or coalesce(body, '') ilike
                '%' || trim(p_query) || '%')
      order by created_at desc
      limit least(greatest(coalesce(p_limit, 50), 1), 100)
    ) po
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_list_channel_posts(uuid, timestamptz, integer, text) from public, anon;
grant execute on function public.cipher_list_channel_posts(uuid, timestamptz, integer, text) to authenticated;

-- Owner-only posting. kind: text | photo | video | poll | quiz |
-- question. Media must already be uploaded to cipher-channels under
-- {owner}/{channel}/... Poll/quiz: p_body is the question,
-- p_poll_options 2-10 option texts; quiz also takes
-- p_quiz_correct_position (0-based index into p_poll_options).
-- Question: p_body is the open question followers answer in text.
create or replace function public.cipher_create_channel_post(
  p_channel_id uuid, p_kind text, p_body text default null,
  p_media_path text default null, p_media_mime text default null,
  p_media_size bigint default null, p_media_width integer default null,
  p_media_height integer default null, p_poll_options jsonb default null,
  p_client_post_id text default null,
  p_quiz_correct_position integer default null
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_channel public.cipher_channels%rowtype;
  v_post public.cipher_channel_posts%rowtype;
  v_opt text;
  v_pos integer := 0;
  v_seen text[] := '{}';
begin
  select * into v_channel from public.cipher_channels
  where id = p_channel_id
    and private.cipher_is_channel_admin(p_channel_id, v_user)
    and (status = 'active'
         or (status = 'suspended' and suspended_until <= now()))
  for update;
  if not found then
    raise exception 'Channel not found or not yours to post in';
  end if;
  if coalesce(p_kind, '') not in ('text', 'photo', 'video', 'poll', 'quiz', 'question') then
    raise exception 'Invalid post kind';
  end if;
  if length(coalesce(p_body, '')) > 4000 then
    raise exception 'Post text is too long';
  end if;
  if p_kind = 'text' and length(trim(coalesce(p_body, ''))) = 0 then
    raise exception 'Post text is empty';
  end if;
  if p_kind in ('photo', 'video') then
    if p_media_path is null
       or p_media_path not like v_user::text || '/' || p_channel_id::text || '/%'
       or p_media_path like '%..%' then
      raise exception 'Invalid post media';
    end if;
    if p_kind = 'photo' and coalesce(p_media_mime, '') not in
         ('image/jpeg', 'image/png', 'image/webp', 'image/gif') then
      raise exception 'Invalid photo type';
    end if;
    if p_kind = 'video' and coalesce(p_media_mime, '') not in
         ('video/mp4', 'video/quicktime', 'video/webm') then
      raise exception 'Invalid video type';
    end if;
    if coalesce(p_media_size, 0) <= 0 or p_media_size > 52428800 then
      raise exception 'Invalid media size (max 50 MB)';
    end if;
  elsif p_media_path is not null then
    raise exception 'This post kind takes no media';
  end if;
  if p_kind = 'question'
     and length(trim(coalesce(p_body, ''))) not between 1 and 500 then
    raise exception 'Question must be 1 to 500 characters';
  end if;
  if p_kind in ('poll', 'quiz') then
    if length(trim(coalesce(p_body, ''))) = 0 then
      raise exception 'Poll question is empty';
    end if;
    if p_poll_options is null or jsonb_typeof(p_poll_options) <> 'array'
       or jsonb_array_length(p_poll_options) not between 2 and 10 then
      raise exception 'Poll needs 2 to 10 options';
    end if;
    if p_kind = 'quiz' and (p_quiz_correct_position is null
       or p_quiz_correct_position < 0
       or p_quiz_correct_position >= jsonb_array_length(p_poll_options)) then
      raise exception 'Quiz needs one correct option';
    end if;
    for v_opt in select trim(x) from jsonb_array_elements_text(p_poll_options) x loop
      if length(v_opt) not between 1 and 200
         or lower(v_opt) = any(v_seen) then
        raise exception 'Invalid poll option';
      end if;
      v_seen := v_seen || lower(v_opt);
    end loop;
  end if;
  if (select count(*) from public.cipher_channel_posts
      where channel_id = p_channel_id
        and created_at > now() - interval '1 hour') >= 30 then
    raise exception 'Posting limit reached (30 per hour)';
  end if;
  insert into public.cipher_channel_posts (
    channel_id, author_id, kind, body, media_path, media_mime,
    media_size, media_width, media_height, client_post_id,
    quiz_correct_position)
  values (
    p_channel_id, v_user, p_kind, nullif(trim(coalesce(p_body, '')), ''),
    p_media_path, p_media_mime, p_media_size, p_media_width,
    p_media_height, nullif(trim(coalesce(p_client_post_id, '')), ''),
    case when p_kind = 'quiz' then p_quiz_correct_position end)
  on conflict (channel_id, client_post_id) where client_post_id is not null
  do nothing
  returning * into v_post;
  if v_post.id is null then
    -- Idempotent retry of the same client post.
    select * into v_post from public.cipher_channel_posts
    where channel_id = p_channel_id and client_post_id = p_client_post_id;
    return private.cipher_channel_post_json(v_post, v_user);
  end if;
  if p_kind in ('poll', 'quiz') then
    for v_opt in select trim(x) from jsonb_array_elements_text(p_poll_options) x loop
      insert into public.cipher_channel_poll_options (post_id, position, text)
      values (v_post.id, v_pos, v_opt);
      v_pos := v_pos + 1;
    end loop;
  end if;
  update public.cipher_channels set updated_at = now() where id = p_channel_id;
  -- Opted-in followers only, still accepted-beta and not banned.
  insert into public.cipher_channel_notification_outbox (user_id, channel_id, post_id)
  select f.user_id, p_channel_id, v_post.id
  from public.cipher_channel_follows f
  join public.cipher_profiles p on p.user_id = f.user_id and not p.is_banned
  where f.channel_id = p_channel_id and f.notify and f.user_id <> v_user
    and private.cipher_is_beta_subscriber(f.user_id)
  on conflict do nothing;
  return private.cipher_channel_post_json(v_post, v_user);
end;
$$;
revoke all on function public.cipher_create_channel_post(uuid, text, text, text, text, bigint, integer, integer, jsonb, text, integer) from public, anon;
grant execute on function public.cipher_create_channel_post(uuid, text, text, text, text, bigint, integer, integer, jsonb, text, integer) to authenticated;

create or replace function public.cipher_delete_channel_post(p_post_id uuid)
returns void
language plpgsql
security definer
set search_path to ''
as $$
declare v_user uuid := private.cipher_require_beta();
begin
  update public.cipher_channel_posts po
  set status = 'removed'
  from public.cipher_channels c
  where po.id = p_post_id and po.status = 'active'
    and c.id = po.channel_id
    and private.cipher_is_channel_admin(c.id, v_user);
  if not found then raise exception 'Post not found'; end if;
end;
$$;
revoke all on function public.cipher_delete_channel_post(uuid) from public, anon;
grant execute on function public.cipher_delete_channel_post(uuid) to authenticated;

-- React (one reaction per user per post; same emoji again or null
-- removes it). Returns the updated post.
create or replace function public.cipher_react_channel_post(
  p_post_id uuid, p_emoji text default null
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_post public.cipher_channel_posts%rowtype;
  v_existing text;
begin
  select po.* into v_post
  from public.cipher_channel_posts po
  join public.cipher_channels c on c.id = po.channel_id
  where po.id = p_post_id and po.status = 'active'
    and (c.status = 'active'
         or (c.status = 'suspended' and c.suspended_until <= now()));
  if not found then raise exception 'Post not found'; end if;
  select emoji into v_existing from public.cipher_channel_reactions
  where post_id = p_post_id and user_id = v_user;
  if p_emoji is null or v_existing = p_emoji then
    delete from public.cipher_channel_reactions
    where post_id = p_post_id and user_id = v_user;
  else
    if length(p_emoji) not between 1 and 16 then
      raise exception 'Invalid reaction';
    end if;
    insert into public.cipher_channel_reactions (post_id, user_id, emoji)
    values (p_post_id, v_user, p_emoji)
    on conflict (post_id, user_id) do update set emoji = excluded.emoji;
  end if;
  return private.cipher_channel_post_json(v_post, v_user);
end;
$$;
revoke all on function public.cipher_react_channel_post(uuid, text) from public, anon;
grant execute on function public.cipher_react_channel_post(uuid, text) to authenticated;

-- Single-choice vote (poll: tap another option to move the vote;
-- quiz: the first answer is final and reveals the correct option).
create or replace function public.cipher_vote_channel_poll(
  p_post_id uuid, p_option_id uuid
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_post public.cipher_channel_posts%rowtype;
begin
  select po.* into v_post
  from public.cipher_channel_posts po
  join public.cipher_channels c on c.id = po.channel_id
  where po.id = p_post_id and po.status = 'active'
    and po.kind in ('poll', 'quiz')
    and (c.status = 'active'
         or (c.status = 'suspended' and c.suspended_until <= now()));
  if not found then raise exception 'Poll not found'; end if;
  if not exists (select 1 from public.cipher_channel_poll_options
                 where id = p_option_id and post_id = p_post_id) then
    raise exception 'Invalid poll option';
  end if;
  if v_post.kind = 'quiz' then
    insert into public.cipher_channel_poll_votes (post_id, option_id, user_id)
    values (p_post_id, p_option_id, v_user)
    on conflict (post_id, user_id) do nothing;
  else
    insert into public.cipher_channel_poll_votes (post_id, option_id, user_id)
    values (p_post_id, p_option_id, v_user)
    on conflict (post_id, user_id) do update set option_id = excluded.option_id;
  end if;
  return private.cipher_channel_post_json(v_post, v_user);
end;
$$;
revoke all on function public.cipher_vote_channel_poll(uuid, uuid) from public, anon;
grant execute on function public.cipher_vote_channel_poll(uuid, uuid) to authenticated;

-- Unique view counts: one counted view per user per post, owner views
-- never count. Client sends the posts that became visible.
create or replace function public.cipher_mark_channel_posts_viewed(
  p_post_ids uuid[]
) returns void
language plpgsql
security definer
set search_path to ''
as $$
declare v_user uuid := private.cipher_require_beta();
begin
  with inserted as (
    insert into public.cipher_channel_post_views (post_id, user_id)
    select po.id, v_user
    from public.cipher_channel_posts po
    join public.cipher_channels c on c.id = po.channel_id
    where po.id = any(coalesce(p_post_ids, '{}'::uuid[]))
      and po.status = 'active'
      and (c.status = 'active'
           or (c.status = 'suspended' and c.suspended_until <= now()))
      and c.owner_id <> v_user
    on conflict do nothing
    returning post_id
  )
  update public.cipher_channel_posts po
  set view_count = po.view_count + 1
  from inserted i where po.id = i.post_id;
end;
$$;
revoke all on function public.cipher_mark_channel_posts_viewed(uuid[]) from public, anon;
grant execute on function public.cipher_mark_channel_posts_viewed(uuid[]) to authenticated;

-- Forward a post (client opens the share sheet with the channel deep
-- link cipher://channel/<id>); counted server-side, rate-limited.
create or replace function public.cipher_forward_channel_post(p_post_id uuid)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_post public.cipher_channel_posts%rowtype;
begin
  select po.* into v_post
  from public.cipher_channel_posts po
  join public.cipher_channels c on c.id = po.channel_id
  where po.id = p_post_id and po.status = 'active'
    and (c.status = 'active'
         or (c.status = 'suspended' and c.suspended_until <= now()));
  if not found then raise exception 'Post not found'; end if;
  if (select count(*) from public.cipher_channel_post_forwards
      where user_id = v_user
        and created_at > now() - interval '1 hour') >= 60 then
    raise exception 'Forward limit reached';
  end if;
  insert into public.cipher_channel_post_forwards (post_id, user_id)
  values (p_post_id, v_user);
  update public.cipher_channel_posts
  set forward_count = forward_count + 1
  where id = p_post_id returning * into v_post;
  return private.cipher_channel_post_json(v_post, v_user);
end;
$$;
revoke all on function public.cipher_forward_channel_post(uuid) from public, anon;
grant execute on function public.cipher_forward_channel_post(uuid) to authenticated;

create or replace function public.cipher_report_channel(
  p_channel_id uuid, p_post_id uuid default null, p_reason text default null
) returns void
language plpgsql
security definer
set search_path to ''
as $$
declare v_user uuid := private.cipher_require_beta();
begin
  if length(trim(coalesce(p_reason, ''))) not between 1 and 500 then
    raise exception 'Report reason is required';
  end if;
  if not exists (select 1 from public.cipher_channels
                 where id = p_channel_id and status <> 'removed') then
    raise exception 'Channel not found';
  end if;
  if p_post_id is not null and not exists (
       select 1 from public.cipher_channel_posts
       where id = p_post_id and channel_id = p_channel_id) then
    raise exception 'Post not found';
  end if;
  if exists (select 1 from public.cipher_channel_reports
             where reporter_id = v_user and channel_id = p_channel_id
               and post_id is not distinct from p_post_id
               and status = 'open') then
    return; -- duplicate open report: no-op
  end if;
  insert into public.cipher_channel_reports
    (reporter_id, channel_id, post_id, reason)
  values (v_user, p_channel_id, p_post_id, trim(p_reason));
end;
$$;
revoke all on function public.cipher_report_channel(uuid, uuid, text) from public, anon;
grant execute on function public.cipher_report_channel(uuid, uuid, text) to authenticated;

-- Owner stats: totals + last-30-days + top posts. Owner only.
create or replace function public.cipher_channel_owner_stats(p_channel_id uuid)
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare v_user uuid := private.cipher_require_beta();
begin
  if not exists (select 1 from public.cipher_channels
                 where id = p_channel_id and status <> 'removed'
                   and private.cipher_is_channel_admin(p_channel_id, v_user)) then
    raise exception 'Channel not found';
  end if;
  return jsonb_build_object(
    'followers', (select count(*) from public.cipher_channel_follows
                  where channel_id = p_channel_id),
    'followers_30d', (select count(*) from public.cipher_channel_follows
                      where channel_id = p_channel_id
                        and created_at > now() - interval '30 days'),
    -- Insights (30 days): unique accounts that viewed any post, and
    -- net follows = follows - unfollows from the events log.
    'accounts_reached_30d', (select count(distinct v.user_id)
                      from public.cipher_channel_post_views v
                      join public.cipher_channel_posts po on po.id = v.post_id
                      where po.channel_id = p_channel_id
                        and v.viewed_at > now() - interval '30 days'),
    'net_follows_30d', (select coalesce(sum(
                          case action when 'follow' then 1 else -1 end), 0)
                      from public.cipher_channel_follow_events
                      where channel_id = p_channel_id
                        and created_at > now() - interval '30 days'),
    'notify_followers', (select count(*) from public.cipher_channel_follows
                         where channel_id = p_channel_id and notify),
    'posts', (select count(*) from public.cipher_channel_posts
              where channel_id = p_channel_id and status = 'active'),
    'views', (select coalesce(sum(view_count), 0)
              from public.cipher_channel_posts
              where channel_id = p_channel_id and status = 'active'),
    'reactions', (select count(*) from public.cipher_channel_reactions r
                  join public.cipher_channel_posts po on po.id = r.post_id
                  where po.channel_id = p_channel_id and po.status = 'active'),
    'poll_votes', (select count(*) from public.cipher_channel_poll_votes v
                   join public.cipher_channel_posts po on po.id = v.post_id
                   where po.channel_id = p_channel_id and po.status = 'active'),
    'question_responses', (select count(*)
                   from public.cipher_channel_question_responses r
                   join public.cipher_channel_posts po on po.id = r.post_id
                   where po.channel_id = p_channel_id and po.status = 'active'
                     and r.status = 'active'),
    'top_posts', coalesce((
      select jsonb_agg(jsonb_build_object(
               'id', po.id, 'kind', po.kind,
               'body', left(coalesce(po.body, ''), 120),
               'view_count', po.view_count, 'created_at', po.created_at)
             order by po.view_count desc)
      from (select * from public.cipher_channel_posts
            where channel_id = p_channel_id and status = 'active'
            order by view_count desc limit 5) po), '[]'::jsonb)
  );
end;
$$;
revoke all on function public.cipher_channel_owner_stats(uuid) from public, anon;
grant execute on function public.cipher_channel_owner_stats(uuid) to authenticated;


-- ---- Question posts: follower answers, owner-only response management.
-- Every RPC is accepted-beta gated like the rest; listing/starring/
-- replying additionally require channel ownership, enforced here, not
-- in the client. Response JSON is masked server-side: display name +
-- avatar only, never user_id/username/email/phone/contact fields. ----

create or replace function private.cipher_channel_question_response_json(
  p_response public.cipher_channel_question_responses, p_owner uuid
) returns jsonb
language sql
stable security definer
set search_path to ''
as $$
  select jsonb_build_object(
    'id', p_response.id,
    'post_id', p_response.post_id,
    -- Display name ONLY. No username fallback: a blank display name
    -- stays null and the client shows a generic label.
    'display_name', (select nullif(trim(p.display_name), '')
                     from public.cipher_profiles p
                     where p.user_id = p_response.user_id),
    -- Avatar masked by the responder's own avatar_visibility, with
    -- the owner as viewer (auth.uid() inside the owner RPCs).
    'avatar_path', (select case
                      when private.cipher_can_view_avatar(p.user_id)
                      then p.avatar_path end
                    from public.cipher_profiles p
                    where p.user_id = p_response.user_id),
    'body', p_response.body,
    'starred', p_response.starred,
    -- Owner's own contacts only (cipher_contacts owner -> contact).
    'is_contact', exists (select 1 from public.cipher_contacts c
                          where c.owner_id = p_owner
                            and c.contact_id = p_response.user_id),
    'owner_reply', p_response.owner_reply,
    'owner_reply_at', p_response.owner_reply_at,
    'created_at', p_response.created_at,
    'updated_at', p_response.updated_at
  );
$$;
revoke all on function private.cipher_channel_question_response_json(
  public.cipher_channel_question_responses, uuid)
  from public, anon, authenticated;

-- Follower answers (or edits their own answer). Followers only: the
-- owner cannot answer their own question, non-followers and blocked
-- pairs cannot answer at all. Returns the post (own answer only).
create or replace function public.cipher_answer_channel_question(
  p_post_id uuid, p_body text
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_post public.cipher_channel_posts%rowtype;
begin
  if length(trim(coalesce(p_body, ''))) not between 1 and 1000 then
    raise exception 'Answer must be 1 to 1000 characters';
  end if;
  select po.* into v_post
  from public.cipher_channel_posts po
  join public.cipher_channels c on c.id = po.channel_id
  where po.id = p_post_id and po.status = 'active'
    and po.kind = 'question'
    and (c.status = 'active'
         or (c.status = 'suspended' and c.suspended_until <= now()))
    and not private.cipher_is_channel_admin(c.id, v_user)
    and exists (select 1 from public.cipher_channel_follows f
                where f.channel_id = c.id and f.user_id = v_user)
    and not exists (select 1 from public.cipher_blocks b
                    where (b.blocker_id = c.owner_id and b.blocked_id = v_user)
                       or (b.blocker_id = v_user and b.blocked_id = c.owner_id));
  if not found then raise exception 'Question not found'; end if;
  insert into public.cipher_channel_question_responses (post_id, user_id, body)
  values (p_post_id, v_user, trim(p_body))
  on conflict (post_id, user_id) do update
    set body = excluded.body, status = 'active', updated_at = now();
  return private.cipher_channel_post_json(v_post, v_user);
end;
$$;
revoke all on function public.cipher_answer_channel_question(uuid, text) from public, anon;
grant execute on function public.cipher_answer_channel_question(uuid, text) to authenticated;

-- Follower deletes their own answer (owner reply/star go with it).
create or replace function public.cipher_delete_channel_question_response(
  p_post_id uuid
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_post public.cipher_channel_posts%rowtype;
begin
  select * into v_post from public.cipher_channel_posts
  where id = p_post_id and kind = 'question';
  if not found then raise exception 'Question not found'; end if;
  delete from public.cipher_channel_question_responses
  where post_id = p_post_id and user_id = v_user;
  return private.cipher_channel_post_json(v_post, v_user);
end;
$$;
revoke all on function public.cipher_delete_channel_question_response(uuid) from public, anon;
grant execute on function public.cipher_delete_channel_question_response(uuid) to authenticated;

-- Owner-only response list. p_filter: all | contacts | replied |
-- starred. Contacts = responders in the OWNER's cipher_contacts.
-- Search matches display name or answer text only, never username.
-- Returns {total, counts:{all,contacts,replied,starred}, responses}.
create or replace function public.cipher_list_channel_question_responses(
  p_post_id uuid, p_filter text default 'all', p_query text default null,
  p_limit integer default 100, p_offset integer default 0
) returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_filter text := coalesce(nullif(trim(coalesce(p_filter, '')), ''), 'all');
  v_q text := nullif(trim(coalesce(p_query, '')), '');
begin
  if v_filter not in ('all', 'contacts', 'replied', 'starred') then
    raise exception 'Invalid response filter';
  end if;
  if not exists (select 1
                 from public.cipher_channel_posts po
                 join public.cipher_channels c on c.id = po.channel_id
                 where po.id = p_post_id and po.kind = 'question'
                   and po.status = 'active'
                   and private.cipher_is_channel_admin(c.id, v_user)
                   and c.status <> 'removed') then
    raise exception 'Question not found';
  end if;
  return jsonb_build_object(
    'counts', jsonb_build_object(
      'all', (select count(*) from public.cipher_channel_question_responses r
              where r.post_id = p_post_id and r.status = 'active'),
      'contacts', (select count(*)
                   from public.cipher_channel_question_responses r
                   where r.post_id = p_post_id and r.status = 'active'
                     and exists (select 1 from public.cipher_contacts c
                                 where c.owner_id = v_user
                                   and c.contact_id = r.user_id)),
      'replied', (select count(*) from public.cipher_channel_question_responses r
                  where r.post_id = p_post_id and r.status = 'active'
                    and r.owner_reply is not null),
      'starred', (select count(*) from public.cipher_channel_question_responses r
                  where r.post_id = p_post_id and r.status = 'active'
                    and r.starred)),
    'total', (select count(*)
              from public.cipher_channel_question_responses r
              join public.cipher_profiles p on p.user_id = r.user_id
              where r.post_id = p_post_id and r.status = 'active'
                and (v_filter = 'all'
                     or (v_filter = 'starred' and r.starred)
                     or (v_filter = 'replied' and r.owner_reply is not null)
                     or (v_filter = 'contacts' and exists (
                           select 1 from public.cipher_contacts c
                           where c.owner_id = v_user
                             and c.contact_id = r.user_id)))
                and (v_q is null
                     or coalesce(p.display_name, '') ilike '%' || v_q || '%'
                     or r.body ilike '%' || v_q || '%')),
    'responses', coalesce((
      select jsonb_agg(
               private.cipher_channel_question_response_json(r, v_user)
               order by r.created_at desc)
      from (
        select r.* from public.cipher_channel_question_responses r
        join public.cipher_profiles p on p.user_id = r.user_id
        where r.post_id = p_post_id and r.status = 'active'
          and (v_filter = 'all'
               or (v_filter = 'starred' and r.starred)
               or (v_filter = 'replied' and r.owner_reply is not null)
               or (v_filter = 'contacts' and exists (
                     select 1 from public.cipher_contacts c
                     where c.owner_id = v_user
                       and c.contact_id = r.user_id)))
          and (v_q is null
               or coalesce(p.display_name, '') ilike '%' || v_q || '%'
               or r.body ilike '%' || v_q || '%')
        order by r.created_at desc
        limit least(greatest(coalesce(p_limit, 100), 1), 200)
        offset greatest(coalesce(p_offset, 0), 0)
      ) r), '[]'::jsonb)
  );
end;
$$;
revoke all on function public.cipher_list_channel_question_responses(uuid, text, text, integer, integer) from public, anon;
grant execute on function public.cipher_list_channel_question_responses(uuid, text, text, integer, integer) to authenticated;

-- Owner stars/unstars a response. Returns the masked response JSON.
create or replace function public.cipher_star_channel_question_response(
  p_response_id uuid, p_starred boolean
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_response public.cipher_channel_question_responses%rowtype;
begin
  update public.cipher_channel_question_responses r
  set starred = coalesce(p_starred, false)
  from public.cipher_channel_posts po
  join public.cipher_channels c on c.id = po.channel_id
  where r.id = p_response_id and r.status = 'active'
    and po.id = r.post_id and po.kind = 'question'
    and private.cipher_is_channel_admin(c.id, v_user)
    and c.status <> 'removed'
  returning r.* into v_response;
  if not found then raise exception 'Response not found'; end if;
  return private.cipher_channel_question_response_json(v_response, v_user);
end;
$$;
revoke all on function public.cipher_star_channel_question_response(uuid, boolean) from public, anon;
grant execute on function public.cipher_star_channel_question_response(uuid, boolean) to authenticated;

-- Owner replies to a response (null/blank clears the reply). The reply
-- is visible to that follower on the post; it is not a DM and exposes
-- no contact info in either direction.
create or replace function public.cipher_reply_channel_question_response(
  p_response_id uuid, p_body text default null
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_response public.cipher_channel_question_responses%rowtype;
begin
  if length(coalesce(p_body, '')) > 1000 then
    raise exception 'Reply is too long';
  end if;
  update public.cipher_channel_question_responses r
  set owner_reply = nullif(trim(coalesce(p_body, '')), ''),
      owner_reply_at = case when nullif(trim(coalesce(p_body, '')), '') is null
                            then null else now() end
  from public.cipher_channel_posts po
  join public.cipher_channels c on c.id = po.channel_id
  where r.id = p_response_id and r.status = 'active'
    and po.id = r.post_id and po.kind = 'question'
    and private.cipher_is_channel_admin(c.id, v_user)
    and c.status <> 'removed'
  returning r.* into v_response;
  if not found then raise exception 'Response not found'; end if;
  return private.cipher_channel_question_response_json(v_response, v_user);
end;
$$;
revoke all on function public.cipher_reply_channel_question_response(uuid, text) from public, anon;
grant execute on function public.cipher_reply_channel_question_response(uuid, text) to authenticated;


-- ---- Channel info / members / admins. Masked member JSON: display
-- name + avatar only, opaque row ref instead of user_id, badge
-- owner/admin/null. Search matches display name only. ----

create or replace function private.cipher_channel_member_json(
  p_ref_id uuid, p_user_id uuid, p_channel_id uuid, p_caller uuid
) returns jsonb
language sql
stable security definer
set search_path to ''
as $$
  select jsonb_build_object(
    'ref_id', p_ref_id,
    'display_name', (select nullif(trim(p.display_name), '')
                     from public.cipher_profiles p
                     where p.user_id = p_user_id),
    'avatar_path', (select case
                      when private.cipher_can_view_avatar(p.user_id)
                      then p.avatar_path end
                    from public.cipher_profiles p
                    where p.user_id = p_user_id),
    'badge', case
      when exists (select 1 from public.cipher_channels c
                   where c.id = p_channel_id and c.owner_id = p_user_id)
        then 'owner'
      when exists (select 1 from public.cipher_channel_admins a
                   where a.channel_id = p_channel_id and a.user_id = p_user_id)
        then 'admin' end,
    'is_contact', exists (select 1 from public.cipher_contacts c
                          where c.owner_id = p_caller
                            and c.contact_id = p_user_id),
    'is_you', p_user_id = p_caller
  );
$$;
revoke all on function private.cipher_channel_member_json(uuid, uuid, uuid, uuid)
  from public, anon, authenticated;

-- Everything the Channel info screen needs in one call. Insights are
-- admin-only (null for followers); counts are public to beta viewers.
create or replace function public.cipher_get_channel_info(p_channel_id uuid)
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_channel public.cipher_channels%rowtype;
  v_admin boolean;
begin
  select * into v_channel from public.cipher_channels
  where id = p_channel_id and status <> 'removed';
  if not found then raise exception 'Channel not found'; end if;
  v_admin := private.cipher_is_channel_admin(p_channel_id, v_user);
  if v_channel.status = 'suspended'
     and (v_channel.suspended_until is null
          or v_channel.suspended_until > now())
     and not v_admin then
    raise exception 'Channel not found';
  end if;
  return jsonb_build_object(
    'channel', private.cipher_channel_json(v_channel, v_user),
    'media_count', (select count(*) from public.cipher_channel_posts
                    where channel_id = p_channel_id and status = 'active'
                      and kind in ('photo', 'video')),
    'links_count', (select coalesce(sum(
                      regexp_count(coalesce(body, ''), 'https?://')), 0)
                    from public.cipher_channel_posts
                    where channel_id = p_channel_id and status = 'active'),
    'insights', case when v_admin then jsonb_build_object(
      'accounts_reached_30d', (select count(distinct v.user_id)
                        from public.cipher_channel_post_views v
                        join public.cipher_channel_posts po
                          on po.id = v.post_id
                        where po.channel_id = p_channel_id
                          and v.viewed_at > now() - interval '30 days'),
      'net_follows_30d', (select coalesce(sum(
                            case action when 'follow' then 1 else -1 end), 0)
                        from public.cipher_channel_follow_events
                        where channel_id = p_channel_id
                          and created_at > now() - interval '30 days'),
      'followers', (select count(*) from public.cipher_channel_follows
                    where channel_id = p_channel_id)
    ) end
  );
end;
$$;
revoke all on function public.cipher_get_channel_info(uuid) from public, anon;
grant execute on function public.cipher_get_channel_info(uuid) to authenticated;

-- Admins list (owner first). Visible to accepted-beta viewers of the
-- channel; masked name + avatar only, own row labelled is_you.
create or replace function public.cipher_list_channel_admins(
  p_channel_id uuid, p_query text default null
) returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_q text := nullif(trim(coalesce(p_query, '')), '');
begin
  if not exists (select 1 from public.cipher_channels
                 where id = p_channel_id and status <> 'removed') then
    raise exception 'Channel not found';
  end if;
  return coalesce((
    select jsonb_agg(m order by (m->>'badge' = 'owner') desc,
                               m->>'display_name')
    from (
      select private.cipher_channel_member_json(
               null, c.owner_id, p_channel_id, v_user) as m
      from public.cipher_channels c where c.id = p_channel_id
      union all
      select private.cipher_channel_member_json(
               a.id, a.user_id, p_channel_id, v_user)
      from public.cipher_channel_admins a
      where a.channel_id = p_channel_id
    ) x
    where v_q is null or coalesce(m->>'display_name', '') ilike '%' || v_q || '%'
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_list_channel_admins(uuid, text) from public, anon;
grant execute on function public.cipher_list_channel_admins(uuid, text) to authenticated;

-- Followers list, WhatsApp rule: only the caller's contacts and the
-- channel's admins are visible; everyone else is hidden (the total
-- follower count is shown separately). The caller's own row is not
-- listed. Masked name + avatar only; search by display name only.
create or replace function public.cipher_list_channel_followers(
  p_channel_id uuid, p_query text default null,
  p_limit integer default 200, p_offset integer default 0
) returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_q text := nullif(trim(coalesce(p_query, '')), '');
begin
  if not exists (select 1 from public.cipher_channels
                 where id = p_channel_id and status <> 'removed') then
    raise exception 'Channel not found';
  end if;
  return jsonb_build_object(
    'follower_count', (select count(*) from public.cipher_channel_follows
                       where channel_id = p_channel_id),
    'followers', coalesce((
      select jsonb_agg(
               private.cipher_channel_member_json(
                 f.id, f.user_id, p_channel_id, v_user)
               order by p.display_name)
      from (
        select f.* from public.cipher_channel_follows f
        join public.cipher_profiles p on p.user_id = f.user_id
        where f.channel_id = p_channel_id
          and f.user_id <> v_user
          and (exists (select 1 from public.cipher_contacts c
                       where c.owner_id = v_user
                         and c.contact_id = f.user_id)
               or private.cipher_is_channel_admin(p_channel_id, f.user_id))
          and (v_q is null
               or coalesce(p.display_name, '') ilike '%' || v_q || '%')
        order by p.display_name
        limit least(greatest(coalesce(p_limit, 200), 1), 500)
        offset greatest(coalesce(p_offset, 0), 0)
      ) f
      join public.cipher_profiles p on p.user_id = f.user_id
    ), '[]'::jsonb)
  );
end;
$$;
revoke all on function public.cipher_list_channel_followers(uuid, text, integer, integer) from public, anon;
grant execute on function public.cipher_list_channel_followers(uuid, text, integer, integer) to authenticated;

-- Owner promotes a visible follower to admin, by opaque follow-row
-- reference (the owner never receives the follower's user_id).
create or replace function public.cipher_add_channel_admin(
  p_channel_id uuid, p_follow_ref_id uuid
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_target uuid;
begin
  if not exists (select 1 from public.cipher_channels
                 where id = p_channel_id and owner_id = v_user
                   and status <> 'removed') then
    raise exception 'Channel not found';
  end if;
  select user_id into v_target from public.cipher_channel_follows
  where id = p_follow_ref_id and channel_id = p_channel_id
    and user_id <> v_user;
  if not found then raise exception 'Follower not found'; end if;
  if (select count(*) from public.cipher_channel_admins
      where channel_id = p_channel_id) >= 50 then
    raise exception 'Admin limit reached (50)';
  end if;
  insert into public.cipher_channel_admins (channel_id, user_id, added_by)
  values (p_channel_id, v_target, v_user)
  on conflict (channel_id, user_id) do nothing;
  return public.cipher_list_channel_admins(p_channel_id, null);
end;
$$;
revoke all on function public.cipher_add_channel_admin(uuid, uuid) from public, anon;
grant execute on function public.cipher_add_channel_admin(uuid, uuid) to authenticated;

-- Owner removes an admin, by opaque admin-row reference.
create or replace function public.cipher_remove_channel_admin(
  p_channel_id uuid, p_admin_ref_id uuid
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare v_user uuid := private.cipher_require_beta();
begin
  if not exists (select 1 from public.cipher_channels
                 where id = p_channel_id and owner_id = v_user
                   and status <> 'removed') then
    raise exception 'Channel not found';
  end if;
  delete from public.cipher_channel_admins
  where id = p_admin_ref_id and channel_id = p_channel_id;
  if not found then raise exception 'Admin not found'; end if;
  return public.cipher_list_channel_admins(p_channel_id, null);
end;
$$;
revoke all on function public.cipher_remove_channel_admin(uuid, uuid) from public, anon;
grant execute on function public.cipher_remove_channel_admin(uuid, uuid) to authenticated;

-- An admin dismisses themselves (the owner cannot dismiss themselves;
-- deleting the channel is the owner's exit).
create or replace function public.cipher_dismiss_channel_admin(
  p_channel_id uuid
) returns void
language plpgsql
security definer
set search_path to ''
as $$
declare v_user uuid := private.cipher_require_beta();
begin
  delete from public.cipher_channel_admins
  where channel_id = p_channel_id and user_id = v_user;
  if not found then raise exception 'You are not an admin of this channel'; end if;
end;
$$;
revoke all on function public.cipher_dismiss_channel_admin(uuid) from public, anon;
grant execute on function public.cipher_dismiss_channel_admin(uuid) to authenticated;

-- ---- Admin moderation (Cipher Admin app; is_cipher_admin = official
-- or Admin access, never the official label alone). Admins do NOT need
-- beta acceptance for these, and these grant no main-app access. ----

create or replace function public.cipher_admin_list_channels(
  p_query text default null, p_status text default null,
  p_limit integer default 200
) returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare v_q text := nullif(trim(coalesce(p_query, '')), '');
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  if p_status is not null
     and p_status not in ('active', 'suspended', 'removed') then
    raise exception 'Invalid channel status filter';
  end if;
  return coalesce((
    select jsonb_agg(x order by x.open_reports desc, x.created_at desc)
    from (
      select c.id, c.handle, c.name, c.description, c.avatar_path,
             c.status, c.suspended_until, c.suspension_reason,
             c.owner_id, c.created_at, c.updated_at,
             p.display_name as owner_name,
             (select count(*) from public.cipher_channel_follows f
              where f.channel_id = c.id) as follower_count,
             (select count(*) from public.cipher_channel_posts po
              where po.channel_id = c.id and po.status = 'active') as post_count,
             (select count(*) from public.cipher_channel_reports r
              where r.channel_id = c.id and r.status = 'open') as open_reports,
             1 + (select count(*) from public.cipher_channel_admins a
                  where a.channel_id = c.id) as admin_count
      from public.cipher_channels c
      join public.cipher_profiles p on p.user_id = c.owner_id
      where (p_status is null or c.status = p_status)
        and (v_q is null or c.name ilike '%' || v_q || '%'
             or c.handle ilike '%' || lower(v_q) || '%'
             or coalesce(p.display_name, '') ilike '%' || v_q || '%')
      order by open_reports desc, c.created_at desc
      limit least(greatest(coalesce(p_limit, 200), 1), 500)
    ) x
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_admin_list_channels(text, text, integer) from public, anon;
grant execute on function public.cipher_admin_list_channels(text, text, integer) to authenticated;

-- action: suspend (optional p_minutes; null = until unsuspended) |
-- unsuspend | remove. Removing is terminal for user RPCs.
create or replace function public.cipher_admin_moderate_channel(
  p_channel_id uuid, p_action text, p_reason text default null,
  p_minutes integer default null
) returns text
language plpgsql
security definer
set search_path to ''
as $$
declare v_status text;
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  if coalesce(p_action, '') not in ('suspend', 'unsuspend', 'remove') then
    raise exception 'Invalid moderation action';
  end if;
  update public.cipher_channels
  set status = case p_action when 'suspend' then 'suspended'
                             when 'remove' then 'removed'
                             else 'active' end,
      suspended_until = case
        when p_action = 'suspend' and p_minutes is not null
          then now() + make_interval(mins => greatest(p_minutes, 1))
        else null end,
      suspension_reason = case when p_action = 'suspend'
        then nullif(trim(coalesce(p_reason, '')), '') else null end,
      updated_at = now()
  where id = p_channel_id
    and (p_action <> 'unsuspend' or status = 'suspended')
  returning status into v_status;
  if not found then raise exception 'Channel not found'; end if;
  return v_status;
end;
$$;
revoke all on function public.cipher_admin_moderate_channel(uuid, text, text, integer) from public, anon;
grant execute on function public.cipher_admin_moderate_channel(uuid, text, text, integer) to authenticated;

create or replace function public.cipher_admin_list_channel_posts(
  p_channel_id uuid, p_limit integer default 100
) returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  return coalesce((
    select jsonb_agg(x order by x.created_at desc)
    from (
      select po.id, po.channel_id, po.kind, po.body, po.media_path,
             po.media_mime, po.status, po.view_count, po.created_at,
             (select count(*) from public.cipher_channel_reactions r
              where r.post_id = po.id) as reaction_count,
             (select count(*) from public.cipher_channel_reports r
              where r.post_id = po.id and r.status = 'open') as open_reports,
             (select count(*) from public.cipher_channel_question_responses r
              where r.post_id = po.id and r.status = 'active') as response_count
      from public.cipher_channel_posts po
      where po.channel_id = p_channel_id
      order by po.created_at desc
      limit least(greatest(coalesce(p_limit, 100), 1), 200)
    ) x
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_admin_list_channel_posts(uuid, integer) from public, anon;
grant execute on function public.cipher_admin_list_channel_posts(uuid, integer) to authenticated;

create or replace function public.cipher_admin_remove_channel_post(p_post_id uuid)
returns void
language plpgsql
security definer
set search_path to ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  update public.cipher_channel_posts set status = 'removed'
  where id = p_post_id and status = 'active';
  if not found then raise exception 'Post not found'; end if;
end;
$$;
revoke all on function public.cipher_admin_remove_channel_post(uuid) from public, anon;
grant execute on function public.cipher_admin_remove_channel_post(uuid) to authenticated;

create or replace function public.cipher_admin_list_channel_reports(
  p_status text default 'open', p_limit integer default 200
) returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  return coalesce((
    select jsonb_agg(x order by x.created_at desc)
    from (
      select r.id, r.channel_id, r.post_id, r.reason, r.status,
             r.created_at, r.reporter_id,
             rp.username as reporter_username,
             c.handle as channel_handle, c.name as channel_name,
             c.status as channel_status, c.owner_id,
             po.kind as post_kind, left(coalesce(po.body, ''), 200) as post_body,
             po.status as post_status
      from public.cipher_channel_reports r
      join public.cipher_profiles rp on rp.user_id = r.reporter_id
      join public.cipher_channels c on c.id = r.channel_id
      left join public.cipher_channel_posts po on po.id = r.post_id
      where p_status is null or r.status = p_status
      order by r.created_at desc
      limit least(greatest(coalesce(p_limit, 200), 1), 500)
    ) x
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_admin_list_channel_reports(text, integer) from public, anon;
grant execute on function public.cipher_admin_list_channel_reports(text, integer) to authenticated;

create or replace function public.cipher_admin_resolve_channel_report(
  p_report_id uuid, p_status text
) returns void
language plpgsql
security definer
set search_path to ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  if coalesce(p_status, '') not in ('resolved', 'dismissed') then
    raise exception 'Invalid report status';
  end if;
  update public.cipher_channel_reports
  set status = p_status, resolved_at = now(),
      resolved_by = (select auth.uid())
  where id = p_report_id and status = 'open';
  if not found then raise exception 'Report not found'; end if;
end;
$$;
revoke all on function public.cipher_admin_resolve_channel_report(uuid, text) from public, anon;
grant execute on function public.cipher_admin_resolve_channel_report(uuid, text) to authenticated;

-- Admin question-response moderation. Same masking as the owner list:
-- display name + avatar only, no username/contact fields, even here.
create or replace function public.cipher_admin_list_channel_question_responses(
  p_post_id uuid, p_limit integer default 200
) returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  return coalesce((
    select jsonb_agg(x order by x.created_at desc)
    from (
      select r.id, r.post_id, r.body, r.starred, r.owner_reply,
             r.status, r.created_at,
             nullif(trim(p.display_name), '') as display_name,
             case when private.cipher_can_view_avatar(p.user_id)
                  then p.avatar_path end as avatar_path
      from public.cipher_channel_question_responses r
      join public.cipher_profiles p on p.user_id = r.user_id
      where r.post_id = p_post_id
      order by r.created_at desc
      limit least(greatest(coalesce(p_limit, 200), 1), 500)
    ) x
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_admin_list_channel_question_responses(uuid, integer) from public, anon;
grant execute on function public.cipher_admin_list_channel_question_responses(uuid, integer) to authenticated;

create or replace function public.cipher_admin_remove_channel_question_response(
  p_response_id uuid
) returns void
language plpgsql
security definer
set search_path to ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  update public.cipher_channel_question_responses set status = 'removed'
  where id = p_response_id and status = 'active';
  if not found then raise exception 'Response not found'; end if;
end;
$$;
revoke all on function public.cipher_admin_remove_channel_question_response(uuid) from public, anon;
grant execute on function public.cipher_admin_remove_channel_question_response(uuid) to authenticated;
