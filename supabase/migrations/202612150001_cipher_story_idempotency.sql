-- Story posting idempotency: a client-generated id per local story makes
-- send-job retries upsert the same server row instead of duplicating it.
alter table public.cipher_stories
  add column if not exists client_story_id text;

create unique index if not exists cipher_stories_author_client_story_idx
  on public.cipher_stories (author_id, client_story_id);
