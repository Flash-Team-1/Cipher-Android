-- Cipher official account (additive only). Apply to Cipher Supabase
-- eeupzggcyoivbgnzpfwm only, never CodeFlash.
-- One-way like Signal's official account: welcomes new users, recipients
-- cannot reply (enforced by RLS), owner posts announcements to everyone.

alter table public.cipher_profiles
  add column if not exists is_official boolean not null default false;

create table if not exists public.cipher_official_config (
  id boolean primary key default true check (id),
  official_user_id uuid references auth.users(id) on delete set null,
  welcome_text text not null default 'أهلًا بيك في Cipher 👋 دي المحادثة الرسمية، هنبعتلك هنا التحديثات المهمة. المحادثة دي للقراءة بس ومش هتقدر ترد عليها.',
  updated_at timestamptz not null default now()
);
insert into public.cipher_official_config (id) values (true) on conflict (id) do nothing;
alter table public.cipher_official_config enable row level security;
drop policy if exists cipher_official_config_read on public.cipher_official_config;
create policy cipher_official_config_read on public.cipher_official_config
  for select to authenticated using (true);
grant select on public.cipher_official_config to authenticated;
-- No insert/update/delete policies: only service role / dashboard can change it.

-- Reserved usernames: only the official account may hold them.
create or replace function private.cipher_guard_reserved_username()
returns trigger language plpgsql set search_path = ''
as $$
begin
  if new.username is not null
     and lower(new.username) in ('cipher','official','admin','support','cipherofficial')
     and not new.is_official then
    raise exception 'Username is reserved for the official Cipher account' using errcode = '42501';
  end if;
  return new;
end;
$$;
drop trigger if exists cipher_profiles_reserved_username on public.cipher_profiles;
create trigger cipher_profiles_reserved_username
  before insert or update of username, is_official on public.cipher_profiles
  for each row execute function private.cipher_guard_reserved_username();

-- Users cannot set is_official themselves (only service role bypasses RLS,
-- but column-level guard keeps authenticated updates honest).
create or replace function private.cipher_guard_official_flag()
returns trigger language plpgsql set search_path = ''
as $$
begin
  if (select auth.uid()) is not null and new.is_official is distinct from old.is_official then
    raise exception 'Only the Cipher owner can change the official flag' using errcode = '42501';
  end if;
  return new;
end;
$$;
drop trigger if exists cipher_profiles_official_flag on public.cipher_profiles;
create trigger cipher_profiles_official_flag
  before update of is_official on public.cipher_profiles
  for each row execute function private.cipher_guard_official_flag();

-- Owner setup (service role / SQL editor only): mark account official,
-- reserve @cipher, create welcome conversations for existing users.
create or replace function public.cipher_setup_official(p_user_id uuid, p_display_name text default 'Cipher')
returns void language plpgsql security definer set search_path = ''
as $$
declare v_welcome text; v_user record; v_conv uuid;
begin
  insert into public.cipher_profiles (user_id, username, display_name, is_official)
  values (p_user_id, 'cipher', p_display_name, true)
  on conflict (user_id) do update
    set username = 'cipher', display_name = excluded.display_name, is_official = true;
  update public.cipher_official_config
    set official_user_id = p_user_id, updated_at = now() where id = true
    returning welcome_text into v_welcome;
  for v_user in select user_id from public.cipher_profiles where user_id <> p_user_id loop
    v_conv := null;
    select c.id into v_conv from public.cipher_conversations c
    join public.cipher_conversation_members m1 on m1.conversation_id = c.id and m1.user_id = p_user_id
    join public.cipher_conversation_members m2 on m2.conversation_id = c.id and m2.user_id = v_user.user_id
    where c.kind = 'direct' limit 1;
    if v_conv is null then
      insert into public.cipher_conversations(kind, created_by, title)
      values ('direct', p_user_id, p_display_name) returning id into v_conv;
      insert into public.cipher_conversation_members(conversation_id, user_id, role)
      values (v_conv, p_user_id, 'owner'), (v_conv, v_user.user_id, 'member')
      on conflict do nothing;
      insert into public.cipher_messages(conversation_id, sender_id, sender_device_id, client_message_id, ciphertext, protocol_version, kind)
      values (v_conv, p_user_id, 1, 'welcome-' || v_user.user_id::text,
              encode(convert_to(jsonb_build_object('cipher_welcome', true, 'text', v_welcome)::text, 'utf8'), 'base64'),
              2, 'welcome');
    end if;
  end loop;
