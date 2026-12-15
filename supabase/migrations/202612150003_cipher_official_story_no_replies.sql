-- Official account stories take no replies/reactions.
-- Story replies are tagged kind='story_reply' by the client (ciphertext stays
-- opaque); reject them server-side when the direct peer is the official
-- account and the sender is not the official account itself.
create or replace function private.cipher_block_official_story_reply()
returns trigger
language plpgsql
security definer
set search_path = public, private
as $$
declare
  v_official uuid;
begin
  if new.kind <> 'story_reply' then
    return new;
  end if;
  select official_user_id into v_official
    from public.cipher_official_config where id = true;
  if v_official is null or new.sender_id = v_official then
    return new;
  end if;
  if exists (
    select 1
      from public.cipher_conversations c
      join public.cipher_conversation_members m
        on m.conversation_id = c.id and m.user_id = v_official
     where c.id = new.conversation_id and c.kind = 'direct'
  ) then
    raise exception 'replies to official account stories are disabled'
      using errcode = '42501';
  end if;
  return new;
end;
$$;

drop trigger if exists cipher_block_official_story_reply on public.cipher_messages;
create trigger cipher_block_official_story_reply
  before insert on public.cipher_messages
  for each row execute function private.cipher_block_official_story_reply();
