-- Cipher 8.38.5 gaps part 2 (items 6,7,9,10). Genuine foundations only:
--  6 Calls: 1:1 WebRTC signaling on Cipher's own Supabase (participants-only
--    RLS, block/ban enforced, short-lived rows) + ICE config RPC returning
--    public STUN and honestly reporting turn_configured=false /
--    sfu_configured=false. No TURN/SFU server or credentials exist yet, so
--    media relay and group SFU are NOT claimed; the RingRTC call UI is not
--    rewired in this round (that needs the TURN server first).
--  7 Linked devices: device registration model + QR pairing (new device
--    creates a 5-minute pairing, primary scans cipher://linkdevice QR in
--    the original Linked devices screen and approves), list/revoke/rename
--    in that original screen. Same-account devices already sync messages
--    from cipher_messages; per-device Signal-protocol sessions are not
--    claimed (cipher_devices still holds the primary device row).
--  9 Passkeys: credential storage scaffolding + status RPC only. No
--    ceremony is faked: WebAuthn attestation verification needs a server
--    verifier, the flash.deltadev.me assetlinks domain and stable signing
--    (paused), so configured=false until those exist.
-- 10 Payments: status RPC only, provider_configured=false, Paid backup
--    stays admin-granted. No checkout is faked.
-- No destructive SQL. All writes go through security-definer RPCs.

-- ------------------------------------------------------------------ calls
create table if not exists public.cipher_call_signals (
  id uuid primary key default gen_random_uuid(),
  call_id uuid not null,
  from_user uuid not null references public.cipher_profiles(user_id) on delete cascade,
  to_user uuid not null references public.cipher_profiles(user_id) on delete cascade,
  kind text not null check (kind in ('ring','offer','answer','ice','accept','decline','busy','hangup')),
  payload jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  expires_at timestamptz not null default (now() + interval '2 minutes')
);
create index if not exists cipher_call_signals_to_idx
  on public.cipher_call_signals(to_user, created_at desc);
create index if not exists cipher_call_signals_call_idx
  on public.cipher_call_signals(call_id, created_at);
alter table public.cipher_call_signals enable row level security;
drop policy if exists cipher_call_signals_read_participant on public.cipher_call_signals;
create policy cipher_call_signals_read_participant on public.cipher_call_signals
  for select to authenticated
  using ((select auth.uid()) in (from_user, to_user));
-- No insert/update/delete policies: writes only via the RPC below.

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
  if p_kind not in ('ring','offer','answer','ice','accept','decline','busy','hangup') then
    raise exception 'invalid signal kind' using errcode = '22023';
  end if;
  if octet_length(coalesce(p_payload, '{}'::jsonb)::text) > 16384 then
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
       where from_user = v_me and created_at > now() - interval '1 minute') >= 240 then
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

create or replace function public.cipher_call_ice_servers()
returns jsonb
language plpgsql security definer set search_path to ''
as $$
begin
  if (select auth.uid()) is null then raise exception 'not signed in' using errcode = '42501'; end if;
  -- STUN only. TURN relay + group SFU need their own server/credentials;
  -- reported honestly instead of inventing relay URLs.
  return jsonb_build_object(
    'ice_servers', jsonb_build_array(jsonb_build_object(
      'urls', jsonb_build_array('stun:stun.l.google.com:19302', 'stun:stun1.l.google.com:19302'))),
    'turn_configured', false,
    'sfu_configured', false);
end;
$$;

-- ----------------------------------------------------------- linked devices
create table if not exists public.cipher_linked_devices (
  id uuid primary key default gen_random_uuid(),
  legacy_id integer generated always as identity unique,
  user_id uuid not null references public.cipher_profiles(user_id) on delete cascade,
  name text not null default 'Cipher device',
  public_key text not null,
  status text not null default 'pending' check (status in ('pending','active','revoked')),
  created_at timestamptz not null default now(),
  last_seen_at timestamptz not null default now(),
  revoked_at timestamptz,
  unique (user_id, public_key)
);
create index if not exists cipher_linked_devices_user_idx
  on public.cipher_linked_devices(user_id, status, created_at);
alter table public.cipher_linked_devices enable row level security;
drop policy if exists cipher_linked_devices_read_own on public.cipher_linked_devices;
create policy cipher_linked_devices_read_own on public.cipher_linked_devices
  for select to authenticated
  using (user_id = (select auth.uid()));
