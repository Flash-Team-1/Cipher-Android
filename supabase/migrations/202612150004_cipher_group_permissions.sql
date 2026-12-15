-- Group permissions (original Permissions UI) on the Cipher server:
-- add members / edit group info / send messages (announcement) / member labels.
alter table public.cipher_conversations
  add column if not exists membership_access text not null default 'member'
    check (membership_access in ('member', 'administrator', 'unsatisfiable')),
  add column if not exists attributes_access text not null default 'member'
    check (attributes_access in ('member', 'administrator', 'unsatisfiable')),
  add column if not exists announcement_only boolean not null default false,
  add column if not exists description text;

create or replace function private.cipher_is_group_admin(p_conversation_id uuid, p_user_id uuid)
returns boolean
language sql
stable
security definer
set search_path = public, private
as $$
  select exists (
    select 1 from public.cipher_conversation_members
    where conversation_id = p_conversation_id
      and user_id = p_user_id
      and role in ('owner', 'admin')
  ) or exists (
    select 1 from public.cipher_conversations
    where id = p_conversation_id and created_by = p_user_id
  );
$$;

-- One admin-only RPC for every permission row in the original UI.
create or replace function public.cipher_set_group_permission(
  p_conversation_id uuid,
  p_kind text,
  p_access text
)
returns void
language plpgsql
security definer
set search_path = public, private
as $$
begin
  if not private.cipher_is_group_admin(p_conversation_id, (select auth.uid())) then
    raise exception 'Only group admins can change group permissions' using errcode = '42501';
  end if;
  if p_kind = 'announcement' then
    update public.cipher_conversations
      set announcement_only = (p_access = 'true')
      where id = p_conversation_id;
    return;
  end if;
  if p_access not in ('member', 'administrator', 'unsatisfiable') then
    raise exception 'Invalid access';
  end if;
  if p_kind = 'membership' then
    update public.cipher_conversations set membership_access = p_access where id = p_conversation_id;
  elsif p_kind = 'attributes' then
    update public.cipher_conversations set attributes_access = p_access where id = p_conversation_id;
  elsif p_kind = 'member_label' then
    update public.cipher_conversations set member_label_access = p_access where id = p_conversation_id;
  else
    raise exception 'Invalid permission kind';
  end if;
end;
$$;
revoke all on function public.cipher_set_group_permission(uuid, text, text) from public, anon;
grant execute on function public.cipher_set_group_permission(uuid, text, text) to authenticated;

-- Edit group info (title/description) respecting attributes_access.
create or replace function public.cipher_set_group_details(
  p_conversation_id uuid,
  p_title text,
  p_description text
)
returns void
language plpgsql
security definer
set search_path = public, private
as $$
declare
  v_access text;
begin
  select attributes_access into v_access
    from public.cipher_conversations where id = p_conversation_id;
  if v_access is null then
    raise exception 'Conversation not found';
  end if;
  if not private.is_cipher_conversation_member(p_conversation_id) then
    raise exception 'Not a group member' using errcode = '42501';
  end if;
  if v_access = 'unsatisfiable'
     or (v_access = 'administrator'
         and not private.cipher_is_group_admin(p_conversation_id, (select auth.uid()))) then
    raise exception 'Only group admins can edit group info' using errcode = '42501';
  end if;
  update public.cipher_conversations
    set title = coalesce(nullif(p_title, ''), title),
        description = p_description
    where id = p_conversation_id;
end;
$$;
revoke all on function public.cipher_set_group_details(uuid, text, text) from public, anon;
grant execute on function public.cipher_set_group_details(uuid, text, text) to authenticated;

-- Add-members permission: creator (initial members), admins, or any member
-- when membership_access = 'member'.
drop policy if exists cipher_members_add_by_creator on public.cipher_conversation_members;
create policy cipher_members_add_by_permission
  on public.cipher_conversation_members
  for insert to authenticated
  with check (
    exists (
      select 1 from public.cipher_conversations c
      where c.id = cipher_conversation_members.conversation_id
        and (
          c.created_by = (select auth.uid())
          or private.cipher_is_group_admin(c.id, (select auth.uid()))
          or (c.membership_access = 'member'
              and private.is_cipher_conversation_member(c.id))
        )
    )
  );

-- Send-messages permission: announcement groups accept admin messages only.
create or replace function private.cipher_enforce_announcement()
returns trigger
language plpgsql
security definer
set search_path = public, private
as $$
begin
  if exists (
    select 1 from public.cipher_conversations c
    where c.id = new.conversation_id
      and c.kind = 'group'
      and c.announcement_only
  ) and not private.cipher_is_group_admin(new.conversation_id, new.sender_id) then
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

-- Member-label permission enforced on label writes.
create or replace function private.cipher_enforce_member_label_access()
returns trigger
language plpgsql
security definer
set search_path = public, private
as $$
declare
  v_access text;
begin
  if new.label_text is not distinct from old.label_text
     and new.label_emoji is not distinct from old.label_emoji then
    return new;
  end if;
  select member_label_access into v_access
    from public.cipher_conversations where id = new.conversation_id;
  if v_access = 'unsatisfiable'
     or (v_access = 'administrator'
         and not private.cipher_is_group_admin(new.conversation_id, new.user_id)) then
    raise exception 'Member labels are restricted in this group' using errcode = '42501';
  end if;
  return new;
end;
$$;
drop trigger if exists cipher_enforce_member_label_access on public.cipher_conversation_members;
create trigger cipher_enforce_member_label_access
  before update on public.cipher_conversation_members
  for each row execute function private.cipher_enforce_member_label_access();
