-- Cipher 8.38.5 item 10 (supersedes generic): Kashier real payments for
-- Paid backup + supporter badges, PayPal as a second provider routed to
-- the owner's PayPal account once credentials exist. Admin grants are
-- preserved untouched. No fake success: an order activates only from the
-- cipher-payments Edge Function after provider signature verification +
-- amount/currency match, via private.cipher_apply_payment_result below
-- (service-role only). Prices are NOT invented here: products start
-- inactive with amount 0 until the owner/admin sets real EGP prices.

create table if not exists public.cipher_payment_products (
  sku text primary key,
  kind text not null check (kind in ('paid_backup','supporter_badge')),
  badge text check (badge in ('boost','star','planet','sun')),
  duration_days integer check (duration_days is null or duration_days > 0),
  amount_minor integer not null default 0 check (amount_minor >= 0),
  currency text not null default 'EGP' check (currency in ('EGP','USD')),
  active boolean not null default false,
  updated_at timestamptz not null default now()
);
insert into public.cipher_payment_products(sku, kind, badge, duration_days) values
  ('paid_backup_30d','paid_backup',null,30),
  ('paid_backup_365d','paid_backup',null,365),
  ('badge_boost_30d','supporter_badge','boost',30),
  ('badge_star_30d','supporter_badge','star',30),
  ('badge_planet_30d','supporter_badge','planet',30),
  ('badge_sun_30d','supporter_badge','sun',30)
on conflict (sku) do nothing;
alter table public.cipher_payment_products enable row level security;
drop policy if exists cipher_payment_products_read_active on public.cipher_payment_products;
create policy cipher_payment_products_read_active on public.cipher_payment_products
  for select to authenticated using (active);

create table if not exists public.cipher_payment_orders (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references public.cipher_profiles(user_id) on delete cascade,
  provider text not null check (provider in ('kashier','paypal')),
  sku text not null references public.cipher_payment_products(sku),
  amount_minor integer not null check (amount_minor > 0),
  currency text not null,
  status text not null default 'pending'
    check (status in ('pending','paid','failed','review','expired')),
  provider_order_id text,
  provider_txn_id text,
  idempotency_key text not null,
  raw_status text,
  created_at timestamptz not null default now(),
  paid_at timestamptz,
  unique (user_id, idempotency_key)
);
create unique index if not exists cipher_payment_orders_provider_txn_idx
  on public.cipher_payment_orders(provider, provider_txn_id)
  where provider_txn_id is not null;
create index if not exists cipher_payment_orders_user_idx
  on public.cipher_payment_orders(user_id, created_at desc);
alter table public.cipher_payment_orders enable row level security;
drop policy if exists cipher_payment_orders_read_own on public.cipher_payment_orders;
create policy cipher_payment_orders_read_own on public.cipher_payment_orders
  for select to authenticated using (user_id = (select auth.uid()));
-- No write policies: orders via RPC, results via service-role function.

create or replace function public.cipher_admin_set_payment_product(
  p_sku text, p_amount_minor integer, p_currency text, p_active boolean)
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare v_me uuid := (select auth.uid());
begin
  if v_me is null or not exists (
    select 1 from public.cipher_profiles where user_id = v_me and coalesce(is_admin, false)) then
    raise exception 'admin only' using errcode = '42501';
  end if;
  if p_amount_minor < 0 or p_currency not in ('EGP','USD') then
    raise exception 'invalid price' using errcode = '22023';
  end if;
  update public.cipher_payment_products
     set amount_minor = p_amount_minor, currency = p_currency,
         active = p_active and p_amount_minor > 0, updated_at = now()
   where sku = p_sku;
  if not found then raise exception 'unknown sku' using errcode = '22023'; end if;
  return (select to_jsonb(p) from public.cipher_payment_products p where sku = p_sku);
end;
$$;

create or replace function public.cipher_create_payment_order(
  p_sku text, p_provider text, p_idempotency_key text)
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare
  v_me uuid := (select auth.uid());
  v_product public.cipher_payment_products%rowtype;
  v_order public.cipher_payment_orders%rowtype;
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  if p_provider not in ('kashier','paypal') then
    raise exception 'unknown provider' using errcode = '22023';
  end if;
  if p_idempotency_key is null or length(p_idempotency_key) < 8 then
    raise exception 'idempotency key required' using errcode = '22023';
  end if;
  select * into v_order from public.cipher_payment_orders
   where user_id = v_me and idempotency_key = p_idempotency_key;
  if found then return to_jsonb(v_order); end if;
  select * into v_product from public.cipher_payment_products where sku = p_sku;
  if not found or not v_product.active or v_product.amount_minor <= 0 then
    raise exception 'product_not_configured' using errcode = '22023';
  end if;
  if exists (select 1 from public.cipher_profiles
              where user_id = v_me and coalesce(is_banned, false)) then
    raise exception 'account banned' using errcode = '42501';
  end if;
  insert into public.cipher_payment_orders(
    user_id, provider, sku, amount_minor, currency, idempotency_key)
  values (v_me, p_provider, p_sku, v_product.amount_minor,
          v_product.currency, p_idempotency_key)
  returning * into v_order;
  return to_jsonb(v_order);
