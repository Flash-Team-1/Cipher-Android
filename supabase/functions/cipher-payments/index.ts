// Cipher payments: Kashier (primary, Egypt) + PayPal (routed to the
// owner's PayPal account). Activation happens ONLY here, after provider
// signature verification + amount/currency match, through the
// service-role RPC cipher_apply_payment_result_service (idempotent).
// No fake success: missing secrets -> 501 provider_not_configured.
//
// Edge Function secrets (never in code/chat):
//   KASHIER_MERCHANT_ID, KASHIER_PAYMENT_API_KEY, KASHIER_SECRET_KEY,
//   KASHIER_MODE (test|live)
//   PAYPAL_CLIENT_ID, PAYPAL_SECRET, PAYPAL_PAYOUT_EMAIL,
//   PAYPAL_WEBHOOK_ID, PAYPAL_MODE (sandbox|live)
// SUPABASE_URL / SUPABASE_SERVICE_ROLE_KEY / SUPABASE_ANON_KEY injected.
//
// Routes:
//   POST /checkout        {order_id} + user JWT -> {checkout_url}
//   POST /webhook/kashier Kashier server webhook (x-kashier-signature)
//   POST /paypal/capture  {order_id, paypal_order_id} + user JWT
//   POST /webhook/paypal  PayPal webhook (verified via PayPal API)
//   GET  /status          -> which providers are configured (booleans)

const SUPABASE_URL = Deno.env.get("SUPABASE_URL")!;
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
const ANON_KEY = Deno.env.get("SUPABASE_ANON_KEY") ?? "";

const kashierConfigured = () =>
  !!(Deno.env.get("KASHIER_MERCHANT_ID") && Deno.env.get("KASHIER_PAYMENT_API_KEY"));
const paypalConfigured = () =>
  !!(Deno.env.get("PAYPAL_CLIENT_ID") && Deno.env.get("PAYPAL_SECRET"));

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status, headers: { "Content-Type": "application/json" },
  });
}

