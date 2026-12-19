-- Cipher Business (server + admin slice).
--
-- Migration number: live head was 202612190001_cipher_member_changes and
-- 202612190002 is reserved by the prepared (not yet applied) beta round,
-- so Business takes 202612190003. It has no dependency on the beta
-- migration and can be applied before or after it.
--
-- Model: one business per Cipher account, WhatsApp-style. The business id
-- IS the owner account id (cipher_business_profiles.owner_id), so a
-- customer chats with the business through the existing direct
-- conversation with that account; no parallel identity is invented.
--
-- Trust boundaries:
-- * is_business_verified is a DISTINCT flag from cipher_profiles
--   .is_verified (blue badge) and .is_official_label. Only Cipher Admin
--   (private.is_cipher_admin(), the existing admin check) can set it,
--   through cipher_admin_set_business_verified(); a guard trigger blocks
--   every other path, including direct owner UPDATEs.
-- * Business profile + available catalog are readable by any signed-in
--   customer (the app requires login; anon gets nothing). Catalog photos
--   live in a public bucket, like avatars/announcements: anyone with the
--   URL can fetch a product photo. Nothing private goes there.
-- * Orders, chat labels and agent membership are RPC-write-only (no
--   insert/update/delete RLS policies), so snapshots, status transitions
--   and permission checks cannot be bypassed with direct table writes.
-- * Agents are separate Cipher accounts. Server permissions govern the
--   business DATA (catalog, orders, labels, quick replies, config,
--   stats). They do NOT grant access to the owner's end-to-end encrypted
--   chats: message ciphertext is keyed to the owner account's devices,
--   and this migration deliberately creates no shared-inbox key sharing.
--   An agent replying to a customer does so from the agent's own account
--   (or the owner links the agent's device as a linked device, which is
--   full account access and is NOT recommended as an agent mechanism).
-- * Welcome/away messages are stored config only. The server cannot
--   send them: Cipher messages are E2E ciphertext produced by a client.
--   The owner/agent client sends the configured text as a normal message
--   when it observes a new conversation / an out-of-hours message.
-- * Stats count message METADATA only (sender, conversation, timestamp
--   from cipher_messages); ciphertext is never read.

-- ---------------------------------------------------------------- tables

create table if not exists public.cipher_business_profiles (
  owner_id uuid primary key
    references public.cipher_profiles(user_id) on delete cascade,
  name text not null check (length(btrim(name)) between 1 and 80),
  description text check (description is null or length(description) <= 1000),
  category text check (category is null or length(category) <= 60),
  address text check (address is null or length(address) <= 300),
  website text check (
    website is null
    or (length(website) <= 300 and website ~ '^https?://')
  ),
  -- e.g. {"mon":{"open":"09:00","close":"17:00"},...,"tz":"Africa/Cairo"}
  hours jsonb not null default '{}'::jsonb
    check (jsonb_typeof(hours) = 'object'),
  is_active boolean not null default true,
  is_business_verified boolean not null default false,
  business_verified_by uuid references public.cipher_profiles(user_id)
    on delete set null,
  business_verified_at timestamptz,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  check (
    (is_business_verified and business_verified_at is not null)
    or (not is_business_verified and business_verified_at is null
        and business_verified_by is null)
  )
);

create table if not exists public.cipher_business_agents (
  id uuid primary key default gen_random_uuid(),
  business_owner_id uuid not null
    references public.cipher_business_profiles(owner_id) on delete cascade,
  agent_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  role text not null check (role in ('owner', 'admin', 'agent')),
  -- Whitelisted boolean keys, validated in the RPCs:
  -- manage_profile, manage_catalog, view_orders, manage_orders,
  -- manage_labels, manage_quick_replies, manage_settings, view_stats,
  -- manage_agents, reply_customers.
  -- Missing key: admin role defaults to allowed, agent role to denied.
  permissions jsonb not null default '{}'::jsonb
    check (jsonb_typeof(permissions) = 'object'),
  status text not null default 'invited'
    check (status in ('invited', 'active', 'declined', 'revoked')),
  invited_by uuid references public.cipher_profiles(user_id)
    on delete set null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (business_owner_id, agent_id)
);
create index if not exists cipher_business_agents_agent_idx
  on public.cipher_business_agents (agent_id, status);

