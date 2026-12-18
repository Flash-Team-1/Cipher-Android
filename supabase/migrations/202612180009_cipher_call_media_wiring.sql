-- Cipher 8.38.6: 1:1 call media wiring.
-- RingRTC offer/answer/ICE/hangup/busy/opaque now ride
-- cipher_call_signals (participants-only RLS, realtime) into the
-- original call UI. Media is peer-to-peer WebRTC; ICE servers come
-- from cipher_call_ice_servers so TURN relay can be enabled later by
-- configuring credentials server-side (cipher_admin_set_ice_servers)
-- with NO app update. No TURN credentials exist yet: the seeded
-- config is STUN-only and turn_configured reports false honestly.
-- No destructive SQL.

-- Opaque RingRTC control messages join the signal kinds.
alter table public.cipher_call_signals
  drop constraint if exists cipher_call_signals_kind_check;
alter table public.cipher_call_signals
  add constraint cipher_call_signals_kind_check
  check (kind in ('ring','offer','answer','ice','accept','decline','busy','hangup','opaque'));

-- Server-side ICE configuration (single row, RPC-only access).
create table if not exists public.cipher_call_ice_config (
  id integer primary key check (id = 1),
  ice_servers jsonb not null default
    '[{"urls":["stun:stun.l.google.com:19302","stun:stun1.l.google.com:19302"]}]'::jsonb,
  ttl_seconds integer not null default 3600 check (ttl_seconds between 60 and 86400),
  updated_at timestamptz not null default now(),
  updated_by uuid
);
alter table public.cipher_call_ice_config enable row level security;
-- No policies: reads/writes only through the RPCs below, so TURN
-- credentials in this table are never directly selectable by clients
-- beyond the short-lived ICE reply to a signed-in caller.
insert into public.cipher_call_ice_config (id) values (1)
on conflict (id) do nothing;

create or replace function public.cipher_call_ice_servers()
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare
  v_servers jsonb;
  v_ttl integer;
  v_turn boolean;
begin
  if (select auth.uid()) is null then raise exception 'not signed in' using errcode = '42501'; end if;
  select ice_servers, ttl_seconds into v_servers, v_ttl
    from public.cipher_call_ice_config where id = 1;
  if v_servers is null then
    v_servers := '[{"urls":["stun:stun.l.google.com:19302","stun:stun1.l.google.com:19302"]}]'::jsonb;
    v_ttl := 3600;
  end if;
  -- TURN counts as configured only with a turn:/turns: URL carrying
  -- both username and credential; a bare URL would not relay.
  select exists (
    select 1
      from jsonb_array_elements(v_servers) as s(server),
           jsonb_array_elements_text(coalesce(s.server->'urls', '[]'::jsonb)) as u(url)
     where (u.url like 'turn:%' or u.url like 'turns:%')
       and coalesce(s.server->>'username', '') <> ''
       and coalesce(s.server->>'credential', s.server->>'password', '') <> ''
  ) into v_turn;
  return jsonb_build_object(
    'ice_servers', v_servers,
    'ttl_seconds', v_ttl,
    'turn_configured', v_turn,
    'sfu_configured', false);
end;
$$;

-- Admin sets ICE servers (e.g. adds TURN relay credentials). Takes
-- effect for the next call on every client, no app update needed.
create or replace function public.cipher_admin_set_ice_servers(
  p_ice_servers jsonb, p_ttl_seconds integer default 3600)
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare
  v_me uuid := (select auth.uid());
begin
  if v_me is null or not exists (
    select 1 from public.cipher_profiles
     where user_id = v_me and coalesce(is_admin, false)) then
    raise exception 'admin only' using errcode = '42501';
  end if;
  if p_ice_servers is null or jsonb_typeof(p_ice_servers) <> 'array'
     or jsonb_array_length(p_ice_servers) = 0
     or jsonb_array_length(p_ice_servers) > 8
     or octet_length(p_ice_servers::text) > 8192 then
    raise exception 'invalid ice servers' using errcode = '22023';
  end if;
  if exists (
    select 1 from jsonb_array_elements(p_ice_servers) as s(server)
     where jsonb_typeof(s.server->'urls') is distinct from 'array'
        or jsonb_array_length(s.server->'urls') = 0
        or exists (
          select 1 from jsonb_array_elements_text(s.server->'urls') as u(url)
           where u.url !~ '^(stun|stuns|turn|turns):[^[:space:]]+$')) then
    raise exception 'invalid ice url' using errcode = '22023';
  end if;
  insert into public.cipher_call_ice_config (id, ice_servers, ttl_seconds, updated_at, updated_by)
  values (1, p_ice_servers, least(greatest(coalesce(p_ttl_seconds, 3600), 60), 86400), now(), v_me)
  on conflict (id) do update
    set ice_servers = excluded.ice_servers,
        ttl_seconds = excluded.ttl_seconds,
        updated_at = now(),
        updated_by = v_me;
  return public.cipher_call_ice_servers();
