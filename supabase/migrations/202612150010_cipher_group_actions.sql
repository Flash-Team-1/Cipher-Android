-- Original group/member actions on the Cipher server: admin promote/demote,
-- add/remove/ban members, leave, terminate, disappearing timer, invite
-- link + join requests, typing indicators, delete-for-everyone kind.
alter table public.cipher_conversations
  add column if not exists terminated boolean not null default false,
  add column if not exists disappearing_timer integer not null default 0,
  add column if not exists invite_enabled boolean not null default false,
  add column if not exists invite_approval boolean not null default false,
  add column if not exists invite_master_hash text,
  add column if not exists invite_password_hash text;

create table if not exists public.cipher_group_bans (
  conversation_id uuid not null references public.cipher_conversations(id) on delete cascade,
  user_id uuid not null references public.cipher_profiles(user_id) on delete cascade,
  banned_by uuid references public.cipher_profiles(user_id),
  created_at timestamptz not null default now(),
  primary key (conversation_id, user_id)
);
alter table public.cipher_group_bans enable row level security;
drop policy if exists cipher_group_bans_read_member on public.cipher_group_bans;
create policy cipher_group_bans_read_member on public.cipher_group_bans
  for select to authenticated
  using ((select private.is_cipher_conversation_member(conversation_id)));

create table if not exists public.cipher_group_join_requests (
  conversation_id uuid not null references public.cipher_conversations(id) on delete cascade,
  user_id uuid not null references public.cipher_profiles(user_id) on delete cascade,
  created_at timestamptz not null default now(),
  primary key (conversation_id, user_id)
);
alter table public.cipher_group_join_requests enable row level security;
drop policy if exists cipher_join_requests_read on public.cipher_group_join_requests;
create policy cipher_join_requests_read on public.cipher_group_join_requests
  for select to authenticated
  using (
    user_id = (select auth.uid())
    or (select private.is_cipher_conversation_member(conversation_id))
  );

create table if not exists public.cipher_typing (
  conversation_id uuid not null references public.cipher_conversations(id) on delete cascade,
  user_id uuid not null references public.cipher_profiles(user_id) on delete cascade,
  typing boolean not null default false,
  updated_at timestamptz not null default now(),
  primary key (conversation_id, user_id)
);
alter table public.cipher_typing enable row level security;
drop policy if exists cipher_typing_read_member on public.cipher_typing;
create policy cipher_typing_read_member on public.cipher_typing
  for select to authenticated
  using ((select private.is_cipher_conversation_member(conversation_id)));
drop policy if exists cipher_typing_write_own on public.cipher_typing;
create policy cipher_typing_write_own on public.cipher_typing
  for all to authenticated
  using (user_id = (select auth.uid()))
  with check (
    user_id = (select auth.uid())
    and (select private.is_cipher_conversation_member(conversation_id))
  );

do $$
declare t text;
begin
  foreach t in array array['cipher_group_bans','cipher_group_join_requests','cipher_typing'] loop
    if not exists (select 1 from pg_publication_tables
      where pubname='supabase_realtime' and schemaname='public' and tablename=t) then
      execute format('alter publication supabase_realtime add table public.%I', t);
    end if;
    execute format('alter table public.%I replica identity full', t);
  end loop;
end $$;

create or replace function private.cipher_is_group_admin(p_conversation_id uuid, p_user_id uuid)
returns boolean language sql stable security definer set search_path to 'public','private'
as $$ select exists (
  select 1 from public.cipher_conversation_members m
  where m.conversation_id = p_conversation_id and m.user_id = p_user_id
    and m.role in ('owner','admin')
) $$;

create or replace function public.cipher_add_conversation_member(
  p_conversation_id uuid, p_user_id uuid, p_role text default 'member')
