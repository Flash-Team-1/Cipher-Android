-- Group member labels (original UI) on the Cipher server.
alter table public.cipher_conversation_members
  add column if not exists label_text text,
  add column if not exists label_emoji text;

drop policy if exists cipher_members_update_own_label on public.cipher_conversation_members;
create policy cipher_members_update_own_label
  on public.cipher_conversation_members
  for update to authenticated
  using (user_id = (select auth.uid()))
  with check (user_id = (select auth.uid()));

-- Column-level grant: members can change only their own label, never role.
grant update (label_text, label_emoji) on public.cipher_conversation_members to authenticated;

alter table public.cipher_conversations
  add column if not exists member_label_access text not null default 'member'
  check (member_label_access in ('member', 'administrator', 'unsatisfiable'));

create or replace function public.cipher_set_member_label_access(
  p_conversation_id uuid,
  p_access text
)
returns void
language plpgsql
security definer
set search_path to ''
as $$
begin
  if p_access not in ('member', 'administrator', 'unsatisfiable') then
    raise exception 'Invalid access';
  end if;
  if not exists (
    select 1 from public.cipher_conversation_members
    where conversation_id = p_conversation_id
      and user_id = (select auth.uid())
      and role in ('owner', 'admin')
  ) then
    raise exception 'Only group admins can change member label access' using errcode = '42501';
  end if;
  update public.cipher_conversations
    set member_label_access = p_access
    where id = p_conversation_id;
end;
$$;

revoke all on function public.cipher_set_member_label_access(uuid, text) from public, anon;
grant execute on function public.cipher_set_member_label_access(uuid, text) to authenticated;
