-- Cipher 8.38.9: Beta program (request/approval, feature flags,
-- announcement audiences). Beta is NOT instant opt-in: a user requests,
-- an admin accepts/rejects/removes, and only 'accepted' users get beta
-- updates, beta feature flags, or beta announcements. NOT applied by the preparation round; apply before/with the
-- 8.38.9 release. The 8.38.9 client is dormant-safe without it: beta
-- status refresh fails soft to the local cache (stable), and the Admin
-- beta reads fail soft to empty.
--
-- Design choices:
-- * State machine: (none) --request--> pending --accept--> accepted
--   --remove--> removed; pending --reject--> rejected. The user may
--   cancel a pending request, leave when accepted, or re-request after
--   rejected/removed. Only admins accept/reject/remove. Accept/reject/
--   remove notify the user with an official-chat message (which mirrors
--   and notifies like an announcement).
-- * Subscription lives in its own table, NOT a cipher_profiles column:
--   profile rows are broadly readable (column grants + visible view), so
--   a profile flag would tell every user who is in beta. Here a user can
--   read only their own row; admins can read all rows. Writes go through
--   RPCs only (no insert/update/delete policies).
-- * Feature flags have no direct client read at all (unreleased feature
--   names stay private). Clients call cipher_my_feature_flags(), which
--   returns only the flags enabled for the caller. Admins manage flags
--   through admin-only RPCs.
-- * Audiences everywhere are 'all' | 'beta' | 'stable' (flags also
--   'off'). 'stable' means NOT currently opted in to beta.
-- * cipher_official_announce_v4 = v3 + p_audience. v3 and older are
--   untouched, so old Admin builds keep sending to everyone exactly as
--   before. 'all' preserves v3 behaviour precisely (every direct
--   conversation the official account is in); 'beta'/'stable' require a
--   non-official, non-banned other member matching the audience.

