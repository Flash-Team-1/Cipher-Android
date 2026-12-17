-- Cipher Admin multi-photo announcements (up to 10 ordered images).
-- Backward compatible: cipher_official_announce / _v2 untouched; old
-- single-photo payloads keep rendering. New payload reuses the existing
-- cipher_attachments bundle the client already materializes as one
-- original album message, caption/button carried once on the bundle.
-- Idempotent per p_client_id: retrying the same announcement (lost
-- response, partial upload then retry) never duplicates bubbles.
create or replace function public.cipher_official_announce_v3(
  p_text text,
  p_ranges jsonb default '[]'::jsonb,
  p_photos jsonb default null,
  p_poll jsonb default null,
  p_button_label text default null,
  p_button_action text default null,
  p_client_id uuid default null
) returns integer
language plpgsql
security definer
set search_path to ''
as $function$
declare
  v_official uuid;
  v_count integer := 0;
  v_conv record;
  v_payload jsonb;
  v_ranges jsonb;
  v_label text := nullif(trim(coalesce(p_button_label, '')), '');
  v_action text := nullif(trim(coalesce(p_button_action, '')), '');
  v_options jsonb;
  v_opt text;
  v_seen text[] := '{}';
  v_photo jsonb;
  v_items jsonb;
  v_ciphertext text;
  v_existing text;
begin
  select official_user_id into v_official
    from public.cipher_official_config where id = true;
  if v_official is null or not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  if p_text is null or length(trim(p_text)) = 0 or length(p_text) > 4000 then
    raise exception 'Invalid announcement text';
  end if;
  if (v_label is null) <> (v_action is null) then
    raise exception 'Button label and action are both required';
  end if;
  if v_label is not null and (length(v_label) > 64
      or v_action !~ '^(https://|cipher://)[^[:space:]]+$'
      or length(v_action) > 2048) then
    raise exception 'Invalid announcement button';
  end if;
  if p_photos is not null then
    if jsonb_typeof(p_photos) <> 'array'
        or jsonb_array_length(p_photos) < 1
        or jsonb_array_length(p_photos) > 10 then
      raise exception 'Announcement photos must be 1 to 10 images';
    end if;
    for v_photo in select value from jsonb_array_elements(p_photos) loop
      if jsonb_typeof(v_photo) <> 'object'
          or coalesce(v_photo->>'path', '') !~ '^[A-Za-z0-9._/-]+$'
          or (v_photo->>'path') like '%..%'
          or coalesce(v_photo->>'mime', '') not in
            ('image/jpeg', 'image/png', 'image/webp', 'image/gif')
          or coalesce((v_photo->>'size')::bigint, 0) <= 0
          or (v_photo->>'size')::bigint > 15728640
          or length(coalesce(v_photo->>'name', '')) > 200 then
        raise exception 'Invalid announcement photo';
      end if;
    end loop;
  end if;
  if p_poll is not null then
    v_options := p_poll->'options';
    if jsonb_typeof(v_options) <> 'array'
        or jsonb_array_length(v_options) < 2
        or jsonb_array_length(v_options) > 10 then
      raise exception 'Poll needs 2 to 10 options';
    end if;
    for v_opt in select trim(x) from jsonb_array_elements_text(v_options) x loop
      if length(v_opt) = 0 or length(v_opt) > 200 or lower(v_opt) = any(v_seen) then
        raise exception 'Invalid poll option';
      end if;
      v_seen := v_seen || lower(v_opt);
    end loop;
  end if;
  if p_photos is not null and p_poll is not null then
    raise exception 'Choose photos or poll';
  end if;
  v_ranges := case when jsonb_typeof(p_ranges) = 'array' then p_ranges else '[]'::jsonb end;
  if v_label is not null then
    v_ranges := v_ranges || jsonb_build_array(jsonb_build_object(
      'start', 0, 'length', length(p_text),
      'button_label', v_label, 'button_action', v_action));
  end if;
  v_payload := jsonb_build_object('cipher_welcome', true, 'text', p_text, 'ranges', v_ranges);
  if p_photos is not null then
    select jsonb_agg(jsonb_build_object(
        'name', coalesce(nullif(photo->>'name', ''), 'photo.jpg'),
        'mime', photo->>'mime',
        'object', photo->>'path',
        'bucket', 'cipher-announcements',
        'public', true,
        'size', (photo->>'size')::bigint)
      order by ord)
      into v_items
      from jsonb_array_elements(p_photos) with ordinality as e(photo, ord);
    v_payload := v_payload || jsonb_build_object(
      'cipher_attachments', true, 'caption', p_text, 'items', v_items);
  end if;
  if p_poll is not null then
    v_payload := v_payload || jsonb_build_object(
      'cipher_poll', true, 'question', p_text, 'options', v_options,
      'allow_multiple', coalesce((p_poll->>'allow_multiple')::boolean, false));
  end if;
  v_ciphertext := encode(convert_to(v_payload::text, 'utf8'), 'base64');
  if p_client_id is not null then
    select ciphertext into v_existing
      from public.cipher_messages
     where sender_id = v_official and sender_device_id = 1
       and client_message_id like 'announce-' || p_client_id::text || '-%'
     limit 1;
    if v_existing is not null and v_existing <> v_ciphertext then
      raise exception 'This announcement was already sent; edit it to send a new one';
    end if;
  end if;
  for v_conv in
    select c.id from public.cipher_conversations c
    join public.cipher_conversation_members m
      on m.conversation_id = c.id and m.user_id = v_official
    where c.kind = 'direct'
  loop
    insert into public.cipher_messages(
      conversation_id, sender_id, sender_device_id, client_message_id,
      ciphertext, protocol_version, kind)
    values (
      v_conv.id, v_official, 1,
      case when p_client_id is null
        then 'announce-' || gen_random_uuid()::text
        else 'announce-' || p_client_id::text || '-' || v_conv.id::text end,
      v_ciphertext, 2, 'welcome')
    on conflict (sender_id, sender_device_id, client_message_id) do nothing;
    v_count := v_count + 1;
  end loop;
  return v_count;
end
$function$;

revoke all on function public.cipher_official_announce_v3(
  text, jsonb, jsonb, jsonb, text, text, uuid) from public, anon;
grant execute on function public.cipher_official_announce_v3(
  text, jsonb, jsonb, jsonb, text, text, uuid) to authenticated, service_role;
