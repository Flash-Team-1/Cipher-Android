package org.flash.cipher.admin

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Calendar
import java.util.Locale
import java.util.zip.CRC32

private val SignalBlue = Color(0xFF2C58C3)
private val SignalBlueDark = Color(0xFFB6C5FA)

private fun ar(): Boolean = Locale.getDefault().language == "ar"
private fun t(arText: String, enText: String): String = if (ar()) arText else enText

private const val REFRESH_WINDOW_MS = 5 * 60_000L

class Api(private val ctx: Context) {
  @Volatile var accessToken: String? = null
  @Volatile var userId: String? = null
  @Volatile private var expiresAtMillis: Long = 0L
  private val refreshLock = Any()
  private val prefs get() = ctx.getSharedPreferences("cipher_admin", Context.MODE_PRIVATE)

  private class AuthExpiredException(message: String, val code: Int = 401) :
    IllegalStateException(message)
  private class HttpException(val code: Int, message: String) :
    IllegalStateException(message)

  // Permanent session: signing out happens only by the user's own choice
  // (signOut) or a definitive server revocation of the refresh token.
  // Network errors, timeouts, 429 and 5xx are TRANSIENT: the stored
  // session is kept untouched and refresh is retried later.
  private enum class RefreshResult { SUCCESS, NO_SESSION, REVOKED, TRANSIENT }

  private fun sessionExpiredMessage(): String =
    t("انتهت الجلسة، سجّل دخولك مرة أخرى", "Your session expired. Please sign in again.")

  fun hasStoredSession(): Boolean =
    !prefs.getString("refresh", null).isNullOrBlank()

  // Transient = keep the stored session and retry later, never log out:
  // network failures, 402 exceed_egress_quota, 429 and 5xx.
  fun isTransientFailure(e: Throwable): Boolean {
    if (e is java.io.IOException) return true
    if (e is HttpException && (e.code == 402 || e.code == 429 || e.code >= 500)) {
      return true
    }
    val raw = e.message.orEmpty()
    return raw.contains("exceed_egress_quota", ignoreCase = true) ||
      raw.contains("network", ignoreCase = true) ||
      raw.contains("Unable to resolve host", ignoreCase = true) ||
      raw.contains("Failed to connect", ignoreCase = true) ||
      raw.contains("timeout", ignoreCase = true)
  }

  private fun clearSession() {
    accessToken = null; userId = null; expiresAtMillis = 0L
    prefs.edit().clear().commit()
  }

  private fun loadPersistedSession() {
    if (accessToken == null) {
      accessToken = prefs.getString("access", null)?.ifBlank { null }
      userId = prefs.getString("user_id", null)?.ifBlank { null }
      expiresAtMillis = prefs.getLong("expires_at_millis", 0L)
    }
  }

  private fun isDefinitiveRevocation(e: Throwable): Boolean {
    if (e !is HttpException) return false
    if (e.code !in listOf(400, 401, 403)) return false
    val m = e.message.orEmpty().lowercase()
    // Only a definitive revocation/ban returns to the original Login
    // screen. 402 (exceed_egress_quota), 429, 5xx and network failures
    // never reach here as definitive: they keep the session and retry.
    return listOf("invalid_grant", "refresh_token_not_found",
      "refresh token not found", "invalid refresh token",
      "session_not_found", "session not found", "session_revoked",
      "user_not_found", "user_banned", "account_banned",
      "refresh_token_already_used").any { m.contains(it) }
  }

  private fun refreshSessionLocked(): RefreshResult {
    val refresh = prefs.getString("refresh", null)?.ifBlank { null }
      ?: return RefreshResult.NO_SESSION
    return try {
      applySession(JSONObject(callOnce("POST", "/auth/v1/token?grant_type=refresh_token",
        JSONObject().put("refresh_token", refresh).toString(), auth = false)))
      RefreshResult.SUCCESS
    } catch (e: Throwable) {
      if (isDefinitiveRevocation(e)) {
        clearSession(); RefreshResult.REVOKED
      } else RefreshResult.TRANSIENT
    }
  }

  // Single-flight: callers that failed with the same (now replaced) token
  // coalesce onto the one refresh that already happened instead of
  // rotating the refresh token again.
  private fun refreshSession(failedToken: String? = null): RefreshResult =
    synchronized(refreshLock) {
      if (failedToken != null && accessToken != null &&
          accessToken != failedToken &&
          (expiresAtMillis == 0L ||
            System.currentTimeMillis() < expiresAtMillis - REFRESH_WINDOW_MS)) {
        RefreshResult.SUCCESS
      } else refreshSessionLocked()
    }

  private fun ensureFreshSession() {
    loadPersistedSession()
    if (accessToken != null && expiresAtMillis > 0 &&
        System.currentTimeMillis() >= expiresAtMillis - REFRESH_WINDOW_MS) {
      when (refreshSession(failedToken = accessToken)) {
        RefreshResult.SUCCESS -> Unit
        // Transient failure: keep the session and let the request itself
        // run (the access token may still be valid inside the window);
        // a 401/403 then goes through refresh-and-retry below.
        RefreshResult.TRANSIENT -> Unit
        RefreshResult.NO_SESSION, RefreshResult.REVOKED ->
          throw IllegalStateException(sessionExpiredMessage())
      }
    }
  }

  // Proactive silent refresh even while the app sits idle, so the access
  // token is renewed before expiry instead of only on the next request.
  init {
    Thread {
      while (true) {
        runCatching {
          Thread.sleep(30_000L)
          loadPersistedSession()
          if (accessToken != null && expiresAtMillis > 0 &&
              System.currentTimeMillis() >= expiresAtMillis - REFRESH_WINDOW_MS) {
            refreshSession(failedToken = accessToken)
          }
        }
      }
    }.apply { isDaemon = true; name = "cipher-admin-session-refresh"; start() }
  }

  private fun call(method: String, path: String, body: String?, auth: Boolean = true): String {
    if (auth) ensureFreshSession()
    val sentToken = accessToken
    return try {
      callOnce(method, path, body, auth)
    } catch (e: AuthExpiredException) {
      if (!auth) throw IllegalStateException(sessionExpiredMessage())
      when (refreshSession(failedToken = sentToken)) {
        RefreshResult.SUCCESS -> Unit
        // Keep the stored session; surface the existing network message.
        RefreshResult.TRANSIENT ->
          throw IllegalStateException("network refresh failed")
        RefreshResult.NO_SESSION, RefreshResult.REVOKED ->
          throw IllegalStateException(sessionExpiredMessage())
      }
      // A 401/403 auth response means the original request was rejected
      // before it ran, so retrying it once cannot duplicate announcements.
      try {
        callOnce(method, path, body, auth)
      } catch (e2: AuthExpiredException) {
        // A repeated 403 is a permission answer, not an expired session:
        // keep the session and surface the server's own message.
        if (e2.code == 403) throw IllegalStateException(e2.message)
        throw IllegalStateException(sessionExpiredMessage())
      }
    }
  }