returns void language plpgsql security definer set search_path to 'public','private'
as $function$
declare v_access text; v_terminated boolean;
begin
  if (select auth.uid()) is null then raise exception 'Authentication required' using errcode='42501'; end if;
  if p_role not in ('admin','member') then raise exception 'Invalid member role'; end if;
  select membership_access, terminated into v_access, v_terminated
    from public.cipher_conversations where id = p_conversation_id and kind='group';
  if not found then raise exception 'Group not found'; end if;
  if v_terminated then raise exception 'Group is terminated' using errcode='42501'; end if;
  if not private.cipher_is_group_admin(p_conversation_id, (select auth.uid()))
     and not (v_access = 'member' and private.is_cipher_conversation_member(p_conversation_id)) then
    raise exception 'You cannot add members to this group' using errcode='42501';
  end if;
  if p_role = 'admin' and not private.cipher_is_group_admin(p_conversation_id, (select auth.uid())) then
    raise exception 'Only admins can add admins' using errcode='42501';
  end if;
  if exists (select 1 from public.cipher_group_bans b
             where b.conversation_id=p_conversation_id and b.user_id=p_user_id) then
    raise exception 'User is banned from this group' using errcode='42501';
  end if;
  if exists (select 1 from public.cipher_profiles p where p.user_id=p_user_id and p.is_banned) then
    raise exception 'User is banned from Cipher' using errcode='42501';
  end if;
  insert into public.cipher_conversation_members(conversation_id, user_id, role)
  values (p_conversation_id, p_user_id, p_role)
  on conflict (conversation_id, user_id) do nothing;
  delete from public.cipher_group_join_requests
   where conversation_id=p_conversation_id and user_id=p_user_id;
end $function$;

create or replace function public.cipher_group_set_member_role(
  p_conversation_id uuid, p_user_id uuid, p_admin boolean)
returns void language plpgsql security definer set search_path to 'public','private'
as $function$
declare v_role text; v_creator uuid;
begin
  if not private.cipher_is_group_admin(p_conversation_id, (select auth.uid())) then
    raise exception 'Only group admins can change member roles' using errcode='42501';
  end if;
  select role into v_role from public.cipher_conversation_members
   where conversation_id=p_conversation_id and user_id=p_user_id;
  if not found then raise exception 'User is not a group member'; end if;
  select created_by into v_creator from public.cipher_conversations where id=p_conversation_id;
  if v_role='owner' or p_user_id=v_creator then
    raise exception 'The group creator cannot be demoted' using errcode='42501';
  end if;
  update public.cipher_conversation_members
     set role = case when p_admin then 'admin' else 'member' end
   where conversation_id=p_conversation_id and user_id=p_user_id;
end $function$;

create or replace function public.cipher_group_remove_member(
  p_conversation_id uuid, p_user_id uuid, p_ban boolean default false)
returns void language plpgsql security definer set search_path to 'public','private'
as $function$
declare v_role text; v_creator uuid;
begin
  if not private.cipher_is_group_admin(p_conversation_id, (select auth.uid())) then
    raise exception 'Only group admins can remove members' using errcode='42501';
  end if;
  if p_user_id = (select auth.uid()) then
    raise exception 'Use leave group instead' using errcode='42501';
  end if;
  select role into v_role from public.cipher_conversation_members
   where conversation_id=p_conversation_id and user_id=p_user_id;
  select created_by into v_creator from public.cipher_conversations where id=p_conversation_id;
  if v_role='owner' or p_user_id=v_creator then
    raise exception 'The group creator cannot be removed' using errcode='42501';
  end if;
  delete from public.cipher_conversation_members
   where conversation_id=p_conversation_id and user_id=p_user_id;
  delete from public.cipher_group_join_requests
   where conversation_id=p_conversation_id and user_id=p_user_id;
  if p_ban then
    insert into public.cipher_group_bans(conversation_id,user_id,banned_by)
    values (p_conversation_id,p_user_id,(select auth.uid()))
    on conflict (conversation_id,user_id) do nothing;
  end if;
end $function$;

create or replace function public.cipher_group_ban(
  p_conversation_id uuid, p_user_id uuid, p_ban boolean)
