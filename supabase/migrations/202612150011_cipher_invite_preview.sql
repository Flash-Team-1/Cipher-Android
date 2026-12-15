-- Optional anonymous invite/username preview for the future deep-link
-- landing page. Hash-only group lookup, enabled links only, minimal fields,
-- never a member list. Username preview is exact-match only and returns
-- public profile fields only (no user id, email, about, or contact data).
create or replace function public.cipher_group_invite_preview(
  p_master_hash text, p_password_hash text)
returns jsonb language plpgsql security definer set search_path to 'public','private'
as $function$
declare v record;
begin
  if p_master_hash is null or p_password_hash is null
     or length(p_master_hash) <> 64 or length(p_password_hash) <> 64 then
    return null;
  end if;
  select c.title, c.description, c.avatar_path, c.invite_approval,
         c.announcement_only,
         (select count(*) from public.cipher_conversation_members m
           where m.conversation_id = c.id) as member_count
    into v
    from public.cipher_conversations c
   where c.kind = 'group' and c.invite_enabled and not c.terminated
     and c.invite_master_hash = p_master_hash
     and c.invite_password_hash = p_password_hash;
  if not found then return null; end if;
  return jsonb_build_object(
    'title', coalesce(v.title, 'Cipher'),
    'description', coalesce(v.description, ''),
    'avatar_path', v.avatar_path,
    'member_count', v.member_count,
    'approval', v.invite_approval,
    'announcement_only', v.announcement_only);
end $function$;

create or replace function public.cipher_username_preview(p_username text)
returns jsonb language plpgsql security definer set search_path to 'public','private'
as $function$
declare v record; v_name text; v_disc text;
begin
  v_name := lower(split_part(coalesce(p_username,''), '.', 1));
  v_disc := split_part(coalesce(p_username,''), '.', 2);
  if v_name = '' or v_disc = '' then return null; end if;
  select display_name, avatar_path, is_verified, is_official_label, is_official
    into v
    from public.cipher_profiles
   where lower(username) = v_name and discriminator::text = v_disc
     and not is_banned;
  if not found then return null; end if;
  return jsonb_build_object(
    'display_name', v.display_name,
    'avatar_path', v.avatar_path,
    'is_verified', v.is_verified,
    'is_official_label', v.is_official_label,
    'is_official', v.is_official);
end $function$;

revoke all on function public.cipher_group_invite_preview(text,text) from public;
revoke all on function public.cipher_username_preview(text) from public;
grant execute on function public.cipher_group_invite_preview(text,text) to anon, authenticated;
grant execute on function public.cipher_username_preview(text) to anon, authenticated;
