// Cipher FCM sender: drains cipher_push_outbox and sends data-only,
// high-priority FCM HTTP v1 wake messages. Payload carries ids only
// (cipher_push, conversation_id, message_id/story_id, kind) -- never a
// message body, sender name, or any content (E2E stays E2E). The client
// wakes, syncs/decrypts from Cipher Supabase, and raises the original
// notification. Dedupe vs realtime/polling is client-side (seen mapping).
//
// Secrets (Supabase Edge Function secrets, never in code):
//   FIREBASE_SERVICE_ACCOUNT_JSON - Firebase service account JSON
//   CIPHER_PUSH_TRIGGER_SECRET    - shared secret for the DB webhook
// SUPABASE_URL / SUPABASE_SERVICE_ROLE_KEY are injected by Supabase.

const SUPABASE_URL = Deno.env.get("SUPABASE_URL")!;
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
const TRIGGER_SECRET = Deno.env.get("CIPHER_PUSH_TRIGGER_SECRET") ?? "";

function restHeaders(extra: Record<string, string> = {}) {
  return {
    apikey: SERVICE_KEY,
    Authorization: `Bearer ${SERVICE_KEY}`,
    "Content-Type": "application/json",
    ...extra,
  };
}

async function rest(path: string, init: RequestInit = {}) {
  const res = await fetch(`${SUPABASE_URL}/rest/v1${path}`, {
    ...init,
    headers: restHeaders((init.headers as Record<string, string>) ?? {}),
  });
  const text = await res.text();
  if (!res.ok) throw new Error(`rest ${res.status}: ${text.slice(0, 200)}`);
  return text ? JSON.parse(text) : null;
}

// ---- Google OAuth2 (service account JWT -> access token) ----
let cachedToken: { token: string; expiresAt: number } | null = null;

function b64url(data: Uint8Array | string): string {
  const bytes = typeof data === "string" ? new TextEncoder().encode(data) : data;
  let binary = "";
  for (const b of bytes) binary += String.fromCharCode(b);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

async function googleAccessToken(): Promise<{ token: string; projectId: string }> {
  const raw = Deno.env.get("FIREBASE_SERVICE_ACCOUNT_JSON");
  if (!raw) throw new Error("FIREBASE_SERVICE_ACCOUNT_JSON secret missing");
  const sa = JSON.parse(raw);
  if (cachedToken && cachedToken.expiresAt > Date.now() + 60_000) {
    return { token: cachedToken.token, projectId: sa.project_id };
  }
  const now = Math.floor(Date.now() / 1000);
  const header = b64url(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const claims = b64url(JSON.stringify({
    iss: sa.client_email,
    scope: "https://www.googleapis.com/auth/firebase.messaging",
    aud: "https://oauth2.googleapis.com/token",
    iat: now,
    exp: now + 3600,
  }));
  const unsigned = `${header}.${claims}`;
  const pem = sa.private_key
    .replace(/-----BEGIN PRIVATE KEY-----/, "")
    .replace(/-----END PRIVATE KEY-----/, "")
    .replace(/\s/g, "");
  const keyBytes = Uint8Array.from(atob(pem), (c) => c.charCodeAt(0));
  const key = await crypto.subtle.importKey(
    "pkcs8", keyBytes,
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"],
  );
  const signature = new Uint8Array(
    await crypto.subtle.sign(
      "RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(unsigned)),
  );
  const jwt = `${unsigned}.${b64url(signature)}`;
  const res = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion: jwt,
    }),
  });
  const body = await res.json();
  if (!res.ok || !body.access_token) {
    throw new Error(`oauth ${res.status}`);
  }
  cachedToken = {
    token: body.access_token,
    expiresAt: Date.now() + (body.expires_in ?? 3600) * 1000,
  };
  return { token: body.access_token, projectId: sa.project_id };
}

interface OutboxRow {
  id: string;
  message_id: string | null;
  story_id: string | null;
  conversation_id: string | null;
  recipient_id: string;
  kind: string;
  attempts: number;
}

