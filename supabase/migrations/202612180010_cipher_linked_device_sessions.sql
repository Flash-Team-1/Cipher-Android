-- Cipher 8.38.6 linked devices, per-device Signal-protocol sessions.
-- A linked device is a real second device of the same account: it has its
-- own identity key, signed/kyber prekeys and one-time prekeys published in
-- cipher_devices under its own device_id (>1, allocated at QR approval,
-- never reused). Senders encrypt one envelope per active device of every
-- member (envelope keys "<user_id>" for the primary device 1, kept for
-- older clients, and "<user_id>:<device_id>" for linked devices).
-- Revoking a linked device marks its cipher_devices row revoked, deletes
-- its unconsumed one-time prekeys, makes prekey-bundle claims refuse it,
-- and a trigger rejects new messages sent from it or carrying an envelope
-- addressed to it. History reaches a newly linked device through the
-- resend-request flow, now per requesting device (the sender re-encrypts
-- for that device's session; plaintext never touches the server).
-- Honest limit: auth is account-level (one Supabase session per login), so
-- a revoked device that keeps its session can still read ciphertext rows;
-- it gets no new envelopes and cannot send. Device-bound auth tokens are
-- the remaining step for hard session revocation.
-- No destructive SQL. Writes go through security-definer RPCs / triggers.

alter table public.cipher_devices
  add column if not exists revoked_at timestamptz,
  add column if not exists linked_device_id uuid
    references public.cipher_linked_devices(id) on delete set null;
alter table public.cipher_linked_devices
  add column if not exists device_id integer;
create unique index if not exists cipher_linked_devices_user_device_idx
  on public.cipher_linked_devices(user_id, device_id) where device_id is not null;
alter table public.cipher_link_pairings
  add column if not exists device_bundle jsonb;

-- ------------------------------------------------------------ pairing v2
-- Called on the NEW device after sign-in. p_bundle carries only public
-- material: registration_id, identity_key_public, signed/kyber prekey
-- (id, public, signature) and one_time_prekeys [{prekey_id, public_key}].
-- Nothing is published as an active device until the primary approves.
create or replace function public.cipher_create_link_pairing(p_name text, p_bundle jsonb)
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare
  v_me uuid := (select auth.uid());
  v_device uuid;
  v_pairing uuid;
  v_code text;
  v_identity text := p_bundle ->> 'identity_key_public';
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  if p_bundle is null
     or coalesce(length(v_identity), 0) < 16 or length(v_identity) > 512
     or coalesce((p_bundle ->> 'registration_id')::int, 0) not between 1 and 16380
     or coalesce(length(p_bundle ->> 'signed_prekey_public'), 0) < 16
     or coalesce(length(p_bundle ->> 'signed_prekey_signature'), 0) < 16
     or coalesce(length(p_bundle ->> 'kyber_prekey_public'), 0) < 16
     or coalesce(length(p_bundle ->> 'kyber_prekey_signature'), 0) < 16
     or jsonb_typeof(coalesce(p_bundle -> 'one_time_prekeys', '[]'::jsonb)) <> 'array'
     or jsonb_array_length(coalesce(p_bundle -> 'one_time_prekeys', '[]'::jsonb)) > 100 then
    raise exception 'invalid device bundle' using errcode = '22023';
  end if;
  if exists (select 1 from public.cipher_profiles where user_id = v_me and coalesce(is_banned, false)) then
    raise exception 'account banned' using errcode = '42501';
  end if;
  if (select count(*) from public.cipher_linked_devices
       where user_id = v_me and status = 'active') >= 5 then
    raise exception 'linked device limit reached' using errcode = '54000';
  end if;
  -- A device identity that is already the primary must not re-link itself.
  if exists (select 1 from public.cipher_devices
              where user_id = v_me and device_id = 1
                and identity_key_public = v_identity) then
    raise exception 'this device is already the primary device' using errcode = '22023';
  end if;
  insert into public.cipher_linked_devices(user_id, name, public_key, status)
  values (v_me, left(coalesce(nullif(trim(p_name), ''), 'Cipher device'), 64), v_identity, 'pending')
  on conflict (user_id, public_key) do update
    set name = excluded.name,
        status = case when public.cipher_linked_devices.status = 'active'
                      then 'active' else 'pending' end,
        revoked_at = case when public.cipher_linked_devices.status = 'active'
                          then public.cipher_linked_devices.revoked_at else null end,
        device_id = case when public.cipher_linked_devices.status = 'active'
                         then public.cipher_linked_devices.device_id else null end,
        last_seen_at = now()
  returning id into v_device;
  v_code := upper(substr(md5(random()::text || clock_timestamp()::text || v_device::text), 1, 12));
  insert into public.cipher_link_pairings(user_id, linked_device_id, code_hash, device_bundle)
  values (v_me, v_device, md5(v_code), p_bundle)
  returning id into v_pairing;
  return jsonb_build_object('pairing_id', v_pairing, 'code', v_code,
                            'linked_device_id', v_device,
                            'expires_at', now() + interval '5 minutes');
end;
$$;

-- Primary approves: allocate a fresh device_id (never reused, so a revoked
-- device's sessions can never be resurrected), publish the new device's
-- identity/prekeys into cipher_devices + cipher_one_time_prekeys.
create or replace function public.cipher_approve_link_pairing(p_pairing_id uuid, p_code text)
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare
  v_me uuid := (select auth.uid());
  v_pairing public.cipher_link_pairings%rowtype;
  v_device public.cipher_linked_devices%rowtype;
  v_bundle jsonb;
  v_device_id integer;
  v_device_ref uuid;
  v_prekey jsonb;
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  perform pg_advisory_xact_lock(hashtext('cipher_link_' || v_me::text));
  select * into v_pairing from public.cipher_link_pairings
   where id = p_pairing_id and user_id = v_me for update;
  if not found or v_pairing.claimed_at is not null or v_pairing.expires_at < now()
     or v_pairing.code_hash <> md5(upper(coalesce(p_code, ''))) then
    raise exception 'pairing code invalid or expired' using errcode = '42501';
  end if;
  v_bundle := v_pairing.device_bundle;
  if v_bundle is null then
    raise exception 'pairing has no device keys; update Cipher on the new device and retry'
      using errcode = '22023';
  end if;
  select * into v_device from public.cipher_linked_devices
   where id = v_pairing.linked_device_id for update;
  if v_device.status = 'active' and v_device.device_id is not null then
    update public.cipher_link_pairings set claimed_at = now() where id = v_pairing.id;
    return jsonb_build_object('id', v_device.id, 'legacy_id', v_device.legacy_id,
      'device_id', v_device.device_id, 'name', v_device.name, 'status', v_device.status,
      'created_at', v_device.created_at, 'last_seen_at', v_device.last_seen_at);
  end if;
  if (select count(*) from public.cipher_linked_devices
       where user_id = v_me and status = 'active') >= 5 then
    raise exception 'linked device limit reached' using errcode = '54000';
  end if;
  select greatest(
           coalesce((select max(device_id) from public.cipher_devices where user_id = v_me), 1),
           coalesce((select max(device_id) from public.cipher_linked_devices where user_id = v_me), 1)
         ) + 1 into v_device_id;
  update public.cipher_linked_devices
     set status = 'active', device_id = v_device_id,
         last_seen_at = now(), revoked_at = null
   where id = v_device.id;
  insert into public.cipher_devices(
    user_id, device_id, registration_id, identity_key_public,
    signed_prekey_id, signed_prekey_public, signed_prekey_signature,
    kyber_prekey_id, kyber_prekey_public, kyber_prekey_signature,
    linked_device_id, revoked_at, updated_at)
  values (
    v_me, v_device_id, (v_bundle ->> 'registration_id')::int,
    v_bundle ->> 'identity_key_public',
    (v_bundle ->> 'signed_prekey_id')::int, v_bundle ->> 'signed_prekey_public',
    v_bundle ->> 'signed_prekey_signature',
    (v_bundle ->> 'kyber_prekey_id')::int, v_bundle ->> 'kyber_prekey_public',
    v_bundle ->> 'kyber_prekey_signature',
    v_device.id, null, now())
  returning id into v_device_ref;
  for v_prekey in select * from jsonb_array_elements(coalesce(v_bundle -> 'one_time_prekeys', '[]'::jsonb))
  loop
    insert into public.cipher_one_time_prekeys(device_ref, prekey_id, public_key)
    values (v_device_ref, (v_prekey ->> 'prekey_id')::int, v_prekey ->> 'public_key')
    on conflict (device_ref, prekey_id) do nothing;
  end loop;
  update public.cipher_link_pairings set claimed_at = now() where id = v_pairing.id;
  select * into v_device from public.cipher_linked_devices where id = v_device.id;
  return jsonb_build_object('id', v_device.id, 'legacy_id', v_device.legacy_id,
                            'device_id', v_device.device_id,
                            'name', v_device.name, 'status', v_device.status,
                            'created_at', v_device.created_at,
                            'last_seen_at', v_device.last_seen_at);
end;
$$;

-- New device polls with its pairing id + one-time code until approved,
-- then learns its allocated device_id. Code required: knowing the pairing
-- id alone reveals nothing.
create or replace function public.cipher_link_pairing_status(p_pairing_id uuid, p_code text)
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
   where id = p_pairing_id and user_id = v_me;
  if not found or v_pairing.code_hash <> md5(upper(coalesce(p_code, ''))) then
    raise exception 'pairing code invalid' using errcode = '42501';
  end if;
  select * into v_device from public.cipher_linked_devices
   where id = v_pairing.linked_device_id;
  return jsonb_build_object(
    'status', case when v_device.status = 'active' then 'active'
                   when v_pairing.expires_at < now() and v_pairing.claimed_at is null then 'expired'
                   else v_device.status end,
    'device_id', v_device.device_id,
    'legacy_id', v_device.legacy_id,
    'name', v_device.name);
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
             'id', id, 'legacy_id', legacy_id, 'device_id', device_id,
             'name', name, 'status', status,
             'created_at', created_at, 'last_seen_at', last_seen_at)
           order by created_at)
      from public.cipher_linked_devices
     where user_id = v_me and status = 'active'), '[]'::jsonb);
