-- Per-user official-contact toggle + username search for any Cipher user.
-- Default preserves one-way official chat until the official account
-- enables contact for that user. Enforced in RLS, not just the app.

alter table public.cipher_profiles
  add column if not exists can_contact_official boolean not null default false;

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
      or exists (
        select 1 from public.cipher_profiles p
        where p.user_id = (select auth.uid())
          and p.can_contact_official
      )
    )
  );

create or replace function public.cipher_admin_set_can_contact_official(
  p_user_id uuid,
  p_allowed boolean
)
returns void
language plpgsql
security definer
set search_path to ''
as $$
begin
  if not (select private.is_cipher_official()) then
    raise exception 'Only the official Cipher account can change contact permission'
      using errcode = '42501';
  end if;
  update public.cipher_profiles
  set can_contact_official = p_allowed
  where user_id = p_user_id;
  if not found then raise exception 'Profile not found'; end if;
end;
$$;

-- Username search for any signed-in Cipher user: exact or prefix,
-- case-insensitive, optional leading @ handled by the app and here.
create or replace function public.cipher_search_profiles(p_query text)
returns table (
  user_id uuid,
  username text,
  display_name text,
  about text,
  avatar_path text,
  is_official boolean,
  is_verified boolean,
  is_banned boolean,
  can_contact_official boolean
)
language sql
stable
security definer
set search_path to ''
as $$
  select p.user_id, p.username, p.display_name, p.about, p.avatar_path,
         p.is_official, p.is_verified, p.is_banned, p.can_contact_official
  from public.cipher_profiles p
  where (select auth.uid()) is not null
    and p.username is not null
    and not p.is_banned
    and lower(p.username) like lower(replace(trim(p_query), '@', '')) || '%'
  order by (lower(p.username) = lower(replace(trim(p_query), '@', ''))) desc,
           p.is_official desc, p.username
  limit 20;
$$;

revoke all on function public.cipher_search_profiles(text) from public, anon;
grant execute on function public.cipher_search_profiles(text) to authenticated;
revoke all on function public.cipher_admin_set_can_contact_official(uuid, boolean) from public, anon;
grant execute on function public.cipher_admin_set_can_contact_official(uuid, boolean) to authenticated;
