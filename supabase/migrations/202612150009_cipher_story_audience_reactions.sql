-- Group stories are visible only to that group's members; My Story
-- (conversation_id null) stays visible to signed-in Cipher users.
-- Reactions are allowed in announcement groups like edits/poll votes.
alter table public.cipher_stories
  add column if not exists conversation_id uuid
  references public.cipher_conversations(id) on delete cascade;

create index if not exists cipher_stories_conversation_idx
  on public.cipher_stories(conversation_id);

drop policy if exists cipher_stories_read on public.cipher_stories;
create policy cipher_stories_read
  on public.cipher_stories
  for select
  to authenticated
  using (
    expires_at > now()
    and (
      conversation_id is null
      or author_id = (select auth.uid())
      or (select private.is_cipher_conversation_member(conversation_id))
    )
  );

drop policy if exists cipher_stories_insert on public.cipher_stories;
create policy cipher_stories_insert
  on public.cipher_stories
  for insert
  to authenticated
  with check (
    author_id = (select auth.uid())
    and (
      conversation_id is null
      or (select private.is_cipher_conversation_member(conversation_id))
    )
  );

drop policy if exists cipher_story_views_insert on public.cipher_story_views;
create policy cipher_story_views_insert
  on public.cipher_story_views
  for insert
  to authenticated
  with check (
    viewer_id = (select auth.uid())
    and exists (
      select 1 from public.cipher_stories s
      where s.id = cipher_story_views.story_id
        and s.expires_at > now()
        and (
          s.conversation_id is null
          or s.author_id = (select auth.uid())
          or (select private.is_cipher_conversation_member(s.conversation_id))
        )
    )
  );

create or replace function private.cipher_enforce_announcement()
returns trigger
language plpgsql
security definer
set search_path to 'public', 'private'
as $function$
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
  if new.kind in ('edit', 'poll_vote', 'reaction') then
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
$function$;