create table if not exists public.cipher_business_products (
  id uuid primary key default gen_random_uuid(),
  business_owner_id uuid not null
    references public.cipher_business_profiles(owner_id) on delete cascade,
  name text not null check (length(btrim(name)) between 1 and 120),
  description text check (description is null or length(description) <= 1000),
  price numeric(12, 2) not null default 0 check (price >= 0),
  currency text not null default 'EGP' check (currency ~ '^[A-Z]{3}$'),
  -- Object path inside bucket cipher-business-media, must live under the
  -- business owner's folder: '<owner_id>/<file>'.
  photo_path text check (
    photo_path is null
    or photo_path like business_owner_id::text || '/%'
  ),
  is_available boolean not null default true,
  sort_order integer not null default 0,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index if not exists cipher_business_products_business_idx
  on public.cipher_business_products (business_owner_id, sort_order, created_at);

create table if not exists public.cipher_business_orders (
  id uuid primary key default gen_random_uuid(),
  business_owner_id uuid not null
    references public.cipher_business_profiles(owner_id) on delete cascade,
  customer_id uuid not null
    references public.cipher_profiles(user_id) on delete cascade,
  product_id uuid references public.cipher_business_products(id)
    on delete set null,
  -- Snapshot at order time: later catalog edits never rewrite an order.
  product_name text not null,
  unit_price numeric(12, 2) not null check (unit_price >= 0),
  currency text not null check (currency ~ '^[A-Z]{3}$'),
  quantity integer not null check (quantity between 1 and 999),
  total_price numeric(14, 2) generated always as (unit_price * quantity) stored,
  status text not null default 'new'
    check (status in ('new', 'confirmed', 'paid', 'delivered', 'cancelled')),
  customer_note text check (customer_note is null or length(customer_note) <= 500),
  conversation_id uuid references public.cipher_conversations(id)
    on delete set null,
  status_updated_by uuid references public.cipher_profiles(user_id)
    on delete set null,
  status_updated_at timestamptz,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index if not exists cipher_business_orders_business_idx
  on public.cipher_business_orders (business_owner_id, status, created_at desc);
create index if not exists cipher_business_orders_customer_idx
  on public.cipher_business_orders (customer_id, created_at desc);

create table if not exists public.cipher_business_quick_replies (
  id uuid primary key default gen_random_uuid(),
  business_owner_id uuid not null
    references public.cipher_business_profiles(owner_id) on delete cascade,
  shortcut text not null check (shortcut ~ '^[A-Za-z0-9_-]{1,32}$'),
  title text check (title is null or length(title) <= 80),
  body text not null check (length(btrim(body)) between 1 and 2000),
  sort_order integer not null default 0,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create unique index if not exists cipher_business_quick_replies_shortcut_idx
  on public.cipher_business_quick_replies (business_owner_id, lower(shortcut));

create table if not exists public.cipher_business_message_config (
  business_owner_id uuid primary key
    references public.cipher_business_profiles(owner_id) on delete cascade,
  welcome_enabled boolean not null default false,
  welcome_message text check (
    welcome_message is null or length(welcome_message) <= 1000),
  away_enabled boolean not null default false,
  away_message text check (
    away_message is null or length(away_message) <= 1000),
  -- Optional away schedule; when null the client falls back to the
  -- profile hours. Shape is client-defined, e.g.
  -- {"days":["fri"],"from":"17:00","to":"09:00","tz":"Africa/Cairo"}.
  away_schedule jsonb check (
    away_schedule is null or jsonb_typeof(away_schedule) = 'object'),
  updated_at timestamptz not null default now(),
  check (not welcome_enabled or nullif(btrim(coalesce(welcome_message, '')), '') is not null),
  check (not away_enabled or nullif(btrim(coalesce(away_message, '')), '') is not null)
);

create table if not exists public.cipher_business_chat_labels (
  id uuid primary key default gen_random_uuid(),
  business_owner_id uuid not null
    references public.cipher_business_profiles(owner_id) on delete cascade,
  conversation_id uuid not null
    references public.cipher_conversations(id) on delete cascade,
  customer_id uuid references public.cipher_profiles(user_id)
    on delete set null,
  label_key text not null check (label_key in (
    'new_customer', 'order', 'paid', 'follow_up', 'custom')),
  custom_label text check (
    custom_label is null or length(btrim(custom_label)) between 1 and 40),
  created_by uuid references public.cipher_profiles(user_id)
    on delete set null,
  created_at timestamptz not null default now(),
  check ((label_key = 'custom') = (custom_label is not null))
);
create unique index if not exists cipher_business_chat_labels_unique_idx
  on public.cipher_business_chat_labels (
    business_owner_id, conversation_id, label_key,
    coalesce(lower(btrim(custom_label)), ''));
create index if not exists cipher_business_chat_labels_business_idx
  on public.cipher_business_chat_labels (business_owner_id, conversation_id);

-- ------------------------------------------------------- private helpers

-- Caller's role in a business: 'owner' | 'admin' | 'agent' | null.
-- Only ACTIVE agent rows count; invited/declined/revoked grant nothing.
create or replace function private.cipher_business_role(p_business_owner_id uuid)
returns text
language sql
stable security definer
set search_path to ''
as $$
  select case
    when (select auth.uid()) is null then null
    when (select auth.uid()) = p_business_owner_id then 'owner'
    else (
      select a.role from public.cipher_business_agents a
      where a.business_owner_id = p_business_owner_id
        and a.agent_id = (select auth.uid())
        and a.status = 'active'
    )
  end;
$$;

create or replace function private.cipher_business_is_member(p_business_owner_id uuid)
returns boolean
language sql
stable security definer
set search_path to ''
as $$
  select private.cipher_business_role(p_business_owner_id) is not null;
$$;

-- Permission check. Owner: everything. Active agent/admin: explicit
-- boolean in permissions wins; a missing key defaults to allowed for
-- role 'admin' and denied for role 'agent'.
create or replace function private.cipher_business_can(
  p_business_owner_id uuid, p_permission text)
returns boolean
language sql
stable security definer
set search_path to ''
as $$
  select case
    when (select auth.uid()) is null then false
    when (select auth.uid()) = p_business_owner_id then true
    else coalesce((
      select case
        when jsonb_typeof(a.permissions -> p_permission) = 'boolean'
          then (a.permissions ->> p_permission)::boolean
        else a.role = 'admin'
      end
      from public.cipher_business_agents a
      where a.business_owner_id = p_business_owner_id
        and a.agent_id = (select auth.uid())
        and a.status = 'active'
    ), false)
  end;
$$;

create or replace function private.cipher_business_active(p_business_owner_id uuid)
returns boolean
language sql
stable security definer
set search_path to ''
as $$
  select exists (
    select 1 from public.cipher_business_profiles b
    join public.cipher_profiles p on p.user_id = b.owner_id
    where b.owner_id = p_business_owner_id
      and b.is_active and not p.is_banned
  );
$$;

create or replace function private.cipher_business_assert_can(
  p_business_owner_id uuid, p_permission text)
returns void
language plpgsql
stable security definer
set search_path to ''
as $$
begin
  if (select auth.uid()) is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if exists (select 1 from public.cipher_profiles
             where user_id = (select auth.uid()) and is_banned) then
    raise exception 'Account is banned' using errcode = '42501';
  end if;
  if not exists (select 1 from public.cipher_business_profiles
                 where owner_id = p_business_owner_id) then
    raise exception 'Business not found' using errcode = 'P0002';
  end if;
  if not private.cipher_business_can(p_business_owner_id, p_permission) then
    raise exception 'Business permission required: %', p_permission
      using errcode = '42501';
  end if;
end;
$$;

create or replace function private.cipher_business_default_permissions(p_role text)
returns jsonb
language sql
immutable
set search_path to ''
as $$
  select case p_role
    when 'owner' then '{
      "manage_profile": true, "manage_catalog": true,
      "view_orders": true, "manage_orders": true,
      "manage_labels": true, "manage_quick_replies": true,
      "manage_settings": true, "view_stats": true,
      "manage_agents": true, "reply_customers": true}'::jsonb
    when 'admin' then '{
      "manage_profile": true, "manage_catalog": true,
      "view_orders": true, "manage_orders": true,
      "manage_labels": true, "manage_quick_replies": true,
      "manage_settings": true, "view_stats": true,
      "manage_agents": false, "reply_customers": true}'::jsonb
    else '{
      "manage_profile": false, "manage_catalog": false,
      "view_orders": true, "manage_orders": true,
      "manage_labels": true, "manage_quick_replies": false,
      "manage_settings": false, "view_stats": false,
      "manage_agents": false, "reply_customers": true}'::jsonb
  end;
$$;

-- Reject unknown keys / non-boolean values so permissions jsonb can
-- never smuggle a truthy string past cipher_business_can().
create or replace function private.cipher_business_validate_permissions(
  p_permissions jsonb)
returns jsonb
language plpgsql
immutable
set search_path to ''
as $$
declare
  v_key text;
  v_allowed constant text[] := array[
    'manage_profile', 'manage_catalog', 'view_orders', 'manage_orders',
    'manage_labels', 'manage_quick_replies', 'manage_settings',
    'view_stats', 'manage_agents', 'reply_customers'];
begin
  if p_permissions is null then
    return null;
  end if;
  if jsonb_typeof(p_permissions) <> 'object' then
    raise exception 'permissions must be a JSON object' using errcode = '22023';
  end if;
  for v_key in select jsonb_object_keys(p_permissions) loop
    if not (v_key = any (v_allowed)) then
      raise exception 'Unknown business permission: %', v_key
        using errcode = '22023';
    end if;
    if jsonb_typeof(p_permissions -> v_key) <> 'boolean' then
      raise exception 'Business permission % must be boolean', v_key
        using errcode = '22023';
    end if;
  end loop;
  return p_permissions;
end;
$$;

revoke all on function private.cipher_business_role(uuid) from public, anon;
revoke all on function private.cipher_business_is_member(uuid) from public, anon;
revoke all on function private.cipher_business_can(uuid, text) from public, anon;
revoke all on function private.cipher_business_active(uuid) from public, anon;
revoke all on function private.cipher_business_assert_can(uuid, text)
  from public, anon, authenticated;
revoke all on function private.cipher_business_default_permissions(text)
  from public, anon, authenticated;
revoke all on function private.cipher_business_validate_permissions(jsonb)
  from public, anon, authenticated;
-- RLS/storage policies evaluate these as the caller.
grant execute on function private.cipher_business_role(uuid) to authenticated;
grant execute on function private.cipher_business_is_member(uuid) to authenticated;
grant execute on function private.cipher_business_can(uuid, text) to authenticated;
grant execute on function private.cipher_business_active(uuid) to authenticated;

-- -------------------------------------------------------------- triggers

-- Business-verified fields move only for Cipher Admin, on every path.
create or replace function private.cipher_business_guard_verified()
returns trigger
language plpgsql
security definer
set search_path to ''
as $$
begin
  if tg_op = 'INSERT' then
    if new.is_business_verified
       and not (select private.is_cipher_admin()) then
      raise exception 'Only Cipher Admin can verify a business'
        using errcode = '42501';
    end if;
  elsif (new.is_business_verified, new.business_verified_by,
         new.business_verified_at)
        is distinct from
        (old.is_business_verified, old.business_verified_by,
         old.business_verified_at)
        and not (select private.is_cipher_admin()) then
    raise exception 'Only Cipher Admin can verify a business'
      using errcode = '42501';
  end if;
  if tg_op = 'UPDATE' and new.owner_id is distinct from old.owner_id then
    raise exception 'Business owner cannot change' using errcode = '42501';
  end if;
  return new;
end;
$$;
revoke all on function private.cipher_business_guard_verified()
  from public, anon, authenticated;

drop trigger if exists cipher_business_guard_verified
  on public.cipher_business_profiles;
create trigger cipher_business_guard_verified
  before insert or update on public.cipher_business_profiles
  for each row execute function private.cipher_business_guard_verified();