  private fun callOnce(method: String, path: String, body: String?, auth: Boolean = true): String {
    val conn = URL(BuildConfig.SUPABASE_URL + path).openConnection() as HttpURLConnection
    conn.requestMethod = method
    conn.setRequestProperty("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY)
    if (auth && accessToken != null) conn.setRequestProperty("Authorization", "Bearer $accessToken")
    conn.setRequestProperty("Content-Type", "application/json")
    conn.connectTimeout = 20000; conn.readTimeout = 30000
    if (body != null) {
      conn.doOutput = true
      OutputStreamWriter(conn.outputStream).use { it.write(body) }
    }
    val code = conn.responseCode
    val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
      ?.bufferedReader()?.readText().orEmpty()
    if (code !in 200..299) {
      val msg = runCatching { JSONObject(text).optString("message") }.getOrNull()
        ?.ifBlank { null } ?: runCatching { JSONObject(text).optString("msg") }.getOrNull()
        ?.ifBlank { null } ?: text.ifBlank { "HTTP $code" }
      if (auth && (code == 401 || code == 403 ||
          msg.contains("JWT expired", ignoreCase = true) ||
          msg.contains("token is expired", ignoreCase = true))) {
        throw AuthExpiredException(msg, code)
      }
      throw HttpException(code, msg)
    }
    return text
  }

  private fun applySession(json: JSONObject) {
    accessToken = json.getString("access_token")
    userId = json.getJSONObject("user").getString("id")
    val expiresIn = json.optLong("expires_in", 0L)
    val expiresAt = json.optLong("expires_at", 0L)
    expiresAtMillis = when {
      expiresAt > 0L -> expiresAt * 1000L
      expiresIn > 0L -> System.currentTimeMillis() + expiresIn * 1000L
      else -> 0L
    }
    val rotated = json.optString("refresh_token")
    // commit(), not apply(): a rotated refresh token must be on disk
    // before anything else runs, or a process kill right after rotation
    // would leave the already-consumed token stored and end the session.
    val edit = prefs.edit()
      .putString("access", accessToken)
      .putString("user_id", userId)
      .putLong("expires_at_millis", expiresAtMillis)
    if (rotated.isNotBlank()) edit.putString("refresh", rotated)
    edit.commit()
  }

  fun login(email: String, password: String) {
    val body = JSONObject().put("email", email.trim()).put("password", password).toString()
    applySession(JSONObject(call("POST", "/auth/v1/token?grant_type=password", body, auth = false)))
  }

  // --- Reverse-Telegram phone sign-in (free) ---
  // Same method as Cipher main/internal/Business: the user opens the
  // official Cipher Telegram bot (t.me/<bot>?start=<code>) and shares
  // their phone number with it; the server confirms. Phone verification alone
  // never grants admin access: the server only issues a session for an
  // already-linked account that already has Admin access (or is the
  // official account), and enterAdmin() re-checks the role afterwards.
  fun phoneAuth(body: JSONObject, auth: Boolean): JSONObject =
    JSONObject(call("POST", "/functions/v1/cipher-phone-auth", body.toString(), auth = auth))

  fun phoneConfig(): JSONObject =
    phoneAuth(JSONObject().put("action", "config"), auth = false)

  fun phoneStart(purpose: String, e164: String): JSONObject =
    phoneAuth(
      JSONObject().put("action", "start").put("purpose", purpose).put("phone_e164", e164),
      auth = purpose == "link"
    )

  fun phoneExchange(purpose: String, challengeId: String, pollSecret: String): JSONObject =
    phoneAuth(
      JSONObject().put("action", "exchange")
        .put("challenge_id", challengeId).put("poll_secret", pollSecret),
      auth = purpose == "link"
    )

  fun loginWithTokenHash(type: String, tokenHash: String) {
    val body = JSONObject().put("type", type).put("token_hash", tokenHash).toString()
    applySession(JSONObject(call("POST", "/auth/v1/verify", body, auth = false)))
  }

  fun adminApproveStart(): JSONObject =
    phoneAuth(JSONObject().put("action", "admin_approve_start"), auth = false)

  fun adminApproveExchange(approvalId: String, pollSecret: String): JSONObject =
    phoneAuth(
      JSONObject().put("action", "admin_approve_exchange")
        .put("approval_id", approvalId).put("poll_secret", pollSecret),
      auth = false
    )

  fun myPhone(): JSONObject = JSONObject(rpc("cipher_my_phone", JSONObject()))

  fun unlinkPhone(userId: String): JSONObject =
    JSONObject(rpc("cipher_admin_unlink_phone", JSONObject().put("p_user_id", userId)))

  // Startup: a persisted access token still outside the refresh window
  // restores with no network at all. Near/past expiry refreshes silently;
  // a transient failure still counts as restored (session kept, the
  // first request retries refresh) so being offline never signs out.
  fun restore(): Boolean {
    loadPersistedSession()
    if (!hasStoredSession()) return false
    if (accessToken != null && expiresAtMillis > 0 &&
        System.currentTimeMillis() < expiresAtMillis - REFRESH_WINDOW_MS) {
      return true
    }
    return when (refreshSession(failedToken = accessToken)) {
      RefreshResult.SUCCESS, RefreshResult.TRANSIENT -> true
      RefreshResult.NO_SESSION, RefreshResult.REVOKED -> false
    }
  }

  fun signOut() {
    runCatching { callOnce("POST", "/auth/v1/logout", "{}") }
    // Under the refresh lock so an in-flight silent refresh cannot
    // resurrect the session after the user's own sign-out.
    synchronized(refreshLock) { clearSession() }
  }

  fun myProfile(): JSONObject? {
    val arr = JSONArray(call("GET",
      "/rest/v1/cipher_profiles?user_id=eq.$userId&select=user_id,username,discriminator,display_name,is_official,is_verified,is_official_label,is_admin,is_banned", null))
    return if (arr.length() > 0) arr.getJSONObject(0) else null
  }

  fun users(): JSONArray {
    val arr = JSONArray(call("GET",
      "/rest/v1/cipher_profiles?select=user_id,username,discriminator,display_name,about,is_official,is_verified,verified_expires_at,is_official_label,is_admin,is_banned,can_contact_official&order=is_official.desc,username.asc&limit=500", null))
    val plans = runCatching { JSONArray(call("GET",
      "/rest/v1/cipher_backup_plans?select=user_id,plan", null)) }.getOrDefault(JSONArray())
    val badges = runCatching { JSONArray(call("GET",
      "/rest/v1/cipher_supporter_badges?select=user_id,badge,expires_at,featured", null)) }.getOrDefault(JSONArray())
    // Beta request/approval state (admin RLS read); empty before the
    // 8.38.9 migration is applied, so old servers degrade to "none".
    val beta = runCatching { JSONArray(call("GET",
      "/rest/v1/cipher_beta_subscribers?select=user_id,status,requested_at,decided_at", null)) }.getOrDefault(JSONArray())
    val betaById = (0 until beta.length()).associate {
      beta.getJSONObject(it).optString("user_id") to beta.getJSONObject(it) }
    val planById = (0 until plans.length()).associate {
      plans.getJSONObject(it).optString("user_id") to plans.getJSONObject(it).optString("plan") }
    val badgesById = (0 until badges.length()).map { badges.getJSONObject(it) }
      .groupBy { it.optString("user_id") }
    for (i in 0 until arr.length()) {
      val u = arr.getJSONObject(i)
      u.put("backup_plan", planById[u.optString("user_id")] ?: "free")
      val mine = badgesById[u.optString("user_id")] ?: emptyList()
      u.put("supporter_badges", JSONArray(mine.map { it.optString("badge") }))
      u.put("supporter_expiries", JSONObject(mine.associate {
        it.optString("badge") to it.optString("expires_at") }))
      u.put("supporter_featured", mine.firstOrNull { it.optBoolean("featured") }
        ?.optString("badge") ?: "")
      val betaRow = betaById[u.optString("user_id")]
      u.put("beta_status", betaRow?.optString("status") ?: "none")
      u.put("beta_requested_at", betaRow?.optString("requested_at") ?: "")
    }
    return arr
  }

  // Enriched server-side: reporter/reported/group/pack/sticker joined,
  // legacy sticker-pack reports unioned in. Admin-only RPC.
  fun reports(): JSONArray = JSONArray(rpc("cipher_admin_list_reports",
    JSONObject().put("p_limit", 200)))

  fun packs(): JSONArray = JSONArray(call("GET",
    "/rest/v1/cipher_sticker_packs?select=id,slug,title,author_name,description,cover_path,is_published,is_verified,verified_at,created_by,local_pack_id,version,created_at,suspended_at,deleted_at&deleted_at=is.null&order=created_at.desc&limit=200", null))

  // Built-in/original packs: catalog identity + verification state only.
  // No pack keys on the server or in Admin; app installs are untouched.
  fun blessedPacks(): JSONArray = JSONArray(call("GET",
    "/rest/v1/cipher_blessed_sticker_packs?select=pack_id,title,author_name,description,install_mode,is_verified,verified_at,cover_path,sticker_paths,sticker_count,sort_order&order=sort_order.asc", null))

  fun packStickers(packId: String): JSONArray = JSONArray(call("GET",
    "/rest/v1/cipher_stickers?pack_id=eq.$packId&select=id,emoji,object_path,sort_order&order=sort_order.asc,created_at.asc", null))

  fun setPackVerified(id: String, v: Boolean, blessed: Boolean) =
    if (blessed) rpc("cipher_admin_set_blessed_sticker_pack_verified",
      JSONObject().put("p_pack_id", id).put("p_verified", v))
    else rpc("cipher_admin_set_sticker_pack_verified",
      JSONObject().put("p_pack_id", id).put("p_verified", v))

  // Decoded sticker previews, keyed by object path. A pack detail grid
  // can hold 89 stickers; without this every recompose/reopen re-downloads
  // and re-decodes all of them.
  private val stickerImageCache =
    object : LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
      override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<String, Bitmap>?
      ): Boolean = size > 96
    }

  /** Sticker/cover image from the private cipher-stickers bucket. */
  fun downloadStickerImage(path: String): Bitmap? {
    val objectPath = normalizeStickerPath(path)
    if (objectPath.isBlank()) return null
    synchronized(stickerImageCache) { stickerImageCache[objectPath] }
      ?.let { return it }
    ensureFreshSession()
    val sentToken = accessToken
    val bitmap = try {
      downloadStickerImageOnce(objectPath)
    } catch (e: AuthExpiredException) {
      when (refreshSession(failedToken = sentToken)) {
        RefreshResult.SUCCESS -> downloadStickerImageOnce(objectPath)
        // Offline/transient: keep the session, placeholder for now.
        RefreshResult.TRANSIENT -> null
        RefreshResult.NO_SESSION, RefreshResult.REVOKED ->
          throw IllegalStateException(sessionExpiredMessage())
      }
    }
    if (bitmap != null) {
      synchronized(stickerImageCache) { stickerImageCache[objectPath] = bitmap }
    }
    return bitmap
  }

  // Catalog/report rows store bare object paths ("blessed/<pack>/s0.png"
  // for built-in packs, "<uid>/<pack>/<file>" for user packs), but accept
  // a bucket-prefixed path or a full storage URL too, so a path-format
  // drift can never silently turn every preview into a placeholder icon.
  private fun normalizeStickerPath(path: String): String {
    var p = path.trim()
    val marker = "/cipher-stickers/"
    val idx = p.indexOf(marker)
    if (idx >= 0) p = p.substring(idx + marker.length)
    if (p.startsWith("cipher-stickers/")) p = p.removePrefix("cipher-stickers/")
    return p.trimStart('/').substringBefore('?')
  }

  private fun downloadStickerImageOnce(path: String): Bitmap? {
    val safe = path.split("/").joinToString("/") {
      java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
    // 1.17 shipped only the direct object route and every cover/sticker
    // still placeholdered on device (WebP packs included), so try every
    // authenticated read route Storage offers for a private bucket, in
    // order, and only give up when all of them fail. A 401 anywhere is
    // session expiry and goes through the refresh-and-retry path above.
    val routes = listOf(
      "/storage/v1/object/authenticated/cipher-stickers/$safe",
      "/storage/v1/object/cipher-stickers/$safe")
    for (route in routes) {
      val bytes = fetchStorageBytes(BuildConfig.SUPABASE_URL + route, auth = true)
      if (bytes != null && bytes.isNotEmpty()) {
        decodeStickerBitmap(bytes)?.let { return it }
      }
    }
    // Last resort: ask Storage for a short-lived signed URL (same RLS
    // read policy), then fetch it. The signed URL carries its own
    // token, so no Authorization header is sent with that GET.
    val signed = runCatching {
      val body = call("POST", "/storage/v1/object/sign/cipher-stickers/$safe",
        JSONObject().put("expiresIn", 600).toString())
      JSONObject(body).optString("signedURL").ifBlank { null }
    }.getOrNull()
    if (signed != null) {
      val url = if (signed.startsWith("http")) signed
        else BuildConfig.SUPABASE_URL + "/storage/v1" +
          (if (signed.startsWith("/")) signed else "/$signed")
      val bytes = fetchStorageBytes(url, auth = false)
      if (bytes != null && bytes.isNotEmpty()) return decodeStickerBitmap(bytes)
    }
    return null
  }

  /** GET bytes from Storage; null on any non-2xx, 401 = session expiry. */
  private fun fetchStorageBytes(url: String, auth: Boolean): ByteArray? {
    val conn = URL(url).openConnection() as HttpURLConnection
    conn.requestMethod = "GET"
    conn.setRequestProperty("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY)
    if (auth && accessToken != null) {
      conn.setRequestProperty("Authorization", "Bearer $accessToken")
    }
    conn.connectTimeout = 20000; conn.readTimeout = 30000
    val code = conn.responseCode
    if (code == 401 || code == 403) throw AuthExpiredException("JWT expired", code)
    if (code !in 200..299) {
      runCatching { conn.errorStream?.close() }
      return null
    }
    return conn.inputStream.use { it.readBytes() }
  }

  /**
   * Decode a sticker preview. Static stickers are WebP and animated ones
   * are APNG (image/png) in both built-in and user packs. BitmapFactory
   * decodes WebP to its first frame, but on APNG it returns null or a
   * blank default image on many devices — that is why every Rocky Talk
   * (and other PNG built-in pack) cover/sticker showed the placeholder
   * icon even though the objects, paths, bucket and read policy are all
   * correct on the server. The main app never hits this because Glide
   * has a dedicated APNG decoder; Admin has no image library, so rebuild
   * a plain static PNG from the APNG first frame and decode that.
   */
  private fun decodeStickerBitmap(bytes: ByteArray): Bitmap? {
    // ImageDecoder (API 28+) natively decodes animated WebP and APNG
    // first frames; BitmapFactory alone placeholdered both on device.
    if (Build.VERSION.SDK_INT >= 28) {
      val decoded = runCatching {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(
          java.nio.ByteBuffer.wrap(bytes))) { decoder, info, _ ->
          decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
          val maxSide = maxOf(info.size.width, info.size.height)
          if (maxSide > 512) {
            val scale = 512f / maxSide
            decoder.setTargetSize(
              (info.size.width * scale).toInt().coerceAtLeast(1),
              (info.size.height * scale).toInt().coerceAtLeast(1))
          }
        }
      }.getOrNull()
      if (decoded != null && !isFullyTransparent(decoded)) return decoded
    }
    val direct = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    val apngFrames = apngFirstFramePngs(bytes)
    if (apngFrames.isEmpty()) return direct
    var fallback: Bitmap? = null
    for (frame in apngFrames) {
      val bitmap = BitmapFactory.decodeByteArray(frame, 0, frame.size)
        ?: continue
      if (!isFullyTransparent(bitmap)) return bitmap
      if (fallback == null) fallback = bitmap
    }
    if (direct != null && !isFullyTransparent(direct)) return direct
    return fallback ?: direct
  }

  private fun isFullyTransparent(bitmap: Bitmap): Boolean {
    if (!bitmap.hasAlpha()) return false
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    return pixels.all { it ushr 24 == 0 }
  }

  /**
   * Static-PNG candidates for an APNG's first frame, or empty if [bytes]
   * is not an APNG. First candidate: the IDAT image with the animation
   * chunks (acTL/fcTL/fdAT) stripped and IHDR resized to the first
   * frame's fcTL dimensions when that fcTL precedes IDAT (optimized
   * APNGs store a sub-rectangle first frame, so the raw file is not a
   * valid static PNG at canvas size). Second candidate, when present:
   * the first fdAT frame converted to IDAT, for APNGs whose IDAT is a
   * blank default image outside the animation. Palette/transparency
   * and other pre-IDAT chunks are preserved verbatim.
   */
  private fun apngFirstFramePngs(bytes: ByteArray): List<ByteArray> {
    val signature = byteArrayOf(
      0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    if (bytes.size < signature.size + 8 ||
        !bytes.copyOfRange(0, signature.size).contentEquals(signature)) {
      return emptyList()
    }
    fun intAt(offset: Int): Int =
      ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)

    var ihdr: ByteArray? = null
    val preIdatChunks = mutableListOf<ByteArray>()
    val idatChunks = mutableListOf<ByteArray>()
    var firstFrameSize: Pair<Int, Int>? = null
    var currentFrameSize: Pair<Int, Int>? = null
    var fdatFrameSize: Pair<Int, Int>? = null
    val fdatChunks = mutableListOf<ByteArray>()
    var collectingFdat = false
    var seenActl = false
    var seenIdat = false

    var pos = signature.size
    while (pos + 8 <= bytes.size) {
      val length = intAt(pos)
      if (length < 0 || pos + 12 + length > bytes.size) return emptyList()
      val type = String(bytes, pos + 4, 4, Charsets.US_ASCII)
      val payloadStart = pos + 8
      val rawChunk = bytes.copyOfRange(pos, pos + 12 + length)
      when (type) {
        "IHDR" -> ihdr = bytes.copyOfRange(payloadStart, payloadStart + length)
        "acTL" -> seenActl = true
        "fcTL" -> {
          if (length >= 20) {
            currentFrameSize = intAt(payloadStart + 4) to intAt(payloadStart + 8)
            if (!seenIdat && firstFrameSize == null) {
              firstFrameSize = currentFrameSize
            }
          }
          // A new frame control after fdAT data ends the first fdAT frame.
          if (fdatChunks.isNotEmpty()) collectingFdat = false
        }
        "IDAT" -> {
          seenIdat = true
          idatChunks += rawChunk
        }
        "fdAT" -> {
          // fdAT payload is a 4-byte sequence number + IDAT-style data.
          if (length > 4 && currentFrameSize != null &&
              (fdatChunks.isEmpty() || collectingFdat)) {
            collectingFdat = true
            if (fdatFrameSize == null) fdatFrameSize = currentFrameSize
            fdatChunks += pngChunk(
              "IDAT", bytes.copyOfRange(payloadStart + 4, payloadStart + length))
          }
        }
        "IEND" -> pos = bytes.size
        else -> if (!seenIdat) preIdatChunks += rawChunk
      }
      if (type == "IEND") break
      pos += 12 + length
    }
    val ihdrPayload = ihdr ?: return emptyList()
    if (!seenActl || idatChunks.isEmpty() || ihdrPayload.size < 8) {
      return emptyList()
    }

    fun build(frameSize: Pair<Int, Int>?, dataChunks: List<ByteArray>): ByteArray {
      val header = ihdrPayload.copyOf()
      if (frameSize != null && frameSize.first > 0 && frameSize.second > 0) {
        fun putInt(offset: Int, value: Int) {
          header[offset] = (value ushr 24).toByte()
          header[offset + 1] = (value ushr 16).toByte()
          header[offset + 2] = (value ushr 8).toByte()
          header[offset + 3] = value.toByte()
        }
        putInt(0, frameSize.first)
        putInt(4, frameSize.second)
      }
      val out = ByteArrayOutputStream()
      out.write(signature)
      out.write(pngChunk("IHDR", header))
      preIdatChunks.forEach { out.write(it) }
      dataChunks.forEach { out.write(it) }
      out.write(pngChunk("IEND", ByteArray(0)))
      return out.toByteArray()
    }

    val candidates = mutableListOf(build(firstFrameSize, idatChunks))
    if (fdatChunks.isNotEmpty()) {
      candidates += build(fdatFrameSize, fdatChunks)
    }
    return candidates
  }

  private fun pngChunk(type: String, payload: ByteArray): ByteArray {
    val typeBytes = type.toByteArray(Charsets.US_ASCII)
    val crc = CRC32()
    crc.update(typeBytes)
    crc.update(payload)
    val out = ByteArrayOutputStream(payload.size + 12)
    fun writeInt(value: Int) {
      out.write(value ushr 24)
      out.write(value ushr 16)
      out.write(value ushr 8)
      out.write(value)
    }
    writeInt(payload.size)
    out.write(typeBytes)
    out.write(payload)
    writeInt(crc.value.toInt())
    return out.toByteArray()
  }

  fun groups(): JSONArray = JSONArray(rpc("cipher_admin_list_groups",
    JSONObject().put("p_search", "")))

  fun setGroupSuspension(conversationId: String, minutes: Int?, reason: String) =
    rpc("cipher_admin_set_group_suspension", JSONObject()
      .put("p_conversation_id", conversationId)
      .put("p_minutes", minutes ?: JSONObject.NULL)
      .put("p_reason", reason.ifBlank { null } ?: JSONObject.NULL))

  private fun rpc(name: String, body: JSONObject): String =
    call("POST", "/rest/v1/rpc/$name", body.toString())

  fun setVerified(userId: String, v: Boolean, days: Int? = null) =
    rpc("cipher_admin_set_verified_days", JSONObject().put("p_user_id", userId)
      .put("p_verified", v).put("p_days", days ?: JSONObject.NULL))
  fun setOfficialLabel(userId: String, v: Boolean) =
    rpc("cipher_admin_set_official_label", JSONObject().put("p_user_id", userId).put("p_label", v))
  fun setAdmin(userId: String, v: Boolean) =
    rpc("cipher_admin_set_admin", JSONObject().put("p_user_id", userId).put("p_admin", v))
  fun setBanned(userId: String, v: Boolean) =
    rpc("cipher_admin_set_banned", JSONObject().put("p_user_id", userId).put("p_banned", v))
  fun setBackupPaid(userId: String, v: Boolean) =
    rpc("cipher_admin_set_backup_plan", JSONObject().put("p_user_id", userId).put("p_paid", v))
  fun setSupporterBadge(userId: String, badge: String, days: Int? = null) =
    rpc("cipher_admin_set_supporter_badge", JSONObject().put("p_user_id", userId)
      .put("p_badge", badge).put("p_days", days ?: JSONObject.NULL))
  fun revokeSupporterBadge(userId: String, badge: String) =
    rpc("cipher_admin_revoke_supporter_badge", JSONObject().put("p_user_id", userId)
      .put("p_badge", badge))
  fun setCanContact(userId: String, v: Boolean) =
    rpc("cipher_admin_set_can_contact_official", JSONObject().put("p_user_id", userId).put("p_allowed", v))
  // Beta is request/approval: only admins accept/reject/remove, and
  // the server notifies the user in the official chat on each decision.
  fun betaRequests(): JSONArray = JSONArray(rpc("cipher_admin_list_beta_requests",
    JSONObject().put("p_status", JSONObject.NULL).put("p_limit", 500)))
  fun decideBeta(userId: String, decision: String) =
    rpc("cipher_admin_decide_beta", JSONObject().put("p_user_id", userId)
      .put("p_decision", decision))
  fun featureFlags(): JSONArray = JSONArray(rpc("cipher_admin_list_feature_flags",
    JSONObject()))
  // rolloutPercent null = keep the stored percent server-side (100 for
  // a new flag); description is passed through so changing audience /
  // rollout never wipes it.
  fun upsertFeatureFlag(key: String, title: String, audience: String,
                        rolloutPercent: Int? = null,
                        description: String? = null) =
    rpc("cipher_admin_upsert_feature_flag", JSONObject().put("p_flag_key", key)
      .put("p_title", title)
      .put("p_description", description ?: JSONObject.NULL)
      .put("p_audience", audience)
      .put("p_rollout_percent", rolloutPercent ?: JSONObject.NULL))
  // Scheduled gradual rollout: server computes eligibility from the
  // start date on every flags fetch (no cron). mode manual clears the
  // schedule and freezes the current effective percent server-side.
  fun setFeatureFlagSchedule(key: String, mode: String, startAtIso: String?,
                             percentPerDay: Double?, usersPerDay: Int?,
                             capPercent: Int, capUsers: Int?) =
    rpc("cipher_admin_set_feature_flag_schedule",
      JSONObject().put("p_flag_key", key).put("p_mode", mode)
        .put("p_start_at", startAtIso ?: JSONObject.NULL)
        .put("p_percent_per_day", percentPerDay ?: JSONObject.NULL)
        .put("p_users_per_day", usersPerDay ?: JSONObject.NULL)
        .put("p_cap_percent", capPercent)
        .put("p_cap_users", capUsers ?: JSONObject.NULL))
  fun pauseFeatureFlagRollout(key: String, paused: Boolean) =
    rpc("cipher_admin_pause_feature_flag_rollout",
      JSONObject().put("p_flag_key", key).put("p_paused", paused))
  fun deleteFeatureFlag(key: String) =
    rpc("cipher_admin_delete_feature_flag", JSONObject().put("p_flag_key", key))
  // Channels (Beta-only): moderation only; these RPCs require
  // is_cipher_admin and grant no main-app channel access.
  fun channels(): JSONArray = JSONArray(rpc("cipher_admin_list_channels",
    JSONObject().put("p_query", JSONObject.NULL).put("p_status", JSONObject.NULL)
      .put("p_limit", 200)))
  fun channelReports(): JSONArray = JSONArray(rpc("cipher_admin_list_channel_reports",
    JSONObject().put("p_status", "open").put("p_limit", 200)))
  fun moderateChannel(channelId: String, action: String) =
    rpc("cipher_admin_moderate_channel", JSONObject().put("p_channel_id", channelId)
      .put("p_action", action).put("p_reason", "Cipher Admin")
      .put("p_minutes", JSONObject.NULL))
  fun channelPosts(channelId: String): JSONArray =
    JSONArray(rpc("cipher_admin_list_channel_posts",
      JSONObject().put("p_channel_id", channelId).put("p_limit", 100)))
  fun removeChannelPost(postId: String) =
    rpc("cipher_admin_remove_channel_post", JSONObject().put("p_post_id", postId))
  // Question responses: server-masked display name + avatar only,
  // no username/phone/email even in Admin.
  fun channelQuestionResponses(postId: String): JSONArray =
    JSONArray(rpc("cipher_admin_list_channel_question_responses",
      JSONObject().put("p_post_id", postId).put("p_limit", 200)))
  fun removeChannelQuestionResponse(responseId: String) =
    rpc("cipher_admin_remove_channel_question_response",
      JSONObject().put("p_response_id", responseId))
  fun resolveChannelReport(reportId: String, status: String) =
    rpc("cipher_admin_resolve_channel_report",
      JSONObject().put("p_report_id", reportId).put("p_status", status))
  fun setReportStatus(id: String, status: String) =
    rpc("cipher_admin_set_report_status", JSONObject().put("p_report_id", id).put("p_status", status))
  fun announce(text: String): Int =
    rpc("cipher_official_announce", JSONObject().put("p_text", text)).trim().toIntOrNull() ?: 0

  fun uploadAnnouncementPhoto(uri: Uri, clientId: String, index: Int): JSONObject {
    ensureFreshSession()
    val sentToken = accessToken
    return try {
      uploadAnnouncementPhotoOnce(uri, clientId, index)
    } catch (e: AuthExpiredException) {
      when (refreshSession(failedToken = sentToken)) {
        RefreshResult.SUCCESS -> Unit
        RefreshResult.TRANSIENT ->
          throw IllegalStateException("network refresh failed")
        RefreshResult.NO_SESSION, RefreshResult.REVOKED ->
          throw IllegalStateException(sessionExpiredMessage())
      }
      try { uploadAnnouncementPhotoOnce(uri, clientId, index) }
      catch (e2: AuthExpiredException) {
        if (e2.code == 403) throw IllegalStateException(e2.message)
        throw IllegalStateException(sessionExpiredMessage())
      }
    }
  }

  private fun uploadAnnouncementPhotoOnce(uri: Uri, clientId: String, index: Int): JSONObject {
    val resolver = ctx.contentResolver
    val mime = resolver.getType(uri) ?: "image/jpeg"
    require(mime in listOf("image/jpeg", "image/png", "image/webp", "image/gif")) { "يجب أن تكون الصورة بصيغة JPEG أو PNG أو WebP أو GIF" }
    val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
      ?: throw IllegalStateException("تعذرت قراءة الصورة")
    require(bytes.isNotEmpty() && bytes.size <= 15 * 1024 * 1024) { "الصورة أكبر من 15 ميغابايت" }
    val ext = when (mime) { "image/png" -> "png"; "image/webp" -> "webp"; "image/gif" -> "gif"; else -> "jpg" }
    val name = "announcement-${index + 1}.$ext"
    // Deterministic per announcement + position: retrying after a partial
    // upload overwrites the same objects instead of orphaning/duplicating.
    val path = "$userId/announce-$clientId-$index.$ext"
    val conn = URL(BuildConfig.SUPABASE_URL + "/storage/v1/object/cipher-announcements/$path")
      .openConnection() as HttpURLConnection
    conn.requestMethod = "POST"
    conn.setRequestProperty("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY)
    conn.setRequestProperty("Authorization", "Bearer $accessToken")
    conn.setRequestProperty("Content-Type", mime)
    conn.setRequestProperty("x-upsert", "true")
    conn.doOutput = true
    conn.outputStream.use { it.write(bytes) }
    val code = conn.responseCode
    if (code !in 200..299) {
      val msg = conn.errorStream?.bufferedReader()?.readText().orEmpty()
      if (code == 401 || code == 403 ||
          msg.contains("JWT expired", ignoreCase = true)) {
        throw AuthExpiredException(msg, code)
      }
      throw IllegalStateException(msg.ifBlank { "HTTP $code" })
    }
    return JSONObject().put("path", path).put("mime", mime).put("name", name).put("size", bytes.size)
  }

  fun announceV3(text: String, ranges: JSONArray, photos: List<JSONObject>, poll: JSONObject?,
                 buttonLabel: String, buttonAction: String, clientId: String,
                 audience: String = "all"): Int {
    val body = JSONObject().put("p_text", text).put("p_ranges", ranges)
      .put("p_client_id", clientId)
    if (buttonLabel.isNotBlank()) body.put("p_button_label", buttonLabel).put("p_button_action", buttonAction)
    if (photos.isNotEmpty()) body.put("p_photos", JSONArray(photos))
    if (poll != null) body.put("p_poll", poll)
    // v4 adds the audience (all/beta/stable; beta = accepted only).
    // Before the 8.38.9 migration, v4 does not exist: fall back to v3
    // only for 'all' — a beta/stable announcement must never silently
    // go to everyone.
    return try {
      rpc("cipher_official_announce_v4",
        JSONObject(body.toString()).put("p_audience", audience))
        .trim().toIntOrNull() ?: 0
    } catch (e: IllegalStateException) {
      val missing = e.message.orEmpty().let {
        it.contains("cipher_official_announce_v4") || it.contains("PGRST202") ||
          it.contains("Could not find the function", ignoreCase = true)
      }
      if (audience == "all" && missing) {
        rpc("cipher_official_announce_v3", body).trim().toIntOrNull() ?: 0
      } else throw e
    }
  }
  fun moderatePack(id: String, action: String) =
    rpc("cipher_admin_moderate_sticker_pack", JSONObject()
      .put("p_pack_id", id).put("p_action", action).put("p_reason", "Cipher Admin"))
  fun setPackPublished(id: String, v: Boolean) {
    moderatePack(id, if (v) "publish" else "unpublish")
  }
  fun deletePack(id: String) { moderatePack(id, "delete") }
}

private fun fullUsername(p: JSONObject): String {
  val name = p.optString("username")
  if (name.isBlank()) return ""
  val d = p.optString("discriminator")
  return if (d.isBlank()) name else "$name.$d"
}
private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

data class AnnounceDraft(
  val text: String, val ranges: JSONArray, val photoUris: List<Uri>,
  val poll: JSONObject?, val buttonLabel: String, val buttonAction: String,
  val clientId: String, val audience: String = "all"
)

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContent { CipherAdminTheme { AdminApp() } }
  }
}

@Composable
private fun CipherAdminTheme(content: @Composable () -> Unit) {
  val dark = isSystemInDarkTheme()
  val colors = if (dark) darkColorScheme(
    primary = SignalBlueDark, onPrimary = Color(0xFF0A2A6B),
    primaryContainer = Color(0xFF464B5C), background = Color(0xFF121212),
    surface = Color(0xFF1C1C1E), surfaceVariant = Color(0xFF2C2C2E)
  ) else lightColorScheme(
    primary = SignalBlue, onPrimary = Color.White,
    primaryContainer = Color(0xFFD2DFFB), background = Color.White,
    surface = Color.White, surfaceVariant = Color(0xFFF0F0F3)
  )
  MaterialTheme(colorScheme = colors, content = content)
}

