-- Disappearing messages: carry the per-message timer chosen at send time
-- and stamp a server expiry so every member's client counts down and
-- deletes the same message, and expired ciphertext is never re-fetched.
alter table public.cipher_messages
  add column if not exists expires_in_seconds integer not null default 0;

create or replace function private.cipher_stamp_message_expiry()
returns trigger
language plpgsql
security definer
set search_path to 'public', 'private'
as $function$
begin
  if new.expires_in_seconds is null or new.expires_in_seconds < 0 then
    new.expires_in_seconds := 0;
  end if;
  if new.expires_in_seconds > 0 then
    new.expires_at := coalesce(new.sent_at, now())
      + make_interval(secs => new.expires_in_seconds);
  else
    new.expires_at := null;
  end if;
  return new;
end $function$;

drop trigger if exists cipher_stamp_message_expiry on public.cipher_messages;
create trigger cipher_stamp_message_expiry
  before insert on public.cipher_messages
  for each row execute function private.cipher_stamp_message_expiry();

-- Members may delete their own expired ciphertext rows (cleanup); reading
-- stays member-only and clients filter expires_at in the future.
drop policy if exists cipher_messages_delete_own_expired on public.cipher_messages;
create policy cipher_messages_delete_own_expired
  on public.cipher_messages
  for delete
  to authenticated
  using (
    sender_id = (select auth.uid())
    and expires_at is not null
    and expires_at <= now()
  );