-- The owner always has an explicit active 'owner' agent row, so clients
-- can render one uniform team list.
create or replace function private.cipher_business_seed_owner_agent()
returns trigger
language plpgsql
security definer
set search_path to ''
as $$
begin
  insert into public.cipher_business_agents (
    business_owner_id, agent_id, role, permissions, status, invited_by)
  values (
    new.owner_id, new.owner_id, 'owner',
    private.cipher_business_default_permissions('owner'), 'active',
    new.owner_id)
  on conflict (business_owner_id, agent_id) do update
    set role = 'owner', status = 'active',
        permissions = private.cipher_business_default_permissions('owner');
  insert into public.cipher_business_message_config (business_owner_id)
  values (new.owner_id)
  on conflict (business_owner_id) do nothing;
  return new;
end;
$$;
revoke all on function private.cipher_business_seed_owner_agent()
  from public, anon, authenticated;

drop trigger if exists cipher_business_seed_owner_agent
  on public.cipher_business_profiles;
create trigger cipher_business_seed_owner_agent
  after insert on public.cipher_business_profiles
  for each row execute function private.cipher_business_seed_owner_agent();

-- The owner row cannot be demoted/revoked/deleted while the business
-- exists. Cascade deletes (business/account removal) still pass: by the
-- time the child row is deleted the parent profile row is already gone.
create or replace function private.cipher_business_guard_owner_agent()
returns trigger
language plpgsql
security definer
set search_path to ''
as $$
begin
  if old.role = 'owner'
     and exists (select 1 from public.cipher_business_profiles
                 where owner_id = old.business_owner_id) then
    if tg_op = 'DELETE' then
      raise exception 'Business owner cannot be removed' using errcode = '42501';
    end if;
    if new.role <> 'owner' or new.status <> 'active'
       or new.agent_id is distinct from old.agent_id
       or new.business_owner_id is distinct from old.business_owner_id then
      raise exception 'Business owner row cannot be demoted'
        using errcode = '42501';
    end if;
  end if;
  if tg_op = 'DELETE' then
    return old;
  end if;
  return new;
end;
$$;
revoke all on function private.cipher_business_guard_owner_agent()
  from public, anon, authenticated;

drop trigger if exists cipher_business_guard_owner_agent
  on public.cipher_business_agents;
create trigger cipher_business_guard_owner_agent
  before update or delete on public.cipher_business_agents
  for each row execute function private.cipher_business_guard_owner_agent();

drop trigger if exists cipher_business_profiles_touch
  on public.cipher_business_profiles;
create trigger cipher_business_profiles_touch
  before update on public.cipher_business_profiles
  for each row execute function private.cipher_touch_updated_at();

drop trigger if exists cipher_business_agents_touch
  on public.cipher_business_agents;
create trigger cipher_business_agents_touch
  before update on public.cipher_business_agents
  for each row execute function private.cipher_touch_updated_at();

drop trigger if exists cipher_business_products_touch
  on public.cipher_business_products;
create trigger cipher_business_products_touch
  before update on public.cipher_business_products
  for each row execute function private.cipher_touch_updated_at();

drop trigger if exists cipher_business_orders_touch
  on public.cipher_business_orders;
create trigger cipher_business_orders_touch
  before update on public.cipher_business_orders
  for each row execute function private.cipher_touch_updated_at();

drop trigger if exists cipher_business_quick_replies_touch
  on public.cipher_business_quick_replies;
create trigger cipher_business_quick_replies_touch
  before update on public.cipher_business_quick_replies
  for each row execute function private.cipher_touch_updated_at();

drop trigger if exists cipher_business_message_config_touch
  on public.cipher_business_message_config;
create trigger cipher_business_message_config_touch
  before update on public.cipher_business_message_config
  for each row execute function private.cipher_touch_updated_at();

-- ------------------------------------------------------------------- RLS

alter table public.cipher_business_profiles enable row level security;
alter table public.cipher_business_agents enable row level security;
alter table public.cipher_business_products enable row level security;
alter table public.cipher_business_orders enable row level security;
alter table public.cipher_business_quick_replies enable row level security;
alter table public.cipher_business_message_config enable row level security;
alter table public.cipher_business_chat_labels enable row level security;

-- Profile: any signed-in customer reads an active business; members and
-- Cipher Admin also read an inactive one. Owner creates; owner or an
-- agent with manage_profile updates (verified fields stay admin-only
-- via the guard trigger). No delete policy: deactivate with is_active,
-- so order history is never wiped from the client.
drop policy if exists cipher_business_profiles_read
  on public.cipher_business_profiles;
create policy cipher_business_profiles_read
  on public.cipher_business_profiles
  for select to authenticated
  using (
    is_active
    or owner_id = (select auth.uid())
    or (select private.cipher_business_is_member(owner_id))
    or (select private.is_cipher_admin())
  );
drop policy if exists cipher_business_profiles_insert
  on public.cipher_business_profiles;
create policy cipher_business_profiles_insert
  on public.cipher_business_profiles
  for insert to authenticated
  with check (owner_id = (select auth.uid()) and not is_business_verified);
drop policy if exists cipher_business_profiles_update
  on public.cipher_business_profiles;
create policy cipher_business_profiles_update
  on public.cipher_business_profiles
  for update to authenticated
  using ((select private.cipher_business_can(owner_id, 'manage_profile')))
  with check ((select private.cipher_business_can(owner_id, 'manage_profile')));

-- Agents: self, the owner, manage_agents holders and Cipher Admin read.
-- Writes are RPC-only.
drop policy if exists cipher_business_agents_read
  on public.cipher_business_agents;
create policy cipher_business_agents_read
  on public.cipher_business_agents
  for select to authenticated
  using (
    agent_id = (select auth.uid())
    or business_owner_id = (select auth.uid())
    or (select private.cipher_business_can(business_owner_id, 'manage_agents'))
    or (select private.is_cipher_admin())
  );

-- Catalog: customers see available products of an active business;
-- members/admin see everything. Writes need manage_catalog.
drop policy if exists cipher_business_products_read
  on public.cipher_business_products;
create policy cipher_business_products_read
  on public.cipher_business_products
  for select to authenticated
  using (
    (is_available
      and (select private.cipher_business_active(business_owner_id)))
    or (select private.cipher_business_is_member(business_owner_id))
    or (select private.is_cipher_admin())
  );
drop policy if exists cipher_business_products_insert
  on public.cipher_business_products;
create policy cipher_business_products_insert
  on public.cipher_business_products
  for insert to authenticated
  with check (
    (select private.cipher_business_can(business_owner_id, 'manage_catalog')));
drop policy if exists cipher_business_products_update
  on public.cipher_business_products;
create policy cipher_business_products_update
  on public.cipher_business_products
  for update to authenticated
  using (
    (select private.cipher_business_can(business_owner_id, 'manage_catalog')))
  with check (
    (select private.cipher_business_can(business_owner_id, 'manage_catalog')));
drop policy if exists cipher_business_products_delete
  on public.cipher_business_products;
create policy cipher_business_products_delete
  on public.cipher_business_products
  for delete to authenticated
  using (
    (select private.cipher_business_can(business_owner_id, 'manage_catalog')));

-- Orders: customer reads own; business side needs view_orders or
-- manage_orders; Cipher Admin reads all. Writes are RPC-only.
drop policy if exists cipher_business_orders_read
  on public.cipher_business_orders;
create policy cipher_business_orders_read
  on public.cipher_business_orders
  for select to authenticated
  using (
    customer_id = (select auth.uid())
    or (select private.cipher_business_can(business_owner_id, 'view_orders'))
    or (select private.cipher_business_can(business_owner_id, 'manage_orders'))
    or (select private.is_cipher_admin())
  );

-- Quick replies: members read (any agent may need to send one); writes
-- need manage_quick_replies. Customers never see them.
drop policy if exists cipher_business_quick_replies_read
  on public.cipher_business_quick_replies;
create policy cipher_business_quick_replies_read
  on public.cipher_business_quick_replies
  for select to authenticated
  using ((select private.cipher_business_is_member(business_owner_id)));
