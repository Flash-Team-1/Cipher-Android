package org.thoughtcrime.securesms.supabase

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.thoughtcrime.securesms.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Cipher backend adapter for the dedicated Cipher Supabase project.
 *
 * This is intentionally separate from CodeFlash's Supabase project and from
 * Signal's production services. Supabase provides Auth, Postgres (PostgREST),
 * Storage and Realtime for Cipher's encrypted payloads. It does not replace
 * Signal calling, CDN, key-transparency or TURN/SFU infrastructure.
 *
 * Only the publishable (anon) key is used on the client. Row Level Security
 * in supabase/migrations is the authorization boundary. Never put a
 * service-role/secret key in the app.
 */
object CipherSupabaseConfig {
  val url: String get() = BuildConfig.SUPABASE_URL.trimEnd('/')
  val publishableKey: String get() = BuildConfig.SUPABASE_PUBLISHABLE_KEY
  val projectRef: String
    get() = url.removePrefix("https://").substringBefore('.')
  val isConfigured: Boolean
    get() = url.startsWith("https://") && publishableKey.startsWith("sb_publishable_")
}

data class CipherSession(
  val accessToken: String,
  val refreshToken: String,
  val userId: String,
  val expiresAtEpochSeconds: Long,
)

open class CipherSupabaseException(val statusCode: Int, message: String) : IOException(message)

/** Refresh token rejected (invalid_grant / revoked / no session): the
 *  session is dead, this is NOT a network failure. Callers must not map
 *  it to the original network-error toasts; CipherBackend.rest() flags
 *  the original unauthorized state instead. Still an IOException so
 *  existing catch sites keep compiling/behaving until updated. */
class CipherSessionExpiredException(message: String) : CipherSupabaseException(401, message)

class CipherSupabaseClient(context: Context) {

  private val prefs: SharedPreferences =
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  // Shared client: one connection pool for every CipherSupabaseClient instance.
  private val http: OkHttpClient = SHARED_HTTP

  @Volatile
  var session: CipherSession? = loadSession()
    private set

  val isSignedIn: Boolean get() = session != null

  // ------------------------------------------------------------------ Auth

  suspend fun signUp(email: String, password: String): JSONObject =
    authRequest("signup", JSONObject().put("email", email).put("password", password))

  suspend fun signIn(email: String, password: String): CipherSession {
    val generation = SESSION_GENERATION.get()
    val body = JSONObject().put("email", email).put("password", password)
    val json = authRequest("token?grant_type=password", body)
    return saveSession(json, generation)
  }

  /**
   * Exchange a one-time token hash (issued server-side after reverse-
   * WhatsApp verification) for a normal Supabase session. Same session
   * storage and provisioning path as email sign-in.
   */
  suspend fun verifyTokenHash(type: String, tokenHash: String): CipherSession {
    // Phone login and Cipher Login both land here: same atomic,
    // confirmed session persistence as every other sign-in (8.38.32).
    val generation = SESSION_GENERATION.get()
    val body = JSONObject().put("type", type).put("token_hash", tokenHash)
    val json = authRequest("verify", body)
    return saveSession(json, generation)
  }

