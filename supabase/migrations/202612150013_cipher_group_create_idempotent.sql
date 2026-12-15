-- Cipher 8.37.18: idempotent group creation + description/timer at creation.
-- A create RPC that lands while its response (or the avatar upload after
-- it) fails must return the same group on retry, not duplicate groups.

alter table public.cipher_conversations
  add column if not exists client_create_id uuid;

create unique index if not exists cipher_conversations_client_create_idx
  on public.cipher_conversations (created_by, client_create_id)
  where client_create_id is not null;

drop function if exists public.cipher_create_conversation(text, text, uuid[]);

create or replace function public.cipher_create_conversation(
  p_kind text,
  p_title text default null,
  p_member_ids uuid[] default '{}'::uuid[],
  p_client_create_id uuid default null,
  p_description text default null,
  p_disappearing_timer integer default 0
)
returns uuid
language plpgsql
security definer
set search_path to ''
as $function$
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

  -- Idempotent retry of the same create attempt.
  if p_client_create_id is not null then
    select id into v_conversation_id
      from public.cipher_conversations
     where created_by = v_user and client_create_id = p_client_create_id;
    if found then
      return v_conversation_id;
    end if;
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

  insert into public.cipher_conversations
    (kind, created_by, title, description, disappearing_timer, client_create_id)
  values (
    p_kind, v_user, nullif(trim(p_title), ''),
    nullif(trim(coalesce(p_description, '')), ''),
    greatest(coalesce(p_disappearing_timer, 0), 0),
    p_client_create_id
  )
  on conflict (created_by, client_create_id) where client_create_id is not null
  do nothing
  returning id into v_conversation_id;

  if v_conversation_id is null then
    select id into v_conversation_id
      from public.cipher_conversations
     where created_by = v_user and client_create_id = p_client_create_id;
    return v_conversation_id;
  end if;

  insert into public.cipher_conversation_members (conversation_id, user_id, role)
  values (v_conversation_id, v_user, 'owner')
  on conflict do nothing;

  foreach v_member in array v_members loop
    insert into public.cipher_conversation_members (conversation_id, user_id, role)
    values (v_conversation_id, v_member, 'member')
    on conflict do nothing;
  end loop;

  return v_conversation_id;
end;
$function$;

revoke all on function public.cipher_create_conversation(text, text, uuid[], uuid, text, integer) from public;
grant execute on function public.cipher_create_conversation(text, text, uuid[], uuid, text, integer) to authenticated;