end;
$$;

-- Revoke invalidates the device cryptographically: its cipher_devices row
-- is marked revoked, unconsumed one-time prekeys are deleted, bundle
-- claims refuse it, and the message trigger rejects envelopes to it and
-- sends from it.
create or replace function public.cipher_revoke_linked_device(p_legacy_id integer)
returns boolean
language plpgsql security definer set search_path to ''
as $$
declare
  v_me uuid := (select auth.uid());
  v_device public.cipher_linked_devices%rowtype;
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  update public.cipher_linked_devices
     set status = 'revoked', revoked_at = now()
   where legacy_id = p_legacy_id and user_id = v_me and status <> 'revoked'
  returning * into v_device;
  if not found then return false; end if;
  if v_device.device_id is not null then
    delete from public.cipher_one_time_prekeys p
     using public.cipher_devices d
     where p.device_ref = d.id and d.user_id = v_me
       and d.device_id = v_device.device_id and p.consumed_at is null;
    update public.cipher_devices set revoked_at = now(), updated_at = now()
     where user_id = v_me and device_id = v_device.device_id;
    delete from public.cipher_message_resend_requests
     where requester_id = v_me and requester_device_id = v_device.device_id;
  end if;
  return true;
end;
$$;

-- Active devices of the given users, for per-device fan-out + session
-- fingerprint checks. Public key material only (same fields a bundle
-- claim returns); revoked devices are excluded.
create or replace function public.cipher_list_user_devices(p_user_ids uuid[])
returns jsonb
language plpgsql security definer set search_path to ''
as $$
begin
  if (select auth.uid()) is null then raise exception 'not signed in' using errcode = '42501'; end if;
  if p_user_ids is null or array_length(p_user_ids, 1) is null
     or array_length(p_user_ids, 1) > 1000 then
    raise exception 'invalid user list' using errcode = '22023';
  end if;
  return coalesce((
    select jsonb_agg(jsonb_build_object(
             'user_id', user_id, 'device_id', device_id,
             'registration_id', registration_id,
             'identity_key_public', identity_key_public,
             'signed_prekey_id', signed_prekey_id,
             'kyber_prekey_id', kyber_prekey_id, 'updated_at', updated_at)
           order by user_id, device_id)
      from public.cipher_devices
     where user_id = any(p_user_ids) and revoked_at is null), '[]'::jsonb);
