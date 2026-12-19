-- Cipher feature-flag percentage + scheduled gradual rollout (extends
-- 202612190002 beta / feature flags; channels seed is in 202612190003).
-- NOT applied by the preparation round; apply after 202612190002 (and
-- after 202612190003 if the channels seed must already exist -- the
-- seed below is idempotent either way). Renumber if another pending
-- round takes 202612190004 before this is applied (round-business and
-- round-8390-channels both currently claim 202612190003).
--
-- Manual rollout semantics (no behaviour change on apply):
-- * rollout_percent is the BASE percent, a percentage OF THE FLAG'S
--   AUDIENCE, not of all users. audience='beta' + 10 = 10% of accepted
--   beta subscribers; audience='all' + 10 = 10% of signed-in users;
--   'off' = nobody, whatever the percent/schedule.
-- * Default 100, existing rows backfilled to 100, schedule mode
--   'manual': every flag behaves exactly as before until an admin
--   lowers the percent or sets a schedule.
-- * Bucketing is deterministic per (flag_key, user_id), server-side
--   only: md5(flag_key || ':' || user_id), first 60 bits, mod 10000
--   -> bucket_bp 0..9999 (basis points, so fractional percent/day
--   steps are real). Percent eligibility: bucket_bp <
--   effective_percent * 100. Same user+flag = same answer on every
--   device/launch; raising the percent only ADDS users; lowering
--   removes the highest buckets first; flags bucket independently
--   (flag_key is in the hash). The client never sees buckets,
--   percents, or schedules -- only the keys enabled for the caller.
--
-- Scheduled gradual rollout (rollout_mode != 'manual'):
-- * Admin sets: start date/time (rollout_start_at), EITHER
--   rollout_percent_per_day (numeric, may be fractional, e.g. 2.5)
--   OR rollout_users_per_day (integer), a cap (rollout_cap_percent
--   0..100, default 100, and/or rollout_cap_users, null = no user
--   cap), and may pause/resume.
-- * No cron: the server computes eligibility from now() on every
--   cipher_my_feature_flags() call. Whole elapsed days only:
--     days = floor((effective_now - start_at) / 1 day), clamped >= 0
--   so the step happens at the start time-of-day, once per day.
--   Before the start date days = 0, i.e. the BASE percent applies
--   (set base 0 to start from nobody; setting a future schedule on a
--   live flag never switches it off by itself). A start in the past
--   catches up immediately to the day count since then.
-- * percent_per_day: effective_percent =
--     min(cap_percent, base + days * percent_per_day)
-- * users_per_day: target_users =
--     min(cap_users, floor(audience_size * cap_percent / 100),
--         floor(audience_size * base / 100) + days * users_per_day)
--   and the eligible users are exactly the first target_users of the
--   audience in stable bucket order (bucket_bp, then full md5, then
--   user_id). audience_size counts non-banned profiles matching the
--   audience (beta = accepted subscribers; stable = everyone else;
--   all = all non-banned). cap_users also applies in percent_per_day
--   mode (target = min(cap_users, floor(N * effective_percent/100),
--   floor(N * cap_percent/100)), same bucket-order ranking).
-- * Pause freezes the clock: rollout_paused_at + accumulated
--   rollout_paused_total_seconds are subtracted from elapsed time, so
--   pausing for 3 days and resuming continues exactly where it froze,
--   however long the pause. Pause/resume are idempotent.
-- * Clearing a schedule (mode 'manual') freezes the CURRENT effective
--   percent into rollout_percent (floored, never expands) and clears
--   start/per-day/caps/pause, so clearing never jumps eligibility.
-- * Bucket order is stable, but in users_per_day / cap_users mode the
--   target is a headcount of a living audience: if many low-bucket
--   users join the audience (e.g. newly accepted beta) while at cap,
--   a higher-bucket user can be displaced. Percent mode cannot
--   displace anyone. Prefer percent_per_day when that matters.
--
-- Access / compatibility:
-- * Writes stay admin-only: RLS on, NO policies, no grants to
--   authenticated (unchanged from 202612190002); write paths are the
--   admin RPCs below, all requiring private.is_cipher_admin()
--   (official account or Admin access, never the official label).
-- * Old clients / old Admin keep working: cipher_my_feature_flags()
--   keeps its exact return shape ({key,title} array). Upsert gains
--   p_rollout_percent default NULL = "keep existing percent (100 for
--   a new flag)", so an old Admin tapping the audience resets neither
--   the percent nor the schedule. (Old 4-arg upsert is dropped first:
--   keeping both would make 4-arg calls ambiguous in PostgREST.)
-- * New Admin against an un-migrated server: flag list still loads
--   (schedule fields absent -> manual/100 defaults in UI), but flag
--   writes fail until this migration is applied. Apply the migration
--   before/with the new Admin build.

