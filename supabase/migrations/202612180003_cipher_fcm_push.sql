-- Cipher FCM killed-app push (client half + server queue).
-- google-services.json (project cipher-898f2, package org.flash.cipher)
-- ships in the app; the client registers its FCM token in
-- cipher_push_tokens (existing table, RLS own-rows only).
--
-- Server send path design (sender NOT deployed yet): an Edge Function
-- holding the Firebase service-account key as a Supabase secret drains
-- cipher_push_outbox, looks up recipient tokens, and sends a data-only
-- high-priority FCM HTTP v1 message {cipher_push, conversation_id,
-- message_id, kind} -- never a message body (E2E). The client wakes,
-- syncs that conversation from Supabase, and raises the original
-- notification. Until the service-account key is provided through
-- secure entry and the function is deployed, outbox rows stay pending
-- and no push is sent; nothing here fakes delivery.

alter table public.cipher_push_tokens
  add column if not exists last_seen_at timestamptz not null default now();

create or replace function private.cipher_touch_push_token()
returns trigger language plpgsql security definer
set search_path to 'public','private'
as $function$
begin
  new.updated_at := now();
  new.last_seen_at := now();
  return new;
end $function$;

drop trigger if exists cipher_touch_push_token on public.cipher_push_tokens;
create trigger cipher_touch_push_token
  before insert or update on public.cipher_push_tokens
  for each row execute function private.cipher_touch_push_token();

create table if not exists public.cipher_push_outbox (
  id uuid primary key default gen_random_uuid(),
  message_id uuid not null references public.cipher_messages(id) on delete cascade,
  conversation_id uuid not null references public.cipher_conversations(id) on delete cascade,
  recipient_id uuid not null references public.cipher_profiles(user_id) on delete cascade,
  kind text not null default 'text',
  status text not null default 'pending' check (status in ('pending','sent','failed')),
  attempts integer not null default 0,
  last_error text,
  created_at timestamptz not null default now(),
  sent_at timestamptz,
  unique (message_id, recipient_id)
);
create index if not exists cipher_push_outbox_pending_idx
  on public.cipher_push_outbox(status, created_at) where status = 'pending';
alter table public.cipher_push_outbox enable row level security;
-- No policies: only the service role (Edge Function) reads/drains the
-- queue. Authenticated clients can neither read nor write it.

create or replace function private.cipher_enqueue_push()
returns trigger language plpgsql security definer
set search_path to 'public','private'
as $function$
begin
  if new.kind not in ('text','attachment','poll','story_reply','welcome',
                      'admin_delete','group_notice') then
    return new;
  end if;
  insert into public.cipher_push_outbox
    (message_id, conversation_id, recipient_id, kind)
  select new.id, new.conversation_id, m.user_id, new.kind
    from public.cipher_conversation_members m
   where m.conversation_id = new.conversation_id
     and m.user_id <> new.sender_id
  on conflict (message_id, recipient_id) do nothing;
  return new;
exception when others then
  -- Push queueing must never block sending a message.
  return new;
end $function$;

drop trigger if exists cipher_enqueue_push on public.cipher_messages;
create trigger cipher_enqueue_push
  after insert on public.cipher_messages
  for each row execute function private.cipher_enqueue_push();
