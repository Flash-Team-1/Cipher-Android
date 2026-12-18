-- Owner-set prices (EGP), still INACTIVE until Kashier keys are provided
-- via secure entry and sandbox-verified. No payment can succeed while
-- active=false (cipher_create_payment_order rejects inactive products).
-- Paid backup: 50/month, 400/year. Supporter badges per 30 days:
-- Boost 30, Star 50, Planet 80, Sun 130.
update public.cipher_payment_products set amount_minor = 5000,  currency = 'EGP', active = false, updated_at = now() where sku = 'paid_backup_30d';
update public.cipher_payment_products set amount_minor = 40000, currency = 'EGP', active = false, updated_at = now() where sku = 'paid_backup_365d';
update public.cipher_payment_products set amount_minor = 3000,  currency = 'EGP', active = false, updated_at = now() where sku = 'badge_boost_30d';
update public.cipher_payment_products set amount_minor = 5000,  currency = 'EGP', active = false, updated_at = now() where sku = 'badge_star_30d';
update public.cipher_payment_products set amount_minor = 8000,  currency = 'EGP', active = false, updated_at = now() where sku = 'badge_planet_30d';
update public.cipher_payment_products set amount_minor = 13000, currency = 'EGP', active = false, updated_at = now() where sku = 'badge_sun_30d';