end;
$$;
revoke all on function public.cipher_setup_official(uuid, text) from public, anon, authenticated;

-- Welcome conversation for every new user (after profile auto-create).
create or replace function private.cipher_welcome_new_user()
returns trigger language plpgsql security definer set search_path = ''
as $$
declare v_official uuid; v_welcome text; v_conv uuid;
begin
  select official_user_id, welcome_text into v_official, v_welcome
  from public.cipher_official_config where id = true;
  if v_official is null or v_official = new.id then return new; end if;
  insert into public.cipher_conversations(kind, created_by, title)
  values ('direct', v_official, 'Cipher') returning id into v_conv;
  insert into public.cipher_conversation_members(conversation_id, user_id, role)
  values (v_conv, v_official, 'owner'), (v_conv, new.id, 'member')
  on conflict do nothing;
  insert into public.cipher_messages(conversation_id, sender_id, sender_device_id, client_message_id, ciphertext, protocol_version, kind)
  values (v_conv, v_official, 1, 'welcome-' || new.id::text,
          encode(convert_to(jsonb_build_object('cipher_welcome', true, 'text', v_welcome)::text, 'utf8'), 'base64'),
          2, 'welcome');
  return new;
end;
$$;
drop trigger if exists cipher_welcome_on_auth_user_created on auth.users;
create trigger cipher_welcome_on_auth_user_created
  after insert on auth.users
  for each row execute function private.cipher_welcome_new_user();

-- One-way enforcement: in a conversation containing the official account,
-- only the official account may send.
drop policy if exists cipher_messages_send_member on public.cipher_messages;
create policy cipher_messages_send_member on public.cipher_messages
  for insert to authenticated with check (
    sender_id = (select auth.uid())
    and (select private.is_cipher_conversation_member(conversation_id))
    and (
      sender_id = (select official_user_id from public.cipher_official_config where id = true)
      or not exists (
        select 1 from public.cipher_conversation_members m
        where m.conversation_id = cipher_messages.conversation_id
          and m.user_id = (select official_user_id from public.cipher_official_config where id = true)
      )
    )
  );

-- Owner announcements: official account posts to every user's official chat.
create or replace function public.cipher_official_announce(p_text text)
returns integer language plpgsql security definer set search_path = ''
as $$
declare v_official uuid; v_count integer := 0; v_conv record;
begin
  select official_user_id into v_official from public.cipher_official_config where id = true;
  if v_official is null or (select auth.uid()) <> v_official then
    raise exception 'Only the official Cipher account can announce' using errcode = '42501';
  end if;
  if p_text is null or length(trim(p_text)) = 0 then raise exception 'Empty announcement'; end if;
  for v_conv in
    select c.id from public.cipher_conversations c
    join public.cipher_conversation_members m on m.conversation_id = c.id and m.user_id = v_official
    where c.kind = 'direct'
  loop
    insert into public.cipher_messages(conversation_id, sender_id, sender_device_id, client_message_id, ciphertext, protocol_version, kind)
    values (v_conv.id, v_official, 1, 'announce-' || gen_random_uuid()::text,
            encode(convert_to(jsonb_build_object('cipher_welcome', true, 'text', p_text)::text, 'utf8'), 'base64'),
            2, 'welcome');
    v_count := v_count + 1;
  end loop;
  return v_count;
end;
$$;
revoke all on function public.cipher_official_announce(text) from public, anon;
grant execute on function public.cipher_official_announce(text) to authenticated;