end;
$$;

-- This device checks whether it is still linked (revoked devices sign
-- out locally) and touches last_seen.
create or replace function public.cipher_my_device_status(p_device_id integer)
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare
  v_me uuid := (select auth.uid());
  v_status text;
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  if p_device_id is null or p_device_id <= 1 then
    return jsonb_build_object('status', 'primary', 'device_id', 1);
  end if;
  select status into v_status from public.cipher_linked_devices
   where user_id = v_me and device_id = p_device_id;
  if v_status = 'active' then
    update public.cipher_linked_devices set last_seen_at = now()
     where user_id = v_me and device_id = p_device_id;
  end if;
  return jsonb_build_object('status', coalesce(v_status, 'unknown'),
                            'device_id', p_device_id);
end;
$$;

-- Bundle claims refuse revoked devices (same body as before + revoked_at).
create or replace function public.cipher_claim_prekey_bundle(p_user_id uuid, p_device_id integer)
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare
  v_device jsonb;
  v_prekey jsonb;
  v_device_ref uuid;
  v_device_updated timestamptz;
begin
  if (select auth.uid()) is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  select d.id, d.updated_at,
    jsonb_build_object(
      'user_id', d.user_id, 'device_id', d.device_id, 'registration_id', d.registration_id,
      'identity_key_public', d.identity_key_public, 'signed_prekey_id', d.signed_prekey_id,
      'signed_prekey_public', d.signed_prekey_public, 'signed_prekey_signature', d.signed_prekey_signature,
      'kyber_prekey_id', d.kyber_prekey_id, 'kyber_prekey_public', d.kyber_prekey_public,
      'kyber_prekey_signature', d.kyber_prekey_signature
    )
  into v_device_ref, v_device_updated, v_device
  from public.cipher_devices d
  where d.user_id = p_user_id and d.device_id = p_device_id and d.revoked_at is null;
  if v_device is null then return null; end if;
  with candidate as (
    select id from public.cipher_one_time_prekeys
    where device_ref = v_device_ref
      and consumed_at is null
      and created_at >= v_device_updated - interval '10 minutes'
    order by created_at desc
    for update skip locked
    limit 1
  )
  update public.cipher_one_time_prekeys p set consumed_at = now()
  from candidate c where p.id = c.id
  returning jsonb_build_object('prekey_id', p.prekey_id, 'public_key', p.public_key) into v_prekey;
  return jsonb_build_object('device', v_device, 'one_time_prekey', v_prekey);