drop policy if exists cipher_business_quick_replies_insert
  on public.cipher_business_quick_replies;
create policy cipher_business_quick_replies_insert
  on public.cipher_business_quick_replies
  for insert to authenticated
  with check (
    (select private.cipher_business_can(
      business_owner_id, 'manage_quick_replies')));
drop policy if exists cipher_business_quick_replies_update
  on public.cipher_business_quick_replies;
create policy cipher_business_quick_replies_update
  on public.cipher_business_quick_replies
  for update to authenticated
  using (
    (select private.cipher_business_can(
      business_owner_id, 'manage_quick_replies')))
  with check (
    (select private.cipher_business_can(
      business_owner_id, 'manage_quick_replies')));
drop policy if exists cipher_business_quick_replies_delete
  on public.cipher_business_quick_replies;
create policy cipher_business_quick_replies_delete
  on public.cipher_business_quick_replies
  for delete to authenticated
  using (
    (select private.cipher_business_can(
      business_owner_id, 'manage_quick_replies')));

-- Welcome/away config: members read; writes need manage_settings.
drop policy if exists cipher_business_message_config_read
  on public.cipher_business_message_config;
create policy cipher_business_message_config_read
  on public.cipher_business_message_config
  for select to authenticated
  using ((select private.cipher_business_is_member(business_owner_id)));
drop policy if exists cipher_business_message_config_insert
  on public.cipher_business_message_config;
create policy cipher_business_message_config_insert
  on public.cipher_business_message_config
  for insert to authenticated
  with check (
    (select private.cipher_business_can(business_owner_id, 'manage_settings')));
drop policy if exists cipher_business_message_config_update
  on public.cipher_business_message_config;
create policy cipher_business_message_config_update
  on public.cipher_business_message_config
  for update to authenticated
  using (
    (select private.cipher_business_can(business_owner_id, 'manage_settings')))
  with check (
    (select private.cipher_business_can(business_owner_id, 'manage_settings')));

-- Chat labels: members read; writes are RPC-only so the conversation
-- link is always validated. Customers never see labels about them.
drop policy if exists cipher_business_chat_labels_read
  on public.cipher_business_chat_labels;
create policy cipher_business_chat_labels_read
  on public.cipher_business_chat_labels
  for select to authenticated
  using ((select private.cipher_business_is_member(business_owner_id)));

revoke all on public.cipher_business_profiles from public, anon;
revoke all on public.cipher_business_agents from public, anon;
revoke all on public.cipher_business_products from public, anon;
revoke all on public.cipher_business_orders from public, anon;
revoke all on public.cipher_business_quick_replies from public, anon;
revoke all on public.cipher_business_message_config from public, anon;
revoke all on public.cipher_business_chat_labels from public, anon;
grant select, insert, update on public.cipher_business_profiles to authenticated;
grant select on public.cipher_business_agents to authenticated;
grant select, insert, update, delete
  on public.cipher_business_products to authenticated;
grant select on public.cipher_business_orders to authenticated;
grant select, insert, update, delete
  on public.cipher_business_quick_replies to authenticated;
grant select, insert, update
  on public.cipher_business_message_config to authenticated;
grant select on public.cipher_business_chat_labels to authenticated;

-- ------------------------------------------------------------------ RPCs

-- Create or update a business profile. p_business_owner_id defaults to
-- the caller; an agent with manage_profile may pass the owner's id to
-- edit an existing business, but only the owner can create one.
create or replace function public.cipher_business_upsert_profile(
  p_name text,
  p_description text default null,
  p_category text default null,
  p_address text default null,
  p_website text default null,
  p_hours jsonb default '{}'::jsonb,
  p_is_active boolean default true,
  p_business_owner_id uuid default null
)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_uid uuid := (select auth.uid());
  v_owner uuid := coalesce(p_business_owner_id, (select auth.uid()));
  v_row public.cipher_business_profiles;
begin
  if v_uid is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if exists (select 1 from public.cipher_profiles
             where user_id = v_uid and is_banned) then
    raise exception 'Account is banned' using errcode = '42501';
  end if;
  if nullif(btrim(coalesce(p_name, '')), '') is null then
    raise exception 'Business name is required' using errcode = '22023';
  end if;
  if exists (select 1 from public.cipher_business_profiles
             where owner_id = v_owner) then
    perform private.cipher_business_assert_can(v_owner, 'manage_profile');
  elsif v_owner <> v_uid then
    raise exception 'Only the owner can create this business'
      using errcode = '42501';
  end if;

  insert into public.cipher_business_profiles (
    owner_id, name, description, category, address, website, hours,
    is_active)
  values (
    v_owner, btrim(p_name), nullif(btrim(coalesce(p_description, '')), ''),
    nullif(btrim(coalesce(p_category, '')), ''),
    nullif(btrim(coalesce(p_address, '')), ''),
    nullif(btrim(coalesce(p_website, '')), ''),
    coalesce(p_hours, '{}'::jsonb), coalesce(p_is_active, true))
  on conflict (owner_id) do update set
    name = excluded.name,
    description = excluded.description,
    category = excluded.category,
    address = excluded.address,
    website = excluded.website,
    hours = excluded.hours,
    is_active = excluded.is_active
  returning * into v_row;
  return to_jsonb(v_row);
end;
$$;

-- Customer-facing business view: profile + catalog in one call.
-- Inactive businesses are invisible to non-members (same error as a
-- missing business, so existence is not leaked).
create or replace function public.cipher_business_get(p_business_owner_id uuid)
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_profile public.cipher_business_profiles;
  v_member boolean;
begin
  if (select auth.uid()) is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  select * into v_profile from public.cipher_business_profiles
  where owner_id = p_business_owner_id;
  v_member := private.cipher_business_is_member(p_business_owner_id)
    or (select private.is_cipher_admin());
  if v_profile.owner_id is null
     or (not private.cipher_business_active(p_business_owner_id)
         and not v_member) then
    raise exception 'Business not found' using errcode = 'P0002';
  end if;
  return jsonb_build_object(
    'profile', to_jsonb(v_profile),
    'owner', (
      select jsonb_build_object(
        'user_id', p.user_id, 'username', p.username,
        'discriminator', p.discriminator,
        'display_name', p.display_name, 'avatar_path', p.avatar_path,
        'is_verified', p.is_verified,
        'is_official_label', p.is_official_label)
      from public.cipher_profiles p where p.user_id = p_business_owner_id),
    'my_role', private.cipher_business_role(p_business_owner_id),
    'products', coalesce((
      select jsonb_agg(to_jsonb(pr) order by pr.sort_order, pr.created_at)
      from public.cipher_business_products pr
      where pr.business_owner_id = p_business_owner_id
        and (pr.is_available or v_member)
    ), '[]'::jsonb)
  );
end;
$$;

-- Everything the signed-in user needs to render Business tools: their
-- own business (profile, config, quick replies, team when allowed) and
-- every business they belong to as an agent (including pending invites).
create or replace function public.cipher_business_my_state()
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_uid uuid := (select auth.uid());
begin
  if v_uid is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  return jsonb_build_object(
    'my_business', (
      select to_jsonb(b) from public.cipher_business_profiles b
      where b.owner_id = v_uid),
    'message_config', (
      select to_jsonb(c) from public.cipher_business_message_config c
      where c.business_owner_id = v_uid),
    'quick_replies', coalesce((
      select jsonb_agg(to_jsonb(q) order by q.sort_order, q.created_at)
      from public.cipher_business_quick_replies q
      where q.business_owner_id = v_uid
    ), '[]'::jsonb),
    'my_team', case
      when private.cipher_business_can(v_uid, 'manage_agents')
           or exists (select 1 from public.cipher_business_profiles
                      where owner_id = v_uid)
      then coalesce((
        select jsonb_agg(
          to_jsonb(a) || jsonb_build_object(
            'agent_username', p.username,
            'agent_discriminator', p.discriminator,
            'agent_display_name', p.display_name)
          order by a.created_at)
        from public.cipher_business_agents a
        left join public.cipher_profiles p on p.user_id = a.agent_id
        where a.business_owner_id = v_uid
      ), '[]'::jsonb)
      else '[]'::jsonb
    end,
    'memberships', coalesce((
      select jsonb_agg(
        jsonb_build_object(
          'business_owner_id', a.business_owner_id,
          'business_name', b.name,
          'is_business_verified', b.is_business_verified,
          'role', a.role, 'permissions', a.permissions,
          'status', a.status, 'invited_by', a.invited_by,
          'created_at', a.created_at)
        order by a.created_at)
      from public.cipher_business_agents a
      join public.cipher_business_profiles b
        on b.owner_id = a.business_owner_id
      where a.agent_id = v_uid and a.business_owner_id <> v_uid
    ), '[]'::jsonb)
  );