returns void language plpgsql security definer set search_path to 'public','private'
as $function$
begin
  if not private.cipher_is_group_admin(p_conversation_id, (select auth.uid())) then
    raise exception 'Only group admins can ban members' using errcode='42501';
  end if;
  if p_ban then
    perform public.cipher_group_remove_member(p_conversation_id,p_user_id,true);
  else
    delete from public.cipher_group_bans
     where conversation_id=p_conversation_id and user_id=p_user_id;
  end if;
end $function$;

create or replace function public.cipher_group_leave(p_conversation_id uuid)
returns void language plpgsql security definer set search_path to 'public','private'
as $function$
begin
  delete from public.cipher_conversation_members
   where conversation_id=p_conversation_id and user_id=(select auth.uid());
  delete from public.cipher_typing
   where conversation_id=p_conversation_id and user_id=(select auth.uid());
end $function$;

create or replace function public.cipher_group_terminate(p_conversation_id uuid)
returns void language plpgsql security definer set search_path to 'public','private'
as $function$
begin
  if not private.cipher_is_group_admin(p_conversation_id, (select auth.uid())) then
    raise exception 'Only group admins can terminate the group' using errcode='42501';
  end if;
  update public.cipher_conversations set terminated=true, updated_at=now()
   where id=p_conversation_id and kind='group';
end $function$;

create or replace function public.cipher_group_set_timer(
  p_conversation_id uuid, p_seconds integer)
returns void language plpgsql security definer set search_path to 'public','private'
as $function$
declare v_access text;
begin
  select attributes_access into v_access from public.cipher_conversations
   where id=p_conversation_id and kind='group';
  if not found then raise exception 'Group not found'; end if;
  if not private.is_cipher_conversation_member(p_conversation_id)
     or (v_access='administrator'
         and not private.cipher_is_group_admin(p_conversation_id,(select auth.uid()))) then
    raise exception 'You cannot change group settings' using errcode='42501';
  end if;
  update public.cipher_conversations
     set disappearing_timer=greatest(p_seconds,0), updated_at=now()
   where id=p_conversation_id;
end $function$;

create or replace function public.cipher_group_set_invite(
  p_conversation_id uuid, p_enabled boolean, p_approval boolean,
  p_master_hash text, p_password_hash text)
returns void language plpgsql security definer set search_path to 'public','private'
as $function$
begin
  if not private.cipher_is_group_admin(p_conversation_id, (select auth.uid())) then
    raise exception 'Only group admins can change the invite link' using errcode='42501';
  end if;
  update public.cipher_conversations
     set invite_enabled=p_enabled, invite_approval=p_approval,
         invite_master_hash=p_master_hash, invite_password_hash=p_password_hash,
         updated_at=now()
   where id=p_conversation_id and kind='group';
end $function$;

create or replace function public.cipher_group_join_info(
  p_master_hash text, p_password_hash text)
returns jsonb language plpgsql security definer set search_path to 'public','private'
as $function$
declare v record;
begin
  if (select auth.uid()) is null then raise exception 'Authentication required' using errcode='42501'; end if;
  select c.id,c.title,c.description,c.avatar_path,c.invite_approval,c.announcement_only,
         (select count(*) from public.cipher_conversation_members m where m.conversation_id=c.id) as member_count
    into v
    from public.cipher_conversations c
   where c.kind='group' and c.invite_enabled and not c.terminated
     and c.invite_master_hash=p_master_hash and c.invite_password_hash=p_password_hash;
  if not found then raise exception 'Invite link is not active' using errcode='42501'; end if;
  return jsonb_build_object(
    'conversation_id',v.id,'title',coalesce(v.title,'Cipher'),
    'description',coalesce(v.description,''),'avatar_path',v.avatar_path,
    'member_count',v.member_count,'approval',v.invite_approval,
    'announcement_only',v.announcement_only);
end $function$;

