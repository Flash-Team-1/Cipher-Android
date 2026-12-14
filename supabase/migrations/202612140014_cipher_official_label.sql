-- Separate written official-account label from blue-badge verification
-- and from the official/admin account identity:
--   is_verified       -> blue badge
--   is_official_label -> written "Official account" label
--   is_official       -> official/admin account identity (one-way chat etc.)
-- All three are server-controlled; only the official account (separate
-- admin app) may grant/revoke the label.

alter table public.cipher_profiles
  add column if not exists is_official_label boolean not null default false;

update public.cipher_profiles
set is_official_label = true
where is_official and not is_official_label;

create or replace function private.cipher_guard_profile_flags()
returns trigger
language plpgsql
set search_path to ''
as $$
begin
  if (select auth.uid()) is not null
     and not (select private.is_cipher_official())
     and (new.is_verified is distinct from old.is_verified
       or new.is_banned is distinct from old.is_banned
       or new.is_official is distinct from old.is_official
       or new.is_official_label is distinct from old.is_official_label) then
    raise exception 'Verification flags are controlled by Cipher' using errcode = '42501';
  end if;
  return new;
end;
$$;

drop trigger if exists cipher_profiles_guard_flags on public.cipher_profiles;
create trigger cipher_profiles_guard_flags
  before update of is_verified, is_banned, is_official, is_official_label
  on public.cipher_profiles
  for each row execute function private.cipher_guard_profile_flags();

create or replace function public.cipher_admin_set_official_label(
  p_user_id uuid,
  p_label boolean
)
returns void
language plpgsql
security definer
set search_path to ''
as $$
begin
  if not (select private.is_cipher_official()) then
    raise exception 'Only the official Cipher account can change the official label'
      using errcode = '42501';
  end if;
  update public.cipher_profiles
  set is_official_label = p_label
  where user_id = p_user_id;
  if not found then raise exception 'Profile not found'; end if;
end;
$$;

revoke all on function public.cipher_admin_set_official_label(uuid, boolean) from public, anon;
grant execute on function public.cipher_admin_set_official_label(uuid, boolean) to authenticated;

drop function if exists public.cipher_search_profiles(text);
create function public.cipher_search_profiles(p_query text)
returns table (
  user_id uuid, username text, discriminator text, display_name text,
  about text, avatar_path text, is_official boolean, is_verified boolean,
  is_official_label boolean, is_banned boolean, can_contact_official boolean
)
language sql stable security definer set search_path to ''
as $$
  select p.user_id, p.username, p.discriminator, p.display_name, p.about,
         p.avatar_path, p.is_official, p.is_verified, p.is_official_label,
         p.is_banned, p.can_contact_official
  from public.cipher_profiles p
  where (select auth.uid()) is not null
    and p.username is not null and not p.is_banned
    and (
      lower(p.username) like lower(replace(trim(p_query), '@', '')) || '%'
      or lower(p.username || '.' || coalesce(p.discriminator, ''))
         = lower(replace(trim(p_query), '@', ''))
    )
  order by (lower(p.username || '.' || coalesce(p.discriminator, ''))
            = lower(replace(trim(p_query), '@', ''))) desc,
           p.is_official desc, p.username
  limit 20;
$$;

revoke all on function public.cipher_search_profiles(text) from public, anon;
grant execute on function public.cipher_search_profiles(text) to authenticated;
