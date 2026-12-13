-- Cipher client support additions (additive only).
-- Apply to the Cipher Supabase project (AG Chat, ref xxudoqsgbmdjguagnlnq),
-- never to CodeFlash's project.

-- Keep updated_at fresh on profiles/devices/conversations.
create or replace function private.cipher_touch_updated_at()
returns trigger language plpgsql set search_path = ''
as $$
begin
  new.updated_at = now();
  return new;
end;
$$;

drop trigger if exists cipher_profiles_touch on public.cipher_profiles;
create trigger cipher_profiles_touch before update on public.cipher_profiles
  for each row execute function private.cipher_touch_updated_at();
drop trigger if exists cipher_devices_touch on public.cipher_devices;
create trigger cipher_devices_touch before update on public.cipher_devices
  for each row execute function private.cipher_touch_updated_at();
drop trigger if exists cipher_conversations_touch on public.cipher_conversations;
create trigger cipher_conversations_touch before update on public.cipher_conversations
  for each row execute function private.cipher_touch_updated_at();

-- Auto-create an empty profile row when a user signs up.
create or replace function private.cipher_handle_new_user()
returns trigger language plpgsql security definer set search_path = ''
as $$
begin
  insert into public.cipher_profiles (user_id) values (new.id)
  on conflict (user_id) do nothing;
  return new;
end;
$$;
drop trigger if exists cipher_on_auth_user_created on auth.users;
create trigger cipher_on_auth_user_created
  after insert on auth.users
  for each row execute function private.cipher_handle_new_user();

-- Receipts: allow updating own receipt (delivered -> read).
drop policy if exists cipher_receipts_update_own on public.cipher_message_receipts;
create policy cipher_receipts_update_own on public.cipher_message_receipts
  for update to authenticated
  using (user_id = (select auth.uid()))
  with check (user_id = (select auth.uid()));
grant update on public.cipher_message_receipts to authenticated;

-- Members may leave a conversation (delete own membership row).
drop policy if exists cipher_members_leave on public.cipher_conversation_members;
create policy cipher_members_leave on public.cipher_conversation_members
  for delete to authenticated
  using (user_id = (select auth.uid()));
grant delete on public.cipher_conversation_members to authenticated;

-- Username lookup index for contact discovery.
create index if not exists cipher_profiles_username_idx
  on public.cipher_profiles (lower(username)) where username is not null;

-- Realtime for receipts as well as messages/members.
do $$
begin
  if not exists (select 1 from pg_publication_tables where pubname = 'supabase_realtime' and schemaname = 'public' and tablename = 'cipher_message_receipts') then
    alter publication supabase_realtime add table public.cipher_message_receipts;
  end if;
end $$;