  /**
   * Single-flight silent refresh (8.38.32). All callers share
   * [REFRESH_MUTEX], so parallel 401/403s, the proactive keeper timer
   * and foreground checks rotate the refresh token exactly once.
   * Transient failures (offline, 429, 5xx, unknown 403) propagate as
   * IOException and NEVER end the session; only a definitive auth
   * rejection (invalid/rotated-away/revoked refresh token, banned
   * user) becomes [CipherSessionExpiredException], and only after
   * re-checking whether another instance already persisted a newer
   * token (rotation race) instead of re-presenting a used token.
   */
  suspend fun refreshSession(
    force: Boolean = false,
    failedAccessToken: String? = null,
  ): CipherSession =
    REFRESH_MUTEX.withLock {
      adoptPersistedSession()
      retryPendingSessionPersist()
      val current = session ?: throw CipherSessionExpiredException("No Cipher Supabase session")
      val nowSeconds = System.currentTimeMillis() / 1000
      // Proactive window: refresh 5 minutes before expiry, not at the
      // last minute, so a slow network cannot strand the session.
      if (!force && current.expiresAtEpochSeconds > nowSeconds + 300) return@withLock current
      // Forced after a 401/403, but another caller already rotated
      // past the token that failed: reuse it instead of rotating again.
      if (force && failedAccessToken != null &&
        current.accessToken != failedAccessToken &&
        current.expiresAtEpochSeconds > nowSeconds + 60
      ) return@withLock current
      // A genuine 403 (beta gate, RLS, ban) retries with the token a
      // forced refresh just minted; do not rotate again for every
      // repeated 403 in a polling loop.
      if (force && current.accessToken == lastForcedRefreshToken &&
        System.currentTimeMillis() - lastForcedRefreshAtMillis < 20_000
      ) return@withLock current
      val generation = SESSION_GENERATION.get()
      var refreshToken = current.refreshToken
      var attempt = 0
      while (true) {
        attempt++
        val json = try {
          authRequest("token?grant_type=refresh_token",
            JSONObject().put("refresh_token", refreshToken))
        } catch (e: CipherSupabaseException) {
          if (!isDefinitiveRefreshFailure(e)) throw e
          if (attempt == 1) {
            // Another instance may have rotated and persisted while
            // this request was in flight; adopt that token and retry
            // with it. Never re-present the same rejected token:
            // reuse detection could revoke the whole session family.
            delay(1_200)
            adoptPersistedSession()
            val newer = loadSession()?.takeIf {
              it.userId == current.userId && it.refreshToken != refreshToken
            } ?: session?.takeIf {
              it.userId == current.userId && it.refreshToken != refreshToken
            }
            if (newer != null) {
              refreshToken = newer.refreshToken
              continue
            }
          }
          throw CipherSessionExpiredException(e.message ?: "Cipher session expired")
        }
        val saved = saveSession(json, generation, expectedUserId = current.userId)
        if (force) {
          lastForcedRefreshToken = saved.accessToken
          lastForcedRefreshAtMillis = System.currentTimeMillis()
        }
        return@withLock saved
      }
      @Suppress("UNREACHABLE_CODE")
      throw IllegalStateException("unreachable")
    }

  private fun isDefinitiveRefreshFailure(e: CipherSupabaseException): Boolean {
    val message = e.message.orEmpty().lowercase()
    // Supabase project restriction (402 exceed_egress_quota) and
    // rate limiting block auth/token/REST without touching the
    // session: keep session + last data, keeper retries with
    // backoff, NEVER logout/dead (8.38.32 server finding).
    if (e.statusCode == 402 || e.statusCode == 429 ||
      message.contains("exceed_egress_quota") ||
      message.contains("quota") ||
      message.contains("rate limit") ||
      message.contains("too many requests")
    ) return false
    // Only explicit ban/revocation codes (plus a definitively
    // rejected refresh token) translate to the original login.
    if (message.contains("account_banned") ||
      message.contains("session_revoked") ||
      message.contains("invalid_grant") ||
      message.contains("invalid refresh token") ||
      message.contains("refresh_token_not_found") ||
      message.contains("session_not_found") ||
      message.contains("already used") ||
      message.contains("user_banned") ||
      message.contains("user is banned")
    ) return true
    // Existing behaviour for the auth endpoint's own rejections.
    // A generic 403 (gateway/WAF) stays transient: keep the session.
    return e.statusCode == 400 || e.statusCode == 401
  }