end;
$$;

create or replace function public.cipher_business_upsert_product(
  p_business_owner_id uuid,
  p_name text,
  p_description text default null,
  p_price numeric default 0,
  p_currency text default 'EGP',
  p_photo_path text default null,
  p_is_available boolean default true,
  p_sort_order integer default 0,
  p_product_id uuid default null
)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_row public.cipher_business_products;
begin
  perform private.cipher_business_assert_can(
    p_business_owner_id, 'manage_catalog');
  if nullif(btrim(coalesce(p_name, '')), '') is null then
    raise exception 'Product name is required' using errcode = '22023';
  end if;
  if p_product_id is null then
    insert into public.cipher_business_products (
      business_owner_id, name, description, price, currency, photo_path,
      is_available, sort_order)
    values (
      p_business_owner_id, btrim(p_name),
      nullif(btrim(coalesce(p_description, '')), ''),
      coalesce(p_price, 0), upper(coalesce(p_currency, 'EGP')),
      nullif(btrim(coalesce(p_photo_path, '')), ''),
      coalesce(p_is_available, true), coalesce(p_sort_order, 0))
    returning * into v_row;
  else
    update public.cipher_business_products set
      name = btrim(p_name),
      description = nullif(btrim(coalesce(p_description, '')), ''),
      price = coalesce(p_price, 0),
      currency = upper(coalesce(p_currency, 'EGP')),
      photo_path = nullif(btrim(coalesce(p_photo_path, '')), ''),
      is_available = coalesce(p_is_available, true),
      sort_order = coalesce(p_sort_order, 0)
    where id = p_product_id and business_owner_id = p_business_owner_id
    returning * into v_row;
    if v_row.id is null then
      raise exception 'Product not found' using errcode = 'P0002';
    end if;
  end if;
  return to_jsonb(v_row);
end;
$$;

create or replace function public.cipher_business_delete_product(
  p_product_id uuid)
returns void
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_owner uuid;
begin
  select business_owner_id into v_owner
  from public.cipher_business_products where id = p_product_id;
  if v_owner is null then
    raise exception 'Product not found' using errcode = 'P0002';
  end if;
  perform private.cipher_business_assert_can(v_owner, 'manage_catalog');
  delete from public.cipher_business_products where id = p_product_id;
end;
$$;

-- Customer places an order. Price/name/currency are snapshotted from the
-- catalog row server-side; the client cannot name its own price.
create or replace function public.cipher_business_create_order(
  p_business_owner_id uuid,
  p_product_id uuid,
  p_quantity integer default 1,
  p_customer_note text default null,
  p_conversation_id uuid default null
)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_uid uuid := (select auth.uid());
  v_product public.cipher_business_products;
  v_row public.cipher_business_orders;
begin
  if v_uid is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if exists (select 1 from public.cipher_profiles
             where user_id = v_uid and is_banned) then
    raise exception 'Account is banned' using errcode = '42501';
  end if;
  if v_uid = p_business_owner_id then
    raise exception 'You cannot order from your own business'
      using errcode = '22023';
  end if;
  if not private.cipher_business_active(p_business_owner_id) then
    raise exception 'Business not found' using errcode = 'P0002';
  end if;
  select * into v_product from public.cipher_business_products
  where id = p_product_id
    and business_owner_id = p_business_owner_id
    and is_available
  for share;
  if v_product.id is null then
    raise exception 'Product not available' using errcode = 'P0002';
  end if;
  if p_conversation_id is not null and not (
    exists (select 1 from public.cipher_conversations c
            where c.id = p_conversation_id and c.kind = 'direct')
    and exists (select 1 from public.cipher_conversation_members m
                where m.conversation_id = p_conversation_id
                  and m.user_id = v_uid)
    and exists (select 1 from public.cipher_conversation_members m
                where m.conversation_id = p_conversation_id
                  and m.user_id = p_business_owner_id)
  ) then
    raise exception 'Conversation does not match this business'
      using errcode = '22023';
  end if;

  insert into public.cipher_business_orders (
    business_owner_id, customer_id, product_id, product_name, unit_price,
    currency, quantity, customer_note, conversation_id)
  values (
    p_business_owner_id, v_uid, v_product.id, v_product.name,
    v_product.price, v_product.currency, coalesce(p_quantity, 1),
    nullif(btrim(coalesce(p_customer_note, '')), ''), p_conversation_id)
  returning * into v_row;
  return to_jsonb(v_row);
end;
$$;

-- Status machine: new -> confirmed -> paid -> delivered; cancelled is
-- reachable from any non-terminal state. The business side needs
-- manage_orders; the customer may only cancel a still-'new' order.
-- 'paid' is a business-side bookkeeping mark only: no money moves
-- through Cipher for catalog orders in this slice.
create or replace function public.cipher_business_set_order_status(
  p_order_id uuid,
  p_status text
)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_uid uuid := (select auth.uid());
  v_order public.cipher_business_orders;
  v_allowed boolean;
begin
  select * into v_order from public.cipher_business_orders
  where id = p_order_id for update;
  if v_order.id is null then
    raise exception 'Order not found' using errcode = 'P0002';
  end if;
  if private.cipher_business_can(v_order.business_owner_id, 'manage_orders') then
    v_allowed := (v_order.status, p_status) in (
      ('new', 'confirmed'), ('new', 'cancelled'),
      ('confirmed', 'paid'), ('confirmed', 'cancelled'),
      ('paid', 'delivered'), ('paid', 'cancelled'));
  elsif v_order.customer_id = v_uid then
    v_allowed := v_order.status = 'new' and p_status = 'cancelled';
  else
    raise exception 'Business permission required: manage_orders'
      using errcode = '42501';
  end if;
  if not coalesce(v_allowed, false) then
    raise exception 'Order cannot move from % to %', v_order.status, p_status
      using errcode = '22023';
  end if;
  update public.cipher_business_orders set
    status = p_status,
    status_updated_by = v_uid,
    status_updated_at = now()
  where id = p_order_id
  returning * into v_order;
  return to_jsonb(v_order);
end;
$$;

-- Business side (view_orders/manage_orders) lists all orders; anyone
-- else listing a business gets only their own orders with it.
create or replace function public.cipher_business_list_orders(
  p_business_owner_id uuid default null,
  p_status text default null,
  p_limit integer default 50
)
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_uid uuid := (select auth.uid());
  v_owner uuid := coalesce(p_business_owner_id, (select auth.uid()));
  v_business_side boolean;
begin
  if v_uid is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  v_business_side :=
    private.cipher_business_can(v_owner, 'view_orders')
    or private.cipher_business_can(v_owner, 'manage_orders');
  return coalesce((
    select jsonb_agg(
      to_jsonb(o) || jsonb_build_object(
        'customer_username', cp.username,
        'customer_discriminator', cp.discriminator,
        'customer_display_name', cp.display_name)
      order by o.created_at desc)
    from (
      select * from public.cipher_business_orders
      where business_owner_id = v_owner
        and (p_status is null or status = p_status)
        and (v_business_side or customer_id = v_uid)
      order by created_at desc
      limit least(greatest(coalesce(p_limit, 50), 1), 200)
    ) o
    left join public.cipher_profiles cp on cp.user_id = o.customer_id
  ), '[]'::jsonb);
end;
$$;