async function drain(): Promise<{ claimed: number; sent: number; failed: number }> {
  // Claim a batch atomically: pending -> sending, so concurrent webhook
  // invocations never double-send the same row.
  const pending: OutboxRow[] = await rest(
    "/cipher_push_outbox?status=eq.pending&attempts=lt.5" +
      "&select=id,message_id,story_id,conversation_id,recipient_id,kind,attempts" +
      "&order=created_at.asc&limit=100",
  );
  if (!pending.length) return { claimed: 0, sent: 0, failed: 0 };
  const ids = pending.map((r) => r.id);
  const claimed: OutboxRow[] = await rest(
    `/cipher_push_outbox?id=in.(${ids.join(",")})&status=eq.pending`,
    {
      method: "PATCH",
      headers: { Prefer: "return=representation" },
      body: JSON.stringify({ status: "sending" }),
    },
  );
  if (!claimed.length) return { claimed: 0, sent: 0, failed: 0 };

  const { token, projectId } = await googleAccessToken();
  let sent = 0;
  let failed = 0;

  for (const row of claimed) {
    try {
      const tokens: { token: string }[] = await rest(
        `/cipher_push_tokens?user_id=eq.${row.recipient_id}` +
          "&provider=eq.fcm&select=token",
      );
      if (!tokens.length) {
        // No device registered yet: not an error, drop the row.
        await rest(`/cipher_push_outbox?id=eq.${row.id}`, {
          method: "PATCH",
          body: JSON.stringify({
            status: "failed", attempts: row.attempts + 1,
            last_error: "no_fcm_token",
          }),
        });
        failed++;
        continue;
      }
      let anySent = false;
      let lastError = "";
      for (const { token: deviceToken } of tokens) {
        const res = await fetch(
          `https://fcm.googleapis.com/v1/projects/${projectId}/messages:send`,
          {
            method: "POST",
            headers: {
              Authorization: `Bearer ${token}`,
              "Content-Type": "application/json",
            },
            body: JSON.stringify({
              message: {
                token: deviceToken,
                // Data-only + high priority: wakes a killed app through
                // Doze; no notification payload, no content leakage.
                data: {
                  cipher_push: "1",
                  conversation_id: row.conversation_id ?? "",
                  message_id: row.message_id ?? "",
                  story_id: row.story_id ?? "",
                  kind: row.kind,
                },
                android: {
                  priority: "HIGH",
                  ttl: "3600s",
                  collapse_key: row.conversation_id ?? row.story_id ?? "cipher",
                },
              },
            }),
          },
        );
        if (res.ok) {
          anySent = true;
        } else {
          const errText = await res.text();
          lastError = `fcm ${res.status}`;
          // Dead token: remove it so it is never retried.
          if (errText.includes("UNREGISTERED") ||
              errText.includes("INVALID_ARGUMENT")) {
            await rest(
              `/cipher_push_tokens?user_id=eq.${row.recipient_id}` +
                `&provider=eq.fcm&token=eq.${encodeURIComponent(deviceToken)}`,
              { method: "DELETE" },
            ).catch(() => {});
          }
        }
      }
      await rest(`/cipher_push_outbox?id=eq.${row.id}`, {
        method: "PATCH",
        body: JSON.stringify(anySent
          ? {
              status: "sent", attempts: row.attempts + 1,
              sent_at: new Date().toISOString(), last_error: null,
            }
          : {
              status: row.attempts + 1 >= 5 ? "failed" : "pending",
              attempts: row.attempts + 1, last_error: lastError,
            }),
      });
      if (anySent) sent++; else failed++;
    } catch (e) {
      failed++;
      await rest(`/cipher_push_outbox?id=eq.${row.id}`, {
        method: "PATCH",
        body: JSON.stringify({
          status: row.attempts + 1 >= 5 ? "failed" : "pending",
          attempts: row.attempts + 1,
          last_error: String(e).slice(0, 200),
        }),
      }).catch(() => {});
    }
  }
  return { claimed: claimed.length, sent, failed };
}

Deno.serve(async (req) => {
  if (TRIGGER_SECRET &&
      req.headers.get("x-cipher-push-secret") !== TRIGGER_SECRET) {
    return new Response("unauthorized", { status: 401 });
  }
  try {
    const result = await drain();
    return Response.json(result);
  } catch (e) {
    return Response.json({ error: String(e).slice(0, 200) }, { status: 500 });
  }
});