  /**
   * Global 401/403 helper (8.38.32): run [block] with a valid token;
   * on 401/403 force ONE single-flight refresh and retry the original
   * request once with the fresh JWT. A 401/403 request was rejected,
   * not applied, so replaying it cannot duplicate a write. A dead
   * refresh surfaces as [CipherSessionExpiredException]; a transient
   * refresh failure surfaces as its IOException and the session and
   * all local data stay exactly as they are.
   */
  suspend fun <T> withFreshSessionRetry(block: suspend (String) -> T): T {
    val token = validAccessToken()
    return try {
      block(token)
    } catch (e: CipherSupabaseException) {
      if (e is CipherSessionExpiredException ||
        (e.statusCode != 401 && e.statusCode != 403)
      ) throw e
      val refreshed = refreshSession(force = true, failedAccessToken = token)
      block(refreshed.accessToken)
    }
  }

  /** Drop the local session without a server call (account deleted,
   *  approved new primary, admin ban). Bumps the generation first so
   *  an in-flight refresh can never resurrect the cleared session. */
  fun clearLocalSession() {
    synchronized(SESSION_LOCK) {
      SESSION_GENERATION.incrementAndGet()
      pendingPersistSession = null
      session = null
      clearPrefsConfirmed()
    }
  }

  private fun clearPrefsConfirmed() {
    repeat(3) {
      if (prefs.edit().clear().commit() &&
        prefs.getString(KEY_ACCESS_TOKEN, null) == null
      ) return
    }
  }

  /** Forgot password: Supabase sends a reset email. */
  suspend fun requestPasswordReset(email: String) {
    request(
      method = "POST",
      path = "/auth/v1/recover",
      body = JSONObject().put("email", email.trim()),
      accessToken = null,
    )
  }

  suspend fun signOut() {
    // Explicit user sign-out only. Invalidate in-flight refreshes
    // first so their late save cannot resurrect this session.
    val current = session
    synchronized(SESSION_LOCK) {
      SESSION_GENERATION.incrementAndGet()
      pendingPersistSession = null
    }
    if (current != null) {
      runCatching {
        request(
          method = "POST",
          path = "/auth/v1/logout",
          body = JSONObject(),
          accessToken = current.accessToken,
        )
      }
    }
    synchronized(SESSION_LOCK) {
      session = null
      clearPrefsConfirmed()
    }
  }

  // ------------------------------------------------- MFA (TOTP) + account
  // Supabase Auth native TOTP MFA: enroll -> challenge -> verify raises the
  // session to AAL2. Passkey/WebAuthn factors are not offered by Supabase
  // Auth, so there is deliberately no fake passkey path here.

  private suspend fun authed(method: String, path: String, body: JSONObject? = null): JSONObject =
    withFreshSessionRetry { token -> request(method, path, body, token) }

  suspend fun enrollTotp(friendlyName: String): JSONObject =
    authed("POST", "/auth/v1/factors",
      JSONObject().put("factor_type", "totp").put("friendly_name", friendlyName))

  suspend fun challengeFactor(factorId: String): JSONObject =
    authed("POST", "/auth/v1/factors/$factorId/challenge", JSONObject())

  suspend fun verifyFactor(factorId: String, challengeId: String, code: String): CipherSession {
    val json = authed("POST", "/auth/v1/factors/$factorId/verify",
      JSONObject().put("challenge_id", challengeId).put("code", code.trim()))
    return saveSession(json)
  }

  suspend fun listFactors(): JSONArray =
    authed("GET", "/auth/v1/user").optJSONArray("factors") ?: JSONArray()

  suspend fun unenrollFactor(factorId: String) {
    authed("DELETE", "/auth/v1/factors/$factorId")
  }

  /** Authenticator assurance level from the access-token JWT claim. */
  fun currentAal(): String {
    val token = session?.accessToken ?: return "aal1"
    return runCatching {
      val payload = token.split(".")[1]
      val decoded = android.util.Base64.decode(
        payload, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING)
      JSONObject(String(decoded, Charsets.UTF_8)).optString("aal", "aal1")
    }.getOrDefault("aal1")
  }

