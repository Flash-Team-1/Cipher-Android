-- Group/direct delivery repair.
--
-- Root cause of "message sent but never reaches the other member": after a
-- reinstall / account re-provision, the device row is republished with new
-- signed/kyber prekeys, but one-time prekeys from the previous install stay
-- unconsumed on the server. cipher_claim_prekey_bundle picked the OLDEST
-- one-time prekey, so senders encrypted to a one-time prekey whose private
-- half the recipient no longer has; decryption failed forever and the
-- message never appeared on the other side.
--
-- Fix 1: only claim one-time prekeys published with (or after) the current
-- device row, newest first.
-- Fix 2: a recipient that cannot decrypt can request a resend; the sender
-- re-encrypts to a fresh bundle and replaces only that recipient's envelope
-- through a sender-only RPC. No plaintext ever reaches the server.

create or replace function public.cipher_claim_prekey_bundle(p_user_id uuid, p_device_id integer)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $function$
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
  where d.user_id = p_user_id and d.device_id = p_device_id;
  if v_device is null then return null; end if;
  with candidate as (
    select id from public.cipher_one_time_prekeys
    where device_ref = v_device_ref
      and consumed_at is null
      -- Only prekeys from the current device publication (provision inserts
      -- them right after upserting the device row; replenishment is later).
      -- Older rows belong to a previous install whose private keys are gone.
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
$function$;
revoke all on function public.cipher_claim_prekey_bundle(uuid, integer) from public, anon;
grant execute on function public.cipher_claim_prekey_bundle(uuid, integer) to authenticated;

-- Resend requests for envelopes the recipient cannot decrypt.
create table if not exists public.cipher_message_resend_requests (
  message_id uuid not null references public.cipher_messages(id) on delete cascade,
  requester_id uuid not null,
  created_at timestamptz not null default now(),
  primary key (message_id, requester_id)
);
alter table public.cipher_message_resend_requests enable row level security;

drop policy if exists cipher_resend_request_insert on public.cipher_message_resend_requests;
create policy cipher_resend_request_insert
  on public.cipher_message_resend_requests
  for insert to authenticated
  with check (
    requester_id = (select auth.uid())
    and exists (
      select 1 from public.cipher_messages m
      where m.id = cipher_message_resend_requests.message_id
        and m.sender_id <> (select auth.uid())
        and private.is_cipher_conversation_member(m.conversation_id)
    )
  );

drop policy if exists cipher_resend_request_read on public.cipher_message_resend_requests;
create policy cipher_resend_request_read
  on public.cipher_message_resend_requests
  for select to authenticated
  using (
    requester_id = (select auth.uid())
    or exists (
      select 1 from public.cipher_messages m
      where m.id = cipher_message_resend_requests.message_id
        and m.sender_id = (select auth.uid())
    )
  );

drop policy if exists cipher_resend_request_delete on public.cipher_message_resend_requests;
create policy cipher_resend_request_delete
  on public.cipher_message_resend_requests
  for delete to authenticated
  using (
    requester_id = (select auth.uid())
    or exists (
      select 1 from public.cipher_messages m
      where m.id = cipher_message_resend_requests.message_id
        and m.sender_id = (select auth.uid())
    )
  );

-- Sender-only envelope replacement after a resend request. Replaces only the
-- named recipient's envelope inside the stored ciphertext JSON and clears
-- that recipient's resend request.
create or replace function public.cipher_update_message_envelope(
  p_message_id uuid,
  p_recipient_id uuid,
  p_envelope jsonb
)
returns boolean
language plpgsql
security definer
set search_path to ''
as $function$
declare
  v_conversation_id uuid;
  v_envelopes jsonb;
begin
  if (select auth.uid()) is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if p_envelope is null
     or coalesce(p_envelope ->> 'type', '') not in ('prekey', 'whisper')
     or coalesce(p_envelope ->> 'body', '') = '' then
    raise exception 'Invalid envelope';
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
  v_envelopes := jsonb_set(v_envelopes, array[p_recipient_id::text], p_envelope, true);
  update public.cipher_messages
     set ciphertext = replace(
           encode(convert_to(v_envelopes::text, 'UTF8'), 'base64'), E'\n', '')
   where id = p_message_id;
  delete from public.cipher_message_resend_requests
   where message_id = p_message_id and requester_id = p_recipient_id;
  return true;
end;
$function$;
revoke all on function public.cipher_update_message_envelope(uuid, uuid, jsonb) from public, anon;
grant execute on function public.cipher_update_message_envelope(uuid, uuid, jsonb) to authenticated;
