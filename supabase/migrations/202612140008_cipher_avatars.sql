-- Cipher profile avatars: public-read bucket, owner-only writes.
-- avatar_path on cipher_profiles stores "<user_id>/avatar.<ext>".
insert into storage.buckets (id, name, public)
values ('cipher-avatars', 'cipher-avatars', true)
on conflict (id) do update set public = true;

drop policy if exists cipher_avatars_public_read on storage.objects;
create policy cipher_avatars_public_read on storage.objects
  for select to anon, authenticated
  using (bucket_id = 'cipher-avatars');

drop policy if exists cipher_avatars_owner_write on storage.objects;
create policy cipher_avatars_owner_write on storage.objects
  for all to authenticated
  using (
    bucket_id = 'cipher-avatars'
    and (storage.foldername(name))[1] = (select auth.uid())::text
  )
  with check (
    bucket_id = 'cipher-avatars'
    and (storage.foldername(name))[1] = (select auth.uid())::text
  );