  suspend fun updatePassword(newPassword: String) {
    authed("PUT", "/auth/v1/user", JSONObject().put("password", newPassword))
  }

  /** Supabase emails a confirmation link to the new address. */
  suspend fun updateEmail(newEmail: String) {
    authed("PUT", "/auth/v1/user", JSONObject().put("email", newEmail.trim()))
  }

  suspend fun signOutOtherSessions() {
    authed("POST", "/auth/v1/logout?scope=others", JSONObject())
  }

  private suspend fun authRequest(path: String, body: JSONObject): JSONObject =
    request(method = "POST", path = "/auth/v1/$path", body = body, accessToken = null)

  /**
   * Persist a session atomically and confirm the write (8.38.32):
   * all four fields in one editor, commit(), then read back and
   * compare, retrying the commit. The refresh token just rotated
   * server-side; losing this write to process death would leave the
   * revoked token on disk and the next refresh would read as reuse.
   * If the disk write still fails, the rotated session stays in
   * memory as [pendingPersistSession] and is re-persisted on the
   * next keeper tick / token use; an older persisted session is
   * never adopted over it. A generation mismatch (explicit sign-out
   * or a newer sign-in while this request was in flight) drops the
   * save instead of resurrecting the old session.
   */
  private fun saveSession(
    json: JSONObject,
    generation: Long = SESSION_GENERATION.get(),
    expectedUserId: String? = null,
  ): CipherSession {
    val user = json.optJSONObject("user")
    // Some auth responses carry expires_in without expires_at; storing
    // 0 made validAccessToken() treat the token as never-expiring.
    val expiresAt = json.optLong("expires_at", 0L).takeIf { it > 0 }
      ?: (System.currentTimeMillis() / 1000 + json.optLong("expires_in", 3600L))
    val created = CipherSession(
      accessToken = json.optString("access_token"),
      refreshToken = json.optString("refresh_token"),
      userId = user?.optString("id")?.ifBlank { null }
        ?: expectedUserId ?: session?.userId.orEmpty(),
      expiresAtEpochSeconds = expiresAt,
    )
    if (created.accessToken.isBlank() || created.refreshToken.isBlank() ||
      created.userId.isBlank()
    ) {
      // Malformed auth response: transient, keep the old session.
      throw CipherSupabaseException(502, "cipher_auth_incomplete_response")
    }
    synchronized(SESSION_LOCK) {
      if (generation != SESSION_GENERATION.get()) {
        return session ?: throw CipherSessionExpiredException("Cipher session ended")
      }
      session = created
      pendingPersistSession =
        if (persistSessionConfirmed(created)) null else created
      // Invalidate any refresh/sign-in still holding the old
      // generation; its late save must not overwrite this session.
      SESSION_GENERATION.incrementAndGet()
    }
    return created
  }

  private fun persistSessionConfirmed(created: CipherSession): Boolean {
    repeat(3) {
      val committed = prefs.edit()
        .putString(KEY_ACCESS_TOKEN, created.accessToken)
        .putString(KEY_REFRESH_TOKEN, created.refreshToken)
        .putString(KEY_USER_ID, created.userId)
        .putLong(KEY_EXPIRES_AT, created.expiresAtEpochSeconds)
        .commit()
      if (committed && loadSession() == created) return true
    }
    return false
  }

  /** Re-persist a rotated session whose confirmed write failed. */
  fun retryPendingSessionPersist() {
    val pending = pendingPersistSession ?: return
    synchronized(SESSION_LOCK) {
      if (pendingPersistSession == pending &&
        persistSessionConfirmed(pending)
      ) {
        pendingPersistSession = null
      }
    }
  }

  private fun loadSession(): CipherSession? {
    val access = prefs.getString(KEY_ACCESS_TOKEN, null)?.ifBlank { null }
      ?: return null
    val refresh = prefs.getString(KEY_REFRESH_TOKEN, null)?.ifBlank { null }
      ?: return null
    val userId = prefs.getString(KEY_USER_ID, null)?.ifBlank { null }
      ?: return null
    return CipherSession(access, refresh, userId, prefs.getLong(KEY_EXPIRES_AT, 0L))
  }

