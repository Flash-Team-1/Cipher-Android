-- Separate official-account label verification from blue-badge verification.
-- is_verified = blue badge. is_official_label = "This is the official and only
-- chat from Cipher" row in the original profile UI. Neither grants admin;
-- is_official remains the sole moderation flag.
alter table public.cipher_profiles
  add column if not exists is_official_label boolean not null default false;

update public.cipher_profiles set is_official_label = true where is_official;

create or replace function private.cipher_guard_profile_flags()
returns trigger language plpgsql set search_path to '' as $$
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
end; $$;

drop trigger if exists cipher_profiles_guard_flags on public.cipher_profiles;
create trigger cipher_profiles_guard_flags
  before update of is_verified, is_banned, is_official, is_official_label
  on public.cipher_profiles for each row
  execute function private.cipher_guard_profile_flags();

create or replace function public.cipher_admin_set_official_label(p_user_id uuid, p_label boolean)
returns void language plpgsql security definer set search_path to '' as $$
begin
  if not (select private.is_cipher_official()) then
    raise exception 'Only the official Cipher account can set the official label' using errcode = '42501';
  end if;
  update public.cipher_profiles set is_official_label = p_label where user_id = p_user_id;
  if not found then raise exception 'Profile not found'; end if;
end; $$;

revoke all on function public.cipher_admin_set_official_label(uuid, boolean) from public, anon;
grant execute on function public.cipher_admin_set_official_label(uuid, boolean) to authenticated;
