-- Cipher 8.38.28 workstream C: WhatsApp-like ONE primary session per account.
-- Additive only: no existing session is revoked by this migration. Enforcement
-- starts when an updated client claims/checks its primary session.
-- Linked-device sessions and Cipher Admin sessions are separate and survive a
-- primary switch; only the previous PRIMARY auth session is revoked.

create table if not exists public.cipher_primary_sessions (
  user_id uuid primary key references auth.users(id) on delete cascade,
  auth_session_id uuid not null,
  install_id_hash text not null,
  variant text not null default 'main',
  device_label text not null default '',
  claimed_at timestamptz not null default now(),
  last_seen_at timestamptz not null default now()
);

create table if not exists public.cipher_login_requests (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete cascade,
  new_auth_session_id uuid not null,
  install_id_hash text not null,
  variant text not null default 'main',
  device_label text not null default '',
  status text not null default 'pending'
    check (status in ('pending','approved','denied','expired','cancelled')),
  created_at timestamptz not null default now(),
  expires_at timestamptz not null default (now() + interval '3 minutes'),
  decided_at timestamptz
);
create index if not exists cipher_login_requests_user_status_idx
  on public.cipher_login_requests(user_id, status, created_at desc);
create unique index if not exists cipher_login_requests_one_pending_per_session_idx
  on public.cipher_login_requests(user_id, new_auth_session_id)
  where status = 'pending';

-- Tombstones: a revoked/denied/expired auth session can never re-claim or
-- re-request with the same (still unexpired) access token. A fresh sign-in
-- mints a new auth session and may request again.
create table if not exists public.cipher_revoked_primary_sessions (
  user_id uuid not null references auth.users(id) on delete cascade,
  auth_session_id uuid not null,
  reason text not null check (reason in ('replaced','denied','expired','cancelled')),
  revoked_at timestamptz not null default now(),
  primary key (user_id, auth_session_id)
);

alter table public.cipher_linked_devices
  add column if not exists auth_session_id uuid;

alter table public.cipher_primary_sessions enable row level security;
alter table public.cipher_login_requests enable row level security;
alter table public.cipher_revoked_primary_sessions enable row level security;

-- Realtime visibility for the account's own devices only. No direct writes:
-- every mutation goes through the security-definer RPCs below. install_id is
-- stored only as a sha256 hash, so a same-user session reading these rows
-- cannot spoof the same-install fast path.
drop policy if exists cipher_primary_sessions_read_own on public.cipher_primary_sessions;
create policy cipher_primary_sessions_read_own on public.cipher_primary_sessions
  for select to authenticated using (user_id = (select auth.uid()));
drop policy if exists cipher_login_requests_read_own on public.cipher_login_requests;
create policy cipher_login_requests_read_own on public.cipher_login_requests
  for select to authenticated using (user_id = (select auth.uid()));
-- cipher_revoked_primary_sessions: RLS on, no policies (RPC-only).

revoke all on public.cipher_primary_sessions from anon, authenticated;
revoke all on public.cipher_login_requests from anon, authenticated;
revoke all on public.cipher_revoked_primary_sessions from anon, authenticated;
grant select on public.cipher_primary_sessions to authenticated;
grant select on public.cipher_login_requests to authenticated;

do $$
begin
  if not exists (select 1 from pg_publication_tables
                 where pubname = 'supabase_realtime' and schemaname = 'public'
                   and tablename = 'cipher_primary_sessions') then
    alter publication supabase_realtime add table public.cipher_primary_sessions;
  end if;
  if not exists (select 1 from pg_publication_tables
                 where pubname = 'supabase_realtime' and schemaname = 'public'
                   and tablename = 'cipher_login_requests') then
    alter publication supabase_realtime add table public.cipher_login_requests;
  end if;
end $$;

-- Internal: revoke one Supabase Auth session (refresh tokens + session row).
-- The already-issued access token stays cryptographically valid until its
-- short expiry; updated clients log out immediately on the realtime/poll
-- signal, and refresh is dead at once.
create or replace function public.cipher_revoke_auth_session_internal(
  p_user_id uuid, p_session_id uuid, p_reason text)