alter table public.cipher_feature_flags
  add column if not exists rollout_percent integer not null default 100
    check (rollout_percent between 0 and 100),
  add column if not exists rollout_mode text not null default 'manual'
    check (rollout_mode in ('manual', 'percent_per_day', 'users_per_day')),
  add column if not exists rollout_start_at timestamptz,
  add column if not exists rollout_percent_per_day numeric(10, 2),
  add column if not exists rollout_users_per_day integer,
  add column if not exists rollout_cap_percent integer not null default 100
    check (rollout_cap_percent between 0 and 100),
  add column if not exists rollout_cap_users integer
    check (rollout_cap_users is null or rollout_cap_users > 0),
  add column if not exists rollout_paused_at timestamptz,
  add column if not exists rollout_paused_total_seconds bigint not null default 0
    check (rollout_paused_total_seconds >= 0);

-- Pin invariants even if a column came from an earlier partial attempt
-- without its check (no-op on the normal path).
update public.cipher_feature_flags
   set rollout_percent = least(100, greatest(0, rollout_percent)),
       rollout_cap_percent = least(100, greatest(0, rollout_cap_percent))
 where rollout_percent < 0 or rollout_percent > 100
    or rollout_cap_percent < 0 or rollout_cap_percent > 100;

do $$
declare
  c record;
begin
  for c in
    select * from (values
      ('cipher_feature_flags_rollout_percent_check',
       'check (rollout_percent between 0 and 100)'),
      ('cipher_feature_flags_rollout_mode_check',
       'check (rollout_mode in (''manual'', ''percent_per_day'', ''users_per_day''))'),
      ('cipher_feature_flags_rollout_cap_percent_check',
       'check (rollout_cap_percent between 0 and 100)'),
      ('cipher_feature_flags_rollout_cap_users_check',
       'check (rollout_cap_users is null or rollout_cap_users > 0)'),
      ('cipher_feature_flags_rollout_schedule_check',
       'check ((rollout_mode = ''manual'') or (rollout_start_at is not null and ((rollout_mode = ''percent_per_day'' and rollout_percent_per_day > 0) or (rollout_mode = ''users_per_day'' and rollout_users_per_day > 0))))')
    ) as v(conname, def)
  loop
    if not exists (
      select 1 from pg_constraint
      where conrelid = 'public.cipher_feature_flags'::regclass
        and conname = c.conname
    ) then
      -- Skip when an equivalent unnamed check from add-column exists:
      -- only the schedule check is new here, the rest came inline.
      if c.conname = 'cipher_feature_flags_rollout_schedule_check' then
        execute format(
          'alter table public.cipher_feature_flags add constraint %I %s',
          c.conname, c.def);
      end if;
    end if;
  end loop;
end $$;

-- Re-assert the access model from 202612190002 (idempotent).
alter table public.cipher_feature_flags enable row level security;
revoke all on public.cipher_feature_flags from public, anon, authenticated;

-- Deterministic per-user bucket in basis points 0..9999. Private:
-- clients must not probe buckets (leaks flag existence / membership).
create or replace function private.cipher_flag_bucket_bp(
  p_flag_key text, p_user_id uuid
) returns integer
language sql
immutable
set search_path to ''
as $$
  -- First 15 hex chars of md5 = 60 bits, always a positive bigint.
  select (('x' || substr(md5(p_flag_key || ':' || p_user_id::text), 1, 15))
            ::bit(60)::bigint % 10000)::integer;
