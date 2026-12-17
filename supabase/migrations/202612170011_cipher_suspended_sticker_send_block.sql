-- Suspended sticker packs must not be sendable by any in-app path.
-- Message bodies stay E2E-encrypted; the client additionally sends the
-- sticker pack local ids as plain metadata so the server can enforce
-- suspension at insert time regardless of UI state. Old messages and
-- announcements (no sticker metadata) are untouched.
alter table public.cipher_messages
  add column if not exists sticker_pack_ids text[];

create or replace function private.cipher_block_suspended_sticker()
returns trigger
language plpgsql
security definer
set search_path to ''
as $function$
begin
  if new.sticker_pack_ids is not null
     and array_length(new.sticker_pack_ids, 1) > 0
     and exists (
       select 1 from public.cipher_sticker_packs p
        where p.local_pack_id = any (new.sticker_pack_ids)
          and p.suspended_at is not null
          and p.deleted_at is null
     ) then
    raise exception 'This sticker pack is suspended and cannot be sent'
      using errcode = 'P0001';
  end if;
  return new;
end
$function$;

drop trigger if exists cipher_messages_block_suspended_sticker
  on public.cipher_messages;
create trigger cipher_messages_block_suspended_sticker
  before insert on public.cipher_messages
  for each row execute function private.cipher_block_suspended_sticker();