returns void language plpgsql security definer set search_path to '' as $$
begin
  if p_user_id is null or p_session_id is null then return; end if;
  insert into public.cipher_revoked_primary_sessions(user_id, auth_session_id, reason)
  values (p_user_id, p_session_id, p_reason)
  on conflict (user_id, auth_session_id) do nothing;
  delete from auth.refresh_tokens
   where user_id = p_user_id::text and session_id = p_session_id;
  delete from auth.sessions where user_id = p_user_id and id = p_session_id;
end $$;
revoke all on function public.cipher_revoke_auth_session_internal(uuid, uuid, text)
  from public, anon, authenticated;

create or replace function public.cipher_session_push_internal(
  p_user_id uuid, p_kind text)
returns void language plpgsql security definer set search_path to '' as $$
begin
  -- Best-effort killed-app wake via the existing data-only FCM outbox.
  if exists (select 1 from public.cipher_profiles where user_id = p_user_id) then
    insert into public.cipher_push_outbox(recipient_id, kind, status)
    values (p_user_id, p_kind, 'pending');
  end if;
end $$;
revoke all on function public.cipher_session_push_internal(uuid, text)
  from public, anon, authenticated;

-- Claim / heartbeat / status in one RPC.
--  active   : caller is the one primary (pending_requests lists approvals
--             waiting for this device, if any)
--  pending  : another primary exists; owner must approve on that device
--  denied/expired/revoked : this auth session is blocked for good
--  linked   : caller is an active linked device, never a primary claimant
create or replace function public.cipher_claim_primary_session(
  p_install_id text, p_variant text, p_device_label text)
returns jsonb language plpgsql security definer set search_path to '' as $$
declare
  v_me uuid := (select auth.uid());
  v_sid uuid := nullif((select auth.jwt()) ->> 'session_id', '')::uuid;
  v_hash text;
  v_primary public.cipher_primary_sessions%rowtype;
  v_req public.cipher_login_requests%rowtype;
  v_reason text;
  v_pending jsonb;
