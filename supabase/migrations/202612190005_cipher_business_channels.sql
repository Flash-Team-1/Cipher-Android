-- Cipher Business Channels: link ONE existing Beta channel to a
-- business profile (WhatsApp business-channel pattern). This does NOT
-- create a second channel system: posts, follows, reactions, polls,
-- quiz/question, views, mute/notify, discover, deep link
-- cipher://channel/<id>, admins, Insights and moderation are exactly
-- the main Channels round (202612190003_cipher_channels), with the
-- same privacy (followers never see each other beyond the existing
-- contacts/admins rule; display name + avatar only in member lists)
-- and the same rollout: every user RPC below calls
-- private.cipher_require_beta() first, so pending/rejected/removed/
-- never-requested/signed-out accounts get the same 42501 as for any
-- other channel RPC, reads and writes alike. Admins get no main-app
-- access unless also accepted beta.
--
-- Numbering: 202612190002 = beta, 202612190003 is claimed by BOTH
-- business and channels (both applied live under that number with
-- different names), 202612190004 is claimed by the prepared
-- feature-flag rollout round. This migration is therefore 005; it
-- depends on beta (002) + business (003) + channels (003) all being
-- applied, in any order relative to the flags rollout (004).
--
-- Model: cipher_channels.business_owner_id -> the business profile
-- (whose id IS the owner account id, one business per account).
-- Integrity: a linked channel must be owned by the business owner
-- (check constraint), and a business has at most one non-removed
-- linked channel (partial unique index). Deactivating a business
-- hides the business identity/badge from channel JSON but does not
-- delete or suspend the channel; deleting the business profile row
-- unlinks (on delete set null). The verified-business badge shown on
-- the channel is cipher_business_profiles.is_business_verified,
-- admin-granted only, distinct from the blue badge and official
-- label; clients can never set it (no RPC here touches it).
--
-- Posts remain broadcast content stored server-readable, NOT E2E.

alter table public.cipher_channels
  add column if not exists business_owner_id uuid
    references public.cipher_business_profiles(owner_id)
    on delete set null;

-- A business channel is the business owner's own channel. (Agents
-- govern business data, never the owner's channel identity; channel
-- admins remain the way to let someone else post.)
alter table public.cipher_channels
  drop constraint if exists cipher_channels_business_owner_check;
alter table public.cipher_channels
  add constraint cipher_channels_business_owner_check
  check (business_owner_id is null or business_owner_id = owner_id);

-- One business channel per business (removed channels free the slot,
-- matching the 5-channel owner limit counting non-removed only).
create unique index if not exists cipher_channels_business_unique_idx
  on public.cipher_channels (business_owner_id)
  where business_owner_id is not null and status <> 'removed';

-- Kill switch for the business entry points in the client (hub row,
-- customer catalog row). Server gate stays accepted-beta regardless;
-- the flag can only hide UI, never widen access.
insert into public.cipher_feature_flags (flag_key, title, description, audience)
values ('business_channels', 'Business channels (Beta)',
        'Link a Beta channel to a business profile, accepted beta only', 'beta')
on conflict (flag_key) do nothing;

-- Shared channel JSON, extended with business identity. Identical to
-- the 202612190003 definition plus the business_* fields; business
-- fields are null/false unless the linked profile exists AND is
-- active, so a deactivated business shows as an ordinary channel.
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
    'created_at', p_channel.created_at,
    -- Business link (202612190005). business_owner_id is only exposed
    -- for an active business; it equals owner_id by constraint, so it
    -- reveals nothing the payload did not already carry.
    'is_business_channel', exists (
      select 1 from public.cipher_business_profiles b
      where b.owner_id = p_channel.business_owner_id and b.is_active),
    'business_owner_id', (select b.owner_id
                          from public.cipher_business_profiles b
                          where b.owner_id = p_channel.business_owner_id
                            and b.is_active),
    'business_name', (select b.name
                      from public.cipher_business_profiles b
                      where b.owner_id = p_channel.business_owner_id
                        and b.is_active),
    'business_category', (select nullif(trim(coalesce(b.category, '')), '')
                          from public.cipher_business_profiles b
                          where b.owner_id = p_channel.business_owner_id
                            and b.is_active),
    'is_business_verified', coalesce((
      select b.is_business_verified
      from public.cipher_business_profiles b
      where b.owner_id = p_channel.business_owner_id and b.is_active), false)
  );