-- No write policies: RPCs only.

create table if not exists public.cipher_link_pairings (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references public.cipher_profiles(user_id) on delete cascade,
  linked_device_id uuid not null references public.cipher_linked_devices(id) on delete cascade,
  code_hash text not null,
  expires_at timestamptz not null default (now() + interval '5 minutes'),
  claimed_at timestamptz,
  created_at timestamptz not null default now()
);
alter table public.cipher_link_pairings enable row level security;
drop policy if exists cipher_link_pairings_read_own on public.cipher_link_pairings;
create policy cipher_link_pairings_read_own on public.cipher_link_pairings
  for select to authenticated
  using (user_id = (select auth.uid()));

-- Called on the NEW device (already signed in with the same Cipher
-- account; primary auth is unchanged). Returns the one-time pairing code
-- once; only its hash is stored. The QR shown there encodes
-- cipher://linkdevice?pairing_id=<id>&code=<code>.
create or replace function public.cipher_create_link_pairing(p_name text, p_public_key text)
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare
  v_me uuid := (select auth.uid());
  v_device uuid;
  v_pairing uuid;
  v_code text;
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  if p_public_key is null or length(p_public_key) < 16 or length(p_public_key) > 512 then
    raise exception 'invalid device public key' using errcode = '22023';
  end if;
  if (select count(*) from public.cipher_linked_devices
       where user_id = v_me and status = 'active') >= 5 then
    raise exception 'linked device limit reached' using errcode = '54000';
  end if;
  insert into public.cipher_linked_devices(user_id, name, public_key, status)
  values (v_me, left(coalesce(nullif(trim(p_name), ''), 'Cipher device'), 64), p_public_key, 'pending')
  on conflict (user_id, public_key) do update
    set name = excluded.name,
        status = case when public.cipher_linked_devices.status = 'revoked'
                      then 'pending' else public.cipher_linked_devices.status end,
        revoked_at = case when public.cipher_linked_devices.status = 'revoked'
                          then null else public.cipher_linked_devices.revoked_at end,
        last_seen_at = now()
  returning id into v_device;
  v_code := upper(substr(md5(random()::text || clock_timestamp()::text || v_device::text), 1, 12));
  insert into public.cipher_link_pairings(user_id, linked_device_id, code_hash)
  values (v_me, v_device, md5(v_code))
  returning id into v_pairing;
  return jsonb_build_object('pairing_id', v_pairing, 'code', v_code,
                            'linked_device_id', v_device,
                            'expires_at', now() + interval '5 minutes');
end;
$$;

-- Called on the PRIMARY device after scanning the QR in the original
-- Linked devices screen. Same account + unexpired one-time code required.
create or replace function public.cipher_approve_link_pairing(p_pairing_id uuid, p_code text)
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare
  v_me uuid := (select auth.uid());
  v_pairing public.cipher_link_pairings%rowtype;
  v_device public.cipher_linked_devices%rowtype;
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  select * into v_pairing from public.cipher_link_pairings
   where id = p_pairing_id and user_id = v_me for update;
  if not found or v_pairing.claimed_at is not null or v_pairing.expires_at < now()
     or v_pairing.code_hash <> md5(upper(coalesce(p_code, ''))) then
    raise exception 'pairing code invalid or expired' using errcode = '42501';
  end if;
  if (select count(*) from public.cipher_linked_devices
       where user_id = v_me and status = 'active') >= 5 then
    raise exception 'linked device limit reached' using errcode = '54000';
  end if;
  update public.cipher_link_pairings set claimed_at = now() where id = v_pairing.id;
  update public.cipher_linked_devices
     set status = 'active', last_seen_at = now(), revoked_at = null
   where id = v_pairing.linked_device_id
  returning * into v_device;
  return jsonb_build_object('id', v_device.id, 'legacy_id', v_device.legacy_id,
                            'name', v_device.name, 'status', v_device.status,
                            'created_at', v_device.created_at,
                            'last_seen_at', v_device.last_seen_at);
end;
$$;

create or replace function public.cipher_list_linked_devices()
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare v_me uuid := (select auth.uid());
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  return coalesce((
    select jsonb_agg(jsonb_build_object(
             'id', id, 'legacy_id', legacy_id, 'name', name, 'status', status,
             'created_at', created_at, 'last_seen_at', last_seen_at)
           order by created_at)
      from public.cipher_linked_devices
     where user_id = v_me and status = 'active'), '[]'::jsonb);