begin
  if v_me is null or v_sid is null then
    raise exception 'not signed in' using errcode = '42501';
  end if;
  if p_install_id is null or length(p_install_id) < 8 or length(p_install_id) > 128 then
    raise exception 'invalid install id' using errcode = '22023';
  end if;
  v_hash := encode(extensions.digest(p_install_id, 'sha256'), 'hex');
  perform pg_advisory_xact_lock(hashtext('cipher_primary_' || v_me::text));

  -- Expire stale pending requests first (timeout blocks the new login).
  for v_req in
    update public.cipher_login_requests
       set status = 'expired', decided_at = now()
     where user_id = v_me and status = 'pending' and expires_at < now()
    returning *
  loop
    perform public.cipher_revoke_auth_session_internal(
      v_me, v_req.new_auth_session_id, 'expired');
  end loop;

  select reason into v_reason from public.cipher_revoked_primary_sessions
   where user_id = v_me and auth_session_id = v_sid;
  if v_reason is not null then
    return jsonb_build_object('status',
      case v_reason when 'replaced' then 'revoked' else v_reason end);
  end if;

  if exists (select 1 from public.cipher_linked_devices
              where user_id = v_me and auth_session_id = v_sid
                and status = 'active') then
    return jsonb_build_object('status', 'linked');
  end if;

  select * into v_primary from public.cipher_primary_sessions
   where user_id = v_me for update;

  if not found then
    -- First claim (legacy account): this device becomes primary. Unknown
    -- pre-existing sessions (old app versions, linked devices not yet
    -- bound, Cipher Admin) are NOT mass-revoked; each updated primary
    -- variant must pass owner confirmation when it next opens/signs in.
    insert into public.cipher_primary_sessions(
      user_id, auth_session_id, install_id_hash, variant, device_label)
    values (v_me, v_sid, v_hash,
            left(coalesce(nullif(trim(p_variant), ''), 'main'), 32),
            left(coalesce(p_device_label, ''), 64));
    return jsonb_build_object('status', 'active', 'pending_requests', '[]'::jsonb);
  end if;

  if v_primary.auth_session_id = v_sid then
    update public.cipher_primary_sessions
       set last_seen_at = now(), install_id_hash = v_hash,
           variant = left(coalesce(nullif(trim(p_variant), ''), variant), 32),
           device_label = left(coalesce(nullif(trim(p_device_label), ''), device_label), 64)
     where user_id = v_me;
    select coalesce(jsonb_agg(jsonb_build_object(
             'id', id, 'variant', variant, 'device_label', device_label,
             'created_at', created_at, 'expires_at', expires_at)
             order by created_at), '[]'::jsonb)
      into v_pending
      from public.cipher_login_requests
     where user_id = v_me and status = 'pending';
    return jsonb_build_object('status', 'active', 'pending_requests', v_pending);
  end if;

  -- Same install signing in again (session expired / re-login on the same
  -- app instance): no confirmation needed, old session of this install dies.
  -- A primary whose auth session is already gone, or unseen for 30+ days
  -- (lost/wiped phone), is likewise reclaimable so nobody is locked out.
  if v_primary.install_id_hash = v_hash
     or not exists (select 1 from auth.sessions
                     where id = v_primary.auth_session_id and user_id = v_me)
     or v_primary.last_seen_at < now() - interval '30 days' then
    perform public.cipher_revoke_auth_session_internal(
      v_me, v_primary.auth_session_id, 'replaced');
    update public.cipher_primary_sessions
       set auth_session_id = v_sid, install_id_hash = v_hash,
           variant = left(coalesce(nullif(trim(p_variant), ''), 'main'), 32),
           device_label = left(coalesce(p_device_label, ''), 64),
           claimed_at = now(), last_seen_at = now()
     where user_id = v_me;
    perform public.cipher_session_push_internal(v_me, 'session_revoked');
    return jsonb_build_object('status', 'active', 'pending_requests', '[]'::jsonb);
  end if;

  -- Another live primary exists: owner confirmation on that device.
  select * into v_req from public.cipher_login_requests
   where user_id = v_me and new_auth_session_id = v_sid
   order by created_at desc limit 1;
  if found and v_req.status = 'pending' then
    return jsonb_build_object('status', 'pending', 'request_id', v_req.id,
                              'expires_at', v_req.expires_at);
  end if;
  if found and v_req.status in ('denied', 'expired', 'cancelled') then
    return jsonb_build_object('status', v_req.status);
  end if;
  insert into public.cipher_login_requests(
    user_id, new_auth_session_id, install_id_hash, variant, device_label)
  values (v_me, v_sid, v_hash,
          left(coalesce(nullif(trim(p_variant), ''), 'main'), 32),
          left(coalesce(p_device_label, ''), 64))
  returning * into v_req;
  perform public.cipher_session_push_internal(v_me, 'session_login');
  return jsonb_build_object('status', 'pending', 'request_id', v_req.id,
                            'expires_at', v_req.expires_at);
end $$;

-- Owner decision, only from the current primary session.
create or replace function public.cipher_decide_login_request(
  p_request_id uuid, p_approve boolean)
returns jsonb language plpgsql security definer set search_path to '' as $$
declare
  v_me uuid := (select auth.uid());
  v_sid uuid := nullif((select auth.jwt()) ->> 'session_id', '')::uuid;
  v_primary public.cipher_primary_sessions%rowtype;
  v_req public.cipher_login_requests%rowtype;
