-- Cipher sticker packs on owner's Supabase (additive only).
-- Published packs are public-read; only the official account can publish.
-- Apply to Cipher eeupzggcyoivbgnzpfwm only, never CodeFlash.

create table if not exists public.cipher_sticker_packs (
  id uuid primary key default gen_random_uuid(),
  slug text unique not null check (slug ~ '^[a-z0-9_-]{2,64}$'),
  title text not null,
  description text,
  cover_path text,
  is_published boolean not null default false,
  created_by uuid references auth.users(id) on delete set null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create table if not exists public.cipher_stickers (
  id uuid primary key default gen_random_uuid(),
  pack_id uuid not null references public.cipher_sticker_packs(id) on delete cascade,
  emoji text,
  object_path text not null,
  sort_order integer not null default 0,
  created_at timestamptz not null default now(),
  unique(pack_id, object_path)
);
create index if not exists cipher_stickers_pack_idx on public.cipher_stickers(pack_id, sort_order);
alter table public.cipher_sticker_packs enable row level security;
alter table public.cipher_stickers enable row level security;

create or replace function private.is_cipher_official()
returns boolean language sql stable security definer set search_path = ''
as $$
  select exists (
    select 1 from public.cipher_official_config
    where id = true and official_user_id = (select auth.uid())
  );
$$;
revoke all on function private.is_cipher_official() from public, anon;
grant execute on function private.is_cipher_official() to authenticated;

drop policy if exists cipher_sticker_packs_read on public.cipher_sticker_packs;
create policy cipher_sticker_packs_read on public.cipher_sticker_packs
  for select to anon, authenticated
  using (is_published or (select private.is_cipher_official()));
drop policy if exists cipher_sticker_packs_write_official on public.cipher_sticker_packs;
create policy cipher_sticker_packs_write_official on public.cipher_sticker_packs
  for all to authenticated
  using ((select private.is_cipher_official()))
  with check ((select private.is_cipher_official()));
drop policy if exists cipher_stickers_read on public.cipher_stickers;
create policy cipher_stickers_read on public.cipher_stickers
  for select to anon, authenticated
  using (exists (
    select 1 from public.cipher_sticker_packs p
    where p.id = pack_id and (p.is_published or (select private.is_cipher_official()))
  ));
drop policy if exists cipher_stickers_write_official on public.cipher_stickers;
create policy cipher_stickers_write_official on public.cipher_stickers
  for all to authenticated
  using ((select private.is_cipher_official()))
  with check ((select private.is_cipher_official()));
grant select on public.cipher_sticker_packs, public.cipher_stickers to anon, authenticated;
grant insert, update, delete on public.cipher_sticker_packs, public.cipher_stickers to authenticated;

insert into storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
values ('cipher-stickers', 'cipher-stickers', true, 10485760,
        array['image/png','image/webp','image/gif','image/jpeg'])
on conflict (id) do nothing;
drop policy if exists cipher_stickers_public_read on storage.objects;
create policy cipher_stickers_public_read on storage.objects
  for select to anon, authenticated using (bucket_id = 'cipher-stickers');
drop policy if exists cipher_stickers_official_write on storage.objects;
create policy cipher_stickers_official_write on storage.objects
  for all to authenticated
  using (bucket_id = 'cipher-stickers' and (select private.is_cipher_official()))
  with check (bucket_id = 'cipher-stickers' and (select private.is_cipher_official()));