create table if not exists public.cipher_beta_subscribers (
  user_id uuid primary key
    references public.cipher_profiles(user_id) on delete cascade,
  status text not null default 'pending'
    check (status in ('pending', 'accepted', 'rejected', 'removed')),
  -- Client language at request time, so the decision message in the
  -- official chat can be sent in Arabic or English.
  locale text check (locale is null or length(locale) <= 16),
  requested_at timestamptz not null default now(),
  decided_at timestamptz,
  decided_by uuid,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create index if not exists cipher_beta_subscribers_status_idx
  on public.cipher_beta_subscribers (status, requested_at desc);

alter table public.cipher_beta_subscribers enable row level security;

-- Self or admin reads only; writes happen only through the
-- security-definer RPCs below (user: request/cancel own; admin:
-- accept/reject/remove).
drop policy if exists cipher_beta_subscribers_read_self_or_admin
  on public.cipher_beta_subscribers;
create policy cipher_beta_subscribers_read_self_or_admin
  on public.cipher_beta_subscribers
  for select to authenticated
  using (user_id = (select auth.uid()) or (select private.is_cipher_admin()));

revoke all on public.cipher_beta_subscribers from public, anon;
grant select on public.cipher_beta_subscribers to authenticated;

create table if not exists public.cipher_feature_flags (
  flag_key text primary key
    check (flag_key ~ '^[a-z][a-z0-9_]{2,63}$'),
  title text not null check (length(trim(title)) between 1 and 120),
  description text check (description is null or length(description) <= 500),
  audience text not null default 'off'
    check (audience in ('off', 'beta', 'stable', 'all')),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  updated_by uuid
);

alter table public.cipher_feature_flags enable row level security;

-- No policies at all: no direct client reads or writes. Access is via
-- cipher_my_feature_flags() (caller-filtered) and the admin RPCs.
revoke all on public.cipher_feature_flags from public, anon, authenticated;

create or replace function private.cipher_is_beta_subscriber(p_user_id uuid)
returns boolean
language sql
stable security definer
set search_path to ''
as $$
  select exists (
    select 1 from public.cipher_beta_subscribers
    where user_id = p_user_id and status = 'accepted'
  );
$$;
revoke all on function private.cipher_is_beta_subscriber(uuid)
  from public, anon, authenticated;

-- Own beta status: 'none' | 'pending' | 'accepted' | 'rejected' |
-- 'removed', so the client needs no special case for "never requested".
create or replace function public.cipher_my_beta_status()
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_user uuid := (select auth.uid());
  v_row public.cipher_beta_subscribers%rowtype;
begin
  if v_user is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  select * into v_row from public.cipher_beta_subscribers where user_id = v_user;
  return jsonb_build_object(
    'status', coalesce(v_row.status, 'none'),
    'requested_at', v_row.requested_at,
    'decided_at', v_row.decided_at
  );
end;
$$;
revoke all on function public.cipher_my_beta_status() from public, anon;
grant execute on function public.cipher_my_beta_status() to authenticated;

-- Request beta for yourself. From none/rejected/removed this creates a
-- fresh pending request; pending/accepted are idempotent no-ops (a
-- double tap or retry never resets an accepted user back to pending).
-- This grants nothing by itself: no beta updates or features until an
-- admin accepts. Returns the status (same shape as above).
create or replace function public.cipher_request_beta(p_locale text default null)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := (select auth.uid());
begin
  if v_user is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if exists (select 1 from public.cipher_profiles
             where user_id = v_user and is_banned) then
    raise exception 'Banned accounts cannot request beta'
      using errcode = '42501';
  end if;
  insert into public.cipher_beta_subscribers (user_id, status, locale)
  values (v_user, 'pending', left(nullif(trim(coalesce(p_locale, '')), ''), 16))
  on conflict (user_id) do update set
    status = 'pending',
    locale = excluded.locale,
    requested_at = now(),
    decided_at = null,
    decided_by = null,
    updated_at = now()
  where public.cipher_beta_subscribers.status in ('rejected', 'removed');
  return public.cipher_my_beta_status();
end;
$$;
revoke all on function public.cipher_request_beta(text) from public, anon;
grant execute on function public.cipher_request_beta(text) to authenticated;

-- Cancel your own pending request, leave beta when accepted, or clear
-- a rejected/removed state. Deletes only your own row; you may request
-- again afterwards. Returns the status ('none').
create or replace function public.cipher_cancel_beta()
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := (select auth.uid());
begin
  if v_user is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  delete from public.cipher_beta_subscribers where user_id = v_user;
  return public.cipher_my_beta_status();
end;
$$;
revoke all on function public.cipher_cancel_beta() from public, anon;
grant execute on function public.cipher_cancel_beta() to authenticated;

-- Notify a user of a beta decision in the official chat, exactly like
-- an announcement message (cipher_welcome payload, kind 'welcome'), so
-- it mirrors into the original thread and notifies through the existing
-- message/push path. Creates the official direct conversation if the
-- user somehow does not have one yet.
create or replace function private.cipher_notify_beta_decision(
  p_user_id uuid, p_status text, p_locale text
) returns void
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_official uuid;
  v_conv uuid;
  v_text text;
  v_ar boolean := coalesce(p_locale, '') like 'ar%';
begin
  select official_user_id into v_official
    from public.cipher_official_config where id = true;
  if v_official is null or v_official = p_user_id then return; end if;
  v_text := case p_status
    when 'accepted' then case when v_ar
      then 'تم قبولك في برنامج Cipher التجريبي (Beta). هتوصلك التحديثات والميزات الجديدة بدري قبل الإصدار المستقر.'
      else 'You have been accepted into the Cipher beta program. You will get new updates and features early, before the stable release.' end
    when 'rejected' then case when v_ar
      then 'طلبك للانضمام لبرنامج Cipher التجريبي (Beta) لم يُقبل المرة دي. تقدر تطلب تاني في أي وقت من الإعدادات.'
      else 'Your request to join the Cipher beta program was not accepted this time. You can request again any time from Settings.' end
    when 'removed' then case when v_ar
      then 'تمت إزالتك من برنامج Cipher التجريبي (Beta). هترجع لقناة التحديثات المستقرة، وتقدر تطلب الانضمام تاني من الإعدادات.'
      else 'You have been removed from the Cipher beta program. You are back on the stable update channel, and you can request to join again from Settings.' end
    else null end;
  if v_text is null then return; end if;
  select c.id into v_conv
  from public.cipher_conversations c
  join public.cipher_conversation_members m1
    on m1.conversation_id = c.id and m1.user_id = v_official
  join public.cipher_conversation_members m2
    on m2.conversation_id = c.id and m2.user_id = p_user_id
  where c.kind = 'direct'
  limit 1;
  if v_conv is null then
    insert into public.cipher_conversations(kind, created_by, title)
    values ('direct', v_official, 'Cipher') returning id into v_conv;
    insert into public.cipher_conversation_members(conversation_id, user_id, role)
    values (v_conv, v_official, 'owner'), (v_conv, p_user_id, 'member')
    on conflict do nothing;
  end if;
  insert into public.cipher_messages(
    conversation_id, sender_id, sender_device_id, client_message_id,
    ciphertext, protocol_version, kind)
  values (
    v_conv, v_official, 1,
    'beta-' || p_status || '-' || gen_random_uuid()::text,
    encode(convert_to(jsonb_build_object(
      'cipher_welcome', true, 'text', v_text, 'ranges', '[]'::jsonb,
      'beta_status', p_status)::text, 'utf8'), 'base64'),
    2, 'welcome')
  on conflict (sender_id, sender_device_id, client_message_id) do nothing;
end;
$$;
revoke all on function private.cipher_notify_beta_decision(uuid, text, text)
  from public, anon, authenticated;

-- Feature flags enabled for the caller, as a JSON array of
-- {"key": ..., "title": ...}. 'beta' flags only reach current beta
-- subscribers, 'stable' flags only reach non-subscribers, 'all' reaches
-- everyone signed in, 'off' reaches nobody. Banned accounts get none.
create or replace function public.cipher_my_feature_flags()
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_user uuid := (select auth.uid());
  v_beta boolean;
begin
  if v_user is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if exists (select 1 from public.cipher_profiles
             where user_id = v_user and is_banned) then
    return '[]'::jsonb;
  end if;
  v_beta := private.cipher_is_beta_subscriber(v_user);
  return coalesce((
    select jsonb_agg(jsonb_build_object('key', f.flag_key, 'title', f.title)
                     order by f.flag_key)
    from public.cipher_feature_flags f
    where f.audience = 'all'
       or (f.audience = 'beta' and v_beta)
       or (f.audience = 'stable' and not v_beta)
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_my_feature_flags() from public, anon;
grant execute on function public.cipher_my_feature_flags() to authenticated;

-- ---- Admin (Cipher Admin app; is_cipher_admin = official or Admin
-- access, never the official label alone) ----

-- All beta requests/subscribers for Cipher Admin, pending first.
-- p_status optionally filters to one state.
create or replace function public.cipher_admin_list_beta_requests(
  p_status text default null, p_limit integer default 500
) returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  if p_status is not null
     and p_status not in ('pending', 'accepted', 'rejected', 'removed') then
    raise exception 'Invalid beta status filter';
  end if;
  return coalesce((
    select jsonb_agg(x order by
             case x.status when 'pending' then 0 when 'accepted' then 1
                           when 'rejected' then 2 else 3 end,
             x.requested_at desc)
    from (
      select b.user_id, b.status, b.locale, b.requested_at, b.decided_at,
             b.updated_at, p.username, p.discriminator, p.display_name,
             p.is_official, p.is_verified, p.is_official_label, p.is_banned
      from public.cipher_beta_subscribers b
      join public.cipher_profiles p on p.user_id = b.user_id
      where p_status is null or b.status = p_status
      order by case b.status when 'pending' then 0 when 'accepted' then 1
                             when 'rejected' then 2 else 3 end,
               b.requested_at desc
      limit least(greatest(coalesce(p_limit, 500), 1), 2000)
    ) x
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_admin_list_beta_requests(text, integer)
  from public, anon;
grant execute on function public.cipher_admin_list_beta_requests(text, integer)
  to authenticated;

-- Admin decision. Transitions:
--   accept: pending/rejected/removed (or no row: direct add) -> accepted
--   reject: pending -> rejected
--   remove: accepted -> removed
-- Anything else raises, so a stale Admin list cannot silently flip a
-- user. The user is notified in the official chat on every decision.
create or replace function public.cipher_admin_decide_beta(
  p_user_id uuid, p_decision text
) returns text
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_current text;
  v_locale text;
  v_new text;
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  if coalesce(p_decision, '') not in ('accept', 'reject', 'remove') then
    raise exception 'Invalid beta decision';
  end if;
  if not exists (select 1 from public.cipher_profiles where user_id = p_user_id) then
    raise exception 'Profile not found';
  end if;
  select status, locale into v_current, v_locale
    from public.cipher_beta_subscribers where user_id = p_user_id
    for update;
  v_new := case p_decision
             when 'accept' then 'accepted'
             when 'reject' then 'rejected'
             else 'removed' end;
  if (p_decision = 'reject' and coalesce(v_current, 'none') <> 'pending')
     or (p_decision = 'remove' and coalesce(v_current, 'none') <> 'accepted') then
    raise exception 'Cannot % a beta user in state %',
      p_decision, coalesce(v_current, 'none');
  end if;
  if v_current is null then
    insert into public.cipher_beta_subscribers
      (user_id, status, decided_at, decided_by)
    values (p_user_id, v_new, now(), (select auth.uid()));
  elsif v_current <> v_new then
    update public.cipher_beta_subscribers
    set status = v_new, decided_at = now(),
        decided_by = (select auth.uid()), updated_at = now()
    where user_id = p_user_id;
  else
    -- Already in the target state (e.g. double accept): no duplicate
    -- notification.
    return v_new;
  end if;
  perform private.cipher_notify_beta_decision(p_user_id, v_new, v_locale);
  return v_new;
end;
$$;
revoke all on function public.cipher_admin_decide_beta(uuid, text)
  from public, anon;
grant execute on function public.cipher_admin_decide_beta(uuid, text)
  to authenticated;

create or replace function public.cipher_admin_list_feature_flags()
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  return coalesce((
    select jsonb_agg(jsonb_build_object(
             'flag_key', f.flag_key, 'title', f.title,
             'description', f.description, 'audience', f.audience,
             'created_at', f.created_at, 'updated_at', f.updated_at)
           order by f.flag_key)
    from public.cipher_feature_flags f
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_admin_list_feature_flags() from public, anon;
grant execute on function public.cipher_admin_list_feature_flags() to authenticated;

create or replace function public.cipher_admin_upsert_feature_flag(
  p_flag_key text, p_title text, p_description text, p_audience text
) returns void
language plpgsql
security definer
set search_path to ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  if coalesce(p_flag_key, '') !~ '^[a-z][a-z0-9_]{2,63}$' then
    raise exception 'Invalid flag key (lowercase letters, digits, underscore)';
  end if;
  if length(trim(coalesce(p_title, ''))) not between 1 and 120 then
    raise exception 'Invalid flag title';
  end if;
  if coalesce(p_audience, '') not in ('off', 'beta', 'stable', 'all') then
    raise exception 'Invalid flag audience';
  end if;
  insert into public.cipher_feature_flags
    (flag_key, title, description, audience, updated_by)
  values (p_flag_key, trim(p_title),
          nullif(trim(coalesce(p_description, '')), ''),
          p_audience, (select auth.uid()))
  on conflict (flag_key) do update set
    title = excluded.title,
    description = excluded.description,
    audience = excluded.audience,
    updated_at = now(),
    updated_by = excluded.updated_by;
end;
$$;
revoke all on function public.cipher_admin_upsert_feature_flag(text, text, text, text)
  from public, anon;
grant execute on function public.cipher_admin_upsert_feature_flag(text, text, text, text)
  to authenticated;

create or replace function public.cipher_admin_delete_feature_flag(p_flag_key text)
returns void
language plpgsql
security definer
set search_path to ''
as $$
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  delete from public.cipher_feature_flags where flag_key = p_flag_key;
end;
$$;
revoke all on function public.cipher_admin_delete_feature_flag(text)
  from public, anon;
grant execute on function public.cipher_admin_delete_feature_flag(text)
  to authenticated;

-- ---- Announcement audiences: v4 = v3 + p_audience ('all' default).
-- The payload gains an 'audience' field (old clients ignore unknown
-- fields); it also makes the idempotency check reject reusing the same
-- client id for a different audience.
create or replace function public.cipher_official_announce_v4(
  p_text text,
  p_ranges jsonb default '[]'::jsonb,
  p_photos jsonb default null,
  p_poll jsonb default null,
  p_button_label text default null,
  p_button_action text default null,
  p_client_id uuid default null,
  p_audience text default 'all'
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
  v_audience text := coalesce(nullif(trim(coalesce(p_audience, '')), ''), 'all');
begin
  select official_user_id into v_official
    from public.cipher_official_config where id = true;
  if v_official is null or not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  if v_audience not in ('all', 'beta', 'stable') then
    raise exception 'Invalid announcement audience';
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
  v_payload := jsonb_build_object('cipher_welcome', true, 'text', p_text,
                                  'ranges', v_ranges, 'audience', v_audience);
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
      and (
        v_audience = 'all'
        or exists (
          select 1
          from public.cipher_conversation_members other
          join public.cipher_profiles p on p.user_id = other.user_id
          where other.conversation_id = c.id
            and other.user_id <> v_official
            and not p.is_banned
            and private.cipher_is_beta_subscriber(other.user_id)
                = (v_audience = 'beta')
        )
      )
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

revoke all on function public.cipher_official_announce_v4(
  text, jsonb, jsonb, jsonb, text, text, uuid, text) from public, anon;
grant execute on function public.cipher_official_announce_v4(
  text, jsonb, jsonb, jsonb, text, text, uuid, text) to authenticated, service_role;