create or replace function public.cipher_group_join(
  p_master_hash text, p_password_hash text)
returns jsonb language plpgsql security definer set search_path to 'public','private'
as $function$
declare v_id uuid; v_approval boolean; v_uid uuid := (select auth.uid());
begin
  if v_uid is null then raise exception 'Authentication required' using errcode='42501'; end if;
  select id, invite_approval into v_id, v_approval
    from public.cipher_conversations
   where kind='group' and invite_enabled and not terminated
     and invite_master_hash=p_master_hash and invite_password_hash=p_password_hash;
  if not found then raise exception 'Invite link is not active' using errcode='42501'; end if;
  if exists (select 1 from public.cipher_group_bans b
             where b.conversation_id=v_id and b.user_id=v_uid) then
    raise exception 'You are banned from this group' using errcode='42501';
  end if;
  if exists (select 1 from public.cipher_conversation_members m
             where m.conversation_id=v_id and m.user_id=v_uid) then
    return jsonb_build_object('conversation_id',v_id,'joined',true,'pending',false);
  end if;
  if v_approval then
    insert into public.cipher_group_join_requests(conversation_id,user_id)
    values (v_id,v_uid) on conflict do nothing;
    return jsonb_build_object('conversation_id',v_id,'joined',false,'pending',true);
  end if;
  insert into public.cipher_conversation_members(conversation_id,user_id,role)
  values (v_id,v_uid,'member') on conflict do nothing;
  return jsonb_build_object('conversation_id',v_id,'joined',true,'pending',false);
end $function$;

create or replace function public.cipher_group_approve_join(
  p_conversation_id uuid, p_user_id uuid, p_approve boolean)
returns void language plpgsql security definer set search_path to 'public','private'
as $function$
begin
  if not private.cipher_is_group_admin(p_conversation_id, (select auth.uid())) then
    raise exception 'Only group admins can approve join requests' using errcode='42501';
  end if;
  delete from public.cipher_group_join_requests
   where conversation_id=p_conversation_id and user_id=p_user_id;
  if p_approve then
    if exists (select 1 from public.cipher_group_bans b
               where b.conversation_id=p_conversation_id and b.user_id=p_user_id) then
      raise exception 'User is banned from this group' using errcode='42501';
    end if;
    insert into public.cipher_conversation_members(conversation_id,user_id,role)
    values (p_conversation_id,p_user_id,'member') on conflict do nothing;
  end if;
end $function$;

create or replace function public.cipher_group_cancel_join(p_conversation_id uuid)
returns void language plpgsql security definer set search_path to 'public','private'
as $function$
begin
  delete from public.cipher_group_join_requests
   where conversation_id=p_conversation_id and user_id=(select auth.uid());
end $function$;

-- Announcement/terminated enforcement: reactions, edits, poll votes and
-- delete-for-everyone stay allowed for non-admins in announcement groups.
create or replace function private.cipher_enforce_announcement()
returns trigger language plpgsql security definer
set search_path to 'public','private'
as $function$
declare v_announcement boolean; v_attributes text; v_terminated boolean;
begin
  select c.announcement_only, c.attributes_access, c.terminated
    into v_announcement, v_attributes, v_terminated
  from public.cipher_conversations c
  where c.id = new.conversation_id and c.kind = 'group';
  if not found then return new; end if;
  if v_terminated then
    raise exception 'Group is terminated' using errcode='42501';
  end if;
  if private.cipher_is_group_admin(new.conversation_id, new.sender_id) then
    return new;
  end if;
  if new.kind in ('edit','poll_vote','reaction','delete') then
    return new;
  end if;
  if new.kind in ('pin','unpin') then
    if v_attributes = 'administrator' then
      raise exception 'Only group admins can pin messages in this group' using errcode='42501';
    end if;
    return new;
  end if;
  if v_announcement then
    raise exception 'Only group admins can send messages in this group' using errcode='42501';
  end if;
  return new;
end $function$;