end;
$$;

-- A client must not resurrect a revoked device or invent a linked device
-- by writing cipher_devices directly: device_id > 1 rows may only be
-- updated (prekey rotation) while the matching linked device is active
-- with the same identity, and revoked_at can never be cleared by a client.
create or replace function public.cipher_guard_device_write()
returns trigger
language plpgsql security definer set search_path to ''
as $$
begin
  if tg_op = 'INSERT' and new.device_id > 1 and not exists (
    select 1 from public.cipher_linked_devices l
     where l.user_id = new.user_id and l.device_id = new.device_id
       and l.status = 'active' and l.public_key = new.identity_key_public) then
    raise exception 'linked devices are created by QR approval only' using errcode = '42501';
  end if;
  if tg_op = 'UPDATE' then
    if old.revoked_at is not null and new.revoked_at is null then
      raise exception 'revoked device cannot be reactivated' using errcode = '42501';
    end if;
    if new.device_id > 1 and new.revoked_at is null and not exists (
      select 1 from public.cipher_linked_devices l
       where l.user_id = new.user_id and l.device_id = new.device_id
         and l.status = 'active' and l.public_key = new.identity_key_public) then
      raise exception 'linked device is not active' using errcode = '42501';
    end if;
  end if;
  return new;
end;
$$;
drop trigger if exists cipher_guard_device_write on public.cipher_devices;
create trigger cipher_guard_device_write
  before insert or update on public.cipher_devices
  for each row execute function public.cipher_guard_device_write();

