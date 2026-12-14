-- Cipher Stories on the owner's Supabase. Original Stories UI, Cipher backend.
create table if not exists public.cipher_stories (
  id uuid primary key default gen_random_uuid(),
  author_id uuid not null references auth.users(id) on delete cascade,
  kind text not null default 'text' check (kind in ('text','image','video')),
  body text,
  media_path text,
  created_at timestamptz not null default now(),
  expires_at timestamptz not null default (now() + interval '24 hours')
);
create index if not exists cipher_stories_expiry_idx on public.cipher_stories (expires_at desc);
create index if not exists cipher_stories_author_idx on public.cipher_stories (author_id, created_at desc);

create table if not exists public.cipher_story_views (
  story_id uuid not null references public.cipher_stories(id) on delete cascade,
  viewer_id uuid not null references auth.users(id) on delete cascade,
  viewed_at timestamptz not null default now(),
  primary key (story_id, viewer_id)
);

alter table public.cipher_stories enable row level security;
alter table public.cipher_story_views enable row level security;

drop policy if exists cipher_stories_read on public.cipher_stories;
create policy cipher_stories_read on public.cipher_stories
  for select to authenticated using (expires_at > now());
drop policy if exists cipher_stories_insert on public.cipher_stories;
create policy cipher_stories_insert on public.cipher_stories
  for insert to authenticated with check (author_id = auth.uid());
drop policy if exists cipher_stories_delete on public.cipher_stories;
create policy cipher_stories_delete on public.cipher_stories
  for delete to authenticated using (author_id = auth.uid());

drop policy if exists cipher_story_views_read on public.cipher_story_views;
create policy cipher_story_views_read on public.cipher_story_views
  for select to authenticated using (
    viewer_id = auth.uid()
    or exists (select 1 from public.cipher_stories s where s.id = story_id and s.author_id = auth.uid())
  );
drop policy if exists cipher_story_views_insert on public.cipher_story_views;
create policy cipher_story_views_insert on public.cipher_story_views
  for insert to authenticated with check (viewer_id = auth.uid());

insert into storage.buckets (id, name, public)
values ('cipher-stories', 'cipher-stories', false)
on conflict (id) do nothing;

drop policy if exists cipher_stories_media_read on storage.objects;
create policy cipher_stories_media_read on storage.objects
  for select to authenticated using (bucket_id = 'cipher-stories');
drop policy if exists cipher_stories_media_write on storage.objects;
create policy cipher_stories_media_write on storage.objects
  for insert to authenticated with check (
    bucket_id = 'cipher-stories' and (storage.foldername(name))[1] = auth.uid()::text
  );
drop policy if exists cipher_stories_media_delete on storage.objects;
create policy cipher_stories_media_delete on storage.objects
  for delete to authenticated using (
    bucket_id = 'cipher-stories' and (storage.foldername(name))[1] = auth.uid()::text
  );