async function hmacHex(key: string, message: string): Promise<string> {
  const cryptoKey = await crypto.subtle.importKey(
    "raw", new TextEncoder().encode(key),
    { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const sig = new Uint8Array(
    await crypto.subtle.sign("HMAC", cryptoKey, new TextEncoder().encode(message)));
  return [...sig].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function timingSafeEqual(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

async function rest(path: string, init: RequestInit, token: string) {
  const res = await fetch(`${SUPABASE_URL}/rest/v1${path}`, {
    ...init,
    headers: {
      apikey: token === SERVICE_KEY ? SERVICE_KEY : ANON_KEY,
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
      ...((init.headers as Record<string, string>) ?? {}),
    },
  });
  const text = await res.text();
  if (!res.ok) throw new Error(`rest ${res.status}: ${text.slice(0, 200)}`);
  return text ? JSON.parse(text) : null;
}

/** Order as the signed-in user sees it (RLS own-row only). */
async function ownOrder(orderId: string, userJwt: string) {
  const rows = await rest(
    `/cipher_payment_orders?id=eq.${orderId}&select=*`, { method: "GET" }, userJwt);
  return rows?.[0] ?? null;
}

async function applyResult(orderId: string, provider: string, txnId: string | null,
    amountMinor: number, currency: string, success: boolean, rawStatus: string) {
  return rest("/rpc/cipher_apply_payment_result_service", {
    method: "POST",
    body: JSON.stringify({
      p_order_id: orderId, p_provider: provider, p_provider_txn_id: txnId,
      p_amount_minor: amountMinor, p_currency: currency,
      p_success: success, p_raw_status: rawStatus,
    }),
  }, SERVICE_KEY);
}

async function kashierCheckout(order: any, req: Request) {
  const mid = Deno.env.get("KASHIER_MERCHANT_ID")!;
  const apiKey = Deno.env.get("KASHIER_PAYMENT_API_KEY")!;
  const mode = Deno.env.get("KASHIER_MODE") === "live" ? "live" : "test";
  const amount = (order.amount_minor / 100).toFixed(2);
  // Classic Kashier hosted-checkout order hash: HMAC-SHA256 over
  // /?payment={mid}.{orderId}.{amount}.{currency} keyed by Payment API Key.
  // Must be re-verified against the merchant sandbox before going live.
  const hash = await hmacHex(apiKey,
    `/?payment=${mid}.${order.id}.${amount}.${order.currency}`);
  const webhook = new URL(req.url);
  webhook.pathname = webhook.pathname.replace(/\/checkout$/, "/webhook/kashier");
  const params = new URLSearchParams({
    merchantId: mid, orderId: order.id, amount, currency: order.currency,
    hash, mode, display: "en",
    merchantRedirect: "cipher://settings/backups",
    serverWebhook: webhook.toString(),
    failureRedirect: "true",
  });
  return `https://checkout.kashier.io/?${params.toString()}`;
}

async function paypalAccessToken(): Promise<string> {
  const base = Deno.env.get("PAYPAL_MODE") === "live"
    ? "https://api-m.paypal.com" : "https://api-m.sandbox.paypal.com";
  const res = await fetch(`${base}/v1/oauth2/token`, {
    method: "POST",
    headers: {
      Authorization: "Basic " + btoa(
        `${Deno.env.get("PAYPAL_CLIENT_ID")}:${Deno.env.get("PAYPAL_SECRET")}`),
      "Content-Type": "application/x-www-form-urlencoded",
    },
    body: "grant_type=client_credentials",
  });
  if (!res.ok) throw new Error(`paypal auth ${res.status}`);
  return (await res.json()).access_token;
}

function paypalBase() {
  return Deno.env.get("PAYPAL_MODE") === "live"
    ? "https://api-m.paypal.com" : "https://api-m.sandbox.paypal.com";
}

async function paypalCheckout(order: any) {
  const token = await paypalAccessToken();
  const payoutEmail = Deno.env.get("PAYPAL_PAYOUT_EMAIL");
  const purchaseUnit: any = {
    reference_id: order.id,
    custom_id: order.id,
    amount: {
      currency_code: order.currency,
      value: (order.amount_minor / 100).toFixed(2),
    },
  };
  // Route the money to the owner's PayPal account when configured.
  if (payoutEmail) purchaseUnit.payee = { email_address: payoutEmail };
  const res = await fetch(`${paypalBase()}/v2/checkout/orders`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${token}`, "Content-Type": "application/json",
      "PayPal-Request-Id": order.id,
    },
    body: JSON.stringify({
      intent: "CAPTURE", purchase_units: [purchaseUnit],
      application_context: {
        return_url: "cipher://settings/backups",
        cancel_url: "cipher://settings/backups",
      },
    }),
  });
  const data = await res.json();
  if (!res.ok) throw new Error(`paypal order ${res.status}`);
  const approve = data.links?.find((l: any) => l.rel === "approve")?.href;
  return { checkout_url: approve, paypal_order_id: data.id };
}

Deno.serve(async (req) => {
  const url = new URL(req.url);
  const path = url.pathname.replace(/^.*\/cipher-payments/, "") || "/";

  if (path === "/status" && req.method === "GET") {
    return json({
      kashier_configured: kashierConfigured(),
      paypal_configured: paypalConfigured(),
    });
  }

  if (path === "/checkout" && req.method === "POST") {
    const userJwt = (req.headers.get("Authorization") ?? "").replace(/^Bearer\s+/i, "");
    if (!userJwt) return json({ error: "not_signed_in" }, 401);
    const { order_id } = await req.json().catch(() => ({}));
    if (!order_id) return json({ error: "order_id_required" }, 400);
    const order = await ownOrder(order_id, userJwt).catch(() => null);
    if (!order) return json({ error: "order_not_found" }, 404);
    if (order.status === "paid") return json({ error: "already_paid" }, 409);
    if (order.provider === "kashier") {
      if (!kashierConfigured()) return json({ error: "provider_not_configured", provider: "kashier" }, 501);
      return json({ checkout_url: await kashierCheckout(order, req), provider: "kashier" });
    }
    if (!paypalConfigured()) return json({ error: "provider_not_configured", provider: "paypal" }, 501);
    return json({ ...(await paypalCheckout(order)), provider: "paypal" });
  }

  if (path === "/webhook/kashier" && req.method === "POST") {
    if (!kashierConfigured()) return json({ error: "provider_not_configured" }, 501);
    const payload = await req.json().catch(() => null);
    const data = payload?.data ?? payload;
    if (!data) return json({ error: "bad_payload" }, 400);
    // Verify HMAC-SHA256 (Payment API Key) over the payload's
    // signatureKeys fields, sorted, as key=value pairs. Fixed fallback
    // field list so a forged payload cannot shrink the signed set.
    const expectedKeys = ["merchantOrderId", "amount", "currency", "status", "transactionId"];
    const keys: string[] = Array.isArray(data.signatureKeys) && data.signatureKeys.length
      ? [...data.signatureKeys].sort() : expectedKeys;
    if (!expectedKeys.every((k) => keys.includes(k))) {
      return json({ error: "signature_keys_incomplete" }, 401);
    }
    const message = keys.map((k) => `${k}=${data[k] ?? ""}`).join("&");
    const expected = await hmacHex(Deno.env.get("KASHIER_PAYMENT_API_KEY")!, message);
    const provided = (req.headers.get("x-kashier-signature") ??
      data.signature ?? "").toLowerCase();
    if (!provided || !timingSafeEqual(expected, provided)) {
      return json({ error: "bad_signature" }, 401);
    }
    const orderId = data.merchantOrderId;
    const amountMinor = Math.round(parseFloat(data.amount) * 100);
    const success = String(data.status).toUpperCase() === "SUCCESS";
    const result = await applyResult(orderId, "kashier",
      data.transactionId ? String(data.transactionId) : null,
      amountMinor, String(data.currency ?? ""), success, String(data.status ?? ""));
    return json(result);
  }

  if (path === "/paypal/capture" && req.method === "POST") {
    if (!paypalConfigured()) return json({ error: "provider_not_configured", provider: "paypal" }, 501);
    const userJwt = (req.headers.get("Authorization") ?? "").replace(/^Bearer\s+/i, "");
    const { order_id, paypal_order_id } = await req.json().catch(() => ({}));
    const order = order_id ? await ownOrder(order_id, userJwt).catch(() => null) : null;
    if (!order || !paypal_order_id) return json({ error: "order_not_found" }, 404);
    const token = await paypalAccessToken();
    const res = await fetch(
      `${paypalBase()}/v2/checkout/orders/${paypal_order_id}/capture`, {
        method: "POST",
        headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
      });
    const data = await res.json();
    const capture = data.purchase_units?.[0]?.payments?.captures?.[0];
    const success = res.ok && data.status === "COMPLETED" && capture?.status === "COMPLETED";
    const amountMinor = capture
      ? Math.round(parseFloat(capture.amount.value) * 100) : 0;
    const result = await applyResult(order.id, "paypal", capture?.id ?? null,
      amountMinor, capture?.amount?.currency_code ?? "",
      success, String(data.status ?? res.status));
    return json(result);
  }

  if (path === "/webhook/paypal" && req.method === "POST") {
    if (!paypalConfigured() || !Deno.env.get("PAYPAL_WEBHOOK_ID")) {
      return json({ error: "provider_not_configured", provider: "paypal" }, 501);
    }
    const event = await req.json().catch(() => null);
    if (!event) return json({ error: "bad_payload" }, 400);
    const token = await paypalAccessToken();
    const verify = await fetch(
      `${paypalBase()}/v1/notifications/verify-webhook-signature`, {
        method: "POST",
        headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
        body: JSON.stringify({
          auth_algo: req.headers.get("paypal-auth-algo"),
          cert_url: req.headers.get("paypal-cert-url"),
          transmission_id: req.headers.get("paypal-transmission-id"),
          transmission_sig: req.headers.get("paypal-transmission-sig"),
          transmission_time: req.headers.get("paypal-transmission-time"),
          webhook_id: Deno.env.get("PAYPAL_WEBHOOK_ID"),
          webhook_event: event,
        }),
      });
    const verdict = await verify.json().catch(() => ({}));
    if (verdict.verification_status !== "SUCCESS") {
      return json({ error: "bad_signature" }, 401);
    }
    if (event.event_type === "PAYMENT.CAPTURE.COMPLETED") {
      const resource = event.resource ?? {};
      const orderId = resource.custom_id;
      if (orderId) {
        const result = await applyResult(orderId, "paypal", resource.id ?? null,
          Math.round(parseFloat(resource.amount?.value ?? "0") * 100),
          resource.amount?.currency_code ?? "", true, event.event_type);
        return json(result);
      }
    }
    return json({ status: "ignored" });
  }

  return json({ error: "not_found" }, 404);
});