  /**
   * Adopt the persisted session when another instance rotated it,
   * and drop the in-memory copy when it was cleared elsewhere
   * (explicit sign-out / session ended). Never adopt an older
   * persisted session over a newer in-memory rotation whose disk
   * write is still pending.
   */
  private fun adoptPersistedSession() {
    val persisted = loadSession()
    val current = session
    if (persisted == null) {
      if (pendingPersistSession == null) session = null
      return
    }
    if (current == null) {
      if (pendingPersistSession == null) session = persisted
      return
    }
    if (persisted.refreshToken == current.refreshToken) {
      if (persisted.expiresAtEpochSeconds > current.expiresAtEpochSeconds) {
        session = persisted
      }
      return
    }
    if (pendingPersistSession != null) return
    if (persisted.expiresAtEpochSeconds >= current.expiresAtEpochSeconds) {
      session = persisted
    }
  }

  suspend fun validAccessToken(): String {
    adoptPersistedSession()
    retryPendingSessionPersist()
    val current = session ?: throw CipherSessionExpiredException("Sign in to Cipher Supabase first")
    val nowSeconds = System.currentTimeMillis() / 1000
    // expiresAt == 0 (legacy save without expiry) means unknown, not
    // never-expires: refresh once instead of sending a stale token.
    // 5-minute proactive window, same as the keeper timer.
    if (current.expiresAtEpochSeconds != 0L &&
      current.expiresAtEpochSeconds > nowSeconds + 300
    ) {
      return current.accessToken
    }
    // Offline near expiry: do not pay a refresh connect-timeout on
    // every request. The keeper retries with backoff; forced
    // 401/403 refreshes bypass this cooldown.
    if (System.currentTimeMillis() - lastTransientRefreshFailureAtMillis < 30_000) {
      return current.accessToken
    }
    return try {
      refreshSession().accessToken
    } catch (e: CipherSessionExpiredException) {
      throw e
    } catch (e: IOException) {
      lastTransientRefreshFailureAtMillis = System.currentTimeMillis()
      // Refresh unreachable (offline/5xx): keep the session and let
      // the server judge the current token; the caller's 401/403
      // path force-refreshes and surfaces the real network error if
      // it is still unreachable. Never a logout.
      current.accessToken
    }
  }

  // ------------------------------------------------------------- PostgREST

  suspend fun upsertProfile(username: String?, displayName: String?, about: String?): JSONArray {
    val userId = session?.userId ?: throw CipherSupabaseException(401, "Sign in first")
    // Only non-null fields: a merge-upsert with about:null would wipe the bio.
    val row = JSONObject().put("user_id", userId)
    if (username != null) row.put("username", username)
    if (displayName != null) row.put("display_name", displayName)
    if (about != null) row.put("about", about)
    return restArray(
      method = "POST",
      path = "/rest/v1/cipher_profiles?on_conflict=user_id",
      body = JSONArray().put(row),
      prefer = "resolution=merge-duplicates,return=representation",
    )
  }

  suspend fun registerDevice(
    deviceId: Int,
    registrationId: Int,
    identityKeyPublic: String,
    signedPreKeyId: Int,
    signedPreKeyPublic: String,
    signedPreKeySignature: String,
  ): JSONArray {
    val userId = session?.userId ?: throw CipherSupabaseException(401, "Sign in first")
    val row = JSONObject()
      .put("user_id", userId)
      .put("device_id", deviceId)
      .put("registration_id", registrationId)
      .put("identity_key_public", identityKeyPublic)
      .put("signed_prekey_id", signedPreKeyId)
      .put("signed_prekey_public", signedPreKeyPublic)
      .put("signed_prekey_signature", signedPreKeySignature)
    return restArray(
      method = "POST",
      path = "/rest/v1/cipher_devices?on_conflict=user_id,device_id",
      body = JSONArray().put(row),
      prefer = "resolution=merge-duplicates,return=representation",
    )
  }

