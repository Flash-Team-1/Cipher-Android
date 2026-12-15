-- @v_4_y.09 is an official no-reply account: blue badge + written
-- official label, and nobody can reply to it in a direct chat.
-- cipher.81 remains the configured official/admin identity (is_official
-- + Admin access); official-label accounts do not gain admin rights.
-- Poll votes still work in official chats (announcement polls), and
-- announcement buttons are links, not replies.

update public.cipher_profiles
set is_verified = true,
    is_official_label = true,
    can_contact_official = false
where username = 'v_4_y' and discriminator = '09';

-- One-way enforcement for every official-label direct chat, not only
-- the configured cipher.81 chat. The official-label account itself can
-- send; anyone else can only vote in polls. The can_contact_official
-- allowance applies only to the configured cipher.81 chat.
drop policy if exists cipher_messages_send_member on public.cipher_messages;
create policy cipher_messages_send_member on public.cipher_messages
  for insert to authenticated
  with check (
    sender_id = (select auth.uid())
    and (select private.is_cipher_conversation_member(cipher_messages.conversation_id))
    and not exists (
      select 1 from public.cipher_profiles p
      where p.user_id = (select auth.uid()) and p.is_banned
    )
    and (
      kind = 'poll_vote'
      or not exists (
        select 1
        from public.cipher_conversations c
        join public.cipher_conversation_members m
          on m.conversation_id = c.id
        join public.cipher_profiles p
          on p.user_id = m.user_id
        where c.id = cipher_messages.conversation_id
          and c.kind = 'direct'
          and p.user_id <> (select auth.uid())
          and (p.is_official or p.is_official_label)
          and not (
            p.user_id = (select official_user_id
                         from public.cipher_official_config where id = true)
            and exists (
              select 1 from public.cipher_profiles me
              where me.user_id = (select auth.uid())
                and me.can_contact_official
            )
          )
      )
    )
  );

-- Story replies to official-label accounts are blocked too.
create or replace function private.cipher_block_official_story_reply()
returns trigger
language plpgsql
security definer
set search_path = 'public', 'private'
as $$
begin
  if new.kind <> 'story_reply' then
    return new;
  end if;
  if exists (
    select 1
    from public.cipher_conversations c
    join public.cipher_conversation_members m
      on m.conversation_id = c.id
    join public.cipher_profiles p
      on p.user_id = m.user_id
    where c.id = new.conversation_id
      and c.kind = 'direct'
      and p.user_id <> new.sender_id
      and (p.is_official or p.is_official_label)
  ) then
    raise exception 'replies to official account stories are disabled'
      using errcode = '42501';
  end if;
  return new;
end;
$$;