drop policy if exists cipher_prekeys_insert_own on public.cipher_one_time_prekeys;
create policy cipher_prekeys_insert_own on public.cipher_one_time_prekeys
  for insert to authenticated
  with check (exists (
    select 1 from public.cipher_devices d
     where d.id = cipher_one_time_prekeys.device_ref
       and d.user_id = (select auth.uid()) and d.revoked_at is null));

-- ------------------------------------------------- per-device resend/history
alter table public.cipher_message_resend_requests
  add column if not exists requester_device_id integer not null default 1;
alter table public.cipher_message_resend_requests
  drop constraint if exists cipher_message_resend_requests_pkey;
alter table public.cipher_message_resend_requests
  add constraint cipher_message_resend_requests_pkey
  primary key (message_id, requester_id, requester_device_id);

-- A linked device may request history for its own account's messages too
-- (sender = same account, other device); membership is still required.
drop policy if exists cipher_resend_request_insert on public.cipher_message_resend_requests;
create policy cipher_resend_request_insert on public.cipher_message_resend_requests
  for insert to authenticated
  with check (
    requester_id = (select auth.uid())
    and requester_device_id >= 1
    and exists (
      select 1 from public.cipher_messages m
       where m.id = cipher_message_resend_requests.message_id
         and private.is_cipher_conversation_member(m.conversation_id)));

-- Sender re-encrypts for one requesting device. The envelope is stored
-- under "<recipient>:<device>" (plus the legacy "<recipient>" key for
-- device 1 so older clients keep decrypting). Revoked targets refused.
create or replace function public.cipher_update_message_envelope(
  p_message_id uuid, p_recipient_id uuid, p_recipient_device_id integer, p_envelope jsonb)
returns boolean
language plpgsql security definer set search_path to ''
as $$
declare
  v_conversation_id uuid;
  v_envelopes jsonb;
  v_device integer := coalesce(p_recipient_device_id, 1);
begin
  if (select auth.uid()) is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if p_envelope is null
     or coalesce(p_envelope ->> 'type', '') not in ('prekey', 'whisper')
     or coalesce(p_envelope ->> 'body', '') = '' then
    raise exception 'Invalid envelope';
  end if;
  if v_device > 1 and not exists (
    select 1 from public.cipher_devices d
     where d.user_id = p_recipient_id and d.device_id = v_device
       and d.revoked_at is null) then
    raise exception 'Recipient device is not active' using errcode = '42501';
  end if;
  select m.conversation_id,
         convert_from(decode(m.ciphertext, 'base64'), 'UTF8')::jsonb
    into v_conversation_id, v_envelopes
  from public.cipher_messages m
  where m.id = p_message_id and m.sender_id = (select auth.uid())
  for update;
  if v_conversation_id is null then
    raise exception 'Message not found or not yours' using errcode = '42501';
  end if;
  if not exists (
    select 1 from public.cipher_conversation_members cm
    where cm.conversation_id = v_conversation_id and cm.user_id = p_recipient_id
  ) then
    raise exception 'Recipient is not a conversation member' using errcode = '42501';
  end if;
  v_envelopes := jsonb_set(v_envelopes,
    array[p_recipient_id::text || ':' || v_device::text], p_envelope, true);
  if v_device = 1 then
    v_envelopes := jsonb_set(v_envelopes, array[p_recipient_id::text], p_envelope, true);
  end if;
  update public.cipher_messages
     set ciphertext = replace(
           encode(convert_to(v_envelopes::text, 'UTF8'), 'base64'), E'\n', '')
   where id = p_message_id;
  delete from public.cipher_message_resend_requests
   where message_id = p_message_id and requester_id = p_recipient_id
     and requester_device_id = v_device;
  return true;