$$;
revoke all on function private.cipher_flag_bucket_bp(text, uuid)
  from public, anon, authenticated;

-- Whole elapsed rollout days for a flag, pause-aware, clamped >= 0.
create or replace function private.cipher_flag_rollout_days(
  p_flag public.cipher_feature_flags
) returns bigint
language sql
stable
set search_path to ''
as $$
  select case
    when p_flag.rollout_mode = 'manual'
         or p_flag.rollout_start_at is null then 0::bigint
    else greatest(0::bigint, floor(
      (extract(epoch from (
         coalesce(p_flag.rollout_paused_at, now())
         - p_flag.rollout_start_at))
       - p_flag.rollout_paused_total_seconds) / 86400)::bigint)
  end;
$$;
revoke all on function private.cipher_flag_rollout_days(
  public.cipher_feature_flags) from public, anon, authenticated;

-- Non-banned audience headcount (users_per_day / cap_users / admin UI).
create or replace function private.cipher_flag_audience_size(
  p_audience text
) returns bigint
language sql
stable security definer
set search_path to ''
as $$
  select count(*)::bigint
  from public.cipher_profiles p
  where not p.is_banned
    and (p_audience = 'all'
         or (p_audience = 'beta'
             and private.cipher_is_beta_subscriber(p.user_id))
         or (p_audience = 'stable'
             and not private.cipher_is_beta_subscriber(p.user_id))
         or p_audience = 'off' and false);
$$;
revoke all on function private.cipher_flag_audience_size(text)
  from public, anon, authenticated;

-- Effective percent right now (for percent modes; for users_per_day
-- the percent equivalent of the current headcount target, for Admin
-- display / schedule clearing).
create or replace function private.cipher_flag_effective_percent(
  p_flag public.cipher_feature_flags
) returns numeric
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_days bigint := private.cipher_flag_rollout_days(p_flag);
  v_n bigint;
  v_target bigint;
begin
  if p_flag.audience = 'off' then
    return 0;
  end if;
  if p_flag.rollout_mode = 'percent_per_day' then
    return least(p_flag.rollout_cap_percent::numeric,
                 p_flag.rollout_percent
                   + v_days * coalesce(p_flag.rollout_percent_per_day, 0));
  end if;
  if p_flag.rollout_mode = 'users_per_day' then
    v_n := private.cipher_flag_audience_size(p_flag.audience);
    if v_n = 0 then return 0; end if;
    v_target := private.cipher_flag_target_users(p_flag, v_n);
    return round(100.0 * v_target / v_n, 2);
  end if;
  return p_flag.rollout_percent::numeric;
end;
$$;
revoke all on function private.cipher_flag_effective_percent(
  public.cipher_feature_flags) from public, anon, authenticated;

-- Exact eligible headcount when the rollout is headcount-governed
-- (users_per_day, or any mode with cap_users); null when pure percent
-- bucketing decides. Defined after effective_percent in file order is
-- fine: plpgsql resolves callees at runtime.
create or replace function private.cipher_flag_target_users(
  p_flag public.cipher_feature_flags, p_audience_size bigint
) returns bigint
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_days bigint := private.cipher_flag_rollout_days(p_flag);
  v_target bigint;
begin
  if p_flag.audience = 'off' or p_audience_size <= 0 then
    return 0;
  end if;
  if p_flag.rollout_mode = 'users_per_day' then
    v_target := floor(p_audience_size * p_flag.rollout_percent / 100.0)::bigint
      + v_days * coalesce(p_flag.rollout_users_per_day, 0);
  elsif p_flag.rollout_cap_users is not null then
    v_target := floor(p_audience_size
      * private.cipher_flag_effective_percent(p_flag) / 100.0)::bigint;
  else
    return null;
  end if;
  v_target := least(v_target,
    floor(p_audience_size * p_flag.rollout_cap_percent / 100.0)::bigint,
    p_audience_size);
  if p_flag.rollout_cap_users is not null then
    v_target := least(v_target, p_flag.rollout_cap_users::bigint);
  end if;
  return greatest(0::bigint, v_target);
end;
$$;
revoke all on function private.cipher_flag_target_users(
  public.cipher_feature_flags, bigint) from public, anon, authenticated;