create or replace function public.cipher_business_upsert_quick_reply(
  p_business_owner_id uuid,
  p_shortcut text,
  p_body text,
  p_title text default null,
  p_sort_order integer default 0,
  p_quick_reply_id uuid default null
)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_row public.cipher_business_quick_replies;
begin
  perform private.cipher_business_assert_can(
    p_business_owner_id, 'manage_quick_replies');
  if p_quick_reply_id is null then
    insert into public.cipher_business_quick_replies (
      business_owner_id, shortcut, title, body, sort_order)
    values (
      p_business_owner_id, btrim(p_shortcut),
      nullif(btrim(coalesce(p_title, '')), ''), p_body,
      coalesce(p_sort_order, 0))
    returning * into v_row;
  else
    update public.cipher_business_quick_replies set
      shortcut = btrim(p_shortcut),
      title = nullif(btrim(coalesce(p_title, '')), ''),
      body = p_body,
      sort_order = coalesce(p_sort_order, 0)
    where id = p_quick_reply_id
      and business_owner_id = p_business_owner_id
    returning * into v_row;
    if v_row.id is null then
      raise exception 'Quick reply not found' using errcode = 'P0002';
    end if;
  end if;
  return to_jsonb(v_row);
end;
$$;

create or replace function public.cipher_business_delete_quick_reply(
  p_quick_reply_id uuid)
returns void
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_owner uuid;
begin
  select business_owner_id into v_owner
  from public.cipher_business_quick_replies where id = p_quick_reply_id;
  if v_owner is null then
    raise exception 'Quick reply not found' using errcode = 'P0002';
  end if;
  perform private.cipher_business_assert_can(v_owner, 'manage_quick_replies');
  delete from public.cipher_business_quick_replies where id = p_quick_reply_id;
end;
$$;

create or replace function public.cipher_business_set_message_config(
  p_business_owner_id uuid,
  p_welcome_enabled boolean,
  p_welcome_message text default null,
  p_away_enabled boolean default false,
  p_away_message text default null,
  p_away_schedule jsonb default null
)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_row public.cipher_business_message_config;
begin
  perform private.cipher_business_assert_can(
    p_business_owner_id, 'manage_settings');
  insert into public.cipher_business_message_config (
    business_owner_id, welcome_enabled, welcome_message, away_enabled,
    away_message, away_schedule)
  values (
    p_business_owner_id, coalesce(p_welcome_enabled, false),
    nullif(btrim(coalesce(p_welcome_message, '')), ''),
    coalesce(p_away_enabled, false),
    nullif(btrim(coalesce(p_away_message, '')), ''), p_away_schedule)
  on conflict (business_owner_id) do update set
    welcome_enabled = excluded.welcome_enabled,
    welcome_message = excluded.welcome_message,
    away_enabled = excluded.away_enabled,
    away_message = excluded.away_message,
    away_schedule = excluded.away_schedule
  returning * into v_row;
  return to_jsonb(v_row);
end;
$$;

-- Labels attach to a conversation the business owner takes part in
-- (typically the direct chat with the customer). An agent with
-- manage_labels can label it without being a conversation member --
-- the label is business data, not chat access.
create or replace function public.cipher_business_set_chat_label(
  p_business_owner_id uuid,
  p_conversation_id uuid,
  p_label_key text,
  p_custom_label text default null,
  p_customer_id uuid default null
)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_row public.cipher_business_chat_labels;
  v_custom text := case
    when p_label_key = 'custom'
      then nullif(btrim(coalesce(p_custom_label, '')), '')
    else null end;
begin
  perform private.cipher_business_assert_can(
    p_business_owner_id, 'manage_labels');
  if p_label_key not in ('new_customer', 'order', 'paid', 'follow_up', 'custom') then
    raise exception 'Unknown chat label: %', p_label_key using errcode = '22023';
  end if;
  if p_label_key = 'custom' and v_custom is null then
    raise exception 'Custom label text is required' using errcode = '22023';
  end if;
  if not exists (
    select 1 from public.cipher_conversation_members m
    where m.conversation_id = p_conversation_id
      and m.user_id = p_business_owner_id
  ) then
    raise exception 'Conversation does not belong to this business'
      using errcode = '22023';
  end if;
  insert into public.cipher_business_chat_labels (
    business_owner_id, conversation_id, customer_id, label_key,
    custom_label, created_by)
  values (
    p_business_owner_id, p_conversation_id, p_customer_id, p_label_key,
    v_custom, (select auth.uid()))
  on conflict do nothing
  returning * into v_row;
  if v_row.id is null then
    select * into v_row from public.cipher_business_chat_labels
    where business_owner_id = p_business_owner_id
      and conversation_id = p_conversation_id
      and label_key = p_label_key
      and coalesce(lower(btrim(custom_label)), '')
          = coalesce(lower(v_custom), '');
  end if;
  return to_jsonb(v_row);
end;
$$;

create or replace function public.cipher_business_remove_chat_label(
  p_business_owner_id uuid,
  p_conversation_id uuid,
  p_label_key text,
  p_custom_label text default null
)
returns void
language plpgsql
security definer
set search_path to ''
as $$
begin
  perform private.cipher_business_assert_can(
    p_business_owner_id, 'manage_labels');
  delete from public.cipher_business_chat_labels
  where business_owner_id = p_business_owner_id
    and conversation_id = p_conversation_id
    and label_key = p_label_key
    and coalesce(lower(btrim(custom_label)), '')
        = coalesce(lower(nullif(btrim(coalesce(p_custom_label, '')), '')), '');
end;
$$;

create or replace function public.cipher_business_list_chat_labels(
  p_business_owner_id uuid default null,
  p_conversation_id uuid default null
)
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_owner uuid := coalesce(p_business_owner_id, (select auth.uid()));
begin
  if not private.cipher_business_is_member(v_owner) then
    raise exception 'Business membership required' using errcode = '42501';
  end if;
  return coalesce((
    select jsonb_agg(to_jsonb(l) order by l.created_at)
    from public.cipher_business_chat_labels l
    where l.business_owner_id = v_owner
      and (p_conversation_id is null
           or l.conversation_id = p_conversation_id)
  ), '[]'::jsonb);
end;
$$;

-- ------------------------------------------------------------ agent RPCs

create or replace function public.cipher_business_invite_agent(
  p_business_owner_id uuid,
  p_agent_id uuid,
  p_role text default 'agent',
  p_permissions jsonb default null
)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_uid uuid := (select auth.uid());
  v_existing public.cipher_business_agents;
  v_row public.cipher_business_agents;
  v_permissions jsonb;
begin
  perform private.cipher_business_assert_can(
    p_business_owner_id, 'manage_agents');
  if p_role not in ('admin', 'agent') then
    raise exception 'Agent role must be admin or agent' using errcode = '22023';
  end if;
  if p_role = 'admin' and v_uid <> p_business_owner_id then
    raise exception 'Only the business owner can grant the admin role'
      using errcode = '42501';
  end if;
  if p_agent_id = p_business_owner_id then
    raise exception 'The owner is already on the team' using errcode = '22023';
  end if;
  if not exists (select 1 from public.cipher_profiles
                 where user_id = p_agent_id and not is_banned) then
    raise exception 'Agent account not found' using errcode = 'P0002';
  end if;
  v_permissions := coalesce(
    private.cipher_business_validate_permissions(p_permissions),
    private.cipher_business_default_permissions(p_role));

  select * into v_existing from public.cipher_business_agents
  where business_owner_id = p_business_owner_id and agent_id = p_agent_id
  for update;
  if v_existing.id is not null and v_existing.status = 'active' then
    raise exception 'Already an active agent of this business'
      using errcode = '22023';
  end if;
  insert into public.cipher_business_agents (
    business_owner_id, agent_id, role, permissions, status, invited_by)
  values (
    p_business_owner_id, p_agent_id, p_role, v_permissions, 'invited', v_uid)
  on conflict (business_owner_id, agent_id) do update set
    role = excluded.role,
    permissions = excluded.permissions,
    status = 'invited',
    invited_by = excluded.invited_by
  returning * into v_row;
  return to_jsonb(v_row);
end;
$$;

