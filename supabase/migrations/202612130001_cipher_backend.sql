-- Cipher backend schema for the AG Chat Supabase project.
-- The client must encrypt message bodies and attachments before upload.
create schema if not exists private;
revoke all on schema private from public, anon;
grant usage on schema private to authenticated;

create table if not exists public.cipher_profiles (
  user_id uuid primary key references auth.users(id) on delete cascade,
  username text unique,
  display_name text,
  avatar_path text,
  about text,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  constraint cipher_profiles_username_format check (username is null or username ~ '^[a-zA-Z0-9_.]{3,32}$')
);
create table if not exists public.cipher_devices (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete cascade,
  device_id integer not null check (device_id > 0),
  registration_id integer not null check (registration_id between 1 and 16380),
  identity_key_public text not null,
  signed_prekey_id integer not null,
  signed_prekey_public text not null,
  signed_prekey_signature text not null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique(user_id, device_id)
);
create index if not exists cipher_devices_user_idx on public.cipher_devices(user_id);
create table if not exists public.cipher_one_time_prekeys (
  id uuid primary key default gen_random_uuid(),
  device_ref uuid not null references public.cipher_devices(id) on delete cascade,
  prekey_id integer not null,
  public_key text not null,
  created_at timestamptz not null default now(),
  consumed_at timestamptz,
  unique(device_ref, prekey_id)
);
create index if not exists cipher_prekeys_available_idx on public.cipher_one_time_prekeys(device_ref, created_at) where consumed_at is null;
create table if not exists public.cipher_conversations (
  id uuid primary key default gen_random_uuid(),
  kind text not null default 'direct' check (kind in ('direct','group')),
  created_by uuid not null references auth.users(id) on delete restrict,
  title text,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create table if not exists public.cipher_conversation_members (
  conversation_id uuid not null references public.cipher_conversations(id) on delete cascade,
  user_id uuid not null references auth.users(id) on delete cascade,
  role text not null default 'member' check (role in ('owner','admin','member')),
  joined_at timestamptz not null default now(),
  primary key(conversation_id, user_id)
);
create index if not exists cipher_members_user_idx on public.cipher_conversation_members(user_id, conversation_id);

create or replace function private.is_cipher_conversation_member(p_conversation_id uuid)
returns boolean language sql stable security definer set search_path = ''
as $$
  select exists (
    select 1 from public.cipher_conversation_members m
    where m.conversation_id = p_conversation_id and m.user_id = (select auth.uid())
  );
$$;
revoke all on function private.is_cipher_conversation_member(uuid) from public, anon;
grant execute on function private.is_cipher_conversation_member(uuid) to authenticated;

create table if not exists public.cipher_messages (
  id uuid primary key default gen_random_uuid(),
  conversation_id uuid not null references public.cipher_conversations(id) on delete cascade,
  sender_id uuid not null references auth.users(id) on delete cascade,
  sender_device_id integer not null,
  client_message_id text not null,
  ciphertext text not null,
  protocol_version smallint not null default 1,
  sent_at timestamptz not null default now(),
  expires_at timestamptz,
  unique(sender_id, sender_device_id, client_message_id)
);
create index if not exists cipher_messages_conversation_idx on public.cipher_messages(conversation_id, sent_at desc);
create index if not exists cipher_messages_expiry_idx on public.cipher_messages(expires_at) where expires_at is not null;
create table if not exists public.cipher_message_receipts (
  message_id uuid not null references public.cipher_messages(id) on delete cascade,
  user_id uuid not null references auth.users(id) on delete cascade,
  delivered_at timestamptz,
  read_at timestamptz,
  primary key(message_id, user_id)
);
create table if not exists public.cipher_attachments (
  id uuid primary key default gen_random_uuid(),
  conversation_id uuid not null references public.cipher_conversations(id) on delete cascade,
  uploaded_by uuid not null references auth.users(id) on delete cascade,
  object_path text not null unique,
  encrypted_size bigint not null check (encrypted_size >= 0),
  encrypted_sha256 text,
  encryption_version smallint not null default 1,
  created_at timestamptz not null default now()
);
create table if not exists public.cipher_push_tokens (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete cascade,
  device_id integer not null,
  provider text not null check (provider in ('fcm','apns')),
  token text not null,
  updated_at timestamptz not null default now(),
  unique(user_id, device_id, provider)
);

alter table public.cipher_profiles enable row level security;
alter table public.cipher_devices enable row level security;
alter table public.cipher_one_time_prekeys enable row level security;
alter table public.cipher_conversations enable row level security;
alter table public.cipher_conversation_members enable row level security;
alter table public.cipher_messages enable row level security;
alter table public.cipher_message_receipts enable row level security;
alter table public.cipher_attachments enable row level security;
alter table public.cipher_push_tokens enable row level security;

drop policy if exists cipher_profiles_read on public.cipher_profiles;
create policy cipher_profiles_read on public.cipher_profiles for select to authenticated using (true);
drop policy if exists cipher_profiles_insert_own on public.cipher_profiles;
create policy cipher_profiles_insert_own on public.cipher_profiles for insert to authenticated with check ((select auth.uid()) = user_id);
drop policy if exists cipher_profiles_update_own on public.cipher_profiles;
create policy cipher_profiles_update_own on public.cipher_profiles for update to authenticated using ((select auth.uid()) = user_id) with check ((select auth.uid()) = user_id);

drop policy if exists cipher_devices_read_own on public.cipher_devices;
create policy cipher_devices_read_own on public.cipher_devices for select to authenticated using ((select auth.uid()) = user_id);
drop policy if exists cipher_devices_insert_own on public.cipher_devices;
create policy cipher_devices_insert_own on public.cipher_devices for insert to authenticated with check ((select auth.uid()) = user_id);
drop policy if exists cipher_devices_update_own on public.cipher_devices;
create policy cipher_devices_update_own on public.cipher_devices for update to authenticated using ((select auth.uid()) = user_id) with check ((select auth.uid()) = user_id);
drop policy if exists cipher_devices_delete_own on public.cipher_devices;
create policy cipher_devices_delete_own on public.cipher_devices for delete to authenticated using ((select auth.uid()) = user_id);

drop policy if exists cipher_prekeys_read_public on public.cipher_one_time_prekeys;
create policy cipher_prekeys_read_public on public.cipher_one_time_prekeys for select to authenticated using (true);
drop policy if exists cipher_prekeys_insert_own on public.cipher_one_time_prekeys;
create policy cipher_prekeys_insert_own on public.cipher_one_time_prekeys for insert to authenticated with check (
  exists (select 1 from public.cipher_devices d where d.id = device_ref and d.user_id = (select auth.uid()))
);

drop policy if exists cipher_conversations_read_member on public.cipher_conversations;
create policy cipher_conversations_read_member on public.cipher_conversations for select to authenticated using ((select private.is_cipher_conversation_member(id)));
drop policy if exists cipher_conversations_create_own on public.cipher_conversations;
create policy cipher_conversations_create_own on public.cipher_conversations for insert to authenticated with check ((select auth.uid()) = created_by);
drop policy if exists cipher_members_read_member on public.cipher_conversation_members;
create policy cipher_members_read_member on public.cipher_conversation_members for select to authenticated using ((select private.is_cipher_conversation_member(conversation_id)));
drop policy if exists cipher_members_add_by_creator on public.cipher_conversation_members;
create policy cipher_members_add_by_creator on public.cipher_conversation_members for insert to authenticated with check (
  exists (select 1 from public.cipher_conversations c where c.id = conversation_id and c.created_by = (select auth.uid()))
);

drop policy if exists cipher_messages_read_member on public.cipher_messages;
create policy cipher_messages_read_member on public.cipher_messages for select to authenticated using ((select private.is_cipher_conversation_member(conversation_id)));
drop policy if exists cipher_messages_send_member on public.cipher_messages;
create policy cipher_messages_send_member on public.cipher_messages for insert to authenticated with check (
  sender_id = (select auth.uid()) and (select private.is_cipher_conversation_member(conversation_id))
);
drop policy if exists cipher_receipts_read_own on public.cipher_message_receipts;
create policy cipher_receipts_read_own on public.cipher_message_receipts for select to authenticated using (user_id = (select auth.uid()));
drop policy if exists cipher_receipts_insert_own on public.cipher_message_receipts;
create policy cipher_receipts_insert_own on public.cipher_message_receipts for insert to authenticated with check (
  user_id = (select auth.uid()) and exists (
    select 1 from public.cipher_messages m where m.id = message_id and (select private.is_cipher_conversation_member(m.conversation_id))
  )
);
drop policy if exists cipher_attachments_read_member on public.cipher_attachments;
create policy cipher_attachments_read_member on public.cipher_attachments for select to authenticated using ((select private.is_cipher_conversation_member(conversation_id)));
drop policy if exists cipher_attachments_insert_member on public.cipher_attachments;
create policy cipher_attachments_insert_member on public.cipher_attachments for insert to authenticated with check (
  uploaded_by = (select auth.uid()) and (select private.is_cipher_conversation_member(conversation_id))
);
drop policy if exists cipher_push_tokens_own on public.cipher_push_tokens;
create policy cipher_push_tokens_own on public.cipher_push_tokens for select to authenticated using (user_id = (select auth.uid()));
drop policy if exists cipher_push_tokens_insert_own on public.cipher_push_tokens;
create policy cipher_push_tokens_insert_own on public.cipher_push_tokens for insert to authenticated with check (user_id = (select auth.uid()));
drop policy if exists cipher_push_tokens_update_own on public.cipher_push_tokens;
create policy cipher_push_tokens_update_own on public.cipher_push_tokens for update to authenticated using (user_id = (select auth.uid())) with check (user_id = (select auth.uid()));
drop policy if exists cipher_push_tokens_delete_own on public.cipher_push_tokens;
create policy cipher_push_tokens_delete_own on public.cipher_push_tokens for delete to authenticated using (user_id = (select auth.uid()));

grant select, insert, update on public.cipher_profiles to authenticated;
grant select, insert, update, delete on public.cipher_devices to authenticated;
grant select, insert on public.cipher_one_time_prekeys to authenticated;
grant select, insert on public.cipher_conversations to authenticated;
grant select, insert on public.cipher_conversation_members to authenticated;
grant select, insert on public.cipher_messages to authenticated;
grant select, insert on public.cipher_message_receipts to authenticated;
grant select, insert on public.cipher_attachments to authenticated;
grant select, insert, update, delete on public.cipher_push_tokens to authenticated;

insert into storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
values ('cipher-encrypted-media', 'cipher-encrypted-media', false, 104857600, array['application/octet-stream'])
on conflict (id) do nothing;
drop policy if exists cipher_media_read_member on storage.objects;
create policy cipher_media_read_member on storage.objects for select to authenticated using (
  bucket_id = 'cipher-encrypted-media' and (select private.is_cipher_conversation_member((storage.foldername(name))[1]::uuid))
);
drop policy if exists cipher_media_upload_member on storage.objects;
create policy cipher_media_upload_member on storage.objects for insert to authenticated with check (
  bucket_id = 'cipher-encrypted-media' and (select private.is_cipher_conversation_member((storage.foldername(name))[1]::uuid))
);
drop policy if exists cipher_media_delete_uploader on storage.objects;
create policy cipher_media_delete_uploader on storage.objects for delete to authenticated using (
  bucket_id = 'cipher-encrypted-media' and owner_id = (select auth.uid())::text
);

do $$
begin
  if not exists (select 1 from pg_publication_tables where pubname = 'supabase_realtime' and schemaname = 'public' and tablename = 'cipher_messages') then
    alter publication supabase_realtime add table public.cipher_messages;
  end if;
  if not exists (select 1 from pg_publication_tables where pubname = 'supabase_realtime' and schemaname = 'public' and tablename = 'cipher_conversation_members') then
    alter publication supabase_realtime add table public.cipher_conversation_members;
  end if;
end $$;

create or replace function public.cipher_claim_prekey_bundle(p_user_id uuid, p_device_id integer)
returns jsonb language plpgsql security definer set search_path = ''
as $$
declare v_device jsonb; v_prekey jsonb;
begin
  if (select auth.uid()) is null then raise exception 'Authentication required' using errcode = '42501'; end if;
  select jsonb_build_object(
    'user_id', d.user_id, 'device_id', d.device_id, 'registration_id', d.registration_id,
    'identity_key_public', d.identity_key_public, 'signed_prekey_id', d.signed_prekey_id,
    'signed_prekey_public', d.signed_prekey_public, 'signed_prekey_signature', d.signed_prekey_signature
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

create or replace function public.cipher_create_conversation(p_kind text, p_title text default null, p_member_ids uuid[] default '{}')
returns uuid language plpgsql security definer set search_path = ''
as $$
declare v_user uuid := (select auth.uid()); v_conversation_id uuid; v_member uuid;
begin
  if v_user is null then raise exception 'Authentication required' using errcode = '42501'; end if;
  if p_kind not in ('direct','group') then raise exception 'Invalid conversation kind'; end if;
  if p_kind = 'direct' and coalesce(array_length(p_member_ids, 1), 0) <> 1 then raise exception 'A direct conversation must have exactly one other participant'; end if;
  if p_kind = 'group' and coalesce(array_length(p_member_ids, 1), 0) < 1 then raise exception 'A group conversation must have at least one other participant'; end if;
  insert into public.cipher_conversations(kind, created_by, title)
  values (p_kind, v_user, nullif(trim(p_title), '')) returning id into v_conversation_id;
  insert into public.cipher_conversation_members(conversation_id, user_id, role) values (v_conversation_id, v_user, 'owner');
  foreach v_member in array p_member_ids loop
    if v_member <> v_user then
      insert into public.cipher_conversation_members(conversation_id, user_id, role)
      values (v_conversation_id, v_member, 'member') on conflict do nothing;
    end if;
  end loop;
  return v_conversation_id;
end;
$$;
revoke all on function public.cipher_create_conversation(text, text, uuid[]) from public, anon;
grant execute on function public.cipher_create_conversation(text, text, uuid[]) to authenticated;

create or replace function public.cipher_add_conversation_member(p_conversation_id uuid, p_user_id uuid, p_role text default 'member')
returns void language plpgsql security definer set search_path = ''
as $$
begin
  if (select auth.uid()) is null then raise exception 'Authentication required' using errcode = '42501'; end if;
  if p_role not in ('admin','member') then raise exception 'Invalid member role'; end if;
  if not exists (
    select 1 from public.cipher_conversation_members m
    where m.conversation_id = p_conversation_id and m.user_id = (select auth.uid()) and m.role in ('owner','admin')
  ) then raise exception 'Only conversation owners or admins can add members' using errcode = '42501'; end if;
  insert into public.cipher_conversation_members(conversation_id, user_id, role)
  values (p_conversation_id, p_user_id, p_role) on conflict (conversation_id, user_id) do nothing;
end;
$$;
revoke all on function public.cipher_add_conversation_member(uuid, uuid, text) from public, anon;
grant execute on function public.cipher_add_conversation_member(uuid, uuid, text) to authenticated;
