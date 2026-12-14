-- User-created sticker packs like WhatsApp (additive; replaces official-only
-- write policies from 202612140004 with owner-write). Cipher Supabase only.

drop policy if exists cipher_sticker_packs_write_official on public.cipher_sticker_packs;
create policy cipher_sticker_packs_write_own on public.cipher_sticker_packs
  for all to authenticated
  using (created_by = (select auth.uid()) or (select private.is_cipher_official()))
  with check (created_by = (select auth.uid()) or (select private.is_cipher_official()));

drop policy if exists cipher_stickers_write_official on public.cipher_stickers;
create policy cipher_stickers_write_pack_owner on public.cipher_stickers
  for all to authenticated
  using (exists (
    select 1 from public.cipher_sticker_packs p
    where p.id = pack_id and (p.created_by = (select auth.uid()) or (select private.is_cipher_official()))
  ))
  with check (exists (
    select 1 from public.cipher_sticker_packs p
    where p.id = pack_id and (p.created_by = (select auth.uid()) or (select private.is_cipher_official()))
  ));

-- Storage: users upload under <their-user-id>/..., official anywhere.
drop policy if exists cipher_stickers_official_write on storage.objects;
create policy cipher_stickers_owner_write on storage.objects
  for all to authenticated
  using (bucket_id = 'cipher-stickers' and (
    (storage.foldername(name))[1] = (select auth.uid())::text
    or (select private.is_cipher_official())
  ))
  with check (bucket_id = 'cipher-stickers' and (
    (storage.foldername(name))[1] = (select auth.uid())::text
    or (select private.is_cipher_official())
  ));

create table if not exists public.cipher_sticker_installs (
  user_id uuid not null references auth.users(id) on delete cascade,
  pack_id uuid not null references public.cipher_sticker_packs(id) on delete cascade,
  installed_at timestamptz not null default now(),
  primary key (user_id, pack_id)
);
alter table public.cipher_sticker_installs enable row level security;
drop policy if exists cipher_sticker_installs_own on public.cipher_sticker_installs;
create policy cipher_sticker_installs_own on public.cipher_sticker_installs
  for all to authenticated
  using (user_id = (select auth.uid()))
  with check (user_id = (select auth.uid()));
grant select, insert, delete on public.cipher_sticker_installs to authenticated;

create table if not exists public.cipher_sticker_reports (
  id uuid primary key default gen_random_uuid(),
  pack_id uuid not null references public.cipher_sticker_packs(id) on delete cascade,
  reporter_id uuid not null references auth.users(id) on delete cascade,
  reason text,
  created_at timestamptz not null default now(),
  unique (pack_id, reporter_id)
);
alter table public.cipher_sticker_reports enable row level security;
drop policy if exists cipher_sticker_reports_insert on public.cipher_sticker_reports;
create policy cipher_sticker_reports_insert on public.cipher_sticker_reports
  for insert to authenticated with check (reporter_id = (select auth.uid()));
drop policy if exists cipher_sticker_reports_read_official on public.cipher_sticker_reports;
create policy cipher_sticker_reports_read_official on public.cipher_sticker_reports
  for select to authenticated using ((select private.is_cipher_official()));
grant select, insert on public.cipher_sticker_reports to authenticated;