end;
$$;

-- Service-role only (Edge Function after signature verification).
-- Idempotent: a paid order never re-activates; amount/currency mismatch
-- goes to 'review' and activates nothing.
create or replace function private.cipher_apply_payment_result(
  p_order_id uuid, p_provider text, p_provider_txn_id text,
  p_amount_minor integer, p_currency text, p_success boolean, p_raw_status text)
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare
  v_order public.cipher_payment_orders%rowtype;
  v_product public.cipher_payment_products%rowtype;
begin
  select * into v_order from public.cipher_payment_orders
   where id = p_order_id for update;
  if not found then raise exception 'unknown order' using errcode = '22023'; end if;
  if v_order.provider <> p_provider then
    raise exception 'provider mismatch' using errcode = '22023';
  end if;
  if v_order.status = 'paid' then
    return jsonb_build_object('status','paid','idempotent',true);
  end if;
  if not p_success then
    update public.cipher_payment_orders
       set status = 'failed', provider_txn_id = coalesce(p_provider_txn_id, provider_txn_id),
           raw_status = p_raw_status
     where id = v_order.id;
    return jsonb_build_object('status','failed','idempotent',false);
  end if;
  if p_amount_minor <> v_order.amount_minor or upper(p_currency) <> v_order.currency then
    update public.cipher_payment_orders
       set status = 'review', provider_txn_id = coalesce(p_provider_txn_id, provider_txn_id),
           raw_status = p_raw_status
     where id = v_order.id;
    return jsonb_build_object('status','review','reason','amount_currency_mismatch');
  end if;
  select * into v_product from public.cipher_payment_products where sku = v_order.sku;
  update public.cipher_payment_orders
     set status = 'paid', paid_at = now(),
         provider_txn_id = coalesce(p_provider_txn_id, provider_txn_id),
         raw_status = p_raw_status
   where id = v_order.id;
  if v_product.kind = 'paid_backup' then
    insert into public.cipher_backup_plans(user_id, plan, granted_by, updated_at)
    values (v_order.user_id, 'paid_granted', null, now())
    on conflict (user_id) do update
      set plan = 'paid_granted', granted_by = null, updated_at = now();
  else
    insert into public.cipher_supporter_badges(user_id, badge, expires_at, granted_by, updated_at, featured)
    values (v_order.user_id, v_product.badge,
            case when v_product.duration_days is null then null
                 else now() + make_interval(days => v_product.duration_days) end,
            null, now(),
            not exists (select 1 from public.cipher_supporter_badges
                         where user_id = v_order.user_id and featured
                           and (expires_at is null or expires_at > now())))
    on conflict (user_id, badge) do update
      set expires_at = case
            when public.cipher_supporter_badges.expires_at is null then null
            when v_product.duration_days is null then null
            else greatest(public.cipher_supporter_badges.expires_at, now())
                 + make_interval(days => v_product.duration_days) end,
          granted_by = null, updated_at = now();
  end if;
  return jsonb_build_object('status','paid','idempotent',false,'sku',v_order.sku);
end;
$$;
revoke all on function private.cipher_apply_payment_result(uuid,text,text,integer,text,boolean,text)
  from public, anon, authenticated;

-- Billing status now reports both providers; configured flags stay false
-- in the DB (real keys live only as Edge Function secrets, checked by
-- the cipher-payments function, never stored here).
create or replace function public.cipher_billing_status()
returns jsonb
language plpgsql security definer set search_path to ''
as $$
declare
  v_me uuid := (select auth.uid());
  v_plan text;
begin
  if v_me is null then raise exception 'not signed in' using errcode = '42501'; end if;
  select plan into v_plan from public.cipher_backup_plans where user_id = v_me;
  return jsonb_build_object(
    'provider', 'kashier',
    'providers', jsonb_build_array('kashier','paypal'),
    'provider_configured', false,
    'paid_source', 'admin_grant_or_verified_payment',
    'plan', coalesce(v_plan, 'free'),
    'products', coalesce((
      select jsonb_agg(to_jsonb(p) order by sku)
        from public.cipher_payment_products p where p.active), '[]'::jsonb));
end;
$$;

revoke all on function public.cipher_admin_set_payment_product(text,integer,text,boolean) from public, anon;
revoke all on function public.cipher_create_payment_order(text,text,text) from public, anon;
grant execute on function public.cipher_admin_set_payment_product(text,integer,text,boolean) to authenticated;
grant execute on function public.cipher_create_payment_order(text,text,text) to authenticated;