-- Is this user inside the flag's rollout right now? Caller has
-- already matched the audience. Headcount mode ranks the caller in
-- stable bucket order among the audience; percent mode compares the
-- bucket to the effective percent. O(audience) only in headcount
-- mode, per flag, per flags fetch (launch/settings/stories) -- fine
-- at Cipher's scale; percent mode is O(1).
create or replace function private.cipher_flag_rollout_eligible(
  p_flag public.cipher_feature_flags, p_user_id uuid
) returns boolean
language plpgsql
stable security definer
set search_path to ''
as $$
declare
  v_n bigint;
  v_target bigint;
  v_rank bigint;
begin
  if p_flag.audience = 'off' then
    return false;
  end if;
  if p_flag.rollout_mode = 'users_per_day'
     or p_flag.rollout_cap_users is not null then
    v_n := private.cipher_flag_audience_size(p_flag.audience);
    v_target := private.cipher_flag_target_users(p_flag, v_n);
    if coalesce(v_target, 0) <= 0 then
      return false;
    end if;
    select count(*) + 1 into v_rank
    from public.cipher_profiles p
    where not p.is_banned
      and (p_flag.audience = 'all'
           or (p_flag.audience = 'beta'
               and private.cipher_is_beta_subscriber(p.user_id))
           or (p_flag.audience = 'stable'
               and not private.cipher_is_beta_subscriber(p.user_id)))
      and (private.cipher_flag_bucket_bp(p_flag.flag_key, p.user_id),
           md5(p_flag.flag_key || ':' || p.user_id::text),
           p.user_id)
          < (private.cipher_flag_bucket_bp(p_flag.flag_key, p_user_id),
             md5(p_flag.flag_key || ':' || p_user_id::text),
             p_user_id);
    return v_rank <= v_target;
  end if;
  return private.cipher_flag_bucket_bp(p_flag.flag_key, p_user_id)
         < private.cipher_flag_effective_percent(p_flag) * 100;
end;
$$;
revoke all on function private.cipher_flag_rollout_eligible(
  public.cipher_feature_flags, uuid) from public, anon, authenticated;

-- Feature flags enabled for the caller: audience match AND inside the
-- (possibly scheduled) rollout right now. Same shape and same
-- banned/unauthenticated behaviour as 202612190002.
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
    where (f.audience = 'all'
           or (f.audience = 'beta' and v_beta)
           or (f.audience = 'stable' and not v_beta))
      and private.cipher_flag_rollout_eligible(f, v_user)
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_my_feature_flags() from public, anon;
grant execute on function public.cipher_my_feature_flags() to authenticated;

-- Admin list: rollout + schedule + computed-now fields (additive;
-- old Admin builds ignore unknown fields).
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
             'rollout_percent', f.rollout_percent,
             'rollout_mode', f.rollout_mode,
             'rollout_start_at', f.rollout_start_at,
             'rollout_percent_per_day', f.rollout_percent_per_day,
             'rollout_users_per_day', f.rollout_users_per_day,
             'rollout_cap_percent', f.rollout_cap_percent,
             'rollout_cap_users', f.rollout_cap_users,
             'rollout_paused', f.rollout_paused_at is not null,
             'rollout_paused_at', f.rollout_paused_at,
             'rollout_days_elapsed', private.cipher_flag_rollout_days(f),
             'effective_percent',
               private.cipher_flag_effective_percent(f),
             'audience_size',
               private.cipher_flag_audience_size(f.audience),
             'target_users', private.cipher_flag_target_users(
               f, private.cipher_flag_audience_size(f.audience)),
             'created_at', f.created_at, 'updated_at', f.updated_at)
           order by f.flag_key)
    from public.cipher_feature_flags f
  ), '[]'::jsonb);
end;
$$;
revoke all on function public.cipher_admin_list_feature_flags() from public, anon;
grant execute on function public.cipher_admin_list_feature_flags() to authenticated;

-- Upsert audience/base percent. p_rollout_percent NULL = keep existing
-- percent (100 when creating), so old Admin builds cannot reset a
-- rollout; schedule fields are never touched here.
drop function if exists public.cipher_admin_upsert_feature_flag(
  text, text, text, text);