end;
$$;

-- Recipient ack: dispatched signals are deleted so realtime+poll
-- redelivery can never replay an offer/ICE twice. Own rows only.
create or replace function public.cipher_call_signal_ack(p_ids uuid[])
returns integer
language plpgsql security definer set search_path to ''
as $$
declare
  v_me uuid := (select auth.uid());
  v_deleted integer;
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  if p_ids is null or array_length(p_ids, 1) is null then return 0; end if;
  if array_length(p_ids, 1) > 200 then
    raise exception 'too many ids' using errcode = '22023';
  end if;
  delete from public.cipher_call_signals
   where id = any (p_ids) and to_user = v_me;
  get diagnostics v_deleted = row_count;
  -- Opportunistic stale cleanup for this account's expired rows.
  delete from public.cipher_call_signals
   where expires_at < now() and (from_user = v_me or to_user = v_me);
  return v_deleted;
end;
$$;

-- Signal RPC: opaque kind + larger payload ceiling for RingRTC
-- offer/answer blobs (16 KB was tight for video offers).
create or replace function public.cipher_call_signal(
  p_to uuid, p_call_id uuid, p_kind text, p_payload jsonb default '{}'::jsonb)
returns uuid
language plpgsql security definer set search_path to ''
as $$
declare
  v_me uuid := (select auth.uid());
  v_id uuid;
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  if p_to is null or p_to = v_me then raise exception 'invalid callee' using errcode = '22023'; end if;
  if p_kind not in ('ring','offer','answer','ice','accept','decline','busy','hangup','opaque') then
    raise exception 'invalid signal kind' using errcode = '22023';
  end if;
  if octet_length(coalesce(p_payload, '{}'::jsonb)::text) > 65536 then
    raise exception 'signal payload too large' using errcode = '22023';
  end if;
  if not exists (select 1 from public.cipher_profiles where user_id = p_to and not coalesce(is_banned, false)) then
    raise exception 'callee unavailable' using errcode = '42501';
  end if;
  if exists (select 1 from public.cipher_profiles where user_id = v_me and coalesce(is_banned, false)) then
    raise exception 'account banned' using errcode = '42501';
  end if;
  if exists (select 1 from public.cipher_blocks
              where (blocker_id = v_me and blocked_id = p_to)
                 or (blocker_id = p_to and blocked_id = v_me)) then
    raise exception 'blocked' using errcode = '42501';
  end if;
  if (select count(*) from public.cipher_call_signals
       where from_user = v_me and created_at > now() - interval '1 minute') >= 600 then
    raise exception 'too many call signals' using errcode = '54000';
  end if;
  delete from public.cipher_call_signals
   where expires_at < now() and (from_user = v_me or to_user = v_me);
  insert into public.cipher_call_signals(call_id, from_user, to_user, kind, payload)
  values (p_call_id, v_me, p_to, p_kind, coalesce(p_payload, '{}'::jsonb))
  returning id into v_id;
  return v_id;
end;
$$;

revoke all on function public.cipher_call_signal(uuid, uuid, text, jsonb) from public, anon;
revoke all on function public.cipher_call_ice_servers() from public, anon;
revoke all on function public.cipher_call_signal_ack(uuid[]) from public, anon;
revoke all on function public.cipher_admin_set_ice_servers(jsonb, integer) from public, anon;
grant execute on function public.cipher_call_signal(uuid, uuid, text, jsonb) to authenticated;
grant execute on function public.cipher_call_ice_servers() to authenticated;
grant execute on function public.cipher_call_signal_ack(uuid[]) to authenticated;
grant execute on function public.cipher_admin_set_ice_servers(jsonb, integer) to authenticated;
