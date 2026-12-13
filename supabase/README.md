# Cipher Supabase backend

Cipher has its **own** Supabase project ("Cipher", ref `eeupzggcyoivbgnzpfwm`).
It must never share CodeFlash's Supabase project.

## What lives where
- Client config: `SUPABASE_URL` + `SUPABASE_PUBLISHABLE_KEY` BuildConfig fields in
  `app/build.gradle.kts`. The publishable key is safe in the app; authorization is
  enforced by Row Level Security. **Never** put a secret/service-role key in the app or repo.
- Client adapter: `app/src/main/java/org/thoughtcrime/securesms/supabase/CipherSupabaseClient.kt`
  (Auth, PostgREST, Storage, Realtime over OkHttp).
- Schema: `supabase/migrations/`
  - `202612130001_cipher_backend.sql` — profiles, devices, one-time prekeys,
    conversations, members, encrypted messages, receipts, attachments metadata,
    push tokens, RLS policies, private storage bucket `cipher-encrypted-media`,
    Realtime publication, RPCs (claim prekey bundle, create conversation, add member).
  - `202612140001_cipher_client_support.sql` — updated_at triggers, auto-profile on
    signup, receipt updates, leave-conversation, username index, receipts realtime.

## Apply the schema (project owner, one time)
The connected Muse Supabase account does not include the Cipher project, so apply
from the Cipher project dashboard or CLI:

1. Open https://supabase.com/dashboard/project/eeupzggcyoivbgnzpfwm
2. SQL Editor → run `202612130001_cipher_backend.sql`, then
   `202612140001_cipher_client_support.sql` (in order), or with the CLI:
   `supabase link --project-ref eeupzggcyoivbgnzpfwm && supabase db push`
3. Authentication → Providers: enable Email (and phone/OTP if desired).
   Set Site URL / redirect URLs for the app if using email confirmation links.
4. Storage: confirm private bucket `cipher-encrypted-media` exists (migration creates it).
5. Realtime: confirm `cipher_messages`, `cipher_conversation_members`,
   `cipher_message_receipts` are in the `supabase_realtime` publication.

## Security model
- Message bodies and attachments are encrypted on-device (Signal protocol) before
  upload; Supabase stores ciphertext only.
- Every table has RLS enabled; users can only read conversations they belong to,
  send as themselves, and manage their own devices/tokens/receipts.
- Prekey claiming is an atomic security-definer RPC so one-time prekeys are
  consumed exactly once.

## Honest limits
Supabase replaces Cipher's account/profile/device/prekey/message-relay/storage
backend foundation. It is **not** a drop-in replacement for Signal's calling
(TURN/SFU), CDN, key-transparency, SVR, or CDSI services; those Signal endpoints
in the app remain until dedicated Cipher services exist. The adapter above is the
integration point for migrating registration and message transport onto Supabase.

## Live status (2026-12-14)
Migrations `202612130001_cipher_backend` and `202612140001_cipher_client_support`
were applied to the Cipher project (`eeupzggcyoivbgnzpfwm`, eu-west-1) and verified:
9 cipher tables with RLS enabled, private bucket `cipher-encrypted-media`,
Realtime on messages/members/receipts, Email auth enabled.