create or replace function public.cipher_admin_upsert_feature_flag(
  p_flag_key text, p_title text, p_description text, p_audience text,
  p_rollout_percent integer default null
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
  if p_rollout_percent is not null
     and p_rollout_percent not between 0 and 100 then
    raise exception 'Invalid rollout percent (0-100)';
  end if;
  insert into public.cipher_feature_flags
    (flag_key, title, description, audience, rollout_percent, updated_by)
  values (p_flag_key, trim(p_title),
          nullif(trim(coalesce(p_description, '')), ''),
          p_audience, coalesce(p_rollout_percent, 100),
          (select auth.uid()))
  on conflict (flag_key) do update set
    title = excluded.title,
    description = excluded.description,
    audience = excluded.audience,
    rollout_percent = coalesce(p_rollout_percent,
                               public.cipher_feature_flags.rollout_percent),
    updated_at = now(),
    updated_by = excluded.updated_by;
end;
$$;
revoke all on function public.cipher_admin_upsert_feature_flag(
  text, text, text, text, integer) from public, anon;
grant execute on function public.cipher_admin_upsert_feature_flag(
  text, text, text, text, integer) to authenticated;

-- Set / replace / clear the schedule. Setting a schedule resets the
-- pause clock. Clearing (p_mode='manual') freezes the current
-- effective percent (floored) as the manual base. Base percent and
-- audience are changed through the upsert above, not here.
create or replace function public.cipher_admin_set_feature_flag_schedule(
  p_flag_key text,
  p_mode text,
  p_start_at timestamptz default null,
  p_percent_per_day numeric default null,
  p_users_per_day integer default null,
  p_cap_percent integer default 100,
  p_cap_users integer default null
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_flag public.cipher_feature_flags%rowtype;
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  select * into v_flag from public.cipher_feature_flags
   where flag_key = p_flag_key for update;
  if not found then
    raise exception 'Feature flag not found';
  end if;
  if coalesce(p_mode, '') not in
       ('manual', 'percent_per_day', 'users_per_day') then
    raise exception 'Invalid rollout mode';
  end if;
  if p_mode = 'manual' then
    update public.cipher_feature_flags set
      rollout_percent = floor(
        private.cipher_flag_effective_percent(v_flag))::integer,
      rollout_mode = 'manual',
      rollout_start_at = null,
      rollout_percent_per_day = null,
      rollout_users_per_day = null,
      rollout_cap_percent = 100,
      rollout_cap_users = null,
      rollout_paused_at = null,
      rollout_paused_total_seconds = 0,
      updated_at = now(), updated_by = (select auth.uid())
    where flag_key = p_flag_key
    returning * into v_flag;
  else
    if p_start_at is null then
      raise exception 'Rollout start date is required';
    end if;
    if p_mode = 'percent_per_day'
       and (p_percent_per_day is null
            or p_percent_per_day <= 0 or p_percent_per_day > 100) then
      raise exception 'Invalid percent per day (0-100, may be fractional)';
    end if;
    if p_mode = 'users_per_day'
       and (p_users_per_day is null
            or p_users_per_day < 1 or p_users_per_day > 1000000) then
      raise exception 'Invalid users per day (1-1000000)';
    end if;
    if coalesce(p_cap_percent, 100) not between 0 and 100 then
      raise exception 'Invalid cap percent (0-100)';
    end if;
    if p_cap_users is not null and p_cap_users < 1 then
      raise exception 'Invalid cap users (at least 1, or empty for no cap)';
    end if;
    update public.cipher_feature_flags set
      rollout_mode = p_mode,
      rollout_start_at = p_start_at,
      rollout_percent_per_day = case when p_mode = 'percent_per_day'
        then round(p_percent_per_day, 2) end,
      rollout_users_per_day = case when p_mode = 'users_per_day'
        then p_users_per_day end,
      rollout_cap_percent = coalesce(p_cap_percent, 100),
      rollout_cap_users = p_cap_users,
      rollout_paused_at = null,
      rollout_paused_total_seconds = 0,
      updated_at = now(), updated_by = (select auth.uid())
    where flag_key = p_flag_key
    returning * into v_flag;
  end if;
  return jsonb_build_object(
    'flag_key', v_flag.flag_key,
    'rollout_percent', v_flag.rollout_percent,
    'rollout_mode', v_flag.rollout_mode,
    'rollout_start_at', v_flag.rollout_start_at,
    'effective_percent', private.cipher_flag_effective_percent(v_flag),
    'rollout_paused', v_flag.rollout_paused_at is not null);
end;
$$;
revoke all on function public.cipher_admin_set_feature_flag_schedule(
  text, text, timestamptz, numeric, integer, integer, integer)
  from public, anon;
grant execute on function public.cipher_admin_set_feature_flag_schedule(
  text, text, timestamptz, numeric, integer, integer, integer)
  to authenticated;

-- Pause / resume a scheduled rollout. Idempotent: pausing a paused
-- flag keeps the original pause instant; resuming a running flag is
-- a no-op. Elapsed time excludes every paused interval.
create or replace function public.cipher_admin_pause_feature_flag_rollout(
  p_flag_key text, p_paused boolean
) returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_flag public.cipher_feature_flags%rowtype;
begin
  if not (select private.is_cipher_admin()) then
    raise exception 'Cipher Admin access required' using errcode = '42501';
  end if;
  select * into v_flag from public.cipher_feature_flags
   where flag_key = p_flag_key for update;
  if not found then
    raise exception 'Feature flag not found';
  end if;
  if v_flag.rollout_mode = 'manual' then
    raise exception 'No scheduled rollout to pause or resume';
  end if;
  if p_paused and v_flag.rollout_paused_at is null then
    update public.cipher_feature_flags set
      rollout_paused_at = now(),
      updated_at = now(), updated_by = (select auth.uid())
    where flag_key = p_flag_key
    returning * into v_flag;
  elsif not p_paused and v_flag.rollout_paused_at is not null then
    update public.cipher_feature_flags set
      rollout_paused_total_seconds = rollout_paused_total_seconds
        + greatest(0, extract(epoch from
            (now() - rollout_paused_at))::bigint),
      rollout_paused_at = null,
      updated_at = now(), updated_by = (select auth.uid())
    where flag_key = p_flag_key
    returning * into v_flag;
  end if;
  return jsonb_build_object(
    'flag_key', v_flag.flag_key,
    'rollout_mode', v_flag.rollout_mode,
    'rollout_paused', v_flag.rollout_paused_at is not null,
    'rollout_days_elapsed', private.cipher_flag_rollout_days(v_flag),
    'effective_percent', private.cipher_flag_effective_percent(v_flag));
end;
$$;
revoke all on function public.cipher_admin_pause_feature_flag_rollout(
  text, boolean) from public, anon;
grant execute on function public.cipher_admin_pause_feature_flag_rollout(
  text, boolean) to authenticated;

-- Seeds (idempotent, never override an admin's later choice):
-- * channels: already seeded 'beta'/100/manual by 202612190003;
--   re-asserted so this migration alone leaves the kill switch
--   present. Channel RPCs additionally require accepted beta
--   server-side (private.cipher_require_beta) and the client gate is
--   accepted-beta AND flag, so audience/schedule here can only
--   subdivide the beta cohort, never expose channels to stable.
-- * formatting: WhatsApp-style composing (round-formatting). Seeded
--   'beta'/100/manual = exactly today's accepted-beta-only behaviour
--   once the client gate is CipherBackend.formattingVisible()
--   (accepted beta AND 'formatting' flag). Until that gate swap ships
--   in the formatting overlay, this row is a dormant kill switch.
--   Received-message rendering is deliberately NOT gated.
insert into public.cipher_feature_flags
  (flag_key, title, description, audience, rollout_percent)
values
  ('channels', 'Channels (Beta)',
   'WhatsApp-like channels, accepted beta subscribers only', 'beta', 100),
  ('formatting', 'Text formatting (Beta)',
   'WhatsApp-style *bold* _italic_ ~strike~ composing, accepted beta subscribers only',
   'beta', 100)
on conflict (flag_key) do nothing;