$$;
revoke all on function private.cipher_channel_json(public.cipher_channels, uuid)
  from public, anon, authenticated;

-- ---- User RPCs (accepted beta only, every one) ----

-- Caller's business-channel state for Settings > Business:
-- {has_business, business_name, is_business_verified, channel|null}.
-- has_business means an ACTIVE profile; channel is the linked
-- non-removed channel (suspended included, owner must see it).
create or replace function public.cipher_business_my_channel()
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_business public.cipher_business_profiles%rowtype;
  v_channel public.cipher_channels%rowtype;
begin
  select * into v_business from public.cipher_business_profiles
  where owner_id = v_user;
  select * into v_channel from public.cipher_channels
  where business_owner_id = v_user and status <> 'removed';
  return jsonb_build_object(
    'has_business', v_business.owner_id is not null and v_business.is_active,
    'business_name', case when v_business.is_active then v_business.name end,
    'is_business_verified',
      coalesce(v_business.is_active and v_business.is_business_verified, false),
    'channel', case when v_channel.id is null then null
                    else private.cipher_channel_json(v_channel, v_user) end
  );
end;
$$;
revoke all on function public.cipher_business_my_channel() from public, anon;
grant execute on function public.cipher_business_my_channel() to authenticated;

-- Create the business channel. Same validations/limits as
-- cipher_create_channel (handle shape, 5 non-removed channels per
-- owner, avatar in own folder); name/description default to the
-- business profile's when blank. Requires an active business and no
-- existing non-removed linked channel.
create or replace function public.cipher_business_create_channel(
  p_handle text, p_name text default null,
  p_description text default null, p_avatar_path text default null
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_handle text := lower(trim(coalesce(p_handle, '')));
  v_business public.cipher_business_profiles%rowtype;
  v_name text;
  v_channel public.cipher_channels%rowtype;
begin
  select * into v_business from public.cipher_business_profiles
  where owner_id = v_user and is_active;
  if not found then
    raise exception 'Create an active business profile first';
  end if;
  if exists (select 1 from public.cipher_channels
             where business_owner_id = v_user and status <> 'removed') then
    raise exception 'This business already has a channel';
  end if;
  if v_handle !~ '^[a-z][a-z0-9_]{2,31}$' then
    raise exception 'Invalid channel handle (3-32 lowercase letters, digits, underscore)';
  end if;
  v_name := coalesce(nullif(trim(coalesce(p_name, '')), ''), v_business.name);
  if length(v_name) not between 1 and 80 then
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
  insert into public.cipher_channels
    (owner_id, business_owner_id, handle, name, description, avatar_path)
  values (v_user, v_user, v_handle, v_name,
          coalesce(nullif(trim(coalesce(p_description, '')), ''),
                   nullif(trim(coalesce(v_business.description, '')), '')),
          p_avatar_path)
  returning * into v_channel;
  insert into public.cipher_channel_follows (channel_id, user_id)
  values (v_channel.id, v_user) on conflict do nothing;
  return private.cipher_channel_json(v_channel, v_user);
exception when unique_violation then
  raise exception 'That channel handle is taken';
end;
$$;
revoke all on function public.cipher_business_create_channel(text, text, text, text)
  from public, anon;
grant execute on function public.cipher_business_create_channel(text, text, text, text)
  to authenticated;

-- Link an existing own channel as the business channel (e.g. created
-- before the business profile). Owner-only; one per business.
create or replace function public.cipher_business_link_channel(
  p_channel_id uuid
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_channel public.cipher_channels%rowtype;
begin
  if not exists (select 1 from public.cipher_business_profiles
                 where owner_id = v_user and is_active) then
    raise exception 'Create an active business profile first';
  end if;
  if exists (select 1 from public.cipher_channels
             where business_owner_id = v_user and status <> 'removed'
               and id <> p_channel_id) then
    raise exception 'This business already has a channel';
  end if;
  update public.cipher_channels
  set business_owner_id = v_user, updated_at = now()
  where id = p_channel_id and owner_id = v_user and status <> 'removed'
  returning * into v_channel;
  if not found then raise exception 'Channel not found'; end if;
  return private.cipher_channel_json(v_channel, v_user);
end;
$$;
revoke all on function public.cipher_business_link_channel(uuid) from public, anon;
grant execute on function public.cipher_business_link_channel(uuid) to authenticated;

-- Unlink (channel keeps existing as an ordinary channel; followers,
-- posts and handle are untouched).
create or replace function public.cipher_business_unlink_channel()
returns void
language plpgsql
security definer
set search_path to ''
as $$
declare v_user uuid := private.cipher_require_beta();
begin
  update public.cipher_channels
  set business_owner_id = null, updated_at = now()
  where business_owner_id = v_user and status <> 'removed';
  if not found then raise exception 'This business has no channel'; end if;
end;
$$;
revoke all on function public.cipher_business_unlink_channel() from public, anon;
grant execute on function public.cipher_business_unlink_channel() to authenticated;

-- Customer view: the channel linked to a business, or null. Suspended
-- channels resolve for channel admins only and removed for nobody,
-- exactly like cipher_get_channel; inactive businesses resolve null.
create or replace function public.cipher_business_get_channel(
  p_business_owner_id uuid
) returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_user uuid := private.cipher_require_beta();
  v_channel public.cipher_channels%rowtype;
begin
  select c.* into v_channel
  from public.cipher_channels c
  join public.cipher_business_profiles b
    on b.owner_id = c.business_owner_id and b.is_active
  where c.business_owner_id = p_business_owner_id
    and c.status <> 'removed'
    and (c.status = 'active'
         or c.suspended_until is not null and c.suspended_until <= now()
         or private.cipher_is_channel_admin(c.id, v_user));
  if not found then return null; end if;
  return private.cipher_channel_json(v_channel, v_user);
end;
$$;
revoke all on function public.cipher_business_get_channel(uuid) from public, anon;
grant execute on function public.cipher_business_get_channel(uuid) to authenticated;

-- ---- Admin: channel list gains business identity (additive) ----
-- Identical to the 202612190003 definition plus business fields, so
-- Cipher Admin can badge business channels; old Admin builds ignore
-- the extra keys.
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
                  where a.channel_id = c.id) as admin_count,
             c.business_owner_id,
             b.name as business_name,
             coalesce(b.is_active, false) as business_is_active,
             coalesce(b.is_active and b.is_business_verified, false)
               as is_business_verified
      from public.cipher_channels c
      join public.cipher_profiles p on p.user_id = c.owner_id
      left join public.cipher_business_profiles b
        on b.owner_id = c.business_owner_id
      where (p_status is null or c.status = p_status)
        and (v_q is null or c.name ilike '%' || v_q || '%'
             or c.handle ilike '%' || lower(v_q) || '%'
             or coalesce(p.display_name, '') ilike '%' || v_q || '%'
             or coalesce(b.name, '') ilike '%' || v_q || '%')
      order by open_reports desc, c.created_at desc
      limit least(greatest(coalesce(p_limit, 200), 1), 500)
    ) x
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_admin_list_channels(text, text, integer)
  from public, anon;
grant execute on function public.cipher_admin_list_channels(text, text, integer)
  to authenticated;