end;
$$;

create or replace function public.cipher_revoke_linked_device(p_legacy_id integer)
returns boolean
language plpgsql security definer set search_path to ''
as $$
declare v_me uuid := (select auth.uid());
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  update public.cipher_linked_devices
     set status = 'revoked', revoked_at = now()
   where legacy_id = p_legacy_id and user_id = v_me and status <> 'revoked';
  return found;
end;
$$;

create or replace function public.cipher_rename_linked_device(p_legacy_id integer, p_name text)
returns boolean
language plpgsql security definer set search_path to ''
as $$
declare v_me uuid := (select auth.uid());
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  if p_name is null or trim(p_name) = '' then
    raise exception 'invalid device name' using errcode = '22023';
  end if;
  update public.cipher_linked_devices
     set name = left(trim(p_name), 64)
   where legacy_id = p_legacy_id and user_id = v_me and status = 'active';
  return found;
end;
$$;

-- ---------------------------------------------------------------- passkeys
create table if not exists public.cipher_passkey_credentials (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references public.cipher_profiles(user_id) on delete cascade,
  credential_id text not null unique,
  public_key text not null,
  sign_count bigint not null default 0,
  name text,
  created_at timestamptz not null default now(),
  last_used_at timestamptz
);
alter table public.cipher_passkey_credentials enable row level security;
drop policy if exists cipher_passkey_credentials_read_own on public.cipher_passkey_credentials;
create policy cipher_passkey_credentials_read_own on public.cipher_passkey_credentials
  for select to authenticated
  using (user_id = (select auth.uid()));
-- No write policies: rows may only be created by a future WebAuthn
-- verifier (Edge Function) after attestation checks, never by clients.

create or replace function public.cipher_passkey_status()
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare v_me uuid := (select auth.uid());
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  return jsonb_build_object(
    'configured', false,
    'rp_id', null,
    'blockers', jsonb_build_array(
      'flash.deltadev.me assetlinks domain not linked',
      'stable signing paused',
      'WebAuthn attestation verifier not deployed'),
    'credentials', (select count(*) from public.cipher_passkey_credentials where user_id = v_me));
end;
$$;

-- ----------------------------------------------------------------- billing
create or replace function public.cipher_billing_status()
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare
  v_me uuid := (select auth.uid());
  v_plan text;
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  select plan into v_plan from public.cipher_backup_plans where user_id = v_me;
  return jsonb_build_object(
    'provider_configured', false,
    'paid_source', 'admin_grant',
    'plan', coalesce(v_plan, 'free'));
end;
$$;

-- Realtime for call signaling + linked-device changes.
do $$
declare t text;
begin
  foreach t in array array['cipher_call_signals','cipher_linked_devices'] loop
    if not exists (
      select 1 from pg_publication_tables
       where pubname = 'supabase_realtime' and schemaname = 'public' and tablename = t) then
      execute format('alter publication supabase_realtime add table public.%I', t);
    end if;
  end loop;
end;
$$;

revoke all on function public.cipher_call_signal(uuid, uuid, text, jsonb) from public, anon;
revoke all on function public.cipher_call_ice_servers() from public, anon;
revoke all on function public.cipher_create_link_pairing(text, text) from public, anon;
revoke all on function public.cipher_approve_link_pairing(uuid, text) from public, anon;
revoke all on function public.cipher_list_linked_devices() from public, anon;
revoke all on function public.cipher_revoke_linked_device(integer) from public, anon;
revoke all on function public.cipher_rename_linked_device(integer, text) from public, anon;
revoke all on function public.cipher_passkey_status() from public, anon;
revoke all on function public.cipher_billing_status() from public, anon;
grant execute on function public.cipher_call_signal(uuid, uuid, text, jsonb) to authenticated;
grant execute on function public.cipher_call_ice_servers() to authenticated;
grant execute on function public.cipher_create_link_pairing(text, text) to authenticated;
grant execute on function public.cipher_approve_link_pairing(uuid, text) to authenticated;
grant execute on function public.cipher_list_linked_devices() to authenticated;
grant execute on function public.cipher_revoke_linked_device(integer) to authenticated;
grant execute on function public.cipher_rename_linked_device(integer, text) to authenticated;
grant execute on function public.cipher_passkey_status() to authenticated;
grant execute on function public.cipher_billing_status() to authenticated;
