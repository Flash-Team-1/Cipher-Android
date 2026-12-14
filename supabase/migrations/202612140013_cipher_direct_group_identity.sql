-- Direct/group creation identity fixes:
-- * Original CreateGroup allows Skip -> solo group; server must accept a
--   group with no other members yet.
-- * Direct conversation validates the peer profile explicitly (exists,
--   not banned, not self) before creating, so a stale local identity
--   fails with a clear error instead of a participant-count error.
-- * Member ids are de-duplicated and self is always excluded.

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
  -- Groups may start solo (original Skip flow) and gain members later.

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

create or replace function public.cipher_direct_conversation(p_peer_id uuid)
returns uuid
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := (select auth.uid());
  v_id uuid;
begin
  if v_user is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if p_peer_id is null or p_peer_id = v_user then
    raise exception 'Cannot start a direct conversation with yourself';
  end if;
  if not exists (
    select 1 from public.cipher_profiles p
    where p.user_id = p_peer_id and not p.is_banned
  ) then
    raise exception 'Cipher user not found';
  end if;
  select c.id into v_id
  from public.cipher_conversations c
  join public.cipher_conversation_members m1
    on m1.conversation_id = c.id and m1.user_id = v_user
  join public.cipher_conversation_members m2
    on m2.conversation_id = c.id and m2.user_id = p_peer_id
  where c.kind = 'direct'
    and (select count(*) from public.cipher_conversation_members m
         where m.conversation_id = c.id) = 2
  order by c.created_at
  limit 1;
  if v_id is not null then
    return v_id;
  end if;
  return public.cipher_create_conversation('direct', null, array[p_peer_id]);
end;
$$;

revoke all on function public.cipher_create_conversation(text, text, uuid[]) from public, anon;
grant execute on function public.cipher_create_conversation(text, text, uuid[]) to authenticated;
revoke all on function public.cipher_direct_conversation(uuid) from public, anon;
grant execute on function public.cipher_direct_conversation(uuid) to authenticated;