private enum class Screen { Loading, Login, PhoneLink, Home, Users, UserDetail, Groups, GroupDetail, Reports, ReportDetail, StickerReports, Packs, PackDetail, Announce, Beta, Channels }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AdminApp() {
  val ctx = LocalContext.current
  val api = remember { Api(ctx) }
  val scope = rememberCoroutineScope()
  var screen by remember { mutableStateOf(Screen.Loading) }
  var me by remember { mutableStateOf<JSONObject?>(null) }
  var users by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
  var reports by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
  var stickerReports by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
  var packs by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
  var blessedPacks by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
  var selectedPack by remember { mutableStateOf<JSONObject?>(null) }
  var packFromReport by remember { mutableStateOf(false) }
  var reportFromStickerReports by remember { mutableStateOf(false) }
  var groups by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
  var betaRequests by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
  var featureFlags by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
  var channels by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
  var channelReports by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
  var selectedUser by remember { mutableStateOf<JSONObject?>(null) }
  var selectedReport by remember { mutableStateOf<JSONObject?>(null) }
  var selectedGroup by remember { mutableStateOf<JSONObject?>(null) }
  var busy by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf<String?>(null) }
  var notice by remember { mutableStateOf<String?>(null) }

  fun fail(e: Throwable) {
    // Never show raw JSON, error codes or exception text to the user.
    val raw = e.message.orEmpty()
    error = when {
      raw.contains("email_login_closed_use_phone") ->
        t("سجّل دخولك برقم هاتفك المرتبط",
          "Sign in with your linked phone number")
      api.isTransientFailure(e) ||
        raw.contains("UnknownHost", ignoreCase = true) ||
        raw.contains("Unable to resolve host", ignoreCase = true) ||
        raw.contains("Failed to connect", ignoreCase = true) ||
        raw.contains("timeout", ignoreCase = true) ||
        raw.contains("network", ignoreCase = true) ->
        t("خطأ في الشبكة. تحقق من اتصالك وحاول مرة أخرى",
          "Network error. Check your connection and try again")
      raw.contains("refresh token", ignoreCase = true) ||
        raw.contains("jwt", ignoreCase = true) ||
        raw.contains("session", ignoreCase = true) ->
        t("انتهت جلستك. سجّل دخولك مرة أخرى للمتابعة",
          "Your session has expired. Sign in again to continue")
      else -> t("حدث خطأ. حاول مرة أخرى", "Something went wrong. Please try again")
    }
  }

  suspend fun loadAll(): List<JSONObject> = withContext(Dispatchers.IO) {
    val freshUsers = api.users().objects()
    users = freshUsers
    reports = api.reports().objects()
    stickerReports = reports.filter {
      it.optString("target_type") in listOf("pack", "sticker") }
    packs = api.packs().objects().onEach { it.put("kind", "user") }
    blessedPacks = runCatching { api.blessedPacks().objects() }.getOrDefault(emptyList())
      .onEach { row ->
        row.put("kind", "blessed")
        row.put("id", row.optString("pack_id"))
        if (jsonStringOrNull(row, "author_name") == null) row.put("author_name", "Cipher")
        row.put("is_published", true)
      }
    // Keep an open pack/report detail in sync after an action reloads data.
    selectedPack?.let { sel ->
      selectedPack = (packs + blessedPacks).firstOrNull {
        it.optString("id") == sel.optString("id") &&
          it.optString("kind") == sel.optString("kind") } ?: sel
    }
    selectedReport?.let { sel ->
      selectedReport = reports.firstOrNull {
        it.optString("id") == sel.optString("id") } ?: sel
    }
    groups = runCatching { api.groups().objects() }.getOrDefault(emptyList())
    betaRequests = runCatching { api.betaRequests().objects() }.getOrDefault(emptyList())
    featureFlags = runCatching { api.featureFlags().objects() }.getOrDefault(emptyList())
    channels = runCatching { api.channels().objects() }.getOrDefault(emptyList())
    channelReports = runCatching { api.channelReports().objects() }.getOrDefault(emptyList())
    freshUsers
  }

  suspend fun enterAdmin(): Boolean {
    val profile = withContext(Dispatchers.IO) { api.myProfile() }
    // Admin access is its own server role: the written official label
    // (is_official_label) and blue badge do NOT grant it. Only the
    // official account or a user with Admin access turned on may enter.
    val authorized = profile != null && !profile.optBoolean("is_banned") &&
      (profile.optBoolean("is_official") || profile.optBoolean("is_admin"))
    if (!authorized) {
      withContext(Dispatchers.IO) { api.signOut() }
      error = t("هذا الحساب غير مصرّح له بدخول Cipher Admin. التوثيق الرسمي المكتوب وحده ليس صلاحية إدارة؛ فعّل Admin access من حساب cipher.81",
        "This account is not authorized for Cipher Admin. The official label alone is not admin access; turn on Admin access from cipher.81")
      screen = Screen.Login
      return false
    }
    me = profile
    // Legacy migration: an authorized admin without a linked number must
    // link it before completing use, once Telegram verification is
    // configured on the server. Server state applies to every variant.
    val linked = runCatching {
      withContext(Dispatchers.IO) { api.myPhone() }.optBoolean("linked")
    }.getOrDefault(false)
    if (!linked) {
      val enabled = runCatching {
        val config = withContext(Dispatchers.IO) { api.phoneConfig() }
        val channel = config.optString("channel")
        config.optBoolean("enabled") &&
          (channel.isBlank() || channel == "telegram")
      }.getOrDefault(false)
      if (enabled) {
        screen = Screen.PhoneLink
        return true
      }
    }
    loadAll()
    screen = Screen.Home
    return true
  }

  LaunchedEffect(Unit) {
    // Permanent session: with a stored session, a transient (network)
    // failure at startup retries instead of dropping to Login; Login is
    // reached only with no stored session, a definitive revocation, or
    // the unauthorized-account path inside enterAdmin().
    var retryDelayMs = 5_000L
    while (true) {
      val done = runCatching {
        val restored = withContext(Dispatchers.IO) { api.restore() }
        if (restored) enterAdmin() else screen = Screen.Login
        true
      }.getOrElse { e ->
        if (api.isTransientFailure(e) &&
            withContext(Dispatchers.IO) { api.hasStoredSession() }) {
          false
        } else {
          screen = Screen.Login; true
        }
      }
      if (done) break
      delay(retryDelayMs)
      retryDelayMs = (retryDelayMs * 2).coerceAtMost(60_000L)
    }
  }

  fun act(block: suspend () -> Unit) {
    if (busy) return
    busy = true; error = null
    scope.launch {
      runCatching { block() }.onFailure { fail(it) }
      busy = false
    }
  }

  val title = when (screen) {
    Screen.Users -> t("المستخدمون", "Users")
    Screen.UserDetail -> selectedUser?.optString("display_name")?.ifBlank { "Cipher" } ?: "Cipher"
    Screen.Groups -> t("المجموعات", "Groups")
    Screen.GroupDetail -> selectedGroup?.optString("title")?.ifBlank { "Cipher" } ?: "Cipher"
    Screen.Reports -> t("البلاغات", "Reports")
    Screen.ReportDetail -> t("بلاغ", "Report")
    Screen.StickerReports -> t("بلاغات الملصقات", "Sticker reports")
    Screen.Packs -> t("حزم الملصقات", "Sticker packs")
    Screen.PackDetail -> selectedPack?.optString("title")?.ifBlank { "Cipher" } ?: t("حزمة ملصقات", "Sticker pack")
    Screen.Announce -> t("إعلان", "Announcement")
    Screen.Beta -> t("برنامج Beta", "Beta program")
    Screen.Channels -> t("القنوات", "Channels")
    Screen.PhoneLink -> t("رقم الهاتف", "Phone number")
    else -> "Cipher Admin"
  }
  val showBack = screen !in listOf(Screen.Loading, Screen.Login, Screen.Home)

  Scaffold(
    topBar = {
      if (screen != Screen.Login && screen != Screen.Loading) {
        TopAppBar(
          title = { Text(title, fontWeight = FontWeight.SemiBold) },
          navigationIcon = {
            if (showBack) IconButton(onClick = {
              screen = when (screen) {
                Screen.UserDetail -> Screen.Users
                Screen.ReportDetail ->
                  if (reportFromStickerReports) Screen.StickerReports else Screen.Reports
                Screen.PackDetail -> if (packFromReport) Screen.ReportDetail else Screen.Packs
                Screen.GroupDetail -> Screen.Groups
                else -> Screen.Home
              }
            }) { Icon(painterResource(R.drawable.ic_back), contentDescription = t("رجوع", "Back")) }
          },
          actions = {
            if (screen == Screen.Home) IconButton(onClick = { act { loadAll(); notice = t("تم تحديث البيانات", "Refreshed") } }) {
              Icon(painterResource(R.drawable.ic_refresh), contentDescription = t("تحديث", "Refresh"))
            }
          }
        )
      }
    }
  ) { padding ->
    Box(Modifier.fillMaxSize().padding(padding)) {
      when (screen) {
        Screen.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          CircularProgressIndicator()
        }
        Screen.Login -> LoginScreen(
          api = api,
          busy = busy,
          error = error,
          onBusy = { busy = it },
          onLogin = { email, password ->
            act {
              withContext(Dispatchers.IO) { api.login(email, password) }
              enterAdmin()
            }
          },
          onPhoneVerified = { result ->
            act {
              withContext(Dispatchers.IO) {
                api.loginWithTokenHash(
                  result.optString("type").ifBlank { "magiclink" },
                  result.getString("token_hash")
                )
              }
              enterAdmin()
            }
          }
        )
        Screen.PhoneLink -> Column(
          Modifier.fillMaxSize().padding(horizontal = 28.dp).verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.Center
        ) {
          Text(t("رقم الهاتف", "Phone number"), fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
          Spacer(Modifier.height(8.dp))
          Text(
            t("اربط رقمك لتسجيل الدخول به لاحقًا. الرقم لا يظهر للمستخدمين الآخرين.",
              "Link your number to sign in with it later. The number is never shown to other users."),
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
          Spacer(Modifier.height(24.dp))
          AdminPhoneFlow(
            api = api,
            purpose = "link",
            busy = busy,
            onBusy = { busy = it },
            onVerified = {
              notice = t("تم ربط رقم هاتفك. يمكنك الآن تسجيل الدخول به",
                "Your phone number is linked. You can now sign in with it")
              act { loadAll(); screen = Screen.Home }
            }
          )
        }
        Screen.Home -> HomeScreen(me, users.size, reports.count { it.optString("status") == "open" },
          stickerReports.size, packs.size + blessedPacks.size, groups.size,
          betaRequests.count { it.optString("status") == "pending" }, channelReports.size,
          onOpen = { screen = it },
          onSignOut = { act { withContext(Dispatchers.IO) { api.signOut() }; me = null; screen = Screen.Login } })
        Screen.Users -> UsersScreen(users) { selectedUser = it; screen = Screen.UserDetail }
        Screen.UserDetail -> selectedUser?.let { user ->
          UserDetailScreen(user, isSelf = user.optString("user_id") == api.userId, busy = busy,
            canManageAdmin = me?.optBoolean("is_official") == true,
            canSelfGrant = me?.optBoolean("is_official") == true,
            onVerified = { v, days -> act { withContext(Dispatchers.IO) { api.setVerified(user.optString("user_id"), v, days) }; loadAll(); selectedUser = loadAll().firstOrNull { it.optString("user_id") == user.optString("user_id") } } },
            onOfficialLabel = { v -> act { withContext(Dispatchers.IO) { api.setOfficialLabel(user.optString("user_id"), v) }; selectedUser = loadAll().firstOrNull { it.optString("user_id") == user.optString("user_id") } } },
            onAdmin = { v -> act { withContext(Dispatchers.IO) { api.setAdmin(user.optString("user_id"), v) }; selectedUser = loadAll().firstOrNull { it.optString("user_id") == user.optString("user_id") } } },
            onCanContact = { v -> act { withContext(Dispatchers.IO) { api.setCanContact(user.optString("user_id"), v) }; selectedUser = loadAll().firstOrNull { it.optString("user_id") == user.optString("user_id") } } },
            onBanned = { v -> act { withContext(Dispatchers.IO) { api.setBanned(user.optString("user_id"), v) }; selectedUser = loadAll().firstOrNull { it.optString("user_id") == user.optString("user_id") } } },
            onBetaDecision = { decision -> act { withContext(Dispatchers.IO) { api.decideBeta(user.optString("user_id"), decision) }; selectedUser = loadAll().firstOrNull { it.optString("user_id") == user.optString("user_id") }; notice = t("تم تحديث حالة Beta وإبلاغ المستخدم في المحادثة الرسمية", "Beta status updated; the user was notified in the official chat") } },
            onUnlinkPhone = { act { withContext(Dispatchers.IO) { api.unlinkPhone(user.optString("user_id")) }; notice = t("تم فك ربط رقم الهاتف. يمكن للمستخدم ربط رقم جديد", "Phone number unlinked. The user can link a new number") } },
            onBackupPaid = { v -> act { withContext(Dispatchers.IO) { api.setBackupPaid(user.optString("user_id"), v) }; selectedUser = loadAll().firstOrNull { it.optString("user_id") == user.optString("user_id") } } },
            onSupporterBadge = { badge, days -> act { withContext(Dispatchers.IO) {
              if (badge.startsWith("-")) api.revokeSupporterBadge(user.optString("user_id"), badge.drop(1))
              else api.setSupporterBadge(user.optString("user_id"), badge, days) }
              selectedUser = loadAll().firstOrNull { it.optString("user_id") == user.optString("user_id") } } })
        }
        Screen.Groups -> GroupsScreen(groups) { selectedGroup = it; screen = Screen.GroupDetail }
        Screen.GroupDetail -> selectedGroup?.let { group ->
          GroupDetailScreen(group, busy,
            onSuspend = { minutes, reason -> act {
              withContext(Dispatchers.IO) { api.setGroupSuspension(group.optString("conversation_id"), minutes, reason) }
              loadAll()
              selectedGroup = groups.firstOrNull { it.optString("conversation_id") == group.optString("conversation_id") }
              notice = if (minutes == null) t("تم إلغاء إيقاف المجموعة", "Group ban lifted")
                       else t("تم إيقاف المجموعة مؤقتًا", "Group suspended")
            } })
        }
        Screen.Reports -> ReportsScreen(reports, users) {
          selectedReport = it; reportFromStickerReports = false; screen = Screen.ReportDetail }
        Screen.ReportDetail -> selectedReport?.let { report ->
          ReportDetailScreen(api, report, users, packs + blessedPacks, groups, busy,
            onStatus = { status -> act {
              withContext(Dispatchers.IO) { api.setReportStatus(report.optString("id"), status) }
              loadAll() } },
            onOpenUser = { user -> selectedUser = user; screen = Screen.UserDetail },
            onOpenPack = { pack -> selectedPack = pack; packFromReport = true; screen = Screen.PackDetail },
            onOpenGroup = { group -> selectedGroup = group; screen = Screen.GroupDetail },
            onBanUser = { userId -> act {
              withContext(Dispatchers.IO) { api.setBanned(userId, true) }; loadAll()
              notice = t("تم حظر الحساب", "Account banned") } },
            onPackAction = { pack, action -> act {
              withContext(Dispatchers.IO) {
                when (action) {
                  "unverify" -> api.setPackVerified(pack.optString("id"), false,
                    pack.optString("kind") == "blessed")
                  "verify" -> api.setPackVerified(pack.optString("id"), true,
                    pack.optString("kind") == "blessed")
                  else -> api.moderatePack(pack.optString("id"), action)
                } }
              loadAll() } },
            onNotice = { notice = it })
        }
        Screen.StickerReports -> StickerReportsScreen(api, stickerReports) {
          selectedReport = it; reportFromStickerReports = true; screen = Screen.ReportDetail }
        Screen.Packs -> PacksScreen(api, packs, blessedPacks, busy) { pack ->
          selectedPack = pack; packFromReport = false; screen = Screen.PackDetail }
        Screen.PackDetail -> selectedPack?.let { pack ->
          PackDetailScreen(api, pack, busy,
            onVerified = { v -> act {
              withContext(Dispatchers.IO) { api.setPackVerified(pack.optString("id"), v,
                pack.optString("kind") == "blessed") }; loadAll() } },
            onPublished = { v -> act {
              withContext(Dispatchers.IO) { api.setPackPublished(pack.optString("id"), v) }; loadAll() } },
            onModerate = { action -> act {
              withContext(Dispatchers.IO) { api.moderatePack(pack.optString("id"), action) }; loadAll() } },
            onDelete = { act {
              withContext(Dispatchers.IO) { api.deletePack(pack.optString("id")) }
              loadAll(); screen = Screen.Packs } })
        }
        Screen.Announce -> AnnounceScreen(busy) { draft ->
          act {
            val count = withContext(Dispatchers.IO) {
              // Upload every photo first, in order; any failure aborts
              // before the announcement RPC, so a partial set is never sent.
              val photos = draft.photoUris.mapIndexed { index, uri ->
                api.uploadAnnouncementPhoto(uri, draft.clientId, index)
              }
              api.announceV3(draft.text, draft.ranges, photos, draft.poll,
                draft.buttonLabel, draft.buttonAction, draft.clientId, draft.audience)
            }
            notice = t("تم إرسال الإعلان إلى $count محادثة", "Announcement sent to $count chats")
            screen = Screen.Home
          }
        }
        Screen.Beta -> BetaScreen(betaRequests, featureFlags, busy,
          onOpenUser = { userId ->
            selectedUser = users.firstOrNull { it.optString("user_id") == userId }
            if (selectedUser != null) screen = Screen.UserDetail
          },
          onDecision = { userId, decision -> act {
            withContext(Dispatchers.IO) { api.decideBeta(userId, decision) }
            loadAll()
            notice = t("تم تحديث حالة Beta وإبلاغ المستخدم في المحادثة الرسمية",
              "Beta status updated; the user was notified in the official chat")
          } },
          onFlagChange = { flag, audience, rolloutPercent -> act {
            withContext(Dispatchers.IO) {
              api.upsertFeatureFlag(flag.optString("flag_key"),
                flag.optString("title"), audience, rolloutPercent,
                jsonStringOrNull(flag, "description"))
            }
            loadAll()
            notice = t("تم تحديث الميزة: " + flag.optString("flag_key") +
                " · " + flagAudienceLabel(audience) + " · " + rolloutPercent + "%",
              "Feature updated: " + flag.optString("flag_key") +
                " · " + flagAudienceLabel(audience) + " · " + rolloutPercent + "%")
          } },
          onFlagSchedule = { flag, mode, startAtIso, percentPerDay,
                             usersPerDay, capPercent, capUsers -> act {
            withContext(Dispatchers.IO) {
              api.setFeatureFlagSchedule(flag.optString("flag_key"), mode,
                startAtIso, percentPerDay, usersPerDay, capPercent, capUsers)
            }
            loadAll()
            notice = t("تم تحديث جدول الإطلاق التدريجي: " + flag.optString("flag_key"),
              "Gradual rollout schedule updated: " + flag.optString("flag_key"))
          } },
          onFlagPause = { flag, paused -> act {
            withContext(Dispatchers.IO) {
              api.pauseFeatureFlagRollout(flag.optString("flag_key"), paused)
            }
            loadAll()
            notice = if (paused)
              t("أُوقف الإطلاق التدريجي مؤقتًا: " + flag.optString("flag_key"),
                "Gradual rollout paused: " + flag.optString("flag_key"))
            else
              t("استؤنف الإطلاق التدريجي: " + flag.optString("flag_key"),
                "Gradual rollout resumed: " + flag.optString("flag_key"))
          } },
          onCreateFlag = { key, title -> act {
            withContext(Dispatchers.IO) { api.upsertFeatureFlag(key, title, "beta") }
            loadAll()
            notice = t("تم إنشاء الميزة التجريبية لأعضاء Beta فقط، غيّر الجمهور من القائمة",
              "Feature flag created for beta members only; change its audience in the list")
          } },
          onDeleteFlag = { key -> act {
            withContext(Dispatchers.IO) { api.deleteFeatureFlag(key) }
            loadAll()
          } })
        Screen.Channels -> ChannelsScreen(api, channels, channelReports, busy,
          onModerate = { channelId, action -> act {
            withContext(Dispatchers.IO) { api.moderateChannel(channelId, action) }
            loadAll()
            notice = t("تم تحديث حالة القناة", "Channel status updated")
          } },
          onRemovePost = { postId -> act {
            withContext(Dispatchers.IO) { api.removeChannelPost(postId) }
            loadAll()
            notice = t("تم حذف المنشور", "Post removed")
          } },
          onResolveReport = { reportId, status -> act {
            withContext(Dispatchers.IO) { api.resolveChannelReport(reportId, status) }
            loadAll()
          } },
          onRemoveQuestionResponse = { responseId -> act {
            withContext(Dispatchers.IO) {
              api.removeChannelQuestionResponse(responseId)
            }
            notice = t("تم حذف الرد", "Response removed")
          } },
          onNotice = { notice = it })
      }
      if (busy && screen != Screen.Login) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
    }
  }

  error?.takeIf { screen != Screen.Login }?.let { msg ->
    AlertDialog(onDismissRequest = { error = null }, confirmButton = {
      TextButton(onClick = { error = null }) { Text(t("حسنًا", "OK")) }
    }, title = { Text("Cipher Admin") }, text = { Text(msg) })
  }
  notice?.let { msg ->
    AlertDialog(onDismissRequest = { notice = null }, confirmButton = {
      TextButton(onClick = { notice = null }) { Text(t("حسنًا", "OK")) }
    }, title = { Text("Cipher Admin") }, text = { Text(msg) })
  }
}

