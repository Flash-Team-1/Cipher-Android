-- Cipher verified accounts (additive). Cipher Supabase only.
-- Distinct from official badge: is_official = Cipher itself, is_verified = admin-granted.
alter table public.cipher_profiles
  add column if not exists is_verified boolean not null default false;

create or replace function public.cipher_admin_set_verified(p_user_id uuid, p_verified boolean)
returns void language plpgsql security definer set search_path = ''
as $$
begin
  if not (select private.is_cipher_official()) then
    raise exception 'Only the official Cipher account can verify accounts' using errcode = '42501';
  end if;
  update public.cipher_profiles set is_verified = p_verified where user_id = p_user_id;
  if not found then raise exception 'Profile not found'; end if;
end;
$$;
revoke all on function public.cipher_admin_set_verified(uuid, boolean) from public, anon;
grant execute on function public.cipher_admin_set_verified(uuid, boolean) to authenticated;
