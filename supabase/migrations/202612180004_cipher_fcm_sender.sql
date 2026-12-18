-- Cipher FCM sender wiring: story push coverage, atomic claim status,
-- and a pg_net webhook from the outbox to the cipher-push Edge Function.
-- The trigger secret lives in Vault (set out-of-band) and as an Edge
-- Function secret; it never appears in this migration.

alter table public.cipher_push_outbox
  drop constraint if exists cipher_push_outbox_status_check;
alter table public.cipher_push_outbox
  add constraint cipher_push_outbox_status_check
  check (status in ('pending','sending','sent','failed'));

alter table public.cipher_push_outbox
  add column if not exists story_id uuid
    references public.cipher_stories(id) on delete cascade;
alter table public.cipher_push_outbox
  alter column message_id drop not null,
  alter column conversation_id drop not null;
create unique index if not exists cipher_push_outbox_story_recipient_idx
  on public.cipher_push_outbox(story_id, recipient_id)
  where story_id is not null;

-- Story push: group stories go to group members, direct stories to
-- people who have the author in their Cipher contacts (the story
-- audience), never to the author.
create or replace function private.cipher_enqueue_story_push()
returns trigger language plpgsql security definer
set search_path to 'public','private'
as $function$
begin
  if new.conversation_id is not null then
    insert into public.cipher_push_outbox
      (story_id, conversation_id, recipient_id, kind)
    select new.id, new.conversation_id, m.user_id, 'story'
      from public.cipher_conversation_members m
     where m.conversation_id = new.conversation_id
       and m.user_id <> new.author_id
    on conflict do nothing;
  else
    insert into public.cipher_push_outbox
      (story_id, conversation_id, recipient_id, kind)
    select new.id, null, c.owner_id, 'story'
      from public.cipher_contacts c
     where c.contact_id = new.author_id
       and c.owner_id <> new.author_id
    on conflict do nothing;
  end if;
  return new;
exception when others then
  return new;
end $function$;

drop trigger if exists cipher_enqueue_story_push on public.cipher_stories;
create trigger cipher_enqueue_story_push
  after insert on public.cipher_stories
  for each row execute function private.cipher_enqueue_story_push();

-- Webhook: every outbox insert wakes the Edge Function, which drains
-- the pending batch (claim pending->sending prevents double-send).
create extension if not exists pg_net;

create or replace function private.cipher_push_webhook()
returns trigger language plpgsql security definer
set search_path to 'public','private','vault','net'
as $function$
declare v_secret text;
begin
  select decrypted_secret into v_secret
    from vault.decrypted_secrets
   where name = 'cipher_push_trigger_secret'
   limit 1;
  if v_secret is null then
    return new;
  end if;
  perform net.http_post(
    url := 'https://eeupzggcyoivbgnzpfwm.supabase.co/functions/v1/cipher-push',
    body := '{}'::jsonb,
    headers := jsonb_build_object(
      'Content-Type', 'application/json',
      'x-cipher-push-secret', v_secret),
    timeout_milliseconds := 10000);
  return new;
exception when others then
  return new;
end $function$;

drop trigger if exists cipher_push_webhook on public.cipher_push_outbox;
create trigger cipher_push_webhook
  after insert on public.cipher_push_outbox
  for each row execute function private.cipher_push_webhook();
