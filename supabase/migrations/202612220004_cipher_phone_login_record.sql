-- Cipher 8.38.29: record phone-login completion server-side.
-- The edge exchange issued the session but finish_exchange was never
-- recorded (challenge stuck 'exchanging', phone_link last_login_at null).
-- The signed-in client now calls this idempotent RPC from provision();
-- it only ever touches the caller's own phone link and the exchanging
-- challenges for that same linked number. Additive: no table changes.
create or replace function public.cipher_record_phone_login()
returns jsonb
language plpgsql
security definer
set search_path to ''
as $$
declare
  v_user uuid := auth.uid();
  v_links int := 0;
  v_challenges int := 0;
begin
  if v_user is null then
    raise exception 'not signed in' using errcode = '42501';
  end if;
  update public.cipher_phone_links
     set last_login_at = now()
   where user_id = v_user;
  get diagnostics v_links = row_count;
  update public.cipher_wa_challenges c
     set status = 'consumed',
         consumed_at = coalesce(c.consumed_at, now()),
         resolved_user_id = v_user
   where c.status = 'exchanging'
     and exists (
       select 1 from public.cipher_phone_links l
        where l.user_id = v_user and l.phone_hmac = c.phone_hmac
     );
  get diagnostics v_challenges = row_count;
  return jsonb_build_object(
    'ok', true, 'links', v_links, 'challenges_consumed', v_challenges);
end;
$$;

revoke all on function public.cipher_record_phone_login() from public, anon;
grant execute on function public.cipher_record_phone_login() to authenticated;
