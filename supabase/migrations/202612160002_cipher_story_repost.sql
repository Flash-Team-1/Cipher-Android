-- Cipher story Repost: server-enforced, viewer-only, fresh 24h expiry,
-- original-author attribution, no group-story repost (privacy), no
-- duplicates. Media body/media_path are copied by reference to the same
-- encrypted object; the repost row is the reposter's own story, so
-- replies/reactions go to the reposter, never the original author
-- (official originals stay no-reply).
alter table public.cipher_stories
  add column if not exists repost_of uuid references public.cipher_stories(id) on delete set null,
  add column if not exists original_author_id uuid;

create unique index if not exists cipher_stories_one_repost_per_user
  on public.cipher_stories (author_id, repost_of)
  where repost_of is not null;

create or replace function public.cipher_repost_story(p_story_id uuid)
returns uuid
language plpgsql
security definer
set search_path = public, private, pg_temp
as $$
declare
  v_uid uuid := auth.uid();
  v_original public.cipher_stories%rowtype;
  v_existing uuid;
  v_new_id uuid;
begin
  if v_uid is null then
    raise exception 'Not signed in';
  end if;

  select * into v_original from public.cipher_stories where id = p_story_id;
  if not found then
    raise exception 'Story no longer available';
  end if;
  if v_original.expires_at <= now() then
    raise exception 'Story has expired';
  end if;
  -- Group stories stay inside the group: reposting would expose them to
  -- the reposter's audience, so it is not allowed.
  if v_original.conversation_id is not null then
    raise exception 'Group stories cannot be reposted';
  end if;
  if exists (select 1 from public.cipher_profiles p
             where p.user_id = v_uid and p.is_banned) then
    raise exception 'Account is banned';
  end if;

  -- Idempotent: reposting the same story again returns the same repost.
  select id into v_existing from public.cipher_stories
   where author_id = v_uid and repost_of = p_story_id;
  if v_existing is not null then
    return v_existing;
  end if;

  insert into public.cipher_stories
    (author_id, kind, body, media_path, conversation_id,
     repost_of, original_author_id, expires_at)
  values
    (v_uid, v_original.kind, v_original.body, v_original.media_path, null,
     p_story_id,
     coalesce(v_original.original_author_id, v_original.author_id),
     now() + interval '24 hours')
  returning id into v_new_id;
  return v_new_id;
end;
$$;

revoke all on function public.cipher_repost_story(uuid) from public, anon;
grant execute on function public.cipher_repost_story(uuid) to authenticated;