  /** Atomically claims one one-time prekey for a peer device via RPC. */
  suspend fun claimPreKeyBundle(peerUserId: String, peerDeviceId: Int): JSONObject =
    rpc(
      "cipher_claim_prekey_bundle",
      JSONObject().put("p_user_id", peerUserId).put("p_device_id", peerDeviceId),
    )

  suspend fun createConversation(
    kind: String,
    title: String?,
    memberUserIds: List<String>,
  ): String {
    val result = rpcRaw(
      "cipher_create_conversation",
      JSONObject()
        .put("p_kind", kind)
        .put("p_title", title ?: JSONObject.NULL)
        .put("p_member_ids", JSONArray(memberUserIds)),
    )
    return result.trim().trim('"')
  }

  /** Sends an already-encrypted payload. Plaintext must never reach Supabase. */
  suspend fun sendEncryptedMessage(
    conversationId: String,
    senderDeviceId: Int,
    clientMessageId: String,
    ciphertextBase64: String,
    protocolVersion: Int = 1,
  ): JSONArray {
    val userId = session?.userId ?: throw CipherSupabaseException(401, "Sign in first")
    val row = JSONObject()
      .put("conversation_id", conversationId)
      .put("sender_id", userId)
      .put("sender_device_id", senderDeviceId)
      .put("client_message_id", clientMessageId)
      .put("ciphertext", ciphertextBase64)
      .put("protocol_version", protocolVersion)
    return restArray(
      method = "POST",
      path = "/rest/v1/cipher_messages",
      body = JSONArray().put(row),
      prefer = "return=representation",
    )
  }

  suspend fun fetchMessages(conversationId: String, limit: Int = 100): JSONArray =
    restArray(
      method = "GET",
      path = "/rest/v1/cipher_messages?conversation_id=eq.$conversationId" +
        "&select=*&order=sent_at.desc&limit=$limit",
      body = null,
    )

  suspend fun markReceipt(messageId: String, delivered: Boolean, read: Boolean): JSONArray {
    val userId = session?.userId ?: throw CipherSupabaseException(401, "Sign in first")
    val now = java.time.Instant.now().toString()
    // Omit unset fields: merge-duplicates with explicit nulls would
    // erase an earlier read_at when only delivery is reported later.
    val row = JSONObject()
      .put("message_id", messageId)
      .put("user_id", userId)
    if (delivered) row.put("delivered_at", now)
    if (read) row.put("read_at", now)
    return restArray(
      method = "POST",
      path = "/rest/v1/cipher_message_receipts?on_conflict=message_id,user_id",
      body = JSONArray().put(row),
      prefer = "resolution=merge-duplicates,return=representation",
    )
  }

  suspend fun registerPushToken(deviceId: Int, provider: String, token: String): JSONArray {
    val userId = session?.userId ?: throw CipherSupabaseException(401, "Sign in first")
    val row = JSONObject()
      .put("user_id", userId)
      .put("device_id", deviceId)
      .put("provider", provider)
      .put("token", token)
    return restArray(
      method = "POST",
      path = "/rest/v1/cipher_push_tokens?on_conflict=user_id,device_id,provider",
      body = JSONArray().put(row),
      prefer = "resolution=merge-duplicates,return=representation",
    )
  }

  suspend fun rpc(functionName: String, args: JSONObject): JSONObject =
    JSONObject(rpcRaw(functionName, args).ifBlank { "{}" })

  private suspend fun rpcRaw(functionName: String, args: JSONObject): String =
    withFreshSessionRetry { token ->
      requestRaw("POST", "/rest/v1/rpc/$functionName", args.toString(), token)
    }

