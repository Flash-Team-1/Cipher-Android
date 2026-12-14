-- Signal-style username discriminators: nickname.01, change/delete
-- through server RPCs only, searchable by nickname or full username.

alter table public.cipher_profiles
  add column if not exists discriminator text;

update public.cipher_profiles p
set discriminator = lpad((1 + floor(random() * 99))::int::text, 2, '0')
where p.username is not null and p.discriminator is null;

create unique index if not exists cipher_profiles_username_discriminator_idx
  on public.cipher_profiles (lower(username), discriminator)
  where username is not null;

create or replace function public.cipher_set_username(p_username text)
returns text
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_uid uuid := (select auth.uid());
  v_name text := lower(trim(replace(p_username, '@', '')));
  v_disc text;
  v_official boolean;
begin
  if v_uid is null then raise exception 'Not signed in' using errcode = '42501'; end if;
  if v_name !~ '^[a-z_][a-z0-9_]{2,31}$' then
    raise exception 'Invalid username';
  end if;
  select is_official into v_official from public.cipher_profiles where user_id = v_uid;
  if not coalesce(v_official, false)
     and v_name in ('cipher', 'official', 'admin', 'support', 'flashteam', 'signal') then
    raise exception 'Username is reserved';
  end if;
  for i in 1..100 loop
    v_disc := lpad((1 + floor(random() * 99))::int::text, 2, '0');
    exit when not exists (
      select 1 from public.cipher_profiles
      where lower(username) = v_name and discriminator = v_disc and user_id <> v_uid
    );
  end loop;
  perform set_config('cipher.username_rpc', '1', true);
  update public.cipher_profiles
  set username = v_name, discriminator = v_disc
  where user_id = v_uid;
  return v_name || '.' || v_disc;
end;
$$;

create or replace function public.cipher_delete_username()
returns void
language plpgsql
security definer
set search_path to ''
as $$
declare v_uid uuid := (select auth.uid());
begin
  if v_uid is null then raise exception 'Not signed in' using errcode = '42501'; end if;
  if exists (select 1 from public.cipher_profiles where user_id = v_uid and is_official) then
    raise exception 'The official username cannot be deleted';
  end if;
  perform set_config('cipher.username_rpc', '1', true);
  update public.cipher_profiles set username = null, discriminator = null
  where user_id = v_uid;
end;
$$;

create or replace function private.guard_cipher_username()
returns trigger
language plpgsql
set search_path to ''
as $$
begin
  if (new.username is distinct from old.username
      or new.discriminator is distinct from old.discriminator)
     and coalesce(current_setting('cipher.username_rpc', true), '') <> '1'
     and current_user not in ('postgres', 'service_role', 'supabase_admin') then
    raise exception 'Username changes go through the Cipher username service'
      using errcode = '42501';
  end if;
  return new;
end;
$$;

drop trigger if exists cipher_profiles_guard_username on public.cipher_profiles;
create trigger cipher_profiles_guard_username
  before update on public.cipher_profiles
  for each row execute function private.guard_cipher_username();

drop function if exists public.cipher_search_profiles(text);
create function public.cipher_search_profiles(p_query text)
returns table (
  user_id uuid, username text, discriminator text, display_name text,
  about text, avatar_path text, is_official boolean, is_verified boolean,
  is_banned boolean, can_contact_official boolean
)
language sql stable security definer set search_path to ''
as $$
  select p.user_id, p.username, p.discriminator, p.display_name, p.about,
         p.avatar_path, p.is_official, p.is_verified, p.is_banned,
         p.can_contact_official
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

revoke all on function public.cipher_set_username(text) from public, anon;
grant execute on function public.cipher_set_username(text) to authenticated;
revoke all on function public.cipher_delete_username() from public, anon;
grant execute on function public.cipher_delete_username() to authenticated;
revoke all on function public.cipher_search_profiles(text) from public, anon;
grant execute on function public.cipher_search_profiles(text) to authenticated;