create or replace function public.cipher_business_respond_agent_invite(
  p_business_owner_id uuid,
  p_accept boolean
)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_row public.cipher_business_agents;
begin
  update public.cipher_business_agents set
    status = case when coalesce(p_accept, false) then 'active'
                  else 'declined' end
  where business_owner_id = p_business_owner_id
    and agent_id = (select auth.uid())
    and status = 'invited'
  returning * into v_row;
  if v_row.id is null then
    raise exception 'No pending invite for this business'
      using errcode = 'P0002';
  end if;
  return to_jsonb(v_row);
end;
$$;

-- Change role/permissions/status of an existing agent. Only the owner
-- can grant or revoke the admin role; nobody can touch the owner row
-- (guard trigger backs this up).
create or replace function public.cipher_business_update_agent(
  p_business_owner_id uuid,
  p_agent_id uuid,
  p_role text default null,
  p_permissions jsonb default null,
  p_status text default null
)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_uid uuid := (select auth.uid());
  v_existing public.cipher_business_agents;
  v_row public.cipher_business_agents;
begin
  perform private.cipher_business_assert_can(
    p_business_owner_id, 'manage_agents');
  select * into v_existing from public.cipher_business_agents
  where business_owner_id = p_business_owner_id and agent_id = p_agent_id
  for update;
  if v_existing.id is null then
    raise exception 'Agent not found' using errcode = 'P0002';
  end if;
  if v_existing.role = 'owner' then
    raise exception 'Business owner cannot be changed' using errcode = '42501';
  end if;
  if p_role is not null and p_role not in ('admin', 'agent') then
    raise exception 'Agent role must be admin or agent' using errcode = '22023';
  end if;
  if v_existing.role = 'admin' and v_uid <> p_business_owner_id then
    raise exception 'Only the business owner can change an admin agent'
      using errcode = '42501';
  end if;
  if p_role = 'admin' and v_uid <> p_business_owner_id then
    raise exception 'Only the business owner can grant the admin role'
      using errcode = '42501';
  end if;
  if p_status is not null and p_status not in ('active', 'revoked') then
    raise exception 'Agent status must be active or revoked'
      using errcode = '22023';
  end if;
  update public.cipher_business_agents set
    role = coalesce(p_role, role),
    permissions = coalesce(
      private.cipher_business_validate_permissions(p_permissions),
      permissions),
    status = coalesce(p_status, status)
  where id = v_existing.id
  returning * into v_row;
  return to_jsonb(v_row);
end;
$$;

create or replace function public.cipher_business_remove_agent(
  p_business_owner_id uuid,
  p_agent_id uuid
)
returns void
language plpgsql
security definer
set search_path to ''
as $$
begin
  perform private.cipher_business_assert_can(
    p_business_owner_id, 'manage_agents');
  update public.cipher_business_agents set status = 'revoked'
  where business_owner_id = p_business_owner_id
    and agent_id = p_agent_id
    and role <> 'owner';
  if not found then
    raise exception 'Agent not found' using errcode = 'P0002';
  end if;
end;
$$;

-- An agent leaves on their own; no permission needed beyond being the
-- agent row's subject.
create or replace function public.cipher_business_leave_agent(
  p_business_owner_id uuid
)
returns void
language plpgsql
security definer
set search_path to ''
as $$
begin
  update public.cipher_business_agents set status = 'revoked'
  where business_owner_id = p_business_owner_id
    and agent_id = (select auth.uid())
    and role <> 'owner'
    and status in ('invited', 'active');
  if not found then
    raise exception 'No agent membership for this business'
      using errcode = 'P0002';
  end if;
end;
$$;

-- ----------------------------------------------------------------- stats

-- Honest metadata stats. Messages are counted from cipher_messages
-- rows in DIRECT conversations the owner belongs to: received =
-- sender is not the owner, replies = sender is the owner. Ciphertext
-- is never read, group chats are excluded, and agent-account messages
-- are not attributed to the business (agents chat as themselves).
create or replace function public.cipher_business_stats(
  p_business_owner_id uuid default null,
  p_days integer default 30
)
returns jsonb
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_owner uuid := coalesce(p_business_owner_id, (select auth.uid()));
  v_days integer := least(greatest(coalesce(p_days, 30), 1), 365);
  v_since timestamptz := now() - make_interval(days => v_days);
begin
  perform private.cipher_business_assert_can(v_owner, 'view_stats');
  return jsonb_build_object(
    'business_owner_id', v_owner,
    'days', v_days,
    'since', v_since,
    'messages_received', (
      select count(*) from public.cipher_messages m
      join public.cipher_conversations c on c.id = m.conversation_id
      join public.cipher_conversation_members cm
        on cm.conversation_id = c.id and cm.user_id = v_owner
      where c.kind = 'direct' and m.sender_id <> v_owner
        and m.sent_at >= v_since),
    'replies_sent', (
      select count(*) from public.cipher_messages m
      join public.cipher_conversations c on c.id = m.conversation_id
      join public.cipher_conversation_members cm
        on cm.conversation_id = c.id and cm.user_id = v_owner
      where c.kind = 'direct' and m.sender_id = v_owner
        and m.sent_at >= v_since),
    'distinct_customers_messaged', (
      select count(distinct m.sender_id) from public.cipher_messages m
      join public.cipher_conversations c on c.id = m.conversation_id
      join public.cipher_conversation_members cm
        on cm.conversation_id = c.id and cm.user_id = v_owner
      where c.kind = 'direct' and m.sender_id <> v_owner
        and m.sent_at >= v_since),
    'orders_total', (
      select count(*) from public.cipher_business_orders o
      where o.business_owner_id = v_owner and o.created_at >= v_since),
    'orders_by_status', coalesce((
      select jsonb_object_agg(s.status, s.n) from (
        select status, count(*) as n
        from public.cipher_business_orders
        where business_owner_id = v_owner and created_at >= v_since
        group by status
      ) s
    ), '{}'::jsonb),
    'orders_all_time', (
      select count(*) from public.cipher_business_orders o
      where o.business_owner_id = v_owner),
    -- Bookkeeping value of paid/delivered orders per currency; this is
    -- what the business marked paid, not money Cipher processed.
    'paid_value_by_currency', coalesce((
      select jsonb_object_agg(s.currency, s.total) from (
        select currency, sum(total_price) as total
        from public.cipher_business_orders
        where business_owner_id = v_owner
          and status in ('paid', 'delivered')
          and created_at >= v_since
        group by currency
      ) s
    ), '{}'::jsonb),
    'products_total', (
      select count(*) from public.cipher_business_products
      where business_owner_id = v_owner),
    'products_available', (
      select count(*) from public.cipher_business_products
      where business_owner_id = v_owner and is_available),
    'chat_labels', (
      select count(*) from public.cipher_business_chat_labels
      where business_owner_id = v_owner),
    'quick_replies', (
      select count(*) from public.cipher_business_quick_replies
      where business_owner_id = v_owner),
    'agents_active', (
      select count(*) from public.cipher_business_agents
      where business_owner_id = v_owner and status = 'active'
        and role <> 'owner')
  );
end;
$$;

-- ------------------------------------------------------------- admin RPCs

-- Cipher Admin only, reusing the existing admin check and grant guard
-- (a non-official admin cannot verify their own business).
create or replace function public.cipher_admin_set_business_verified(
  p_business_owner_id uuid,
  p_verified boolean
)
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_row public.cipher_business_profiles;
begin
  perform private.cipher_assert_grant_allowed(p_business_owner_id);
  update public.cipher_business_profiles set
    is_business_verified = coalesce(p_verified, false),
    business_verified_by = case when coalesce(p_verified, false)
      then (select auth.uid()) else null end,
    business_verified_at = case when coalesce(p_verified, false)
      then now() else null end
  where owner_id = p_business_owner_id
  returning * into v_row;
  if v_row.owner_id is null then
    raise exception 'Business not found' using errcode = 'P0002';
  end if;
  return to_jsonb(v_row);
end;
$$;