  private suspend fun restArray(
    method: String,
    path: String,
    body: JSONArray?,
    prefer: String? = null,
  ): JSONArray {
    val text = withFreshSessionRetry { token ->
      requestRaw(method, path, body?.toString(), token, prefer)
    }
    return if (text.isBlank()) JSONArray() else JSONArray(text)
  }

  // --------------------------------------------------------------- Storage

  /** Uploads encrypted attachment bytes to the private Cipher bucket. */
  suspend fun uploadEncryptedAttachment(
    conversationId: String,
    objectName: String,
    encryptedBytes: ByteArray,
  ): JSONObject {
    val path = "$conversationId/$objectName"
    suspend fun uploadOnce(token: String): String = withContext(Dispatchers.IO) {
      val request = Request.Builder()
        .url("${CipherSupabaseConfig.url}/storage/v1/object/cipher-encrypted-media/$path")
        .header("apikey", CipherSupabaseConfig.publishableKey)
        .header("Authorization", "Bearer $token")
        // Deterministic object names make retries idempotent.
        .header("x-upsert", "true")
        .post(encryptedBytes.toRequestBody(OCTET_STREAM))
        .build()
      executeForText(request, MEDIA_HTTP)
    }
    val text = withFreshSessionRetry { token -> uploadOnce(token) }
    return JSONObject(text.ifBlank { "{}" })
  }

  suspend fun downloadEncryptedAttachment(conversationId: String, objectName: String): ByteArray =
    withFreshSessionRetry { token ->
      withContext(Dispatchers.IO) {
        val path = "$conversationId/$objectName"
        val request = Request.Builder()
          .url("${CipherSupabaseConfig.url}/storage/v1/object/cipher-encrypted-media/$path")
          .header("apikey", CipherSupabaseConfig.publishableKey)
          .header("Authorization", "Bearer $token")
          .get()
          .build()
        MEDIA_HTTP.newCall(request).execute().use { response ->
          if (!response.isSuccessful) {
            throw CipherSupabaseException(response.code, response.body?.string().orEmpty())
          }
          response.body?.bytes() ?: ByteArray(0)
        }
      }
    }

  // -------------------------------------------------------------- Realtime

