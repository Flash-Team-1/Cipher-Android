-- Group avatar (original edit-group-info UI) on the Cipher server.
alter table public.cipher_conversations
  add column if not exists avatar_path text;

drop function if exists public.cipher_set_group_details(uuid, text, text);
create or replace function public.cipher_set_group_details(
  p_conversation_id uuid,
  p_title text,
  p_description text,
  p_avatar_path text default null,
  p_clear_avatar boolean default false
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
        description = p_description,
        avatar_path = case
          when p_clear_avatar then null
          when p_avatar_path is not null then p_avatar_path
          else avatar_path
        end
    where id = p_conversation_id;
end;
$$;
revoke all on function public.cipher_set_group_details(uuid, text, text, text, boolean) from public, anon;
grant execute on function public.cipher_set_group_details(uuid, text, text, text, boolean) to authenticated;
