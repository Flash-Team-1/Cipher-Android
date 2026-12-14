-- Align the official Cipher user with the app: profile/config agree,
-- verification flags are server-controlled, official one-way applies to
-- direct chats only (groups with the official account stay usable), and
-- conversation creation validates members against real Cipher profiles.

-- Official account: the confirmed auth user owns @cipher, verified, admin
-- via cipher_official_config. Idempotent; touches only that account.
update public.cipher_profiles p
set username = 'cipher',
    display_name = coalesce(nullif(trim(p.display_name), ''), 'Cipher'),
    about = coalesce(nullif(trim(p.about), ''), 'Official Cipher Account'),
    is_official = true,
    is_verified = true,
    is_banned = false
from auth.users u
where u.id = p.user_id
  and lower(u.email) = 'n86646165@gmail.com'
  and u.email_confirmed_at is not null;

insert into public.cipher_official_config (id, official_user_id, welcome_text)
select true, u.id,
  'أهلًا بيك في Cipher 👋 دي المحادثة الرسمية، هنبعتلك هنا التحديثات المهمة. المحادثة دي للقراءة بس ومش هتقدر ترد عليها.'
from auth.users u
where lower(u.email) = 'n86646165@gmail.com'
  and u.email_confirmed_at is not null
on conflict (id) do update
  set official_user_id = excluded.official_user_id;

-- Verification/ban flags are server-controlled: only the official account
-- (via admin RPCs) or server-side roles may change them. A user editing
-- their own profile can never self-verify or unban themselves.
create or replace function private.cipher_guard_profile_flags()
returns trigger
language plpgsql
set search_path to ''
as $$
begin
  if (select auth.uid()) is not null
     and not (select private.is_cipher_official())
     and (new.is_verified is distinct from old.is_verified
       or new.is_banned is distinct from old.is_banned
       or new.is_official is distinct from old.is_official) then
    raise exception 'Verification flags are controlled by Cipher' using errcode = '42501';
  end if;
  return new;
end;
$$;

drop trigger if exists cipher_profiles_guard_flags on public.cipher_profiles;
create trigger cipher_profiles_guard_flags
  before update of is_verified, is_banned, is_official on public.cipher_profiles
  for each row execute function private.cipher_guard_profile_flags();

-- Official one-way: only in the direct official chat. Groups that include
-- the official account remain normal group conversations.
drop policy if exists cipher_messages_send_member on public.cipher_messages;
create policy cipher_messages_send_member
  on public.cipher_messages
  for insert
  to authenticated
  with check (
    sender_id = (select auth.uid())
    and (select private.is_cipher_conversation_member(cipher_messages.conversation_id))
    and not exists (
      select 1 from public.cipher_profiles p
      where p.user_id = (select auth.uid()) and p.is_banned
    )
    and (
      sender_id = (select official_user_id from public.cipher_official_config where id = true)
      or not exists (
        select 1
        from public.cipher_conversations c
        join public.cipher_conversation_members m
          on m.conversation_id = c.id
         and m.user_id = (select official_user_id from public.cipher_official_config where id = true)
        where c.id = cipher_messages.conversation_id
          and c.kind = 'direct'
      )
    )
  );

-- Conversation creation validates members against real Cipher profiles so
-- original CreateGroup/NewConversation selections map cleanly to the server.
create or replace function public.cipher_create_conversation(
  p_kind text,
  p_title text default null,
  p_member_ids uuid[] default '{}'::uuid[]
)
returns uuid
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := (select auth.uid());
  v_conversation_id uuid;
  v_members uuid[];
  v_member uuid;
begin
  if v_user is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if p_kind not in ('direct', 'group') then
    raise exception 'Invalid conversation kind';
  end if;

  select coalesce(array_agg(distinct p.user_id), '{}'::uuid[])
    into v_members
  from public.cipher_profiles p
  where p.user_id = any (coalesce(p_member_ids, '{}'::uuid[]))
    and p.user_id <> v_user
    and not p.is_banned;

  if p_kind = 'direct' and coalesce(array_length(v_members, 1), 0) <> 1 then
    raise exception 'A direct conversation must have exactly one other Cipher participant';
  end if;
  if p_kind = 'group' and coalesce(array_length(v_members, 1), 0) < 1 then
    raise exception 'A group conversation must have at least one other Cipher participant';
  end if;

  insert into public.cipher_conversations (kind, created_by, title)
  values (p_kind, v_user, nullif(trim(p_title), ''))
  returning id into v_conversation_id;

  insert into public.cipher_conversation_members (conversation_id, user_id, role)
  values (v_conversation_id, v_user, 'owner');

  foreach v_member in array v_members loop
    insert into public.cipher_conversation_members (conversation_id, user_id, role)
    values (v_conversation_id, v_member, 'member')
    on conflict do nothing;
  end loop;

  return v_conversation_id;
end;
$$;
