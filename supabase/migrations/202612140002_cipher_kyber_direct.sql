-- Cipher phase 2 (additive only): Kyber prekeys for Signal protocol bundles,
-- direct-conversation find-or-create, message kind for attachments.
-- Apply to Cipher Supabase eeupzggcyoivbgnzpfwm only, never CodeFlash.

alter table public.cipher_devices
  add column if not exists kyber_prekey_id integer,
  add column if not exists kyber_prekey_public text,
  add column if not exists kyber_prekey_signature text;

alter table public.cipher_messages
  add column if not exists kind text not null default 'text';

-- Claim bundle now includes Kyber prekey.
create or replace function public.cipher_claim_prekey_bundle(p_user_id uuid, p_device_id integer)
returns jsonb language plpgsql security definer set search_path = ''
as $$
declare v_device jsonb; v_prekey jsonb;
begin
  if (select auth.uid()) is null then raise exception 'Authentication required' using errcode = '42501'; end if;
  select jsonb_build_object(
    'user_id', d.user_id, 'device_id', d.device_id, 'registration_id', d.registration_id,
    'identity_key_public', d.identity_key_public, 'signed_prekey_id', d.signed_prekey_id,
    'signed_prekey_public', d.signed_prekey_public, 'signed_prekey_signature', d.signed_prekey_signature,
    'kyber_prekey_id', d.kyber_prekey_id, 'kyber_prekey_public', d.kyber_prekey_public,
    'kyber_prekey_signature', d.kyber_prekey_signature
  ) into v_device
  from public.cipher_devices d where d.user_id = p_user_id and d.device_id = p_device_id;
  if v_device is null then return null; end if;
  with candidate as (
    select id from public.cipher_one_time_prekeys
    where device_ref = (select d.id from public.cipher_devices d where d.user_id = p_user_id and d.device_id = p_device_id)
      and consumed_at is null order by created_at for update skip locked limit 1
  )
  update public.cipher_one_time_prekeys p set consumed_at = now()
  from candidate c where p.id = c.id
  returning jsonb_build_object('prekey_id', p.prekey_id, 'public_key', p.public_key) into v_prekey;
  return jsonb_build_object('device', v_device, 'one_time_prekey', v_prekey);
end;
$$;
revoke all on function public.cipher_claim_prekey_bundle(uuid, integer) from public, anon;
grant execute on function public.cipher_claim_prekey_bundle(uuid, integer) to authenticated;

-- Find existing direct conversation with peer or create it.
create or replace function public.cipher_direct_conversation(p_peer_id uuid)
returns uuid language plpgsql security definer set search_path = ''
as $$
declare v_user uuid := (select auth.uid()); v_id uuid;
begin
  if v_user is null then raise exception 'Authentication required' using errcode = '42501'; end if;
  if p_peer_id = v_user then raise exception 'Cannot start a direct conversation with yourself'; end if;
  select c.id into v_id
  from public.cipher_conversations c
  join public.cipher_conversation_members m1 on m1.conversation_id = c.id and m1.user_id = v_user
  join public.cipher_conversation_members m2 on m2.conversation_id = c.id and m2.user_id = p_peer_id
  where c.kind = 'direct'
    and (select count(*) from public.cipher_conversation_members m where m.conversation_id = c.id) = 2
  order by c.created_at limit 1;
  if v_id is not null then return v_id; end if;
  return public.cipher_create_conversation('direct', null, array[p_peer_id]);
end;
$$;
revoke all on function public.cipher_direct_conversation(uuid) from public, anon;
grant execute on function public.cipher_direct_conversation(uuid) to authenticated;
