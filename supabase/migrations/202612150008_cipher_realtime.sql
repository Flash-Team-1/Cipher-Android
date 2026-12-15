-- Cipher near-instant sync while the app process is alive.
-- Realtime postgres_changes is authorized by the same RLS SELECT policies
-- as PostgREST, so only rows the signed-in member may already read are
-- delivered over the websocket. Payloads remain ciphertext/metadata only.

do $$
declare
  t text;
begin
  foreach t in array array[
    'cipher_messages',
    'cipher_message_receipts',
    'cipher_conversations',
    'cipher_conversation_members',
    'cipher_stories',
    'cipher_story_views',
    'cipher_message_resend_requests',
    'cipher_profiles'
  ] loop
    if not exists (
      select 1 from pg_publication_tables
      where pubname = 'supabase_realtime'
        and schemaname = 'public'
        and tablename = t
    ) then
      execute format('alter publication supabase_realtime add table public.%I', t);
    end if;
    -- Full old-row identity lets Realtime authorize UPDATE/DELETE events
    -- against RLS instead of dropping them for lack of row data.
    execute format('alter table public.%I replica identity full', t);
  end loop;
end $$;

-- Delivery/read receipts: the receipt row belongs to the reader, but the
-- original sender must be able to read it (REST sync + Realtime) to show
-- delivered/read state. Previously read-own only, so senders never saw
-- other members' receipts.
drop policy if exists cipher_receipts_read_own on public.cipher_message_receipts;
drop policy if exists cipher_receipts_read_sender_or_own on public.cipher_message_receipts;
create policy cipher_receipts_read_sender_or_own
  on public.cipher_message_receipts
  for select
  to authenticated
  using (
    user_id = (select auth.uid())
    or exists (
      select 1 from public.cipher_messages m
      where m.id = cipher_message_receipts.message_id
        and m.sender_id = (select auth.uid())
    )
  );
