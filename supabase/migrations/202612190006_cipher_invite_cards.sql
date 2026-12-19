-- Cipher invite link cards: minimal preview RPCs for group/channel
-- invite links rendered as cards inside message bubbles.
--
-- PRIVACY CONTRACT (both RPCs):
--   * Returns name / avatar_path / count / description snippet and the
--     caller's own relationship state (joined/pending/following) ONLY.
--   * Never returns a member or follower list, owner id, username,
--     phone, email, or any contact field. (The older
--     cipher_group_join_info still returns members for the original
--     join sheet; the card must not use it once this migration lands.)
--   * Group preview requires the invite secret itself (master-key and
--     password hashes, exactly like cipher_group_join_info), so holding
--     the link is the capability. A disabled/reset/terminated link and
--     a banned caller both get a field-less terminal state.
--   * Channel preview is beta-gated BEFORE any lookup: a non-accepted
--     caller always gets {state: beta_locked, beta_status: <own>} with
--     no channel field at all, whether or not the channel exists, so
--     the card cannot be used to probe beta channels. Following stays
--     on cipher_follow_channel, which re-checks accepted beta.
--   * Suspended/removed channels and expired group links are
--     indistinguishable from not-found for everyone except a channel
--     owner/admin (who may preview their own suspended channel).
--
-- Apply after 202612190002 (beta) + 202612190003 (channels). Renumber
-- if another pending round takes 202612190006. Nothing here changes
-- calls, messages, or existing join/follow RPCs.

create or replace function public.cipher_group_invite_preview(
  p_master_hash text,
  p_password_hash text
) returns jsonb
language plpgsql
stable
security definer
set search_path to ''
as $$
declare
  v_uid uuid := (select auth.uid());
  v_conv public.cipher_conversations%rowtype;
begin
  if v_uid is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if exists (select 1 from public.cipher_profiles
             where user_id = v_uid and is_banned) then
    return jsonb_build_object('state', 'unavailable');
  end if;

  select * into v_conv
    from public.cipher_conversations
   where kind = 'group'
     and invite_enabled
     and not terminated
     and invite_master_hash = p_master_hash
     and invite_password_hash = p_password_hash;
  if not found then
    -- Disabled, reset (password rotated), terminated, or never
    -- existed: one indistinguishable expired state, no fields.
    return jsonb_build_object('state', 'expired');
  end if;

  if exists (select 1 from public.cipher_group_bans b
             where b.conversation_id = v_conv.id and b.user_id = v_uid) then
    return jsonb_build_object('state', 'unavailable');
  end if;

  return jsonb_build_object(
    'state', 'ok',
    'name', coalesce(nullif(trim(v_conv.title), ''), 'Cipher'),
    'description', left(coalesce(v_conv.description, ''), 500),
    'avatar_path', v_conv.avatar_path,
    'count', (select count(*) from public.cipher_conversation_members m
               where m.conversation_id = v_conv.id),
    'approval', coalesce(v_conv.invite_approval, false),
    'announcement_only', coalesce(v_conv.announcement_only, false),
    'joined', exists (select 1 from public.cipher_conversation_members m
                       where m.conversation_id = v_conv.id
                         and m.user_id = v_uid),
    'pending', exists (select 1 from public.cipher_group_join_requests r
                        where r.conversation_id = v_conv.id
                          and r.user_id = v_uid)
  );
end;
$$;
revoke all on function public.cipher_group_invite_preview(text, text)
  from public, anon;
grant execute on function public.cipher_group_invite_preview(text, text)
  to authenticated;

create or replace function public.cipher_channel_invite_preview(
  p_channel_id uuid default null,
  p_handle text default null
) returns jsonb
language plpgsql
stable
security definer
set search_path to ''
as $$
declare
  v_uid uuid := (select auth.uid());
  v_status text;
  v_channel public.cipher_channels%rowtype;
begin
  if v_uid is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if exists (select 1 from public.cipher_profiles
             where user_id = v_uid and is_banned) then
    return jsonb_build_object('state', 'unavailable');
  end if;

  -- Beta gate first, before any channel lookup (see header). The only
  -- thing a non-accepted caller learns is their own beta status.
  if not private.cipher_is_beta_subscriber(v_uid) then
    select status into v_status
      from public.cipher_beta_subscribers
     where user_id = v_uid;
    return jsonb_build_object(
      'state', 'beta_locked',
      'beta_status', coalesce(v_status, 'none')
    );
  end if;

  select * into v_channel
    from public.cipher_channels
   where status <> 'removed'
     and ((p_channel_id is not null and id = p_channel_id)
          or (p_channel_id is null
              and handle = lower(trim(coalesce(p_handle, '')))));
  if not found then
    return jsonb_build_object('state', 'expired');
  end if;

  if v_channel.status = 'suspended'
     and (v_channel.suspended_until is null
          or v_channel.suspended_until > now())
     and not private.cipher_is_channel_admin(v_channel.id, v_uid) then
    return jsonb_build_object('state', 'expired');
  end if;

  return jsonb_build_object(
    'state', 'ok',
    'channel_id', v_channel.id,
    'handle', v_channel.handle,
    'name', v_channel.name,
    'description', left(coalesce(v_channel.description, ''), 500),
    'avatar_path', v_channel.avatar_path,
    'count', (select count(*) from public.cipher_channel_follows f
               where f.channel_id = v_channel.id),
    'following', exists (select 1 from public.cipher_channel_follows f
                          where f.channel_id = v_channel.id
                            and f.user_id = v_uid),
    'is_mine', v_channel.owner_id = v_uid,
    'is_admin', private.cipher_is_channel_admin(v_channel.id, v_uid),
    'owner_is_verified', (select p.is_verified
                            from public.cipher_profiles p
                           where p.user_id = v_channel.owner_id),
    'owner_is_official_label', (select p.is_official_label
                                  from public.cipher_profiles p
                                 where p.user_id = v_channel.owner_id)
  );
end;
$$;
revoke all on function public.cipher_channel_invite_preview(uuid, text)
  from public, anon;
grant execute on function public.cipher_channel_invite_preview(uuid, text)
  to authenticated;