begin
  if v_me is null or v_sid is null then
    raise exception 'not signed in' using errcode = '42501';
  end if;
  perform pg_advisory_xact_lock(hashtext('cipher_primary_' || v_me::text));
  select * into v_primary from public.cipher_primary_sessions
   where user_id = v_me for update;
  if not found or v_primary.auth_session_id <> v_sid then
    raise exception 'only the current primary device can decide'
      using errcode = '42501';
  end if;
  select * into v_req from public.cipher_login_requests
   where id = p_request_id and user_id = v_me for update;
  if not found then
    raise exception 'login request not found' using errcode = '22023';
  end if;
  if v_req.status <> 'pending' then
    return jsonb_build_object('status', v_req.status);
  end if;
  if v_req.expires_at < now() then
    update public.cipher_login_requests
       set status = 'expired', decided_at = now() where id = v_req.id;
    perform public.cipher_revoke_auth_session_internal(
      v_me, v_req.new_auth_session_id, 'expired');
    return jsonb_build_object('status', 'expired');
  end if;
  if coalesce(p_approve, false) then
    update public.cipher_login_requests
       set status = 'approved', decided_at = now() where id = v_req.id;
    -- Kick the old primary (this device) server-side; linked devices and
    -- Cipher Admin sessions are untouched and survive.
    perform public.cipher_revoke_auth_session_internal(
      v_me, v_primary.auth_session_id, 'replaced');
    update public.cipher_primary_sessions
       set auth_session_id = v_req.new_auth_session_id,
           install_id_hash = v_req.install_id_hash,
           variant = v_req.variant, device_label = v_req.device_label,
           claimed_at = now(), last_seen_at = now()
     where user_id = v_me;
    perform public.cipher_session_push_internal(v_me, 'session_revoked');
    return jsonb_build_object('status', 'approved');
  else
    update public.cipher_login_requests
       set status = 'denied', decided_at = now() where id = v_req.id;
    perform public.cipher_revoke_auth_session_internal(
      v_me, v_req.new_auth_session_id, 'denied');
    return jsonb_build_object('status', 'denied');
  end if;
end $$;

-- New device cancels its own pending request (preparing screen sign-out).
create or replace function public.cipher_cancel_login_request(p_request_id uuid)
returns jsonb language plpgsql security definer set search_path to '' as $$
declare
  v_me uuid := (select auth.uid());
  v_sid uuid := nullif((select auth.jwt()) ->> 'session_id', '')::uuid;
  v_req public.cipher_login_requests%rowtype;
begin
  if v_me is null or v_sid is null then
    raise exception 'not signed in' using errcode = '42501';
  end if;
  update public.cipher_login_requests
     set status = 'cancelled', decided_at = now()
   where id = p_request_id and user_id = v_me
     and new_auth_session_id = v_sid and status = 'pending'
  returning * into v_req;
  if found then
    perform public.cipher_revoke_auth_session_internal(v_me, v_sid, 'cancelled');
    return jsonb_build_object('status', 'cancelled');
  end if;
  return jsonb_build_object('status', 'not_pending');
end $$;

-- Voluntary sign-out of the primary frees the slot immediately.
create or replace function public.cipher_release_primary_session()
returns boolean language plpgsql security definer set search_path to '' as $$
declare
  v_me uuid := (select auth.uid());
  v_sid uuid := nullif((select auth.jwt()) ->> 'session_id', '')::uuid;
begin
  if v_me is null or v_sid is null then return false; end if;
  delete from public.cipher_primary_sessions
   where user_id = v_me and auth_session_id = v_sid;
  return found;
end $$;

-- Linked devices bind their auth session so a primary switch never revokes
-- them and they never claim primary. Preserves prior status behaviour.
create or replace function public.cipher_my_device_status(p_device_id integer)
returns jsonb language plpgsql security definer set search_path to '' as $$
declare
  v_me uuid := (select auth.uid());
  v_sid uuid := nullif((select auth.jwt()) ->> 'session_id', '')::uuid;
  v_status text;
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  if p_device_id is null or p_device_id <= 1 then
    return jsonb_build_object('status', 'primary', 'device_id', 1);
  end if;
  select status into v_status from public.cipher_linked_devices
   where user_id = v_me and device_id = p_device_id;
  if v_status = 'active' then
    update public.cipher_linked_devices
       set last_seen_at = now(),
           auth_session_id = coalesce(v_sid, auth_session_id)
     where user_id = v_me and device_id = p_device_id;
  end if;
  return jsonb_build_object('status', coalesce(v_status, 'unknown'),
                            'device_id', p_device_id);
end $$;

revoke all on function public.cipher_claim_primary_session(text, text, text) from public, anon;
revoke all on function public.cipher_decide_login_request(uuid, boolean) from public, anon;
revoke all on function public.cipher_cancel_login_request(uuid) from public, anon;
revoke all on function public.cipher_release_primary_session() from public, anon;
grant execute on function public.cipher_claim_primary_session(text, text, text) to authenticated;
grant execute on function public.cipher_decide_login_request(uuid, boolean) to authenticated;
grant execute on function public.cipher_cancel_login_request(uuid) to authenticated;
grant execute on function public.cipher_release_primary_session() to authenticated;