create or replace function public.cipher_admin_list_businesses(
  p_search text default null,
  p_limit integer default 50
)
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
    select jsonb_agg(row_data order by created_at desc) from (
      select
        to_jsonb(b) || jsonb_build_object(
          'owner_username', p.username,
          'owner_discriminator', p.discriminator,
          'owner_display_name', p.display_name,
          'owner_is_verified', p.is_verified,
          'owner_is_official_label', p.is_official_label,
          'products_count', (
            select count(*) from public.cipher_business_products pr
            where pr.business_owner_id = b.owner_id),
          'orders_count', (
            select count(*) from public.cipher_business_orders o
            where o.business_owner_id = b.owner_id),
          'agents_active', (
            select count(*) from public.cipher_business_agents a
            where a.business_owner_id = b.owner_id
              and a.status = 'active' and a.role <> 'owner')
        ) as row_data,
        b.created_at
      from public.cipher_business_profiles b
      join public.cipher_profiles p on p.user_id = b.owner_id
      where p_search is null
        or b.name ilike '%' || p_search || '%'
        or p.username ilike '%' || p_search || '%'
        or coalesce(p.display_name, '') ilike '%' || p_search || '%'
      order by b.created_at desc
      limit least(greatest(coalesce(p_limit, 50), 1), 200)
    ) s
  ), '[]'::jsonb);
end;
$$;

-- ------------------------------------------------------------ RPC grants

revoke all on function public.cipher_business_upsert_profile(
  text, text, text, text, text, jsonb, boolean, uuid) from public, anon;
revoke all on function public.cipher_business_get(uuid) from public, anon;
revoke all on function public.cipher_business_my_state() from public, anon;
revoke all on function public.cipher_business_upsert_product(
  uuid, text, text, numeric, text, text, boolean, integer, uuid)
  from public, anon;
revoke all on function public.cipher_business_delete_product(uuid)
  from public, anon;
revoke all on function public.cipher_business_create_order(
  uuid, uuid, integer, text, uuid) from public, anon;
revoke all on function public.cipher_business_set_order_status(uuid, text)
  from public, anon;
revoke all on function public.cipher_business_list_orders(uuid, text, integer)
  from public, anon;
revoke all on function public.cipher_business_upsert_quick_reply(
  uuid, text, text, text, integer, uuid) from public, anon;
revoke all on function public.cipher_business_delete_quick_reply(uuid)
  from public, anon;
revoke all on function public.cipher_business_set_message_config(
  uuid, boolean, text, boolean, text, jsonb) from public, anon;
revoke all on function public.cipher_business_set_chat_label(
  uuid, uuid, text, text, uuid) from public, anon;
revoke all on function public.cipher_business_remove_chat_label(
  uuid, uuid, text, text) from public, anon;
revoke all on function public.cipher_business_list_chat_labels(uuid, uuid)
  from public, anon;
revoke all on function public.cipher_business_invite_agent(
  uuid, uuid, text, jsonb) from public, anon;
revoke all on function public.cipher_business_respond_agent_invite(uuid, boolean)
  from public, anon;
revoke all on function public.cipher_business_update_agent(
  uuid, uuid, text, jsonb, text) from public, anon;
revoke all on function public.cipher_business_remove_agent(uuid, uuid)
  from public, anon;
revoke all on function public.cipher_business_leave_agent(uuid)
  from public, anon;
revoke all on function public.cipher_business_stats(uuid, integer)
  from public, anon;
revoke all on function public.cipher_admin_set_business_verified(uuid, boolean)
  from public, anon;
revoke all on function public.cipher_admin_list_businesses(text, integer)
  from public, anon;

grant execute on function public.cipher_business_upsert_profile(
  text, text, text, text, text, jsonb, boolean, uuid) to authenticated;
grant execute on function public.cipher_business_get(uuid) to authenticated;
grant execute on function public.cipher_business_my_state() to authenticated;
grant execute on function public.cipher_business_upsert_product(
  uuid, text, text, numeric, text, text, boolean, integer, uuid)
  to authenticated;
grant execute on function public.cipher_business_delete_product(uuid)
  to authenticated;
grant execute on function public.cipher_business_create_order(
  uuid, uuid, integer, text, uuid) to authenticated;
grant execute on function public.cipher_business_set_order_status(uuid, text)
  to authenticated;
grant execute on function public.cipher_business_list_orders(uuid, text, integer)
  to authenticated;
grant execute on function public.cipher_business_upsert_quick_reply(
  uuid, text, text, text, integer, uuid) to authenticated;
grant execute on function public.cipher_business_delete_quick_reply(uuid)
  to authenticated;
grant execute on function public.cipher_business_set_message_config(
  uuid, boolean, text, boolean, text, jsonb) to authenticated;
grant execute on function public.cipher_business_set_chat_label(
  uuid, uuid, text, text, uuid) to authenticated;
grant execute on function public.cipher_business_remove_chat_label(
  uuid, uuid, text, text) to authenticated;
grant execute on function public.cipher_business_list_chat_labels(uuid, uuid)
  to authenticated;
grant execute on function public.cipher_business_invite_agent(
  uuid, uuid, text, jsonb) to authenticated;
grant execute on function public.cipher_business_respond_agent_invite(uuid, boolean)
  to authenticated;
grant execute on function public.cipher_business_update_agent(
  uuid, uuid, text, jsonb, text) to authenticated;
grant execute on function public.cipher_business_remove_agent(uuid, uuid)
  to authenticated;
grant execute on function public.cipher_business_leave_agent(uuid)
  to authenticated;
grant execute on function public.cipher_business_stats(uuid, integer)
  to authenticated;
grant execute on function public.cipher_admin_set_business_verified(uuid, boolean)
  to authenticated;
grant execute on function public.cipher_admin_list_businesses(text, integer)
  to authenticated;

-- ------------------------------------------------- catalog photo storage

-- Public bucket, same posture as cipher-avatars / cipher-announcements:
-- catalog photos are meant to be seen by every customer. Writes require
-- manage_catalog for the business whose folder the path starts with.
insert into storage.buckets (id, name, public, file_size_limit,
  allowed_mime_types)
values (
  'cipher-business-media', 'cipher-business-media', true, 10485760,
  array['image/jpeg', 'image/png', 'image/webp'])
on conflict (id) do nothing;

drop policy if exists cipher_business_media_read on storage.objects;
create policy cipher_business_media_read
  on storage.objects
  for select to anon, authenticated
  using (bucket_id = 'cipher-business-media');

drop policy if exists cipher_business_media_insert on storage.objects;
create policy cipher_business_media_insert
  on storage.objects
  for insert to authenticated
  with check (
    bucket_id = 'cipher-business-media'
    and (select private.cipher_business_can(
      private.cipher_uuid_or_null((storage.foldername(name))[1]),
      'manage_catalog'))
  );

drop policy if exists cipher_business_media_update on storage.objects;
create policy cipher_business_media_update
  on storage.objects
  for update to authenticated
  using (
    bucket_id = 'cipher-business-media'
    and (select private.cipher_business_can(
      private.cipher_uuid_or_null((storage.foldername(name))[1]),
      'manage_catalog'))
  )
  with check (
    bucket_id = 'cipher-business-media'
    and (select private.cipher_business_can(
      private.cipher_uuid_or_null((storage.foldername(name))[1]),
      'manage_catalog'))
  );

drop policy if exists cipher_business_media_delete on storage.objects;
create policy cipher_business_media_delete
  on storage.objects
  for delete to authenticated
  using (
    bucket_id = 'cipher-business-media'
    and (select private.cipher_business_can(
      private.cipher_uuid_or_null((storage.foldername(name))[1]),
      'manage_catalog'))
  );

-- -------------------------------------------------------------- realtime

-- Live order/team/catalog updates for owner, agents and customers.
-- RLS still decides who receives each row.
do $$
declare
  v_table text;
begin
  foreach v_table in array array[
    'cipher_business_profiles', 'cipher_business_products',
    'cipher_business_orders', 'cipher_business_agents',
    'cipher_business_chat_labels']
  loop
    if not exists (
      select 1 from pg_publication_tables
      where pubname = 'supabase_realtime'
        and schemaname = 'public' and tablename = v_table
    ) then
      execute format(
        'alter publication supabase_realtime add table public.%I', v_table);
    end if;
  end loop;
end;
$$;
