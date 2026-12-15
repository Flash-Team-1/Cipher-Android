-- Pin/unpin + edit delivery permissions.
--
-- Pin/unpin now travel as E2E Cipher server messages (kind pin/unpin) so the
-- other member sees them in the original pinned banner/sheet, and edits as
-- kind edit. The announcement trigger blocked every kind from non-admins,
-- which also blocked a member editing their own message or voting, and made
-- pinning follow the wrong permission. Original rules:
--   * announcement groups: only admins send new messages; edits of your own
--     message and poll votes are not new messages.
--   * pin/unpin: allowed for members unless group attributes access is
--     administrator-only (then admins only), matching the original app.

create or replace function private.cipher_enforce_announcement()
returns trigger
language plpgsql
security definer
set search_path = public, private
as $$
declare
  v_announcement boolean;
  v_attributes text;
begin
  select c.announcement_only, c.attributes_access
    into v_announcement, v_attributes
  from public.cipher_conversations c
  where c.id = new.conversation_id and c.kind = 'group';
  if not found then
    return new;
  end if;
  if private.cipher_is_group_admin(new.conversation_id, new.sender_id) then
    return new;
  end if;
  if new.kind in ('edit', 'poll_vote') then
    return new;
  end if;
  if new.kind in ('pin', 'unpin') then
    if v_attributes = 'administrator' then
      raise exception 'Only group admins can pin messages in this group'
        using errcode = '42501';
    end if;
    return new;
  end if;
  if v_announcement then
    raise exception 'Only group admins can send messages in this group'
      using errcode = '42501';
  end if;
  return new;
end;
$$;
drop trigger if exists cipher_enforce_announcement on public.cipher_messages;
create trigger cipher_enforce_announcement
  before insert on public.cipher_messages
  for each row execute function private.cipher_enforce_announcement();
