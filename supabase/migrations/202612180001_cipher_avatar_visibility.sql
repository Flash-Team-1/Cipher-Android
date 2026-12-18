-- Cipher profile photo privacy: everyone / contacts / nobody.
-- Default 'everyone' preserves current behavior for all existing users.
alter table public.cipher_profiles
  add column if not exists avatar_visibility text not null default 'everyone'
  check (avatar_visibility in ('everyone','contacts','nobody'));

create or replace function private.cipher_can_view_avatar(p_user_id uuid)
returns boolean
language sql
stable
security definer
set search_path to ''
as $$
  select (select auth.uid()) is not null and exists (
    select 1 from public.cipher_profiles p
    where p.user_id = p_user_id
      and (
        p.user_id = (select auth.uid())
        or p.is_official or p.is_official_label
        or (select private.is_cipher_admin())
        or p.avatar_visibility = 'everyone'
        or (p.avatar_visibility = 'contacts' and exists (
              select 1 from public.cipher_contacts c
              where (c.owner_id = p_user_id and c.contact_id = (select auth.uid()))
                 or (c.owner_id = (select auth.uid()) and c.contact_id = p_user_id)))
      )
  );
$$;
revoke all on function private.cipher_can_view_avatar(uuid) from public;
grant execute on function private.cipher_can_view_avatar(uuid) to authenticated;

-- Masked profile read path used by the app. Owner-rights view, so the
-- existing profile-visibility rule is repeated in WHERE to keep RLS semantics.
create or replace view public.cipher_profiles_visible as
select p.user_id, p.username, p.discriminator, p.display_name, p.about,
       case when private.cipher_can_view_avatar(p.user_id) then p.avatar_path end as avatar_path,
       p.avatar_visibility, p.is_official, p.is_verified, p.verified_expires_at,
       p.is_official_label, p.is_banned, p.can_contact_official, p.is_admin,
       p.supporter_badges_visible, p.created_at, p.updated_at
from public.cipher_profiles p
where private.cipher_can_view_profile(p.user_id);
revoke all on public.cipher_profiles_visible from public, anon;
grant select on public.cipher_profiles_visible to authenticated;

create or replace function public.cipher_set_avatar_visibility(p_value text)
returns text
language plpgsql
security definer
set search_path to ''
as $$
begin
  if (select auth.uid()) is null then
    raise exception 'not signed in' using errcode = '42501';
  end if;
  if p_value not in ('everyone','contacts','nobody') then
    raise exception 'invalid avatar visibility' using errcode = '22023';
  end if;
  update public.cipher_profiles
     set avatar_visibility = p_value, updated_at = now()
   where user_id = (select auth.uid());
  return p_value;
end;
$$;
revoke all on function public.cipher_set_avatar_visibility(text) from public, anon;
grant execute on function public.cipher_set_avatar_visibility(text) to authenticated;

-- Exact-username search must respect the same masking.
create or replace function public.cipher_search_profiles(p_query text)
returns table(user_id uuid, username text, discriminator text, display_name text, about text, avatar_path text, is_official boolean, is_verified boolean, is_official_label boolean, is_banned boolean, can_contact_official boolean)
language sql
stable
security definer
set search_path to ''
as $$
  select p.user_id, p.username, p.discriminator, p.display_name, p.about,
         case when private.cipher_can_view_avatar(p.user_id) then p.avatar_path end,
         p.is_official, p.is_verified, p.is_official_label,
         p.is_banned, p.can_contact_official
  from public.cipher_profiles p
  where (select auth.uid()) is not null
    and p.username is not null and not p.is_banned
    and not exists (select 1 from public.cipher_profiles me
                    where me.user_id = (select auth.uid()) and me.is_banned)
    and not exists (select 1 from public.cipher_blocks b
                    where b.blocker_id = p.user_id
                      and b.blocked_id = (select auth.uid()))
    and (
      lower(p.username || '.' || coalesce(p.discriminator, ''))
        = lower(replace(trim(p_query), '@', ''))
      or (position('.' in trim(p_query)) = 0
          and lower(p.username) = lower(replace(trim(p_query), '@', '')))
    )
  order by (lower(p.username || '.' || coalesce(p.discriminator, ''))
            = lower(replace(trim(p_query), '@', ''))) desc,
           p.is_official desc, p.username
  limit 20;
$$;