  /**
   * Opens a Realtime websocket for new encrypted messages in one conversation.
   * Caller owns the returned socket and must close it. Payloads stay encrypted.
   */
  suspend fun subscribeToMessages(
    conversationId: String,
    onMessage: (JSONObject) -> Unit,
    onFailure: (Throwable) -> Unit,
  ): WebSocket {
    val token = validAccessToken()
    val wsUrl = CipherSupabaseConfig.url.replaceFirst("https://", "wss://") +
      "/realtime/v1/websocket?apikey=${CipherSupabaseConfig.publishableKey}&vsn=1.0.0"
    val request = Request.Builder().url(wsUrl).build()
    val joinPayload = JSONObject()
      .put("topic", "realtime:public:cipher_messages:conversation_id=eq.$conversationId")
      .put("event", "phx_join")
      .put(
        "payload",
        JSONObject()
          .put("config", JSONObject().put("broadcast", JSONObject().put("self", false)))
          .put("access_token", token),
      )
      .put("ref", "1")
    return http.newWebSocket(request, object : WebSocketListener() {
      override fun onOpen(webSocket: WebSocket, response: Response) {
        webSocket.send(joinPayload.toString())
      }

      override fun onMessage(webSocket: WebSocket, text: String) {
        runCatching { JSONObject(text) }.getOrNull()?.let(onMessage)
      }

      override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        onFailure(t)
      }
    })
  }

  // ------------------------------------------------------------------ HTTP

  private suspend fun request(
    method: String,
    path: String,
    body: JSONObject?,
    accessToken: String?,
  ): JSONObject {
    val text = requestRaw(method, path, body?.toString(), accessToken)
    return JSONObject(text.ifBlank { "{}" })
  }

  private suspend fun requestRaw(
    method: String,
    path: String,
    body: String?,
    accessToken: String?,
    prefer: String? = null,
  ): String = withContext(Dispatchers.IO) {
    val builder = Request.Builder()
      .url(CipherSupabaseConfig.url + path)
      .header("apikey", CipherSupabaseConfig.publishableKey)
      .header("Content-Type", "application/json")
    if (accessToken != null) {
      builder.header("Authorization", "Bearer $accessToken")
    }
    if (prefer != null) {
      builder.header("Prefer", prefer)
    }
    val requestBody = body?.toRequestBody(JSON_MEDIA_TYPE)
    when (method) {
      "GET" -> builder.get()
      "POST" -> builder.post(requestBody ?: "{}".toRequestBody(JSON_MEDIA_TYPE))
      "PATCH" -> builder.patch(requestBody ?: "{}".toRequestBody(JSON_MEDIA_TYPE))
      "PUT" -> builder.put(requestBody ?: "{}".toRequestBody(JSON_MEDIA_TYPE))
      "DELETE" -> builder.delete(requestBody)
      else -> builder.method(method, requestBody)
    }
    executeForText(builder.build())
  }

  private fun executeForText(request: Request, client: OkHttpClient = http): String {
    client.newCall(request).execute().use { response ->
      val text = response.body?.string().orEmpty()
      if (!response.isSuccessful) {
        throw CipherSupabaseException(response.code, text.ifBlank { response.message })
      }
      return text
    }
  }

  /** List object paths under a prefix (own folder) in a bucket. */
  suspend fun listStoragePaths(bucket: String, prefix: String): List<String> {
    val text = withFreshSessionRetry { token ->
      requestRaw(
        method = "POST",
        path = "/storage/v1/object/list/$bucket",
        body = JSONObject().put("prefix", prefix).put("limit", 1000).toString(),
        accessToken = token,
      )
    }
    val arr = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
      val name = arr.getJSONObject(i).optString("name")
      if (name.isBlank() || name == "null") null else "$prefix/$name"
    }
  }

  /** Delete objects by path in a bucket (Storage API, RLS enforced). */
  suspend fun deleteStoragePaths(bucket: String, paths: List<String>) {
    if (paths.isEmpty()) return
    withFreshSessionRetry { token ->
      requestRaw(
        method = "DELETE",
        path = "/storage/v1/object/$bucket",
        body = JSONObject().put("prefixes", JSONArray(paths)).toString(),
        accessToken = token,
      )
    }
  }

  companion object {
    private val REFRESH_MUTEX = Mutex()
    private val SESSION_LOCK = Any()
    private val SESSION_GENERATION = AtomicLong(0)
    @Volatile private var pendingPersistSession: CipherSession? = null
    @Volatile private var lastForcedRefreshToken: String? = null
    @Volatile private var lastForcedRefreshAtMillis = 0L
    @Volatile private var lastTransientRefreshFailureAtMillis = 0L
    private const val PREFS_NAME = "cipher_supabase_session"
    private const val KEY_ACCESS_TOKEN = "access_token"
    private const val KEY_REFRESH_TOKEN = "refresh_token"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_EXPIRES_AT = "expires_at"
    private val SHARED_HTTP: OkHttpClient = OkHttpClient.Builder()
      .connectTimeout(20, TimeUnit.SECONDS)
      .readTimeout(60, TimeUnit.SECONDS)
      .writeTimeout(60, TimeUnit.SECONDS)
      .build()
    // Photos/videos on mobile data legitimately need longer than the
    // 60s API timeout; a timeout here looked like Processing forever
    // because the send job kept retrying the whole upload.
    private val MEDIA_HTTP: OkHttpClient = SHARED_HTTP.newBuilder()
      .readTimeout(5, TimeUnit.MINUTES)
      .writeTimeout(5, TimeUnit.MINUTES)
      .callTimeout(10, TimeUnit.MINUTES)
      .build()
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val OCTET_STREAM = "application/octet-stream".toMediaType()
  }
}
