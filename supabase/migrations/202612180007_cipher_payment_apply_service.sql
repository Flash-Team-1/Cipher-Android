-- Service-role wrapper so the cipher-payments Edge Function (which only
-- reaches PostgREST public schema) can apply a verified payment result.
-- Rejects every non-service-role caller.
create or replace function public.cipher_apply_payment_result_service(
  p_order_id uuid, p_provider text, p_provider_txn_id text,
  p_amount_minor integer, p_currency text, p_success boolean, p_raw_status text)
returns jsonb
language plpgsql security definer set search_path to ''
as $$
begin
  if coalesce((select auth.jwt() ->> 'role'), '') <> 'service_role' then
    raise exception 'service role only' using errcode = '42501';
  end if;
  return private.cipher_apply_payment_result(
    p_order_id, p_provider, p_provider_txn_id,
    p_amount_minor, p_currency, p_success, p_raw_status);
end;
$$;
revoke all on function public.cipher_apply_payment_result_service(uuid,text,text,integer,text,boolean,text)
  from public, anon, authenticated;