end;
$$;

create or replace function public.cipher_update_message_envelope(
  p_message_id uuid, p_recipient_id uuid, p_envelope jsonb)
returns boolean
language sql security definer set search_path to ''
as $$
  select public.cipher_update_message_envelope(p_message_id, p_recipient_id, 1, p_envelope);
$$;

-- Reject sends from a revoked device and envelopes addressed to one.
-- System kinds carry plaintext JSON, not envelopes, and are exempt.
create or replace function public.cipher_guard_message_devices()
returns trigger
language plpgsql security definer set search_path to ''
as $$
declare
  v_envelopes jsonb;
  v_key text;
  v_user uuid;
  v_device integer;
begin
  -- Updates only happen through cipher_update_message_envelope (no client
  -- update policy), which validates its target device itself; old
  -- envelopes to a since-revoked device must not block history resends.
  if tg_op = 'UPDATE' then return new; end if;
  if new.kind in ('welcome', 'admin_delete', 'group_notice') then
    return new;
  end if;
  if coalesce(new.sender_device_id, 1) > 1 and not exists (
    select 1 from public.cipher_devices d
     where d.user_id = new.sender_id and d.device_id = new.sender_device_id
       and d.revoked_at is null) then
    raise exception 'sender device is not active' using errcode = '42501';
  end if;
  begin
    v_envelopes := convert_from(decode(new.ciphertext, 'base64'), 'UTF8')::jsonb;
  exception when others then
    return new; -- not an envelope map; other guards own that case
  end;
  if jsonb_typeof(v_envelopes) <> 'object' then return new; end if;
  for v_key in select jsonb_object_keys(v_envelopes) loop
    if v_key ~ '^[0-9a-f-]{36}:[0-9]+$' then
      v_user := split_part(v_key, ':', 1)::uuid;
      v_device := split_part(v_key, ':', 2)::int;
      if v_device > 1 and not exists (
        select 1 from public.cipher_devices d
         where d.user_id = v_user and d.device_id = v_device
           and d.revoked_at is null) then
        raise exception 'envelope addressed to inactive device' using errcode = '42501';
      end if;
    end if;
  end loop;
  return new;
end;
$$;
drop trigger if exists cipher_guard_message_devices on public.cipher_messages;
create trigger cipher_guard_message_devices
  before insert or update of ciphertext, sender_device_id on public.cipher_messages
  for each row execute function public.cipher_guard_message_devices();

revoke all on function public.cipher_create_link_pairing(text, jsonb) from public, anon;
revoke all on function public.cipher_link_pairing_status(uuid, text) from public, anon;
revoke all on function public.cipher_list_user_devices(uuid[]) from public, anon;
revoke all on function public.cipher_my_device_status(integer) from public, anon;
revoke all on function public.cipher_update_message_envelope(uuid, uuid, integer, jsonb) from public, anon;
grant execute on function public.cipher_create_link_pairing(text, jsonb) to authenticated;
grant execute on function public.cipher_link_pairing_status(uuid, text) to authenticated;
grant execute on function public.cipher_list_user_devices(uuid[]) to authenticated;
grant execute on function public.cipher_my_device_status(integer) to authenticated;
grant execute on function public.cipher_update_message_envelope(uuid, uuid, integer, jsonb) to authenticated;