@Composable
private fun CipherLogo(size: Int) {
  Box(
    Modifier.size(size.dp).clip(CircleShape)
      .background(Color(0xFF2C58C3)),
    contentAlignment = Alignment.Center
  ) {
    Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = "Cipher",
      modifier = Modifier.size((size * 1.35).toInt().dp))
  }
}

@Composable
private fun LoginScreen(
  api: Api,
  busy: Boolean,
  error: String?,
  onBusy: (Boolean) -> Unit,
  onLogin: (String, String) -> Unit,
  onPhoneVerified: (JSONObject) -> Unit
) {
  Column(
    Modifier.fillMaxSize().padding(horizontal = 28.dp).verticalScroll(rememberScrollState()),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center
  ) {
    CipherLogo(84)
    Spacer(Modifier.height(20.dp))
    Text("Cipher Admin", fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(8.dp))
    Text(t("سجّل الدخول بحساب مصرّح له بالإدارة", "Sign in with an authorized admin account"),
      color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(32.dp))
    AdminApproveFlow(
      api = api,
      busy = busy,
      onBusy = onBusy,
      onVerified = onPhoneVerified
    )
    Spacer(Modifier.height(28.dp))
    AdminPhoneFlow(
      api = api,
      purpose = "admin",
      busy = busy,
      onBusy = onBusy,
      onVerified = onPhoneVerified
    )
    error?.let {
      Spacer(Modifier.height(14.dp))
      Text(it, color = MaterialTheme.colorScheme.error)
    }
    Spacer(Modifier.height(28.dp))
    Text("Copyright © Flash Team", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
  }
}



/**
 * Sign in by approval from the signed-in main Cipher app: Admin shows an
 * 8-digit code (5 minutes, one-time); the owner approves it in Cipher
 * Settings > Account > Approve Cipher Admin sign-in. The server only
 * accepts approval from an account that already has Admin access and
 * mints the session for that same account.
 */
@Composable
private fun AdminApproveFlow(
  api: Api,
  busy: Boolean,
  onBusy: (Boolean) -> Unit,
  onVerified: (JSONObject) -> Unit
) {
  val scope = rememberCoroutineScope()
  var approvalId by remember { mutableStateOf<String?>(null) }
  var pollSecret by remember { mutableStateOf<String?>(null) }
  var code by remember { mutableStateOf("") }
  var status by remember { mutableStateOf<String?>(null) }
  var waiting by remember { mutableStateOf(false) }

  LaunchedEffect(approvalId) {
    val id = approvalId ?: return@LaunchedEffect
    val secret = pollSecret ?: return@LaunchedEffect
    while (waiting) {
      kotlinx.coroutines.delay(2500)
      val result = runCatching {
        withContext(Dispatchers.IO) { api.adminApproveExchange(id, secret) }
      }.getOrNull() ?: continue
      when (result.optString("status")) {
        "verified" -> { waiting = false; onVerified(result) }
        "expired", "consumed" -> {
          waiting = false
          approvalId = null
          status = t("انتهت صلاحية الرمز. احصل على رمز جديد", "This code has expired. Get a new code")
        }
        "rejected" -> {
          waiting = false
          status = t("هذا الحساب غير مصرّح له بدخول Cipher Admin",
            "This account is not authorized for Cipher Admin")
        }
        else -> Unit
      }
    }
  }

  Column(Modifier.fillMaxWidth()) {
    if (approvalId == null) {
      Text(
        t("سجّل دخولك بموافقة من تطبيق Cipher الأساسي المسجل دخوله بحسابك الرسمي",
          "Sign in with approval from the main Cipher app signed in to your official account"),
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp
      )
      Spacer(Modifier.height(16.dp))
      Button(
        onClick = {
          onBusy(true)
          status = null
          scope.launch {
            runCatching { withContext(Dispatchers.IO) { api.adminApproveStart() } }
              .onSuccess { result ->
                approvalId = result.getString("approval_id")
                pollSecret = result.getString("poll_secret")
                code = result.getString("code")
                waiting = true
                onBusy(false)
              }
              .onFailure {
                onBusy(false)
                status = t("حدث خطأ. حاول مرة أخرى", "Something went wrong. Try again")
              }
          }
        },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(26.dp)
      ) {
        if (busy) CircularProgressIndicator(Modifier.size(22.dp), color = MaterialTheme.colorScheme.onPrimary)
        else Text(t("الدخول بموافقة من Cipher", "Sign in with approval from Cipher"), fontSize = 16.sp)
      }
    } else {
      Text(
        t("افتح Cipher ثم الإعدادات ثم الحساب ثم «الموافقة على تسجيل دخول Cipher Admin» وأدخل هذا الرمز. تنتهي صلاحيته خلال 5 دقائق.",
          "Open Cipher, then Settings, then Account, then \"Approve Cipher Admin sign-in\", and enter this code. It expires in 5 minutes."),
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp
      )
      Spacer(Modifier.height(16.dp))
      Text(code, fontSize = 38.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.align(Alignment.CenterHorizontally))
      Spacer(Modifier.height(16.dp))
      if (waiting) {
        Row(Modifier.align(Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
          CircularProgressIndicator(Modifier.size(18.dp))
          Spacer(Modifier.width(10.dp))
          Text(t("بانتظار موافقتك في Cipher…", "Waiting for your approval in Cipher…"),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        }
      }
      TextButton(onClick = {
        waiting = false
        approvalId = null
        pollSecret = null
        code = ""
        status = null
      }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
        Text(t("رمز جديد", "New code"))
      }
    }
    status?.let {
      Spacer(Modifier.height(14.dp))
      Text(it, color = MaterialTheme.colorScheme.error)
    }
  }
}

/**
 * Phone sign-in / linking in Cipher Admin's own design language, using the
 * same free reverse-Telegram verification as the other Cipher variants:
 * the admin opens the official Cipher Telegram bot from the server link
 * (t.me/<bot>?start=<code>), taps Start and shares their phone number
 * with the bot when asked, and the server confirms. For purpose "admin"
 * the server rejects any account that does not already have Admin
 * access; for "link" the signed-in admin links their number for future
 * phone sign-in. Phone verification alone never grants Admin access.
 */
@Composable
private fun AdminPhoneFlow(
  api: Api,
  purpose: String,
  busy: Boolean,
  onBusy: (Boolean) -> Unit,
  onVerified: (JSONObject) -> Unit
) {
  val context = androidx.compose.ui.platform.LocalContext.current
  val scope = rememberCoroutineScope()
  var countryCode by remember { mutableStateOf("+20") }
  var national by remember { mutableStateOf("") }
  var challengeId by remember { mutableStateOf<String?>(null) }
  var pollSecret by remember { mutableStateOf<String?>(null) }
  var code by remember { mutableStateOf("") }
  var telegramLink by remember { mutableStateOf<String?>(null) }
  var botUsername by remember { mutableStateOf<String?>(null) }
  var status by remember { mutableStateOf<String?>(null) }
  var waiting by remember { mutableStateOf(false) }

  fun openTelegram(link: String? = telegramLink) {
    if (link.isNullOrBlank()) {
      status = t("تعذر إنشاء رابط تيليجرام. حاول مرة أخرى",
        "Could not create the Telegram link. Please try again")
      return
    }
    val uri = android.net.Uri.parse(link)
    // Prefer the Telegram app itself; if it is missing, fall back to any
    // other handler (another Telegram client or the browser, which shows
    // the bot page). Only if nothing can open the link do we say plainly
    // that Telegram is not installed.
    runCatching {
      context.startActivity(
        android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
          .setPackage("org.telegram.messenger")
      )
    }.onFailure {
      runCatching {
        context.startActivity(
          android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
        )
      }.onFailure {
        status = t("تيليجرام غير مثبّت على هذا الجهاز",
          "Telegram is not installed on this device")
      }
    }
  }

  LaunchedEffect(challengeId) {
    val id = challengeId ?: return@LaunchedEffect
    val secret = pollSecret ?: return@LaunchedEffect
    while (waiting) {
      kotlinx.coroutines.delay(2500)
      val result = runCatching {
        withContext(Dispatchers.IO) { api.phoneExchange(purpose, id, secret) }
      }.getOrNull() ?: continue
      when (result.optString("status")) {
        "verified", "linked" -> {
          waiting = false
          onVerified(result)
        }
        "expired", "locked", "superseded", "failed" -> {
          waiting = false
          status = t("انتهت صلاحية الرمز. احصل على رمز جديد", "This code has expired. Get a new code")
        }
        "rejected" -> {
          waiting = false
          status = t(
            "هذا الرقم غير مرتبط بحساب له صلاحية إدارة",
            "This number is not linked to an account with Admin access"
          )
        }
        "error" -> {
          waiting = false
          status = when (result.optString("error")) {
            "phone_in_use" -> t("هذا الرقم مرتبط بحساب آخر بالفعل", "This number is already linked to another account")
            "account_has_phone" -> t("هذا الحساب لديه رقم مرتبط بالفعل", "This account already has a linked number")
            else -> t("حدث خطأ. حاول مرة أخرى", "Something went wrong. Try again")
          }
        }
        else -> Unit
      }
    }
  }

  Column(Modifier.fillMaxWidth()) {
    if (challengeId == null) {
      Row(Modifier.fillMaxWidth()) {
        OutlinedTextField(
          countryCode, { countryCode = it }, Modifier.width(96.dp), singleLine = true,
          label = { Text(t("الدولة", "Code")) },
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
          shape = RoundedCornerShape(12.dp)
        )
        Spacer(Modifier.width(12.dp))
        OutlinedTextField(
          national, { national = it }, Modifier.weight(1f), singleLine = true,
          label = { Text(t("رقم الهاتف", "Phone number")) },
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
          shape = RoundedCornerShape(12.dp)
        )
      }
      Spacer(Modifier.height(12.dp))
      Text(
        t("ستتحقق مجانًا عبر تيليجرام: ستفتح بوت Cipher الرسمي وتشارك رقم هاتفك معه، ولن تصلك رسالة SMS.",
          "You will verify for free with Telegram: you will open the official Cipher bot and share your phone number with it. No SMS will be sent."),
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp
      )
      Spacer(Modifier.height(20.dp))
      Button(
        onClick = {
          val digits = national.filter { it.isDigit() }.removePrefix("0")
          val e164 = countryCode.trim().let { if (it.startsWith("+")) it else "+$it" } + digits
          onBusy(true)
          status = null
          scope.launch {
            runCatching {
              val config = withContext(Dispatchers.IO) { api.phoneConfig() }
              val channel = config.optString("channel")
              if (!config.optBoolean("enabled") ||
                (channel.isNotBlank() && channel != "telegram")) {
                throw IllegalStateException(
                  t("لم يُفعّل التحقق عبر تيليجرام بعد، لذلك لا يمكن تسجيل الدخول برقم الهاتف حاليًا",
                    "Telegram verification has not been activated yet, so phone sign-in is not available right now")
                )
              }
              botUsername = config.optString("telegram_bot_username")
                .removePrefix("@").ifBlank { null }
              withContext(Dispatchers.IO) { api.phoneStart(purpose, e164) }
            }.onSuccess { result ->
              challengeId = result.getString("challenge_id")
              pollSecret = result.getString("poll_secret")
              code = result.getString("code")
              telegramLink = result.optString("telegram_link").ifBlank {
                botUsername?.let { bot -> "https://t.me/$bot?start=$code" }
              }
              waiting = true
              onBusy(false)
              openTelegram(telegramLink)
            }.onFailure {
              onBusy(false)
              val raw = it.message.orEmpty()
              status = when {
                raw.contains("تيليجرام") || raw.contains("Telegram verification") -> raw
                raw.contains("exceed_egress_quota", ignoreCase = true) ||
                  raw.contains("UnknownHost", ignoreCase = true) ||
                  raw.contains("Unable to resolve host", ignoreCase = true) ||
                  raw.contains("Failed to connect", ignoreCase = true) ||
                  raw.contains("timeout", ignoreCase = true) ||
                  raw.contains("network", ignoreCase = true) ->
                  t("خطأ في الشبكة. تحقق من اتصالك وحاول مرة أخرى",
                    "Network error. Check your connection and try again")
                else -> t("حدث خطأ. حاول مرة أخرى", "Something went wrong. Try again")
              }
            }
          }
        },
        enabled = !busy && national.isNotBlank(),
        modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(26.dp)
      ) {
        if (busy) CircularProgressIndicator(Modifier.size(22.dp), color = MaterialTheme.colorScheme.onPrimary)
        else Text(t("متابعة", "Continue"), fontSize = 16.sp)
      }
    } else {
      Text(
        t("افتح تيليجرام واضغط «ابدأ» ثم شارك رقم هاتفك مع بوت Cipher الرسمي عند الطلب، ثم عد إلى هنا.",
          "Open Telegram, tap Start, then share your phone number with the official Cipher bot when asked, and return here."),
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp
      )
      botUsername?.let { bot ->
        Spacer(Modifier.height(8.dp))
        Text(
          t("البوت الرسمي: @$bot", "Official bot: @$bot"),
          color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp
        )
      }
      Spacer(Modifier.height(16.dp))
      Text(code, fontSize = 34.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.align(Alignment.CenterHorizontally))
      Spacer(Modifier.height(20.dp))
      Button(
        onClick = { openTelegram() },
        modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(26.dp)
      ) { Text(t("فتح تيليجرام", "Open Telegram"), fontSize = 16.sp) }
      Spacer(Modifier.height(12.dp))
      if (waiting) {
        Row(Modifier.align(Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
          CircularProgressIndicator(Modifier.size(18.dp))
          Spacer(Modifier.width(10.dp))
          Text(t("بانتظار تأكيد الخادم…", "Waiting for the server to confirm…"),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        }
      }
      TextButton(onClick = {
        waiting = false
        challengeId = null
        pollSecret = null
        code = ""
        telegramLink = null
        status = null
      }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
        Text(t("رقم خاطئ؟", "Wrong number?"))
      }
    }
    status?.let {
      Spacer(Modifier.height(14.dp))
      Text(it, color = MaterialTheme.colorScheme.error)
    }
  }
}

@Composable
private fun SettingsRow(icon: Int, title: String, subtitle: String? = null,
                        trailing: String? = null, onClick: (() -> Unit)? = null) {
  Row(
    Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
      .padding(horizontal = 20.dp, vertical = 16.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    RowIcon(icon)
    Spacer(Modifier.width(18.dp))
    Column(Modifier.weight(1f)) {
      Text(title, fontSize = 17.sp)
      subtitle?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp) }
    }
    trailing?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    if (onClick != null) {
      Spacer(Modifier.width(6.dp))
      Icon(painterResource(R.drawable.ic_chevron), contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
  }
}

@Composable
private fun SectionLabel(text: String) {
  Text(text, Modifier.padding(start = 20.dp, top = 22.dp, bottom = 6.dp),
    color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
}

@Composable
private fun HomeScreen(me: JSONObject?, userCount: Int, openReports: Int,
                       stickerReportCount: Int, packCount: Int, groupCount: Int,
                       betaPendingCount: Int = 0, channelReportCount: Int = 0,
                       onOpen: (Screen) -> Unit, onSignOut: () -> Unit) {
  LazyColumn(Modifier.fillMaxSize()) {
    item {
      Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
        CipherLogo(64)
        Spacer(Modifier.width(16.dp))
        Column {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text(me?.optString("display_name")?.ifBlank { "Cipher" } ?: "Cipher",
              fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(6.dp))
            VerifiedBadge(22)
          }
          Text("@" + (me?.let { fullUsername(it) } ?: "cipher"),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
      }
      HorizontalDivider()
      SectionLabel(t("الإدارة", "Administration"))
      SettingsRow(R.drawable.ic_person, t("المستخدمون", "Users"),
        t("التوثيق والحظر والتواصل", "Verification, bans and contact"),
        trailing = userCount.toString()) { onOpen(Screen.Users) }
      SettingsRow(R.drawable.ic_chat, t("المجموعات", "Groups"),
        t("إيقاف المجموعة مؤقتًا لمدة محددة", "Temporarily suspend a group"),
        trailing = groupCount.toString()) { onOpen(Screen.Groups) }
      SettingsRow(R.drawable.ic_flag, t("البلاغات", "Reports"),
        t("بلاغات المستخدمين والمحتوى", "User and content reports"),
        trailing = openReports.toString()) { onOpen(Screen.Reports) }
      SettingsRow(R.drawable.ic_sticker, t("بلاغات الملصقات", "Sticker reports"),
        trailing = stickerReportCount.toString()) { onOpen(Screen.StickerReports) }
      SettingsRow(R.drawable.ic_sticker, t("حزم الملصقات", "Sticker packs"),
        trailing = packCount.toString()) { onOpen(Screen.Packs) }
      HorizontalDivider(Modifier.padding(top = 10.dp))
      SectionLabel("Cipher")
      SettingsRow(R.drawable.ic_campaign, t("إعلان", "Announcement"),
        t("يُرسل في المحادثة الرسمية", "Sent in the official chat")) { onOpen(Screen.Announce) }
      SettingsRow(R.drawable.ic_verified, t("برنامج Beta", "Beta program"),
        t("طلبات الانضمام والميزات التجريبية", "Join requests and beta feature flags"),
        trailing = if (betaPendingCount > 0) betaPendingCount.toString() else null) {
        onOpen(Screen.Beta)
      }
      SettingsRow(R.drawable.ic_campaign, t("القنوات", "Channels"),
        t("إشراف قنوات Beta والبلاغات", "Beta channel moderation and reports"),
        trailing = if (channelReportCount > 0) channelReportCount.toString() else null) {
        onOpen(Screen.Channels)
      }
      SettingsRow(R.drawable.ic_person, t("رقم الهاتف", "Phone number"),
        t("ربط رقم لتسجيل الدخول به", "Link a number to sign in with it")) { onOpen(Screen.PhoneLink) }
      SettingsRow(R.drawable.ic_logout, t("تسجيل الخروج", "Sign out")) { onSignOut() }
      Spacer(Modifier.height(24.dp))
      Text("Copyright © Flash Team", Modifier.padding(horizontal = 20.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
      Spacer(Modifier.height(24.dp))
    }
  }
}

@Composable
private fun Avatar(name: String, official: Boolean) {
  if (official) { CipherLogo(48); return }
  Box(Modifier.size(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
    contentAlignment = Alignment.Center) {
    Text(name.firstOrNull()?.uppercase() ?: "?", fontSize = 20.sp,
      color = MaterialTheme.colorScheme.onPrimaryContainer, fontWeight = FontWeight.SemiBold)
  }
}

@Composable
private fun SearchField(value: String, hint: String, onChange: (String) -> Unit) {
  OutlinedTextField(value, onChange, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
    singleLine = true, placeholder = { Text(hint) },
    leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
    shape = RoundedCornerShape(26.dp))
}

@Composable
private fun UsersScreen(users: List<JSONObject>, onOpen: (JSONObject) -> Unit) {
  var query by remember { mutableStateOf("") }
  val filtered = users.filter {
    query.isBlank() || it.optString("display_name").contains(query, true) ||
      fullUsername(it).contains(query.removePrefix("@"), true)
  }
  Column(Modifier.fillMaxSize()) {
    SearchField(query, t("بحث باسم المستخدم", "Search by username")) { query = it }
    LazyColumn(Modifier.fillMaxSize()) {
      items(filtered, key = { it.optString("user_id") }) { user ->
        Row(Modifier.fillMaxWidth().clickable { onOpen(user) }
          .padding(horizontal = 20.dp, vertical = 12.dp),
          verticalAlignment = Alignment.CenterVertically) {
          Avatar(user.optString("display_name"), user.optBoolean("is_official"))
          Spacer(Modifier.width(14.dp))
          Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Text(user.optString("display_name").ifBlank { "Cipher" }, fontSize = 17.sp)
              if (user.optBoolean("is_verified") || user.optBoolean("is_official")) {
                Spacer(Modifier.width(5.dp))
                VerifiedBadge(18)
              }
            }
            val sub = buildString {
              append("@").append(fullUsername(user))
              if (user.optBoolean("is_admin")) append(" · Admin")
              if (user.optBoolean("is_banned")) append(" · ").append(t("محظور", "Banned"))
              if (user.optBoolean("can_contact_official")) append(" · ").append(t("يمكنه التواصل", "Can contact"))
              when (user.optString("beta_status")) {
                "pending" -> append(" · ").append(t("طلب Beta", "Beta pending"))
                "accepted" -> append(" · Beta")
              }
            }
            Text(sub, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
          }
          Icon(painterResource(R.drawable.ic_chevron), contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
      }
      if (filtered.isEmpty()) item {
        Text(t("لا يوجد مستخدمون", "No users"), Modifier.padding(24.dp),
          color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
  }
}


private fun groupSuspendedUntil(group: JSONObject): String =
  group.optString("suspended_until").takeIf { it.isNotBlank() && it != "null" } ?: ""

private fun isGroupSuspended(group: JSONObject): Boolean {
  if (group.optBoolean("suspended_permanent")) return true
  val until = groupSuspendedUntil(group)
  if (until.isBlank()) return false
  val millis = runCatching { java.time.OffsetDateTime.parse(until).toInstant().toEpochMilli() }
    .getOrDefault(0L)
  return millis > System.currentTimeMillis()
}

@Composable
private fun GroupsScreen(groups: List<JSONObject>, onOpen: (JSONObject) -> Unit) {
  var query by remember { mutableStateOf("") }
  val filtered = groups.filter {
    query.isBlank() || it.optString("title").contains(query, true) ||
      it.optString("owner_username").contains(query.removePrefix("@"), true) ||
      it.optString("owner_display_name").contains(query, true)
  }
  LazyColumn(Modifier.fillMaxSize()) {
    item { SearchField(query, t("ابحث باسم المجموعة أو مالكها", "Search by group or owner")) { query = it } }
    if (filtered.isEmpty()) {
      item {
        Text(t("لا توجد مجموعات مطابقة", "No matching groups"),
          Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
    items(filtered) { group ->
      val suspended = isGroupSuspended(group)
      Row(Modifier.fillMaxWidth().clickable { onOpen(group) }
        .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Avatar(group.optString("title").ifBlank { "?" }, false)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
          Text(group.optString("title").ifBlank { t("مجموعة بلا اسم", "Untitled group") },
            fontSize = 17.sp, fontWeight = FontWeight.Medium)
          Text(
            t("${group.optLong("member_count")} عضو", "${group.optLong("member_count")} members") +
              (group.optString("owner_username").takeIf { it.isNotBlank() }
                ?.let { " · @" + it } ?: ""),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
          if (suspended) {
            Text(
              if (group.optBoolean("suspended_permanent"))
                t("موقوفة دائمًا حتى يُلغى الإيقاف يدويًا", "Suspended until manually lifted")
              else
                t("موقوفة حتى ${groupSuspendedUntil(group).replace('T', ' ').take(16)}",
                  "Suspended until ${groupSuspendedUntil(group).replace('T', ' ').take(16)}"),
              color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
          }
        }
        Icon(painterResource(R.drawable.ic_chevron), contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant)
      }
      HorizontalDivider(Modifier.padding(start = 84.dp))
    }
  }
}

@Composable
private fun GroupDetailScreen(group: JSONObject, busy: Boolean,
                              onSuspend: (Int?, String) -> Unit) {
  val suspended = isGroupSuspended(group)
  val presets = listOf(
    10 to t("10 دقائق", "10 minutes"),
    30 to t("30 دقيقة", "30 minutes"),
    60 to t("ساعة", "1 hour"),
    360 to t("6 ساعات", "6 hours"),
    720 to t("12 ساعة", "12 hours"),
    1440 to t("يوم", "1 day"),
    4320 to t("3 أيام", "3 days"),
    10080 to t("7 أيام", "7 days"),
    43200 to t("30 يومًا", "30 days"),
    -1 to t("دائم حتى يُلغى يدويًا", "Permanent until manually lifted")
  )
  var presetIndex by remember(group.optString("conversation_id")) { mutableStateOf(5) }
  var customHours by remember(group.optString("conversation_id")) { mutableStateOf("") }
  var reason by remember(group.optString("conversation_id")) {
    mutableStateOf(group.optString("suspension_reason").takeIf { it != "null" } ?: "")
  }
  val customMinutes = customHours.toIntOrNull()?.takeIf { it > 0 }?.times(60)
  val minutes = customMinutes ?: presets[presetIndex].first

  LazyColumn(Modifier.fillMaxSize()) {
    item {
      Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
        Avatar(group.optString("title").ifBlank { "?" }, false)
        Spacer(Modifier.width(16.dp))
        Column {
          Text(group.optString("title").ifBlank { t("مجموعة بلا اسم", "Untitled group") },
            fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
          Text(t("${group.optLong("member_count")} عضو", "${group.optLong("member_count")} members") +
              (group.optString("owner_username").takeIf { it.isNotBlank() }
                ?.let { " · @" + it } ?: ""),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
      }
      HorizontalDivider()
      SectionLabel(t("إيقاف المجموعة", "Group suspension"))
      if (suspended) {
        SettingsRow(R.drawable.ic_block, t("المجموعة موقوفة حاليًا", "Group is suspended"),
          if (group.optBoolean("suspended_permanent"))
            t("دائم حتى تلغيه يدويًا — لا يمكن لأحد الكتابة",
              "Permanent until you lift it — nobody can write")
          else
            t("حتى ${groupSuspendedUntil(group).replace('T', ' ').take(16)} — لا يمكن لأحد الكتابة",
              "Until ${groupSuspendedUntil(group).replace('T', ' ').take(16)} — nobody can write"))
      } else {
        SettingsRow(R.drawable.ic_chat, t("المجموعة نشطة", "Group is active"),
          t("يمكن للأعضاء الكتابة بشكل طبيعي", "Members can write normally"))
      }
      SettingsRow(R.drawable.ic_flag, t("مدة الإيقاف", "Suspension duration"),
        if (customMinutes != null) t("$customHours ساعة (مدة مخصصة)", "$customHours hours (custom)")
        else presets[presetIndex].second,
        trailing = t("غيّر", "Change")) {
        customHours = ""
        presetIndex = (presetIndex + 1) % presets.size
      }
      OutlinedTextField(customHours, { customHours = it.filter { c -> c.isDigit() }.take(5) },
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
        singleLine = true,
        label = { Text(t("مدة مخصصة بالساعات (اختياري)", "Custom duration in hours (optional)")) },
        shape = RoundedCornerShape(16.dp))
      OutlinedTextField(reason, { reason = it.take(200) },
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
        label = { Text(t("السبب (اختياري)", "Reason (optional)")) },
        shape = RoundedCornerShape(16.dp))
      Spacer(Modifier.height(12.dp))
      Button(onClick = { onSuspend(minutes, reason) }, enabled = !busy,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(52.dp),
        shape = RoundedCornerShape(26.dp),
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) {
        Text(if (suspended) t("تمديد الإيقاف", "Extend suspension")
             else t("إيقاف المجموعة مؤقتًا", "Suspend group"))
      }
      if (suspended) {
        Spacer(Modifier.height(10.dp))
        OutlinedButton(onClick = { onSuspend(null, "") }, enabled = !busy,
          modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(52.dp),
          shape = RoundedCornerShape(26.dp)) {
          Text(t("إلغاء الإيقاف الآن", "Lift suspension now"))
        }
      }
      Spacer(Modifier.height(24.dp))
    }
  }
}

@Composable
private fun SwitchRow(icon: Int, title: String, subtitle: String, checked: Boolean,
                      enabled: Boolean, onChange: (Boolean) -> Unit) {
  Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
    verticalAlignment = Alignment.CenterVertically) {
    RowIcon(icon)
    Spacer(Modifier.width(18.dp))
    Column(Modifier.weight(1f)) {
      Text(title, fontSize = 17.sp)
      Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
    }
    Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
  }
}

@Composable
private fun UserDetailScreen(user: JSONObject, isSelf: Boolean, busy: Boolean,
                             canManageAdmin: Boolean, canSelfGrant: Boolean = false,
                             onVerified: (Boolean, Int?) -> Unit, onOfficialLabel: (Boolean) -> Unit,
                             onAdmin: (Boolean) -> Unit, onCanContact: (Boolean) -> Unit,
                             onBanned: (Boolean) -> Unit,
                             onBackupPaid: (Boolean) -> Unit = {},
                             onSupporterBadge: (String, Int?) -> Unit = { _, _ -> },
                             onBetaDecision: (String) -> Unit = {},
                             onUnlinkPhone: () -> Unit = {}) {
  var badgeDays by remember { mutableStateOf<Int?>(null) }
  val badgeDaysLabel = when (badgeDays) {
    30 -> t("30 يومًا", "30 days"); 90 -> t("90 يوم", "90 days")
    365 -> t("سنة", "1 year"); else -> t("دائم", "Permanent")
  }
  LazyColumn(Modifier.fillMaxSize()) {
    item {
      Column(Modifier.fillMaxWidth().padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Avatar(user.optString("display_name"), user.optBoolean("is_official"))
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(user.optString("display_name").ifBlank { "Cipher" },
            fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
          if (user.optBoolean("is_verified") || user.optBoolean("is_official")) {
            Spacer(Modifier.width(6.dp))
            VerifiedBadge(22)
          }
        }
        Text("@" + fullUsername(user), color = MaterialTheme.colorScheme.onSurfaceVariant)
        user.optString("about").takeIf { it.isNotBlank() }?.let {
          Spacer(Modifier.height(6.dp)); Text(it)
        }
      }
      HorizontalDivider()
      SettingsRow(R.drawable.ic_verified,
        t("مدة التوثيق والشارات: ", "Verification & badge duration: ") + badgeDaysLabel,
        onClick = {
          badgeDays = when (badgeDays) { null -> 30; 30 -> 90; 90 -> 365; else -> null }
        })
      SwitchRow(R.drawable.ic_verified, t("موثق", "Verified"),
        t("توثيق بالعلامة الزرقاء", "Blue-badge verification") +
          user.optString("verified_expires_at").takeIf { it.isNotBlank() && it != "null" }
            ?.let { " · " + t("ينتهي ", "expires ") + it.take(10) }.orEmpty(),
        user.optBoolean("is_verified"), enabled = !busy && (!isSelf || canSelfGrant),
        onChange = { v -> onVerified(v, badgeDays) })
      SwitchRow(R.drawable.ic_verified, t("حساب رسمي", "Official account"),
        t("هذه هي المحادثة الرسمية والوحيدة من Cipher", "This is the official and only chat from Cipher"),
        user.optBoolean("is_official_label"), enabled = !busy && (!isSelf || canSelfGrant), onChange = onOfficialLabel)
      if (user.optBoolean("is_official_label")) {
        HorizontalDivider(Modifier.padding(start = 64.dp))
        SettingsRow(R.drawable.ic_verified,
          t("هذه هي المحادثة الرسمية والوحيدة من Cipher", "This is the official and only chat from Cipher"))
      }
      SwitchRow(R.drawable.ic_verified, "Admin access",
        t("يمكنه دخول Cipher Admin والإدارة. منفصلة عن التوثيق الرسمي، ولا يمكن تغييرها إلا من مالك الحساب الرسمي",
          "Can sign in to Cipher Admin. Separate from the official label; only the official account owner can change it"),
        user.optBoolean("is_admin"),
        enabled = !busy && canManageAdmin && !user.optBoolean("is_official"),
        onChange = onAdmin)
      SwitchRow(R.drawable.ic_chat, t("يمكنه التواصل مع Cipher", "Can contact Cipher"),
        t("يسمح له بالإرسال في المحادثة الرسمية", "Allow sending in the official chat"),
        user.optBoolean("can_contact_official"), enabled = !busy, onChange = onCanContact)
      SwitchRow(R.drawable.ic_chat, t("نسخ احتياطي مدفوع", "Paid backup"),
        t("منح من المشرف: النص وجميع الوسائط حتى 100GB. من دون منح، الخطة مجانية (الوسائط 45 يومًا)",
          "Admin grant: text + all media up to 100GB. Without a grant the plan is free (45 days of media)"),
        user.optString("backup_plan") == "paid_granted",
        enabled = !busy && (!isSelf || canSelfGrant), onChange = onBackupPaid)
      listOf(
        "boost" to t("شارة Boost", "Boost badge"),
        "star" to t("شارة Star", "Star badge"),
        "planet" to t("شارة Planet", "Planet badge"),
        "sun" to t("شارة Sun", "Sun badge")
      ).forEach { (badgeId, badgeTitle) ->
        SwitchRow(R.drawable.ic_verified, badgeTitle,
          t("شارة داعم أصلية تظهر في الملف الشخصي والمحادثة، يمكنه امتلاك أكثر من واحدة واختيار المميزة. منفصلة عن التوثيق والحساب الرسمي والإشراف",
            "Original supporter badge on profile and chat; can own several and pick the featured one. Separate from verified/official/admin") +
            (user.optJSONObject("supporter_expiries")?.optString(badgeId) ?: "")
              .takeIf { it.isNotBlank() && it != "null" }
              ?.let { " · " + t("تنتهي ", "expires ") + it.take(10) }.orEmpty() +
            if (user.optString("supporter_featured") == badgeId)
              " · " + t("المميزة", "Featured") else "",
          (user.optJSONArray("supporter_badges")?.let { arr ->
            (0 until arr.length()).any { arr.optString(it) == badgeId } } ?: false),
          enabled = !busy && (!isSelf || canSelfGrant),
          onChange = { v -> onSupporterBadge(if (v) badgeId else "-" + badgeId, badgeDays) })
      }
      // Beta is request/approval: pending can be accepted/rejected,
      // accepted can be removed, anyone else can be added directly.
      // The server notifies the user in the official chat.
      run {
        val betaStatus = user.optString("beta_status").ifBlank { "none" }
        val betaLabel = when (betaStatus) {
          "pending" -> t("طلب الانضمام لـ Beta في انتظار قرارك", "Beta join request waiting for your decision")
          "accepted" -> t("مشترك في Beta: تحديثات وميزات بدري", "In beta: early updates and features")
          "rejected" -> t("رُفض طلب Beta من قبل", "Beta request was rejected before")
          "removed" -> t("أُزيل من Beta من قبل", "Was removed from beta before")
          else -> t("غير مشترك في Beta", "Not in beta")
        }
        SettingsRow(R.drawable.ic_verified, t("برنامج Beta", "Beta program"), betaLabel)
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
          horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          if (betaStatus != "accepted") {
            Button(onClick = { onBetaDecision("accept") }, enabled = !busy,
              modifier = Modifier.weight(1f).height(46.dp), shape = RoundedCornerShape(23.dp)) {
              Text(if (betaStatus == "pending") t("قبول في Beta", "Accept into beta")
                   else t("إضافة إلى Beta", "Add to beta"))
            }
          }
          if (betaStatus == "pending") {
            OutlinedButton(onClick = { onBetaDecision("reject") }, enabled = !busy,
              modifier = Modifier.weight(1f).height(46.dp), shape = RoundedCornerShape(23.dp)) {
              Text(t("رفض الطلب", "Reject request"))
            }
          }
          if (betaStatus == "accepted") {
            OutlinedButton(onClick = { onBetaDecision("remove") }, enabled = !busy,
              modifier = Modifier.weight(1f).height(46.dp), shape = RoundedCornerShape(23.dp)) {
              Text(t("إزالة من Beta", "Remove from beta"))
            }
          }
        }
      }
      SettingsRow(R.drawable.ic_person, t("فك ربط رقم الهاتف", "Unlink phone number"),
        t("استرداد إداري عند فقد الرقم، بعد التحقق من الهوية. يعيد فتح دخول البريد لربط رقم جديد",
          "Admin recovery for a lost number, after identity verification. Reopens email sign-in to link a new number")) {
        if (!busy) onUnlinkPhone()
      }
      SwitchRow(R.drawable.ic_block, t("محظور", "Banned"),
        t("يمنعه من الإرسال", "Block from sending"),
        user.optBoolean("is_banned"), enabled = !busy, onChange = onBanned)
    }
  }
}

@Composable
private fun ReportsScreen(reports: List<JSONObject>, users: List<JSONObject>,
                          onOpen: (JSONObject) -> Unit) {
  var query by remember { mutableStateOf("") }
  val filtered = reports.filter {
    query.isBlank() || it.optString("reason").contains(query, true) ||
      it.optString("status").contains(query, true) ||
      it.optString("target_type").contains(query, true) ||
      it.optString("target_label").contains(query, true)
  }
  Column(Modifier.fillMaxSize()) {
    SearchField(query, t("بحث في البلاغات", "Search reports")) { query = it }
    LazyColumn(Modifier.fillMaxSize()) {
      items(filtered, key = { it.optString("id") }) { report ->
        val reporter = report.optJSONObject("reporter")
        val reported = report.optJSONObject("reported")
        Row(Modifier.fillMaxWidth().clickable { onOpen(report) }
          .padding(horizontal = 20.dp, vertical = 14.dp),
          verticalAlignment = Alignment.CenterVertically) {
          Icon(painterResource(R.drawable.ic_flag), contentDescription = null, Modifier.size(26.dp),
            tint = if (report.optString("status") == "open") MaterialTheme.colorScheme.primary
                   else MaterialTheme.colorScheme.onSurfaceVariant)
          Spacer(Modifier.width(18.dp))
          Column(Modifier.weight(1f)) {
            Text(report.optString("target_label").ifBlank { report.optString("reason") }
              .ifBlank { t("بلاغ", "Report") }, fontSize = 17.sp)
            Text(reportTypeLabel(report.optString("target_type")) + " · " +
              reportStatusLabel(report.optString("status")) + " · " +
              report.optString("created_at").take(16).replace("T", " "),
              color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            Text(personLabel(reporter) + " ← " + personLabel(reported),
              color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
          }
          Icon(painterResource(R.drawable.ic_chevron), contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
      }
      if (filtered.isEmpty()) item {
        Text(t("لا توجد بلاغات", "No reports"), Modifier.padding(24.dp),
          color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
  }
}

private fun reportTypeLabel(type: String): String = when (type) {
  "message" -> t("رسالة", "Message")
  "sticker" -> t("ملصق", "Sticker")
  "pack", "sticker_pack" -> t("حزمة ملصقات", "Sticker pack")
  "group" -> t("مجموعة", "Group")
  "user" -> t("مستخدم", "User")
  "story" -> t("قصة", "Story")
  "poll" -> t("استطلاع", "Poll")
  "media" -> t("وسائط", "Media")
  else -> type
}

private fun reportStatusLabel(status: String): String = when (status) {
  "open" -> t("مفتوح", "Open")
  "reviewed" -> t("تمت المراجعة", "Reviewed")
  "dismissed" -> t("مرفوض", "Dismissed")
  "actioned" -> t("اتخذ إجراء", "Actioned")
  else -> status
}

private fun personUsername(person: JSONObject?): String {
  if (person == null) return ""
  val name = person.optString("username")
  if (name.isBlank()) return ""
  val d = person.optString("discriminator")
  return if (d.isBlank()) name else "$name.$d"
}

private fun personLabel(person: JSONObject?): String {
  if (person == null) return "—"
  val name = person.optString("display_name").ifBlank { "Cipher" }
  val username = personUsername(person)
  return if (username.isBlank()) name else "$name (@$username)"
}

private fun jsonStringOrNull(obj: JSONObject?, key: String): String? =
  obj?.optString(key)?.takeIf { it.isNotBlank() && it != "null" }

/** Pack author for display; never the literal "null" from a JSON null. */
private fun packAuthor(pack: JSONObject?): String =
  jsonStringOrNull(pack, "author_name") ?: "Cipher"

/**
 * Original blue verified badge (ic_official blue #2C6BED, #6191F3 at night,
 * white check). Rendered with Image, not Icon: Material3 Icon tints the whole
 * vector with the content color, which turned the badge black.
 */
@Composable
private fun VerifiedBadge(size: Int, contentDescription: String? = null) {
  Image(painterResource(R.drawable.ic_verified), contentDescription,
    Modifier.size(size.dp))
}

/** Settings/switch row icon; the verified badge keeps its original blue. */
@Composable
private fun RowIcon(icon: Int) {
  if (icon == R.drawable.ic_verified) {
    VerifiedBadge(26)
  } else {
    Icon(painterResource(icon), contentDescription = null, Modifier.size(26.dp),
      tint = MaterialTheme.colorScheme.onSurfaceVariant)
  }
}

/** Cover/sticker image from the private bucket, with tap-to-enlarge. */
@Composable
private fun StickerImage(api: Api, path: String?, size: Int, corner: Int = 12,
                         onClick: (() -> Unit)? = null) {
  var bitmap by remember(path) { mutableStateOf<Bitmap?>(null) }
  // Loading and failure used to look identical (the placeholder icon),
  // which hid whether a preview was still downloading or truly broken.
  var loading by remember(path) { mutableStateOf(!path.isNullOrBlank()) }
  var retry by remember(path) { mutableStateOf(0) }
  LaunchedEffect(path, retry) {
    bitmap = null
    loading = !path.isNullOrBlank()
    if (!path.isNullOrBlank()) {
      bitmap = withContext(Dispatchers.IO) {
        runCatching { api.downloadStickerImage(path) }.getOrNull() }
      loading = false
    }
  }
  Box(Modifier.size(size.dp).clip(RoundedCornerShape(corner.dp))
      .background(MaterialTheme.colorScheme.surfaceVariant)
      .then(when {
        onClick != null && bitmap != null -> Modifier.clickable { onClick() }
        bitmap == null && !loading && !path.isNullOrBlank() ->
          Modifier.clickable { retry++ }
        else -> Modifier
      }),
    contentAlignment = Alignment.Center) {
    val bmp = bitmap
    if (bmp != null) {
      Image(bmp.asImageBitmap(), contentDescription = null,
        Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
    } else if (loading) {
      CircularProgressIndicator(
        Modifier.size((size / 3).coerceAtLeast(16).dp))
    } else {
      Icon(painterResource(R.drawable.ic_sticker), contentDescription = null,
        Modifier.size((size / 2).dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
  }
}

@Composable
private fun LargeStickerDialog(api: Api, path: String?, onDismiss: () -> Unit) {
  if (path.isNullOrBlank()) return
  Dialog(onDismissRequest = onDismiss) {
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface) {
      Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        StickerImage(api, path, 280, corner = 16)
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onDismiss) { Text(t("إغلاق", "Close")) }
      }
    }
  }
}

@Composable
private fun ReportDetailScreen(api: Api, report: JSONObject, users: List<JSONObject>,
                               allPacks: List<JSONObject>, groups: List<JSONObject>,
                               busy: Boolean,
                               onStatus: (String) -> Unit,
                               onOpenUser: (JSONObject) -> Unit,
                               onOpenPack: (JSONObject) -> Unit,
                               onOpenGroup: (JSONObject) -> Unit,
                               onBanUser: (String) -> Unit,
                               onPackAction: (JSONObject, String) -> Unit,
                               onNotice: (String) -> Unit) {
  val ctx = LocalContext.current
  val reporter = report.optJSONObject("reporter")
  val reported = report.optJSONObject("reported")
  val conversation = report.optJSONObject("conversation")
  val packInfo = report.optJSONObject("pack")
  val stickerInfo = report.optJSONObject("sticker")
  val snapshot = report.optJSONObject("snapshot")
  val reportedUser = users.firstOrNull {
    it.optString("user_id") == jsonStringOrNull(reported, "id") }
  val pack = allPacks.firstOrNull {
    it.optString("id") == jsonStringOrNull(packInfo, "id") }
  val group = groups.firstOrNull {
    it.optString("conversation_id") == jsonStringOrNull(conversation, "id") }
  var largeImage by remember { mutableStateOf<String?>(null) }
  var confirmBan by remember { mutableStateOf(false) }
  var confirmDeletePack by remember { mutableStateOf(false) }

  val snapshotImage = listOf("sticker_object_path", "cover_path", "media_object_path")
    .firstNotNullOfOrNull { jsonStringOrNull(snapshot, it) }
  val stickerImage = jsonStringOrNull(stickerInfo, "object_path") ?: snapshotImage
  val packCover = jsonStringOrNull(packInfo, "cover_path")

  LazyColumn(Modifier.fillMaxSize()) {
    item {
      SectionLabel(t("البلاغ", "Report"))
      SettingsRow(R.drawable.ic_flag,
        reportTypeLabel(report.optString("target_type")) + " · " +
          reportStatusLabel(report.optString("status")),
        report.optString("created_at").take(19).replace("T", " "))
      SettingsRow(R.drawable.ic_flag, t("السبب", "Reason"),
        report.optString("reason").ifBlank { "Spam" })
      jsonStringOrNull(report, "details")?.let {
        SettingsRow(R.drawable.ic_flag, t("التفاصيل", "Details"), it)
      }
      SettingsRow(R.drawable.ic_flag, t("معرّف الهدف", "Target ID"),
        report.optString("target_id"))
      jsonStringOrNull(report, "message_id")?.let {
        SettingsRow(R.drawable.ic_chat, t("معرّف الرسالة", "Message ID"), it)
      }
      SectionLabel(t("المُبلِّغ", "Reporter"))
      SettingsRow(R.drawable.ic_person, personLabel(reporter),
        jsonStringOrNull(reporter, "id") ?: "—")
      SectionLabel(t("المُبلَّغ عنه", "Reported"))
      if (reported != null) {
        SettingsRow(R.drawable.ic_person, personLabel(reported),
          (jsonStringOrNull(reported, "id") ?: "—") +
            if (reported.optBoolean("is_banned")) " · " + t("محظور", "Banned") else "")
      } else {
        SettingsRow(R.drawable.ic_person,
          report.optString("target_label").ifBlank { t("غير معروف", "Unknown") })
      }
      if (conversation != null) {
        SectionLabel(t("المحادثة", "Conversation"))
        SettingsRow(R.drawable.ic_chat,
          jsonStringOrNull(conversation, "title")
            ?: if (report.optString("conversation_kind") == "group")
              t("مجموعة", "Group") else t("محادثة مباشرة", "Direct chat"),
          (jsonStringOrNull(conversation, "id") ?: "") + " · " +
            report.optString("conversation_kind"))
      }
      if (packInfo != null) {
        SectionLabel(t("حزمة الملصقات", "Sticker pack"))
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically) {
          StickerImage(api, packCover ?: stickerImage, 64) {
            largeImage = packCover ?: stickerImage }
          Spacer(Modifier.width(14.dp))
          Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Text(packInfo.optString("title").ifBlank { "Cipher" }, fontSize = 17.sp)
              if (packInfo.optBoolean("is_verified")) {
                Spacer(Modifier.width(5.dp))
                VerifiedBadge(18, t("موثقة", "Verified"))
              }
            }
            Text(buildString {
                append(packAuthor(packInfo)); append(" · ")
                append(if (packInfo.optString("kind") == "blessed")
                  t("مدمجة أصلية", "Built-in") else t("حزمة مستخدم", "User pack"))
                if (!packInfo.isNull("suspended_at")) {
                  append(" · "); append(t("موقوفة", "Suspended")) }
              }, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            Text(jsonStringOrNull(packInfo, "id") ?: "",
              color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
          }
        }
      }
      if (stickerInfo != null || snapshotImage != null) {
        SectionLabel(t("الملصق", "Sticker"))
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically) {
          StickerImage(api, stickerImage, 88) { largeImage = stickerImage }
          Spacer(Modifier.width(14.dp))
          Column {
            jsonStringOrNull(stickerInfo, "id")?.let {
              Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp) }
            jsonStringOrNull(stickerInfo, "emoji")?.let { Text(it, fontSize = 18.sp) }
            Text(t("انقر على الملصق لعرضه بحجم أكبر", "Tap the sticker to view it larger"),
              color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
          }
        }
      }
      val snapshotText = jsonStringOrNull(snapshot, "text")
        ?: jsonStringOrNull(snapshot, "caption")
        ?: jsonStringOrNull(snapshot, "poll_question")
      if (snapshotText != null) {
        SectionLabel(t("نسخة المُبلِّغ (اختيارية)", "Reporter snapshot (voluntary)"))
        SettingsRow(R.drawable.ic_chat, snapshotText)
      }
      HorizontalDivider(Modifier.padding(top = 10.dp))
      SectionLabel(t("الإجراء", "Action"))
      Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val username = personUsername(reported)
        if (username.isNotBlank()) {
          Button(onClick = {
            val opened = runCatching {
              ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("cipher://u/$username")))
              true
            }.getOrDefault(false)
            if (!opened) {
              if (reportedUser != null) onOpenUser(reportedUser)
              else onNotice(t("تعذر فتح Cipher، الحساب غير موجود في قائمة المشرفين",
                "Could not open Cipher; account is not in the Admin list"))
            }
          }, enabled = !busy, modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(25.dp)) {
            Text(t("افتح الحساب في Cipher", "Open account in Cipher"))
          }
        }
        if (reportedUser != null) {
          OutlinedButton(onClick = { onOpenUser(reportedUser) }, enabled = !busy,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(25.dp)) {
            Text(t("افتح الحساب في الإدارة", "Open account in Admin"))
          }
          if (!reportedUser.optBoolean("is_banned") &&
              !reportedUser.optBoolean("is_official")) {
            OutlinedButton(onClick = { confirmBan = true }, enabled = !busy,
              modifier = Modifier.fillMaxWidth().height(50.dp),
              shape = RoundedCornerShape(25.dp)) {
              Text(t("حظر الحساب المُبلَّغ عنه", "Ban reported account"),
                color = MaterialTheme.colorScheme.error)
            }
          }
        }
        if (pack != null) {
          OutlinedButton(onClick = { onOpenPack(pack) }, enabled = !busy,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(25.dp)) {
            Text(t("افتح الحزمة", "Open pack"))
          }
          if (packInfo?.optBoolean("is_verified") == true) {
            OutlinedButton(onClick = { onPackAction(pack, "unverify") }, enabled = !busy,
              modifier = Modifier.fillMaxWidth().height(50.dp),
              shape = RoundedCornerShape(25.dp)) {
              Text(t("إلغاء توثيق الحزمة", "Unverify pack"))
            }
          }
          if (pack.optString("kind") != "blessed") {
            OutlinedButton(onClick = { onPackAction(pack, "suspend") }, enabled = !busy,
              modifier = Modifier.fillMaxWidth().height(50.dp),
              shape = RoundedCornerShape(25.dp)) {
              Text(t("إيقاف الحزمة", "Suspend pack"))
            }
            OutlinedButton(onClick = { confirmDeletePack = true }, enabled = !busy,
              modifier = Modifier.fillMaxWidth().height(50.dp),
              shape = RoundedCornerShape(25.dp)) {
              Text(t("حذف الحزمة", "Delete pack"),
                color = MaterialTheme.colorScheme.error)
            }
          }
        }
        if (group != null) {
          OutlinedButton(onClick = { onOpenGroup(group) }, enabled = !busy,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(25.dp)) {
            Text(t("افتح المجموعة في الإدارة", "Open group in Admin"))
          }
        }
        HorizontalDivider()
        Button(onClick = { onStatus("reviewed") }, enabled = !busy,
          modifier = Modifier.fillMaxWidth().height(50.dp),
          shape = RoundedCornerShape(25.dp)) {
          Text(t("تمت المراجعة", "Mark reviewed"))
        }
        OutlinedButton(onClick = { onStatus("actioned") }, enabled = !busy,
          modifier = Modifier.fillMaxWidth().height(50.dp),
          shape = RoundedCornerShape(25.dp)) {
          Text(t("اتخذ إجراء", "Mark actioned"))
        }
        OutlinedButton(onClick = { onStatus("dismissed") }, enabled = !busy,
          modifier = Modifier.fillMaxWidth().height(50.dp),
          shape = RoundedCornerShape(25.dp)) {
          Text(t("رفض البلاغ", "Dismiss report"))
        }
        if (report.optString("status") != "open") {
          TextButton(onClick = { onStatus("open") }, enabled = !busy,
            modifier = Modifier.fillMaxWidth()) { Text(t("إعادة فتح", "Reopen")) }
        }
        Spacer(Modifier.height(16.dp))
      }
    }
  }
  LargeStickerDialog(api, largeImage) { largeImage = null }
  if (confirmBan && reportedUser != null) {
    AlertDialog(onDismissRequest = { confirmBan = false },
      title = { Text(t("حظر الحساب؟", "Ban account?")) },
      text = { Text(personLabel(reported)) },
      confirmButton = {
        TextButton(onClick = {
          confirmBan = false
          onBanUser(reportedUser.optString("user_id"))
        }) { Text(t("حظر", "Ban"), color = MaterialTheme.colorScheme.error) }
      },
      dismissButton = {
        TextButton(onClick = { confirmBan = false }) { Text(t("إلغاء", "Cancel")) }
      })
  }
  if (confirmDeletePack && pack != null) {
    AlertDialog(onDismissRequest = { confirmDeletePack = false },
      title = { Text(t("حذف الحزمة؟", "Delete pack?")) },
      text = { Text(pack.optString("title")) },
      confirmButton = {
        TextButton(onClick = {
          confirmDeletePack = false
          onPackAction(pack, "delete")
        }) { Text(t("حذف", "Delete"), color = MaterialTheme.colorScheme.error) }
      },
      dismissButton = {
        TextButton(onClick = { confirmDeletePack = false }) {
          Text(t("إلغاء", "Cancel")) }
      })
  }
}

@Composable
private fun StickerReportsScreen(api: Api, reports: List<JSONObject>,
                                 onOpen: (JSONObject) -> Unit) {
  LazyColumn(Modifier.fillMaxSize()) {
    items(reports, key = { it.optString("id") }) { report ->
      val packInfo = report.optJSONObject("pack")
      val stickerInfo = report.optJSONObject("sticker")
      val thumb = jsonStringOrNull(packInfo, "cover_path")
        ?: jsonStringOrNull(stickerInfo, "object_path")
        ?: jsonStringOrNull(report.optJSONObject("snapshot"), "sticker_object_path")
      Row(Modifier.fillMaxWidth().clickable { onOpen(report) }
        .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        StickerImage(api, thumb, 52)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text(packInfo?.optString("title")?.ifBlank { "Cipher" }
              ?: report.optString("target_label").ifBlank { t("حزمة ملصقات", "Sticker pack") },
              fontSize = 17.sp)
            if (packInfo?.optBoolean("is_verified") == true) {
              Spacer(Modifier.width(5.dp))
              VerifiedBadge(18)
            }
          }
          Text(reportTypeLabel(report.optString("target_type")) + " · " +
            report.optString("reason") + " · " +
            personLabel(report.optJSONObject("reporter")),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        }
        Icon(painterResource(R.drawable.ic_chevron), contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
    if (reports.isEmpty()) item {
      Text(t("لا توجد بلاغات ملصقات", "No sticker reports"), Modifier.padding(24.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
  }
}

@Composable
private fun PackRow(api: Api, pack: JSONObject, onOpen: (JSONObject) -> Unit) {
  var cover by remember(pack.optString("id")) {
    mutableStateOf(jsonStringOrNull(pack, "cover_path")
      ?: pack.optJSONArray("sticker_paths")?.optString(0)
        ?.takeIf { it.isNotBlank() && it != "null" }) }
  LaunchedEffect(pack.optString("id")) {
    // Audit fix: packs without an explicit cover use their first sticker,
    // matching how the main app materializes them. Previously Admin showed
    // only a generic icon and never fetched cover/stickers at all.
    if (cover == null && pack.optString("kind") == "user") {
      cover = withContext(Dispatchers.IO) {
        runCatching { api.packStickers(pack.optString("id")) }.getOrNull()
          ?.takeIf { it.length() > 0 }
          ?.getJSONObject(0)?.optString("object_path")?.ifBlank { null }
      }
    }
  }
  Row(Modifier.fillMaxWidth().clickable { onOpen(pack) }
    .padding(horizontal = 20.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically) {
    StickerImage(api, cover, 56)
    Spacer(Modifier.width(14.dp))
    Column(Modifier.weight(1f)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(pack.optString("title").ifBlank { "Cipher" }, fontSize = 17.sp)
        if (pack.optBoolean("is_verified")) {
          Spacer(Modifier.width(5.dp))
          VerifiedBadge(18, t("موثقة", "Verified"))
        }
      }
      Text(buildString {
          append(packAuthor(pack)); append(" · ")
          if (pack.optString("kind") == "blessed") {
            append(t("مدمجة أصلية", "Built-in"))
            val stickerCount = pack.optInt("sticker_count",
              pack.optJSONArray("sticker_paths")?.length() ?: 0)
            if (stickerCount > 0) {
              append(" · "); append(t("$stickerCount ملصق", "$stickerCount stickers")) }
            if (pack.optString("install_mode") == "install_by_default") {
              append(" · "); append(t("مثبتة افتراضيًا", "Installed by default")) }
          } else {
            append(t("حزمة مستخدم", "User pack")); append(" · ")
            append(when {
              !pack.isNull("suspended_at") -> t("موقوفة", "Suspended")
              pack.optBoolean("is_published") -> t("منشورة", "Published")
              else -> t("غير منشورة", "Unpublished") })
          }
        }, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
    }
    Icon(painterResource(R.drawable.ic_chevron), contentDescription = null,
      tint = MaterialTheme.colorScheme.onSurfaceVariant)
  }
  HorizontalDivider(Modifier.padding(start = 90.dp))
}

@Composable
private fun PacksScreen(api: Api, packs: List<JSONObject>,
                        blessedPacks: List<JSONObject>, busy: Boolean,
                        onOpen: (JSONObject) -> Unit) {
  var query by remember { mutableStateOf("") }
  val blessed = blessedPacks.filter {
    query.isBlank() || it.optString("title").contains(query, true) ||
      packAuthor(it).contains(query, true) }
  val user = packs.filter {
    query.isBlank() || it.optString("title").contains(query, true) ||
      packAuthor(it).contains(query, true) }
  LazyColumn(Modifier.fillMaxSize()) {
    item { SearchField(query, t("ابحث في الحزم", "Search packs")) { query = it } }
    if (blessed.isNotEmpty()) {
      item { SectionLabel(t("حزم مدمجة أصلية", "Built-in packs")) }
      items(blessed, key = { "blessed-" + it.optString("id") }) { pack ->
        PackRow(api, pack, onOpen)
      }
    }
    if (user.isNotEmpty()) {
      item { SectionLabel(t("حزم المستخدمين", "User packs")) }
      items(user, key = { "user-" + it.optString("id") }) { pack ->
        PackRow(api, pack, onOpen)
      }
    }
    if (blessed.isEmpty() && user.isEmpty()) item {
      Text(t("لا توجد حزم ملصقات", "No sticker packs"), Modifier.padding(24.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
  }
}

@Composable
private fun PackDetailScreen(api: Api, pack: JSONObject, busy: Boolean,
                             onVerified: (Boolean) -> Unit,
                             onPublished: (Boolean) -> Unit,
                             onModerate: (String) -> Unit,
                             onDelete: () -> Unit) {
  val blessed = pack.optString("kind") == "blessed"
  var stickers by remember(pack.optString("id"), pack.optString("kind")) {
    mutableStateOf<List<JSONObject>>(emptyList()) }
  var stickersLoaded by remember(pack.optString("id"), pack.optString("kind")) {
    mutableStateOf(false) }
  var largeImage by remember { mutableStateOf<String?>(null) }
  var confirmDelete by remember { mutableStateOf(false) }

  LaunchedEffect(pack.optString("id"), pack.optString("kind")) {
    stickers = if (blessed) {
      val paths = pack.optJSONArray("sticker_paths")
      if (paths == null) emptyList()
      else (0 until paths.length()).map {
        JSONObject().put("object_path", paths.optString(it)) }
    } else {
      withContext(Dispatchers.IO) {
        runCatching { api.packStickers(pack.optString("id")).objects() }
          .getOrDefault(emptyList()) }
    }
    stickersLoaded = true
  }
  val cover = jsonStringOrNull(pack, "cover_path")
    ?: stickers.firstOrNull()?.let { jsonStringOrNull(it, "object_path") }

  LazyColumn(Modifier.fillMaxSize()) {
    item {
      Column(Modifier.fillMaxWidth().padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        StickerImage(api, cover, 132, corner = 20) { largeImage = cover }
        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(pack.optString("title").ifBlank { "Cipher" },
            fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
          if (pack.optBoolean("is_verified")) {
            Spacer(Modifier.width(6.dp))
            VerifiedBadge(22, t("موثقة", "Verified"))
          }
        }
        Text(packAuthor(pack) + " · " +
          if (blessed) t("حزمة مدمجة أصلية", "Built-in pack")
          else t("حزمة مستخدم", "User pack"),
          color = MaterialTheme.colorScheme.onSurfaceVariant)
        jsonStringOrNull(pack, "description")?.let {
          Spacer(Modifier.height(6.dp)); Text(it) }
        Spacer(Modifier.height(6.dp))
        Text(pack.optString("id"),
          color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
        if (!blessed && !pack.isNull("suspended_at")) {
          Text(t("موقوفة", "Suspended"), color = MaterialTheme.colorScheme.error)
        }
      }
      HorizontalDivider()
      SwitchRow(R.drawable.ic_verified, t("حزمة موثقة", "Verified pack"),
        t("علامة التوثيق تظهر على الحزمة في التطبيق. تعديل صاحب الحزمة لمحتواها يلغي التوثيق تلقائيًا",
          "Verification badge shows on the pack in the app. Owner edits to its content clear verification automatically"),
        pack.optBoolean("is_verified"), enabled = !busy, onChange = onVerified)
      if (!blessed) {
        SwitchRow(R.drawable.ic_sticker, t("منشورة", "Published"),
          t("ظاهرة للمستخدمين في التطبيق", "Visible to users in the app"),
          pack.optBoolean("is_published"), enabled = !busy, onChange = onPublished)
        Row(Modifier.padding(horizontal = 20.dp)) {
          TextButton(onClick = {
            onModerate(if (pack.isNull("suspended_at")) "suspend" else "restore")
          }, enabled = !busy) {
            Text(if (pack.isNull("suspended_at")) t("إيقاف الحزمة", "Suspend pack")
                 else t("استعادة الحزمة", "Restore pack"))
          }
          TextButton(onClick = { confirmDelete = true }, enabled = !busy) {
            Text(t("حذف الحزمة", "Delete pack"),
              color = MaterialTheme.colorScheme.error)
          }
        }
      } else {
        SettingsRow(R.drawable.ic_sticker,
          if (pack.optString("install_mode") == "install_by_default")
            t("مثبتة افتراضيًا في التطبيق", "Installed by default in the app")
          else t("متاحة في مدير الملصقات", "Available in the sticker manager"),
          t("تتم مزامنة حالة التوثيق فقط من الخادم؛ لا يتأثر التثبيت المحلي",
            "Only verification state syncs from the server; local installs are untouched"))
      }
      HorizontalDivider(Modifier.padding(top = 10.dp))
      SectionLabel(t("الملصقات", "Stickers") +
        if (stickersLoaded) " (${stickers.size})" else "")
      if (stickersLoaded && stickers.isEmpty()) {
        Text(
          if (blessed) t("معاينة الملصقات غير متزامنة بعد مع الخادم لهذه الحزمة المدمجة",
              "Sticker preview is not synced to the server yet for this built-in pack")
          else t("لا توجد ملصقات في هذه الحزمة", "No stickers in this pack"),
          Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
          color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
    if (stickers.isNotEmpty()) {
      item {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp)) {
          stickers.chunked(4).forEach { rowStickers ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
              rowStickers.forEach { sticker ->
                val path = jsonStringOrNull(sticker, "object_path")
                StickerImage(api, path, 76) { largeImage = path }
              }
            }
          }
        }
        Text(t("انقر على أي ملصق لعرضه بحجم أكبر", "Tap any sticker to view it larger"),
          Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
          color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        Spacer(Modifier.height(20.dp))
      }
    }
  }
  LargeStickerDialog(api, largeImage) { largeImage = null }
  if (confirmDelete) {
    AlertDialog(onDismissRequest = { confirmDelete = false },
      title = { Text(t("حذف الحزمة؟", "Delete pack?")) },
      text = { Text(pack.optString("title")) },
      confirmButton = {
        TextButton(onClick = { confirmDelete = false; onDelete() }) {
          Text(t("حذف", "Delete"), color = MaterialTheme.colorScheme.error)
        }
      },
      dismissButton = {
        TextButton(onClick = { confirmDelete = false }) {
          Text(t("إلغاء", "Cancel")) }
      })
  }
}

private fun loadThumb(ctx: Context, uri: Uri): Bitmap? = runCatching {
  val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
  ctx.contentResolver.openInputStream(uri)?.use {
    BitmapFactory.decodeStream(it, null, bounds)
  }
  var sample = 1
  while (bounds.outWidth / sample > 336 || bounds.outHeight / sample > 336) sample *= 2
  val opts = BitmapFactory.Options().apply { inSampleSize = sample }
  ctx.contentResolver.openInputStream(uri)?.use {
    BitmapFactory.decodeStream(it, null, opts)
  }
}.getOrNull()

@Composable
private fun AnnounceScreen(busy: Boolean, onSend: (AnnounceDraft) -> Unit) {
  val ctx = LocalContext.current
  var mode by remember { mutableStateOf(0) } // 0 text, 1 photo, 2 poll
  var text by remember { mutableStateOf(TextFieldValue("")) }
  val ranges = remember { mutableStateListOf<Triple<Int, Int, String>>() }
  val photoUris = remember { mutableStateListOf<Uri>() }
  // One idempotency id per draft content: retrying the same announcement
  // reuses it (no duplicates); editing anything mints a fresh one.
  var clientId by remember { mutableStateOf(java.util.UUID.randomUUID().toString()) }
  var sentFingerprint by remember { mutableStateOf("") }
  val options = remember { mutableStateListOf("", "") }
  var multiple by remember { mutableStateOf(false) }
  var audience by remember { mutableStateOf("all") } // all | beta | stable
  var buttonLabel by remember { mutableStateOf("") }
  var buttonAction by remember { mutableStateOf("") }
  val picker = rememberLauncherForActivityResult(
    ActivityResultContracts.PickMultipleVisualMedia(10)) { uris ->
    for (uri in uris) {
      if (photoUris.size >= 10) break
      if (uri !in photoUris) photoUris.add(uri)
    }
  }

  fun applyStyle(style: String) {
    val sel = text.selection
    if (sel.collapsed) return
    ranges.add(Triple(sel.start, sel.length, style))
  }
  val preview: AnnotatedString = buildAnnotatedString {
    append(text.text)
    for ((start, length, style) in ranges) {
      if (start < 0 || start + length > text.text.length) continue
      val span = when (style) {
        "BOLD" -> SpanStyle(fontWeight = FontWeight.Bold)
        "ITALIC" -> SpanStyle(fontStyle = FontStyle.Italic)
        "STRIKETHROUGH" -> SpanStyle(textDecoration = TextDecoration.LineThrough)
        "MONOSPACE" -> SpanStyle(fontFamily = FontFamily.Monospace)
        else -> SpanStyle(background = Color.Gray, color = Color.Transparent)
      }
      addStyle(span, start, start + length)
    }
  }
  val buttonValid = (buttonLabel.isBlank() && buttonAction.isBlank()) ||
    (buttonLabel.isNotBlank() && buttonLabel.length <= 64 &&
      (buttonAction.startsWith("https://") || buttonAction.startsWith("cipher://")) &&
      !buttonAction.contains(' '))
  val pollValid = mode != 2 || (options.map { it.trim() }.filter { it.isNotEmpty() }.let {
    it.size in 2..10 && it.map { o -> o.lowercase() }.distinct().size == it.size
  })
  val canSend = !busy && text.text.isNotBlank() && buttonValid && pollValid &&
    (mode != 1 || photoUris.isNotEmpty())

  Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      CipherLogo(48)
      Spacer(Modifier.width(14.dp))
      Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text("Cipher", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
          Spacer(Modifier.width(5.dp))
          VerifiedBadge(18)
        }
        Text(when (audience) {
            "beta" -> t("سيُرسل في المحادثة الرسمية لأعضاء Beta المقبولين فقط",
              "Sent in the official chat to accepted beta members only")
            "stable" -> t("سيُرسل في المحادثة الرسمية لمستخدمي الإصدار المستقر فقط",
              "Sent in the official chat to stable users only")
            else -> t("سيُرسل في المحادثة الرسمية لجميع المستخدمين",
              "Sent in the official chat to all users")
          },
          color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
      }
    }
    Spacer(Modifier.height(16.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      FilterChip(selected = audience == "all", onClick = { audience = "all" },
        label = { Text(t("الكل", "Everyone")) })
      FilterChip(selected = audience == "beta", onClick = { audience = "beta" },
        label = { Text("Beta") })
      FilterChip(selected = audience == "stable", onClick = { audience = "stable" },
        label = { Text(t("المستقر", "Stable")) })
    }
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      FilterChip(selected = mode == 0, onClick = { mode = 0 },
        label = { Text(t("نص", "Text")) })
      FilterChip(selected = mode == 1, onClick = { mode = 1 },
        label = { Text(t("صور", "Photos")) })
      FilterChip(selected = mode == 2, onClick = { mode = 2 },
        label = { Text(t("استطلاع", "Poll")) })
    }
    Spacer(Modifier.height(12.dp))
    if (mode == 1) {
      OutlinedButton(
        onClick = {
          picker.launch(PickVisualMediaRequest(
            ActivityResultContracts.PickVisualMedia.ImageOnly))
        },
        enabled = !busy && photoUris.size < 10,
        modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(24.dp)) {
        Text(when {
          photoUris.isEmpty() -> t("اختيار صور (حتى 10)", "Choose photos (up to 10)")
          photoUris.size >= 10 -> t("تم اختيار 10 صور (الحد الأقصى)", "10 photos selected (max)")
          else -> t("إضافة صور أخرى", "Add more photos")
        })
      }
      if (photoUris.isNotEmpty()) {
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(t("تم اختيار ${photoUris.size} من 10 صور — ستصل بهذا الترتيب",
                 "${photoUris.size} of 10 photos selected — sent in this order"),
            Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
          TextButton(onClick = { photoUris.clear() }, enabled = !busy) {
            Text(t("مسح الكل", "Clear all"))
          }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          photoUris.forEachIndexed { index, uri ->
            Box(Modifier.size(84.dp)) {
              val thumb = remember(uri) { loadThumb(ctx, uri) }
              if (thumb != null) {
                Image(thumb.asImageBitmap(), contentDescription = null,
                  Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)),
                  contentScale = ContentScale.Crop)
              } else {
                Box(Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp))
                  .background(MaterialTheme.colorScheme.surfaceVariant))
              }
              Box(Modifier.align(Alignment.TopStart).padding(4.dp).size(22.dp)
                  .clip(CircleShape).background(SignalBlue),
                  contentAlignment = Alignment.Center) {
                Text("${index + 1}", color = Color.White, fontSize = 12.sp,
                  fontWeight = FontWeight.Bold)
              }
              Box(Modifier.align(Alignment.TopEnd).padding(2.dp).size(26.dp)
                  .clip(CircleShape).background(Color.Black.copy(alpha = 0.55f))
                  .clickable(enabled = !busy) { photoUris.removeAt(index) },
                  contentAlignment = Alignment.Center) {
                Text("✕", color = Color.White, fontSize = 13.sp)
              }
            }
          }
        }
      }
      Spacer(Modifier.height(12.dp))
    }
    OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 110.dp),
      placeholder = { Text(when (mode) {
        1 -> t("التعليق المصاحب للصور", "Photos caption")
        2 -> t("سؤال الاستطلاع", "Poll question")
        else -> t("اكتب الإعلان", "Write the announcement")
      }) },
      shape = RoundedCornerShape(16.dp))
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      listOf("B" to "BOLD", "I" to "ITALIC", "S" to "STRIKETHROUGH",
             "M" to "MONOSPACE", "▦" to "SPOILER").forEach { (label, style) ->
        OutlinedButton(onClick = { applyStyle(style) },
          contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)) {
          Text(label, fontWeight = if (style == "BOLD") FontWeight.Bold else FontWeight.Normal,
            fontStyle = if (style == "ITALIC") FontStyle.Italic else FontStyle.Normal,
            textDecoration = if (style == "STRIKETHROUGH") TextDecoration.LineThrough else null)
        }
      }
      TextButton(onClick = { ranges.clear() }) { Text(t("مسح التنسيق", "Clear")) }
    }
    if (text.text.isNotBlank()) {
      Text(preview, Modifier.padding(vertical = 6.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
    }
    if (mode == 2) {
      options.forEachIndexed { index, option ->
        Row(verticalAlignment = Alignment.CenterVertically) {
          OutlinedTextField(option, { options[index] = it },
            Modifier.weight(1f).padding(vertical = 4.dp),
            placeholder = { Text(t("اختيار ${index + 1}", "Option ${index + 1}")) },
            shape = RoundedCornerShape(16.dp), singleLine = true)
          if (options.size > 2) TextButton(onClick = { options.removeAt(index) }) {
            Text(t("حذف", "Remove"))
          }
        }
      }
      if (options.size < 10) TextButton(onClick = { options.add("") }) {
        Text(t("إضافة اختيار", "Add option"))
      }
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(t("اختيار أكثر من إجابة", "Allow multiple answers"), Modifier.weight(1f))
        Switch(checked = multiple, onCheckedChange = { multiple = it })
      }
    }
    Spacer(Modifier.height(10.dp))
    OutlinedTextField(buttonLabel, { buttonLabel = it }, Modifier.fillMaxWidth(),
      placeholder = { Text(t("نص الزر (اختياري)", "Button label (optional)")) },
      shape = RoundedCornerShape(16.dp), singleLine = true)
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(buttonAction, { buttonAction = it.trim() }, Modifier.fillMaxWidth(),
      placeholder = { Text(t("رابط الزر https:// أو cipher:// (اختياري)", "Button link https:// or cipher:// (optional)")) },
      shape = RoundedCornerShape(16.dp), singleLine = true,
      isError = !buttonValid,
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
    Spacer(Modifier.height(16.dp))
    Button(onClick = {
      val rangesJson = JSONArray()
      for ((start, length, style) in ranges) {
        if (start + length <= text.text.trim().length || start < text.text.length) {
          rangesJson.put(JSONObject().put("start", start).put("length", length).put("style", style))
        }
      }
      val poll = if (mode == 2) JSONObject()
        .put("options", JSONArray(options.map { it.trim() }.filter { it.isNotEmpty() }))
        .put("allow_multiple", multiple) else null
      val fingerprint = listOf(mode.toString(), audience, text.text.trim(),
        photoUris.joinToString(",") { it.toString() },
        poll?.toString().orEmpty(), buttonLabel.trim(), buttonAction.trim())
        .joinToString("|")
      if (fingerprint != sentFingerprint) {
        clientId = java.util.UUID.randomUUID().toString()
        sentFingerprint = fingerprint
      }
      onSend(AnnounceDraft(text.text.trim(), rangesJson,
        if (mode == 1) photoUris.toList() else emptyList(), poll,
        buttonLabel.trim(), buttonAction.trim(), clientId, audience))
    }, enabled = canSend,
      modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(26.dp)) {
      Text(t("نشر الإعلان", "Post announcement"), fontSize = 16.sp)
    }
  }
}


private fun betaStatusLabel(status: String): String = when (status) {
  "pending" -> t("في انتظار القرار", "Pending approval")
  "accepted" -> t("مشترك في Beta", "Beta member")
  "rejected" -> t("مرفوض", "Rejected")
  "removed" -> t("أُزيل من Beta", "Removed from beta")
  else -> status
}

private fun flagAudienceLabel(audience: String): String = when (audience) {
  "beta" -> t("أعضاء Beta فقط", "Beta members only")
  "stable" -> t("المستقر فقط", "Stable only")
  "all" -> t("كل المستخدمين", "Everyone")
  else -> t("معطّلة", "Off")
}

/** Beta requests (pending first) + feature-flag audiences, in the same
 *  original row style as Users/Packs. Decisions notify the user in the
 *  official chat (server-side). */
@Composable
private fun BetaScreen(requests: List<JSONObject>, flags: List<JSONObject>, busy: Boolean,
                       onOpenUser: (String) -> Unit,
                       onDecision: (String, String) -> Unit,
                       onFlagChange: (JSONObject, String, Int) -> Unit,
                       onFlagSchedule: (JSONObject, String, String?, Double?,
                         Int?, Int, Int?) -> Unit,
                       onFlagPause: (JSONObject, Boolean) -> Unit,
                       onCreateFlag: (String, String) -> Unit,
                       onDeleteFlag: (String) -> Unit) {
  var newKey by remember { mutableStateOf("") }
  var newTitle by remember { mutableStateOf("") }
  val keyValid = newKey.matches(Regex("^[a-z][a-z0-9_]{2,63}$"))
  LazyColumn(Modifier.fillMaxSize()) {
    item { SectionLabel(t("طلبات ومشتركي Beta", "Beta requests & members")) }
    if (requests.isEmpty()) item {
      Text(t("لا توجد طلبات Beta بعد. يطلب المستخدم من الإعدادات > تحديثات التطبيق.",
             "No beta requests yet. Users request from Settings > App updates."),
        Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    items(requests, key = { it.optString("user_id") }) { req ->
      val status = req.optString("status")
      Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth().clickable { onOpenUser(req.optString("user_id")) },
          verticalAlignment = Alignment.CenterVertically) {
          Avatar(req.optString("display_name"), req.optBoolean("is_official"))
          Spacer(Modifier.width(14.dp))
          Column(Modifier.weight(1f)) {
            Text(req.optString("display_name").ifBlank { "Cipher" }, fontSize = 17.sp)
            Text("@" + fullUsername(req) + " · " + betaStatusLabel(status) +
              req.optString("requested_at").take(10).takeIf { it.isNotBlank() }
                ?.let { " · $it" }.orEmpty(),
              color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
          }
          Icon(painterResource(R.drawable.ic_chevron), contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (status == "pending" || status == "accepted") {
          Spacer(Modifier.height(8.dp))
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (status == "pending") {
              Button(onClick = { onDecision(req.optString("user_id"), "accept") },
                enabled = !busy, modifier = Modifier.weight(1f).height(44.dp),
                shape = RoundedCornerShape(22.dp)) {
                Text(t("قبول", "Accept"))
              }
              OutlinedButton(onClick = { onDecision(req.optString("user_id"), "reject") },
                enabled = !busy, modifier = Modifier.weight(1f).height(44.dp),
                shape = RoundedCornerShape(22.dp)) {
                Text(t("رفض", "Reject"))
              }
            } else {
              OutlinedButton(onClick = { onDecision(req.optString("user_id"), "remove") },
                enabled = !busy, modifier = Modifier.weight(1f).height(44.dp),
                shape = RoundedCornerShape(22.dp)) {
                Text(t("إزالة من Beta", "Remove from beta"))
              }
            }
          }
        }
      }
      HorizontalDivider(Modifier.padding(start = 82.dp))
    }
    item {
      SectionLabel(t("الميزات التجريبية (Feature flags)", "Feature flags"))
      Text(t("اختر جمهور كل ميزة ونسبة الإطلاق داخله: هذه النسبة من الجمهور المختار نفسه (مثلًا Beta + 10% تعني 10% من أعضاء Beta)، وكل مستخدم ثابت في نسبته على جميع أجهزته، ورفع النسبة يضيف مستخدمين فقط ولا يزيل أحدًا. المفاتيح التي يستخدمها التطبيق في الكود فقط هي التي لها تأثير، ويصل التغيير إلى المستخدم عند فتح التطبيق.",
             "Pick each flag's audience and the rollout percent inside it: the percent is of that audience itself (e.g. Beta + 10% = 10% of beta members), each user stays in the same bucket on every device, and raising the percent only adds users. Only keys the app code actually checks have an effect, and changes reach users when they next open the app."),
        Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
    }
    if (flags.isEmpty()) item {
      Text(t("لا توجد ميزات تجريبية بعد", "No feature flags yet"),
        Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    items(flags, key = { it.optString("flag_key") }) { flag ->
      // Original row style (same as Users/Packs rows) + the announce
      // screen's FilterChips for audience + a Material slider for the
      // rollout percent. Slider edits are local until release, so
      // dragging never spams the server; chips save immediately with
      // the current percent, slider release saves with the current
      // audience.
      val audience = flag.optString("audience").ifBlank { "off" }
      val savedPercent = flag.optInt("rollout_percent", 100).coerceIn(0, 100)
      var percent by remember(flag.optString("flag_key"), savedPercent) {
        mutableStateOf(savedPercent.toFloat())
      }
      Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Column(Modifier.weight(1f)) {
            Text(flag.optString("title").ifBlank { flag.optString("flag_key") },
              fontSize = 17.sp)
            Text(flag.optString("flag_key") + " · " + flagAudienceLabel(audience) +
                " · " + percent.toInt() + "%",
              color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            jsonStringOrNull(flag, "description")?.let {
              Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 14.sp)
            }
          }
          TextButton(onClick = { onDeleteFlag(flag.optString("flag_key")) },
            enabled = !busy) {
            Text(t("حذف", "Delete"), color = MaterialTheme.colorScheme.error)
          }
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier.horizontalScroll(rememberScrollState())) {
          listOf("off" to t("معطّلة", "Off"), "beta" to "Beta",
            "stable" to t("المستقر", "Stable"),
            "all" to t("الكل", "Everyone")).forEach { (value, label) ->
            FilterChip(selected = audience == value,
              onClick = { if (value != audience) {
                onFlagChange(flag, value, percent.toInt()) } },
              enabled = !busy, label = { Text(label) })
          }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Text(t("نسبة الإطلاق", "Rollout"), fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
          Slider(value = percent,
            onValueChange = { percent = it },
            onValueChangeFinished = {
              val target = percent.toInt().coerceIn(0, 100)
              percent = target.toFloat()
              if (target != savedPercent) onFlagChange(flag, audience, target)
            },
            valueRange = 0f..100f, steps = 99, enabled = !busy,
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
          Text(percent.toInt().toString() + "%", fontSize = 14.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier.horizontalScroll(rememberScrollState())) {
          listOf(0, 1, 5, 10, 25, 50, 100).forEach { preset ->
            FilterChip(selected = percent.toInt() == preset,
              onClick = { percent = preset.toFloat()
                if (preset != savedPercent) {
                  onFlagChange(flag, audience, preset) } },
              enabled = !busy, label = { Text("$preset%") })
          }
        }
        FlagScheduleSection(flag, busy, onFlagSchedule, onFlagPause)
      }
      HorizontalDivider(Modifier.padding(start = 20.dp))
    }
    item {
      Spacer(Modifier.height(12.dp))
      OutlinedTextField(newKey, { newKey = it.lowercase().filter { c -> c.isLetterOrDigit() || c == '_' }.take(64) },
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), singleLine = true,
        label = { Text(t("مفتاح الميزة (مثال: new_stories)", "Flag key (e.g. new_stories)")) },
        isError = newKey.isNotEmpty() && !keyValid, shape = RoundedCornerShape(16.dp))
      OutlinedTextField(newTitle, { newTitle = it.take(120) },
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), singleLine = true,
        label = { Text(t("اسم الميزة", "Flag title")) }, shape = RoundedCornerShape(16.dp))
      Spacer(Modifier.height(8.dp))
      Button(onClick = { onCreateFlag(newKey, newTitle.trim()); newKey = ""; newTitle = "" },
        enabled = !busy && keyValid && newTitle.isNotBlank(),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(50.dp),
        shape = RoundedCornerShape(25.dp)) {
        Text(t("إنشاء ميزة لأعضاء Beta", "Create flag for beta members"))
      }
      Spacer(Modifier.height(28.dp))
    }
  }
}


/** Parse a PostgREST timestamptz ("2026-12-20T09:00:00+00:00" or Z). */
private fun parseFlagInstant(value: String?): Long? {
  if (value.isNullOrBlank()) return null
  return runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
    ?: runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }
      .getOrNull()
}

/** Scheduled gradual rollout controls for one flag, in the same
 *  original row/chip/field style as the rest of Cipher Admin. The
 *  server computes eligibility from the start date; this only edits
 *  the schedule. Base percent is the slider above: before the start
 *  date the base applies, then each whole day adds percent/day or
 *  users/day up to the cap. Pause freezes the clock server-side. */
@Composable
private fun FlagScheduleSection(
  flag: JSONObject, busy: Boolean,
  onFlagSchedule: (JSONObject, String, String?, Double?, Int?, Int, Int?) -> Unit,
  onFlagPause: (JSONObject, Boolean) -> Unit
) {
  val ctx = LocalContext.current
  val savedMode = flag.optString("rollout_mode").ifBlank { "manual" }
  val savedStart = parseFlagInstant(jsonStringOrNull(flag, "rollout_start_at"))
  val paused = flag.optBoolean("rollout_paused")
  var expanded by remember(flag.optString("flag_key")) {
    mutableStateOf(savedMode != "manual")
  }
  var mode by remember(flag.optString("flag_key"), savedMode) {
    mutableStateOf(savedMode)
  }
  var startMillis by remember(flag.optString("flag_key"), savedStart) {
    mutableStateOf(savedStart ?: System.currentTimeMillis())
  }
  var perDay by remember(flag.optString("flag_key"), savedMode) {
    mutableStateOf(when (savedMode) {
      "percent_per_day" -> flag.optDouble("rollout_percent_per_day", 10.0)
        .let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() }
      "users_per_day" -> flag.optInt("rollout_users_per_day", 50).toString()
      else -> "10"
    })
  }
  var capPercent by remember(flag.optString("flag_key")) {
    mutableStateOf(flag.optInt("rollout_cap_percent", 100).toString())
  }
  var capUsers by remember(flag.optString("flag_key")) {
    mutableStateOf(if (flag.has("rollout_cap_users") &&
        !flag.isNull("rollout_cap_users"))
      flag.optInt("rollout_cap_users").toString() else "")
  }
  val dateLabel = remember(startMillis) {
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
      .format(java.util.Date(startMillis))
  }
  val perDayValue = perDay.toDoubleOrNull()
  val capPercentValue = capPercent.toIntOrNull()
  val capUsersValue = capUsers.toIntOrNull()
  val scheduleValid = mode == "manual" || (
    perDayValue != null && perDayValue > 0 &&
      (mode != "percent_per_day" || perDayValue <= 100) &&
      (mode != "users_per_day" ||
        (perDayValue % 1.0 == 0.0 && perDayValue <= 1000000)) &&
      capPercentValue != null && capPercentValue in 0..100 &&
      (capUsers.isBlank() || (capUsersValue != null && capUsersValue >= 1)))

  Spacer(Modifier.height(4.dp))
  Row(Modifier.fillMaxWidth().clickable { expanded = !expanded },
    verticalAlignment = Alignment.CenterVertically) {
    Text(t("إطلاق تدريجي مجدول", "Scheduled gradual rollout"),
      fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
      modifier = Modifier.weight(1f))
    Text(when {
        savedMode == "manual" -> t("يدوي", "Manual")
        paused -> t("متوقف مؤقتاً", "Paused")
        else -> t("قيد التشغيل", "Running")
      }, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
    Icon(painterResource(R.drawable.ic_chevron), contentDescription = null,
      tint = MaterialTheme.colorScheme.onSurfaceVariant)
  }
  if (savedMode != "manual") {
    val effective = flag.optDouble("effective_percent", 0.0)
    val target = if (flag.has("target_users") && !flag.isNull("target_users"))
      flag.optLong("target_users") else null
    Text(t("الآن: ", "Now: ") +
        (if (effective % 1.0 == 0.0) effective.toInt().toString()
         else effective.toString()) + "%" +
        (target?.let { " · " + it + t(" مستخدم", " users") } ?: "") +
        " · " + flag.optLong("audience_size") + t(" في الجمهور", " in audience") +
        " · " + flag.optLong("rollout_days_elapsed") + t(" يوم", " days"),
      color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
  }
  if (!expanded) return
  Spacer(Modifier.height(6.dp))
  Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
    modifier = Modifier.horizontalScroll(rememberScrollState())) {
    listOf("manual" to t("يدوي", "Manual"),
      "percent_per_day" to t("٪ كل يوم", "% per day"),
      "users_per_day" to t("مستخدمون كل يوم", "Users per day")
    ).forEach { (value, label) ->
      FilterChip(selected = mode == value, onClick = { mode = value },
        enabled = !busy, label = { Text(label) })
    }
  }
  if (mode != "manual") {
    Text(t("نسبة الأساس هي شريط التمرير أعلاه، وتُطبّق قبل تاريخ البدء. كل يوم كامل بعد البدء يضيف هذه القيمة حتى الحد الأقصى.",
           "The base percent is the slider above and applies before the start date. Each whole day after the start adds this amount, up to the cap."),
      color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp,
      modifier = Modifier.padding(vertical = 4.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically) {
      OutlinedButton(onClick = {
        val cal = Calendar.getInstance().apply { timeInMillis = startMillis }
        DatePickerDialog(ctx, { _, year, month, day ->
          val next = Calendar.getInstance().apply {
            timeInMillis = startMillis
            set(Calendar.YEAR, year); set(Calendar.MONTH, month)
            set(Calendar.DAY_OF_MONTH, day)
          }
          startMillis = next.timeInMillis
          TimePickerDialog(ctx, { _, hour, minute ->
            val timed = Calendar.getInstance().apply {
              timeInMillis = startMillis
              set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute)
              set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }
            startMillis = timed.timeInMillis
          }, next.get(Calendar.HOUR_OF_DAY), next.get(Calendar.MINUTE),
            android.text.format.DateFormat.is24HourFormat(ctx)).show()
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH),
          cal.get(Calendar.DAY_OF_MONTH)).show()
      }, enabled = !busy) {
        Text(t("تاريخ البدء: ", "Start: ") + dateLabel)
      }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      OutlinedTextField(perDay,
        { perDay = it.filter { c -> c.isDigit() || c == '.' }.take(9) },
        Modifier.weight(1f).padding(vertical = 6.dp), singleLine = true,
        label = { Text(if (mode == "percent_per_day")
          t("٪ كل يوم", "% per day") else t("مستخدمون كل يوم", "Users per day")) },
        isError = perDay.isNotEmpty() && !scheduleValid,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        shape = RoundedCornerShape(16.dp))
      OutlinedTextField(capPercent,
        { capPercent = it.filter { c -> c.isDigit() }.take(3) },
        Modifier.weight(1f).padding(vertical = 6.dp), singleLine = true,
        label = { Text(t("حد أقصى ٪", "Cap %")) },
        isError = capPercent.isNotEmpty() &&
          (capPercentValue == null || capPercentValue !in 0..100),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        shape = RoundedCornerShape(16.dp))
      OutlinedTextField(capUsers,
        { capUsers = it.filter { c -> c.isDigit() }.take(9) },
        Modifier.weight(1f).padding(vertical = 6.dp), singleLine = true,
        label = { Text(t("حد المستخدمين (اختياري)", "Cap users (optional)")) },
        isError = capUsers.isNotEmpty() &&
          (capUsersValue == null || capUsersValue < 1),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        shape = RoundedCornerShape(16.dp))
    }
  }
  Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Button(onClick = {
      if (mode == "manual") {
        onFlagSchedule(flag, "manual", null, null, null, 100, null)
      } else {
        onFlagSchedule(flag, mode,
          Instant.ofEpochMilli(startMillis).toString(),
          if (mode == "percent_per_day") perDayValue else null,
          if (mode == "users_per_day") perDayValue?.toInt() else null,
          capPercentValue ?: 100,
          if (capUsers.isBlank()) null else capUsersValue)
      }
    }, enabled = !busy && scheduleValid,
      modifier = Modifier.weight(1f).height(46.dp),
      shape = RoundedCornerShape(23.dp)) {
      Text(if (mode == "manual")
        t("إلغاء الجدول (تثبيت النسبة الحالية)", "Clear schedule (keep current %)")
      else t("حفظ الجدول", "Save schedule"))
    }
    if (savedMode != "manual") {
      OutlinedButton(onClick = { onFlagPause(flag, !paused) },
        enabled = !busy, modifier = Modifier.height(46.dp),
        shape = RoundedCornerShape(23.dp)) {
        Text(if (paused) t("استئناف", "Resume") else t("إيقاف مؤقت", "Pause"))
      }
    }
  }
}

// ---- Channels moderation (Beta-only feature; admin RPCs require
// is_cipher_admin, not beta acceptance, and grant no main-app access) ----
@Composable
private fun ChannelsScreen(
  api: Api,
  channels: List<JSONObject>,
  reports: List<JSONObject>,
  busy: Boolean,
  onModerate: (String, String) -> Unit,
  onRemovePost: (String) -> Unit,
  onResolveReport: (String, String) -> Unit,
  onRemoveQuestionResponse: (String) -> Unit,
  onNotice: (String) -> Unit
) {
  val scope = rememberCoroutineScope()
  var query by remember { mutableStateOf("") }
  var openChannel by remember { mutableStateOf<JSONObject?>(null) }
  var posts by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
  var openResponsesPost by remember { mutableStateOf<String?>(null) }
  var questionResponses by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
  val filtered = channels.filter {
    query.isBlank() || it.optString("name").contains(query, true) ||
      it.optString("handle").contains(query, true) ||
      it.optString("owner_name").contains(query, true)
  }
  LazyColumn(Modifier.fillMaxSize()) {
    item {
      SearchField(query, t("ابحث عن قناة أو مالك", "Search channel or owner")) { query = it }
      SectionLabel(t("بلاغات القنوات", "Channel reports") + " (${reports.size})")
      if (reports.isEmpty()) {
        Text(t("لا توجد بلاغات مفتوحة", "No open reports"),
          Modifier.padding(horizontal = 20.dp),
          color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
    items(reports) { report ->
      Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
        Text("@" + report.optString("channel_handle") + " · " +
          report.optString("channel_name"), fontSize = 17.sp,
          fontWeight = FontWeight.SemiBold)
        Text(report.optString("reason"),
          color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        report.optString("post_body").ifBlank { null }?.let {
          Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        }
        Row {
          val postId = report.optString("post_id")
          if (postId.isNotBlank() && report.optString("post_status") == "active") {
            TextButton(onClick = { onRemovePost(postId) }, enabled = !busy) {
              Text(t("حذف المنشور", "Remove post"), color = MaterialTheme.colorScheme.error)
            }
          }
          TextButton(onClick = { onResolveReport(report.optString("id"), "resolved") },
            enabled = !busy) { Text(t("تم الحل", "Resolved")) }
          TextButton(onClick = { onResolveReport(report.optString("id"), "dismissed") },
            enabled = !busy) { Text(t("تجاهل", "Dismiss")) }
        }
      }
      HorizontalDivider(Modifier.padding(start = 20.dp))
    }
    item { SectionLabel(t("القنوات", "Channels") + " (${filtered.size})") }
    items(filtered) { channel ->
      Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Avatar(channel.optString("name"), false)
          Spacer(Modifier.width(14.dp))
          Column(Modifier.weight(1f)) {
            Text(channel.optString("name"), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text("@" + channel.optString("handle") + " · " +
              channel.optString("owner_name").ifBlank {
                t("مستخدم Cipher", "Cipher user")
              } + " · " +
              channel.optLong("follower_count") + " " + t("متابع", "followers") +
              " · " + channel.optLong("post_count") + " " + t("منشور", "posts") +
              " · " + channel.optLong("admin_count", 1) + " " + t("مشرف", "admins") +
              if (channel.optLong("open_reports") > 0)
                " · " + channel.optLong("open_reports") + " " + t("بلاغ", "reports") else "",
              color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            Text(when (channel.optString("status")) {
              "suspended" -> t("موقوفة", "Suspended")
              "removed" -> t("محذوفة", "Removed")
              else -> t("نشطة", "Active")
            }, color = if (channel.optString("status") == "active")
              MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
              fontSize = 14.sp)
          }
        }
        Row {
          TextButton(onClick = {
            openChannel = channel
            scope.launch {
              posts = withContext(Dispatchers.IO) {
                runCatching {
                  api.channelPosts(channel.optString("id")).objects()
                }.getOrDefault(emptyList())
              }
            }
          }, enabled = !busy) { Text(t("المنشورات", "Posts")) }
          when (channel.optString("status")) {
            "active" -> {
              TextButton(onClick = { onModerate(channel.optString("id"), "suspend") },
                enabled = !busy) {
                Text(t("إيقاف", "Suspend"), color = MaterialTheme.colorScheme.error)
              }
              TextButton(onClick = { onModerate(channel.optString("id"), "remove") },
                enabled = !busy) {
                Text(t("حذف القناة", "Remove channel"), color = MaterialTheme.colorScheme.error)
              }
            }
            "suspended" -> {
              TextButton(onClick = { onModerate(channel.optString("id"), "unsuspend") },
                enabled = !busy) { Text(t("رفع الإيقاف", "Unsuspend")) }
              TextButton(onClick = { onModerate(channel.optString("id"), "remove") },
                enabled = !busy) {
                Text(t("حذف القناة", "Remove channel"), color = MaterialTheme.colorScheme.error)
              }
            }
          }
        }
        if (openChannel?.optString("id") == channel.optString("id")) {
          posts.forEach { post ->
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, top = 6.dp),
              verticalAlignment = Alignment.CenterVertically) {
              Column(Modifier.weight(1f)) {
                Text(post.optString("body").ifBlank { post.optString("kind") },
                  fontSize = 15.sp)
                Text(post.optString("kind") + " · " + post.optLong("view_count") +
                  " " + t("مشاهدة", "views") + " · " + post.optString("status") +
                  if (post.optString("kind") == "question")
                    " · " + post.optLong("response_count") + " " +
                      t("رد", "responses") else "",
                  color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                if (post.optString("kind") == "question") {
                  TextButton(onClick = {
                    openResponsesPost = post.optString("id")
                    scope.launch {
                      questionResponses = withContext(Dispatchers.IO) {
                        runCatching {
                          api.channelQuestionResponses(post.optString("id")).objects()
                        }.getOrDefault(emptyList())
                      }
                    }
                  }, enabled = !busy) {
                    Text(t("ردود السؤال", "Question responses"))
                  }
                  if (openResponsesPost == post.optString("id")) {
                    questionResponses.forEach { response ->
                      Row(Modifier.fillMaxWidth().padding(start = 12.dp, top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                          // Display name only (server-masked).
                          Text(response.optString("display_name")
                            .ifBlank { t("مستخدم Cipher", "Cipher user") },
                            fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                          Text(response.optString("body"), fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (response.optString("status") == "active") {
                          TextButton(onClick = {
                            onRemoveQuestionResponse(response.optString("id"))
                            questionResponses = questionResponses.filter {
                              it.optString("id") != response.optString("id")
                            }
                          }, enabled = !busy) {
                            Text(t("حذف الرد", "Remove"),
                              color = MaterialTheme.colorScheme.error)
                          }
                        }
                      }
                    }
                    if (questionResponses.isEmpty()) {
                      Text(t("لا توجد ردود", "No responses"),
                        Modifier.padding(start = 12.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp)
                    }
                  }
                }
              }
              if (post.optString("status") == "active") {
                TextButton(onClick = { onRemovePost(post.optString("id")) },
                  enabled = !busy) {
                  Text(t("حذف", "Remove"), color = MaterialTheme.colorScheme.error)
                }
              }
            }
          }
          if (posts.isEmpty()) {
            Text(t("لا توجد منشورات", "No posts"),
              Modifier.padding(start = 12.dp, top = 6.dp),
              color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
        }
      }
      HorizontalDivider(Modifier.padding(start = 20.dp))
    }
    item { Spacer(Modifier.height(28.dp)) }
  }
}
