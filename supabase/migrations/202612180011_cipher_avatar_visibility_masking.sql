-- Cipher profile-photo privacy, round 2: mask every remaining raw
-- avatar_path read path. 202612180001 masked cipher_profiles_visible and
-- cipher_search_profiles, but cipher_my_contact_state, the group
-- join-preview member list and cipher_username_preview still returned
-- the raw path, and authenticated clients could SELECT avatar_path
-- straight from cipher_profiles under the row-visibility RLS policy.
-- The client materializes contact-state profiles after the masked
-- conversation mirror, so a "nobody" photo kept reappearing in the
-- chat list / 1:1 header / group members / story surfaces.
-- Official / official-label accounts keep the always-visible exception
-- inside private.cipher_can_view_avatar.

create or replace function public.cipher_my_contact_state()
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_user uuid := (select auth.uid());
  v_result jsonb;
begin
  if v_user is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  select jsonb_build_object(
    'contacts', coalesce((
      select jsonb_agg(to_jsonb(x) order by x.is_official desc, x.username)
      from (
        select p.user_id, p.username, p.discriminator, p.display_name, p.about,
               case when private.cipher_can_view_avatar(p.user_id)
                    then p.avatar_path end as avatar_path,
               p.avatar_visibility, p.is_official, p.is_verified, p.verified_expires_at,
               p.is_official_label, p.is_banned,
               coalesce(c.source, 'official') as source
        from public.cipher_profiles p
        left join public.cipher_contacts c
          on c.owner_id = v_user and c.contact_id = p.user_id
        where p.user_id <> v_user and not p.is_banned
          and (c.contact_id is not null or p.is_official or p.is_official_label)
      ) x), '[]'::jsonb),
    'incoming_requests', coalesce((
      select jsonb_agg(to_jsonb(x) order by x.username)
      from (
        select p.user_id, p.username, p.discriminator, p.display_name, p.about,
               case when private.cipher_can_view_avatar(p.user_id)
                    then p.avatar_path end as avatar_path,
               p.avatar_visibility, p.is_official, p.is_verified, p.verified_expires_at,
               p.is_official_label, p.is_banned
        from public.cipher_message_requests r
        join public.cipher_profiles p on p.user_id = r.requester_id
        where r.recipient_id = v_user and r.state = 'pending' and not p.is_banned
          and not p.is_official and not p.is_official_label
      ) x), '[]'::jsonb),
    'outgoing_requests', coalesce((
      select jsonb_agg(to_jsonb(x) order by x.username)
      from (
        select p.user_id, p.username, p.discriminator, p.display_name, p.about,
               case when private.cipher_can_view_avatar(p.user_id)
                    then p.avatar_path end as avatar_path,
               p.avatar_visibility, p.is_official, p.is_verified, p.verified_expires_at,
               p.is_official_label, p.is_banned
        from public.cipher_message_requests r
        join public.cipher_profiles p on p.user_id = r.recipient_id
        where r.requester_id = v_user and r.state = 'pending' and not p.is_banned
          and not p.is_official and not p.is_official_label
      ) x), '[]'::jsonb),
    'blocked_ids', coalesce((
      select jsonb_agg(b.blocked_id) from public.cipher_blocks b
      where b.blocker_id = v_user), '[]'::jsonb)
  ) into v_result;
  return v_result;
end;
$$;
revoke all on function public.cipher_my_contact_state() from public, anon;
grant execute on function public.cipher_my_contact_state() to authenticated;

-- Group join / pending preview: group avatar (c.avatar_path) is the
-- group's own photo and stays; member photos are masked per viewer.
create or replace function private.cipher_group_join_preview(p_id uuid, p_uid uuid)
returns jsonb
language sql
stable security definer
set search_path to 'public', 'private'
as $$
  select jsonb_build_object(
    'conversation_id', c.id,
    'title', coalesce(c.title, 'Cipher'),
    'description', coalesce(c.description, ''),
    'description_formatting', c.description_formatting,
    'avatar_path', c.avatar_path,
    'created_by', c.created_by,
    'created_at', c.created_at,
    'member_count', (select count(*) from public.cipher_conversation_members m
                      where m.conversation_id = c.id),
    'approval', c.invite_approval,
    'announcement_only', c.announcement_only,
    'disappearing_timer', c.disappearing_timer,
    'joined', exists (select 1 from public.cipher_conversation_members m
                       where m.conversation_id = c.id and m.user_id = p_uid),
    'pending', exists (select 1 from public.cipher_group_join_requests r
                        where r.conversation_id = c.id and r.user_id = p_uid),
    'members', coalesce((
      select jsonb_agg(jsonb_build_object(
        'user_id', m.user_id,
        'role', m.role,
        'label_text', m.label_text,
        'label_emoji', m.label_emoji,
        'display_name', p.display_name,
        'username', p.username,
        'discriminator', p.discriminator,
        'avatar_path', case when private.cipher_can_view_avatar(p.user_id)
                            then p.avatar_path end,
        'avatar_visibility', p.avatar_visibility,
        'is_official', p.is_official,
        'is_verified', p.is_verified,
        'is_official_label', p.is_official_label
      ) order by m.joined_at)
      from public.cipher_conversation_members m
      left join public.cipher_profiles p on p.user_id = m.user_id
      where m.conversation_id = c.id
    ), '[]'::jsonb)
  )
  from public.cipher_conversations c
  where c.id = p_id and c.kind = 'group';
$$;

-- Username preview is anon-executable (pre-login deep link), so
-- "everyone" and official photos still preview, while "contacts" only
-- resolves for a signed-in viewer allowed by cipher_can_view_avatar
-- and "nobody" never resolves except owner/official/admin.
create or replace function public.cipher_username_preview(p_username text)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'private'
as $$
declare v record; v_name text; v_disc text;
begin
  v_name := lower(split_part(coalesce(p_username,''), '.', 1));
  v_disc := split_part(coalesce(p_username,''), '.', 2);
  if v_name = '' or v_disc = '' then return null; end if;
  select user_id, display_name, avatar_path, avatar_visibility,
         is_verified, is_official_label, is_official
    into v
    from public.cipher_profiles
   where lower(username) = v_name and discriminator::text = v_disc
     and not is_banned;
  if not found then return null; end if;
  return jsonb_build_object(
    'display_name', v.display_name,
    'avatar_path', case
      when v.is_official or v.is_official_label
        or v.avatar_visibility = 'everyone'
        or private.cipher_can_view_avatar(v.user_id)
      then v.avatar_path end,
    'avatar_visibility', v.avatar_visibility,
    'is_verified', v.is_verified,
    'is_official_label', v.is_official_label,
    'is_official', v.is_official);
end
$$;

-- Direct table reads must not bypass the masked view: row RLS
-- (cipher_can_view_profile) still governs which rows are visible, but
-- avatar_path itself is only readable through cipher_profiles_visible
-- / the masked RPCs. Own-row UPDATE of avatar_path (upload/clear)
-- keeps working; the app never SELECTs this column from the table.
revoke select on public.cipher_profiles from anon, authenticated;
grant select (
  user_id, username, display_name, about, created_at, updated_at,
  is_official, is_banned, is_verified, can_contact_official,
  discriminator, is_official_label, is_admin, verified_expires_at,
  supporter_badges_visible, avatar_visibility
) on public.cipher_profiles to anon, authenticated;
