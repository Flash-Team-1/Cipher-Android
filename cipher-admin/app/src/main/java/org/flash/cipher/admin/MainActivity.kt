package org.flash.cipher.admin

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

private val SignalBlue = Color(0xFF2C58C3)
private val SignalBlueDark = Color(0xFFB6C5FA)

private fun ar(): Boolean = Locale.getDefault().language == "ar"
private fun t(arText: String, enText: String): String = if (ar()) arText else enText

class Api(private val ctx: Context) {
  var accessToken: String? = null
  var userId: String? = null
  private var expiresAtMillis: Long = 0L
  private val refreshLock = Any()
  private val prefs get() = ctx.getSharedPreferences("cipher_admin", Context.MODE_PRIVATE)

  private class AuthExpiredException(message: String) : IllegalStateException(message)

  private fun sessionExpiredMessage(): String =
    t("انتهت الجلسة، سجّل دخولك تاني", "Your session expired. Please sign in again.")

  private fun refreshSessionLocked(): Boolean {
    val refresh = prefs.getString("refresh", null)?.ifBlank { null } ?: return false
    return runCatching {
      applySession(JSONObject(callOnce("POST", "/auth/v1/token?grant_type=refresh_token",
        JSONObject().put("refresh_token", refresh).toString(), auth = false)))
      true
    }.getOrDefault(false)
  }

  private fun refreshSession(): Boolean = synchronized(refreshLock) { refreshSessionLocked() }

  private fun ensureFreshSession() {
    if (accessToken != null && expiresAtMillis > 0 &&
        System.currentTimeMillis() >= expiresAtMillis - 60_000L) {
      if (!refreshSession()) {
        accessToken = null; userId = null; expiresAtMillis = 0L
        prefs.edit().clear().apply()
        throw IllegalStateException(sessionExpiredMessage())
      }
    }
  }

  private fun call(method: String, path: String, body: String?, auth: Boolean = true): String {
    if (auth) ensureFreshSession()
    return try {
      callOnce(method, path, body, auth)
    } catch (e: AuthExpiredException) {
      if (!auth || !refreshSession()) {
        accessToken = null; userId = null; expiresAtMillis = 0L
        prefs.edit().clear().apply()
        throw IllegalStateException(sessionExpiredMessage())
      }
      // A 401/JWT-expired response means the original request was rejected
      // before it ran, so retrying it once cannot duplicate announcements.
      try {
        callOnce(method, path, body, auth)
      } catch (e2: AuthExpiredException) {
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
      if (auth && (code == 401 || msg.contains("JWT expired", ignoreCase = true) ||
          msg.contains("token is expired", ignoreCase = true))) {
        throw AuthExpiredException(msg)
      }
      throw IllegalStateException(msg)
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
    if (rotated.isNotBlank()) prefs.edit().putString("refresh", rotated).apply()
  }

  fun login(email: String, password: String) {
    val body = JSONObject().put("email", email.trim()).put("password", password).toString()
    applySession(JSONObject(call("POST", "/auth/v1/token?grant_type=password", body, auth = false)))
  }

  fun restore(): Boolean = refreshSession()

  fun signOut() {
    runCatching { callOnce("POST", "/auth/v1/logout", "{}") }
    accessToken = null; userId = null; expiresAtMillis = 0L
    prefs.edit().clear().apply()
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

  /** Sticker/cover image from the private cipher-stickers bucket. */
  fun downloadStickerImage(path: String): Bitmap? {
    ensureFreshSession()
    return try {
      downloadStickerImageOnce(path)
    } catch (e: AuthExpiredException) {
      if (!refreshSession()) throw IllegalStateException(sessionExpiredMessage())
      downloadStickerImageOnce(path)
    }
  }

  private fun downloadStickerImageOnce(path: String): Bitmap? {
    val safe = path.split("/").joinToString("/") {
      java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
    val conn = URL(BuildConfig.SUPABASE_URL + "/storage/v1/object/cipher-stickers/$safe")
      .openConnection() as HttpURLConnection
    conn.requestMethod = "GET"
    conn.setRequestProperty("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY)
    if (accessToken != null) conn.setRequestProperty("Authorization", "Bearer $accessToken")
    conn.connectTimeout = 20000; conn.readTimeout = 30000
    val code = conn.responseCode
    if (code == 401) throw AuthExpiredException("JWT expired")
    if (code !in 200..299) return null
    val bytes = conn.inputStream.use { it.readBytes() }
    if (bytes.isEmpty()) return null
    // Animated WebP decodes to its first frame, which is fine for preview.
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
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
  fun upsertFeatureFlag(key: String, title: String, audience: String) =
    rpc("cipher_admin_upsert_feature_flag", JSONObject().put("p_flag_key", key)
      .put("p_title", title).put("p_description", JSONObject.NULL)
      .put("p_audience", audience))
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
    return try {
      uploadAnnouncementPhotoOnce(uri, clientId, index)
    } catch (e: AuthExpiredException) {
      if (!refreshSession()) {
        accessToken = null; userId = null; expiresAtMillis = 0L
        prefs.edit().clear().apply()
        throw IllegalStateException(sessionExpiredMessage())
      }
      try { uploadAnnouncementPhotoOnce(uri, clientId, index) }
      catch (e2: AuthExpiredException) { throw IllegalStateException(sessionExpiredMessage()) }
    }
  }

  private fun uploadAnnouncementPhotoOnce(uri: Uri, clientId: String, index: Int): JSONObject {
    val resolver = ctx.contentResolver
    val mime = resolver.getType(uri) ?: "image/jpeg"
    require(mime in listOf("image/jpeg", "image/png", "image/webp", "image/gif")) { "الصورة لازم JPEG أو PNG أو WebP أو GIF" }
    val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
      ?: throw IllegalStateException("مش قادر أقرأ الصورة")
    require(bytes.isNotEmpty() && bytes.size <= 15 * 1024 * 1024) { "الصورة أكبر من 15 ميجا" }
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
      if (code == 401 || msg.contains("JWT expired", ignoreCase = true)) {
        throw AuthExpiredException(msg)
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

private enum class Screen { Loading, Login, Home, Users, UserDetail, Groups, GroupDetail, Reports, ReportDetail, StickerReports, Packs, PackDetail, Announce, Beta, Channels }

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

  fun fail(e: Throwable) { error = e.message ?: t("حصل خطأ", "Something went wrong") }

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
      error = t("الحساب ده مش مصرح له بدخول Cipher Admin. التوثيق الرسمي المكتوب لوحده مش صلاحية إدارة؛ فعّل Admin access من حساب cipher.81",
        "This account is not authorized for Cipher Admin. The official label alone is not admin access; turn on Admin access from cipher.81")
      screen = Screen.Login
      return false
    }
    me = profile
    loadAll()
    screen = Screen.Home
    return true
  }

  LaunchedEffect(Unit) {
    runCatching {
      val restored = withContext(Dispatchers.IO) { api.restore() }
      if (restored) enterAdmin() else screen = Screen.Login
    }.onFailure { screen = Screen.Login }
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
    Screen.Users -> t("المستخدمين", "Users")
    Screen.UserDetail -> selectedUser?.optString("display_name")?.ifBlank { "Cipher" } ?: "Cipher"
    Screen.Groups -> t("الجروبات", "Groups")
    Screen.GroupDetail -> selectedGroup?.optString("title")?.ifBlank { "Cipher" } ?: "Cipher"
    Screen.Reports -> t("البلاغات", "Reports")
    Screen.ReportDetail -> t("بلاغ", "Report")
    Screen.StickerReports -> t("بلاغات الملصقات", "Sticker reports")
    Screen.Packs -> t("حزم الملصقات", "Sticker packs")
    Screen.PackDetail -> selectedPack?.optString("title")?.ifBlank { "Cipher" } ?: t("حزمة ملصقات", "Sticker pack")
    Screen.Announce -> t("إعلان", "Announcement")
    Screen.Beta -> t("برنامج Beta", "Beta program")
    Screen.Channels -> t("القنوات", "Channels")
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
            if (screen == Screen.Home) IconButton(onClick = { act { loadAll(); notice = t("اتحدثت البيانات", "Refreshed") } }) {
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
        Screen.Login -> LoginScreen(busy, error) { email, password ->
          act {
            withContext(Dispatchers.IO) { api.login(email, password) }
            enterAdmin()
          }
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
            onBetaDecision = { decision -> act { withContext(Dispatchers.IO) { api.decideBeta(user.optString("user_id"), decision) }; selectedUser = loadAll().firstOrNull { it.optString("user_id") == user.optString("user_id") }; notice = t("اتحدثت حالة Beta واتبلغ المستخدم في الشات الرسمي", "Beta status updated; the user was notified in the official chat") } },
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
              notice = if (minutes == null) t("اترفع تبنيد الجروب", "Group ban lifted")
                       else t("الجروب اتبنّد مؤقتًا", "Group suspended")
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
              notice = t("الحساب اتحظر", "Account banned") } },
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
            notice = t("الإعلان اتبعت لـ $count محادثة", "Announcement sent to $count chats")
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
            notice = t("اتحدثت حالة Beta واتبلغ المستخدم في الشات الرسمي",
              "Beta status updated; the user was notified in the official chat")
          } },
          onFlagAudience = { flag, audience -> act {
            withContext(Dispatchers.IO) {
              api.upsertFeatureFlag(flag.optString("flag_key"),
                flag.optString("title"), audience)
            }
            loadAll()
          } },
          onCreateFlag = { key, title -> act {
            withContext(Dispatchers.IO) { api.upsertFeatureFlag(key, title, "beta") }
            loadAll()
            notice = t("اتعملت الميزة التجريبية لأعضاء Beta بس، غيّر الجمهور من القائمة",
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
            notice = t("اتحدثت حالة القناة", "Channel status updated")
          } },
          onRemovePost = { postId -> act {
            withContext(Dispatchers.IO) { api.removeChannelPost(postId) }
            loadAll()
            notice = t("اتحذف المنشور", "Post removed")
          } },
          onResolveReport = { reportId, status -> act {
            withContext(Dispatchers.IO) { api.resolveChannelReport(reportId, status) }
            loadAll()
          } },
          onRemoveQuestionResponse = { responseId -> act {
            withContext(Dispatchers.IO) {
              api.removeChannelQuestionResponse(responseId)
            }
            notice = t("اتحذف الرد", "Response removed")
          } },
          onNotice = { notice = it })
      }
      if (busy && screen != Screen.Login) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
    }
  }

  error?.takeIf { screen != Screen.Login }?.let { msg ->
    AlertDialog(onDismissRequest = { error = null }, confirmButton = {
      TextButton(onClick = { error = null }) { Text(t("تمام", "OK")) }
    }, title = { Text("Cipher Admin") }, text = { Text(msg) })
  }
  notice?.let { msg ->
    AlertDialog(onDismissRequest = { notice = null }, confirmButton = {
      TextButton(onClick = { notice = null }) { Text(t("تمام", "OK")) }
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
private fun LoginScreen(busy: Boolean, error: String?, onLogin: (String, String) -> Unit) {
  var email by remember { mutableStateOf("") }
  var password by remember { mutableStateOf("") }
  Column(
    Modifier.fillMaxSize().padding(horizontal = 28.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center
  ) {
    CipherLogo(84)
    Spacer(Modifier.height(20.dp))
    Text("Cipher Admin", fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(8.dp))
    Text(t("سجل دخول بحساب مصرح له بالإدارة", "Sign in with an authorized admin account"),
      color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(32.dp))
    OutlinedTextField(email, { email = it }, Modifier.fillMaxWidth(), singleLine = true,
      label = { Text(t("البريد الإلكتروني", "Email")) },
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
      shape = RoundedCornerShape(12.dp))
    Spacer(Modifier.height(14.dp))
    OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), singleLine = true,
      label = { Text(t("كلمة السر", "Password")) },
      visualTransformation = PasswordVisualTransformation(),
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
      shape = RoundedCornerShape(12.dp))
    error?.let {
      Spacer(Modifier.height(14.dp))
      Text(it, color = MaterialTheme.colorScheme.error)
    }
    Spacer(Modifier.height(24.dp))
    Button(onClick = { onLogin(email, password) }, enabled = !busy && email.isNotBlank() && password.isNotEmpty(),
      modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(26.dp)) {
      if (busy) CircularProgressIndicator(Modifier.size(22.dp), color = MaterialTheme.colorScheme.onPrimary)
      else Text(t("تسجيل الدخول", "Sign in"), fontSize = 16.sp)
    }
    Spacer(Modifier.height(28.dp))
    Text("Copyright © Flash Team", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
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
      SettingsRow(R.drawable.ic_person, t("المستخدمين", "Users"),
        t("التوثيق والحظر والتواصل", "Verification, bans and contact"),
        trailing = userCount.toString()) { onOpen(Screen.Users) }
      SettingsRow(R.drawable.ic_chat, t("الجروبات", "Groups"),
        t("تبنيد الجروب مؤقتًا بمدة", "Temporarily suspend a group"),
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
        t("يتبعت في الشات الرسمي", "Sent in the official chat")) { onOpen(Screen.Announce) }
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
              if (user.optBoolean("can_contact_official")) append(" · ").append(t("يقدر يتواصل", "Can contact"))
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
        Text(t("مفيش مستخدمين", "No users"), Modifier.padding(24.dp),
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
    item { SearchField(query, t("ابحث باسم الجروب أو صاحبه", "Search by group or owner")) { query = it } }
    if (filtered.isEmpty()) {
      item {
        Text(t("مفيش جروبات مطابقة", "No matching groups"),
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
          Text(group.optString("title").ifBlank { t("جروب بدون اسم", "Untitled group") },
            fontSize = 17.sp, fontWeight = FontWeight.Medium)
          Text(
            t("${group.optLong("member_count")} عضو", "${group.optLong("member_count")} members") +
              (group.optString("owner_username").takeIf { it.isNotBlank() }
                ?.let { " · @" + it } ?: ""),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
          if (suspended) {
            Text(
              if (group.optBoolean("suspended_permanent"))
                t("متبنّد دائمًا لحد ما يترفع يدويًا", "Suspended until manually lifted")
              else
                t("متبنّد لحد ${groupSuspendedUntil(group).replace('T', ' ').take(16)}",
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
    10 to t("10 دقايق", "10 minutes"),
    30 to t("30 دقيقة", "30 minutes"),
    60 to t("ساعة", "1 hour"),
    360 to t("6 ساعات", "6 hours"),
    720 to t("12 ساعة", "12 hours"),
    1440 to t("يوم", "1 day"),
    4320 to t("3 أيام", "3 days"),
    10080 to t("7 أيام", "7 days"),
    43200 to t("30 يوم", "30 days"),
    -1 to t("دائم لحد ما يترفع يدويًا", "Permanent until manually lifted")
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
          Text(group.optString("title").ifBlank { t("جروب بدون اسم", "Untitled group") },
            fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
          Text(t("${group.optLong("member_count")} عضو", "${group.optLong("member_count")} members") +
              (group.optString("owner_username").takeIf { it.isNotBlank() }
                ?.let { " · @" + it } ?: ""),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
      }
      HorizontalDivider()
      SectionLabel(t("تبنيد الجروب", "Group suspension"))
      if (suspended) {
        SettingsRow(R.drawable.ic_block, t("الجروب متبنّد حاليًا", "Group is suspended"),
          if (group.optBoolean("suspended_permanent"))
            t("دائم لحد ما ترفعه يدويًا — محدش يقدر يكتب",
              "Permanent until you lift it — nobody can write")
          else
            t("لحد ${groupSuspendedUntil(group).replace('T', ' ').take(16)} — محدش يقدر يكتب",
              "Until ${groupSuspendedUntil(group).replace('T', ' ').take(16)} — nobody can write"))
      } else {
        SettingsRow(R.drawable.ic_chat, t("الجروب شغال", "Group is active"),
          t("الأعضاء يقدروا يكتبوا عادي", "Members can write normally"))
      }
      SettingsRow(R.drawable.ic_flag, t("مدة التبنيد", "Suspension duration"),
        if (customMinutes != null) t("$customHours ساعة (مخصصة)", "$customHours hours (custom)")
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
        Text(if (suspended) t("مدّد التبنيد", "Extend suspension")
             else t("بنّد الجروب مؤقتًا", "Suspend group"))
      }
      if (suspended) {
        Spacer(Modifier.height(10.dp))
        OutlinedButton(onClick = { onSuspend(null, "") }, enabled = !busy,
          modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(52.dp),
          shape = RoundedCornerShape(26.dp)) {
          Text(t("ارفع التبنيد دلوقتي", "Lift suspension now"))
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
                             onBetaDecision: (String) -> Unit = {}) {
  var badgeDays by remember { mutableStateOf<Int?>(null) }
  val badgeDaysLabel = when (badgeDays) {
    30 -> t("30 يوم", "30 days"); 90 -> t("90 يوم", "90 days")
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
        t("توثيق بالعلامة الزرقا", "Blue-badge verification") +
          user.optString("verified_expires_at").takeIf { it.isNotBlank() && it != "null" }
            ?.let { " · " + t("ينتهي ", "expires ") + it.take(10) }.orEmpty(),
        user.optBoolean("is_verified"), enabled = !busy && (!isSelf || canSelfGrant),
        onChange = { v -> onVerified(v, badgeDays) })
      SwitchRow(R.drawable.ic_verified, t("حساب رسمي", "Official account"),
        t("دي المحادثة الرسمية والوحيدة من Cipher", "This is the official and only chat from Cipher"),
        user.optBoolean("is_official_label"), enabled = !busy && (!isSelf || canSelfGrant), onChange = onOfficialLabel)
      if (user.optBoolean("is_official_label")) {
        HorizontalDivider(Modifier.padding(start = 64.dp))
        SettingsRow(R.drawable.ic_verified,
          t("دي المحادثة الرسمية والوحيدة من Cipher", "This is the official and only chat from Cipher"))
      }
      SwitchRow(R.drawable.ic_verified, "Admin access",
        t("يقدر يدخل Cipher Admin ويدير. منفصلة عن التوثيق الرسمي، ومالك الحساب الرسمي بس يقدر يغيّرها",
          "Can sign in to Cipher Admin. Separate from the official label; only the official account owner can change it"),
        user.optBoolean("is_admin"),
        enabled = !busy && !isSelf && canManageAdmin && !user.optBoolean("is_official"),
        onChange = onAdmin)
      SwitchRow(R.drawable.ic_chat, t("يقدر يتواصل مع Cipher", "Can contact Cipher"),
        t("يسمح له يبعت في الشات الرسمي", "Allow sending in the official chat"),
        user.optBoolean("can_contact_official"), enabled = !busy && !isSelf, onChange = onCanContact)
      SwitchRow(R.drawable.ic_chat, t("نسخ احتياطي مدفوع", "Paid backup"),
        t("منح من الأدمن: نص وكل الميديا لحد 100GB. من غير منح الخطة مجانية (ميديا 45 يوم)",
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
          t("شارة داعم أصلية تظهر في البروفايل والشات، يقدر يملك أكتر من واحدة ويختار المميزة. منفصلة عن التوثيق والرسمي والأدمن",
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
          "rejected" -> t("طلب Beta اترفض قبل كده", "Beta request was rejected before")
          "removed" -> t("اتشال من Beta قبل كده", "Was removed from beta before")
          else -> t("مش مشترك في Beta", "Not in beta")
        }
        SettingsRow(R.drawable.ic_verified, t("برنامج Beta", "Beta program"), betaLabel)
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
          horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          if (betaStatus != "accepted") {
            Button(onClick = { onBetaDecision("accept") }, enabled = !busy && !isSelf,
              modifier = Modifier.weight(1f).height(46.dp), shape = RoundedCornerShape(23.dp)) {
              Text(if (betaStatus == "pending") t("قبول في Beta", "Accept into beta")
                   else t("إضافة لـ Beta", "Add to beta"))
            }
          }
          if (betaStatus == "pending") {
            OutlinedButton(onClick = { onBetaDecision("reject") }, enabled = !busy && !isSelf,
              modifier = Modifier.weight(1f).height(46.dp), shape = RoundedCornerShape(23.dp)) {
              Text(t("رفض الطلب", "Reject request"))
            }
          }
          if (betaStatus == "accepted") {
            OutlinedButton(onClick = { onBetaDecision("remove") }, enabled = !busy && !isSelf,
              modifier = Modifier.weight(1f).height(46.dp), shape = RoundedCornerShape(23.dp)) {
              Text(t("إزالة من Beta", "Remove from beta"))
            }
          }
        }
      }
      SwitchRow(R.drawable.ic_block, t("محظور", "Banned"),
        t("يمنعه من الإرسال", "Block from sending"),
        user.optBoolean("is_banned"), enabled = !busy && !isSelf, onChange = onBanned)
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
        Text(t("مفيش بلاغات", "No reports"), Modifier.padding(24.dp),
          color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
  }
}

private fun reportTypeLabel(type: String): String = when (type) {
  "message" -> t("رسالة", "Message")
  "sticker" -> t("ملصق", "Sticker")
  "pack", "sticker_pack" -> t("حزمة ملصقات", "Sticker pack")
  "group" -> t("جروب", "Group")
  "user" -> t("مستخدم", "User")
  "story" -> t("ستوري", "Story")
  "poll" -> t("استطلاع", "Poll")
  "media" -> t("ميديا", "Media")
  else -> type
}

private fun reportStatusLabel(status: String): String = when (status) {
  "open" -> t("مفتوح", "Open")
  "reviewed" -> t("اتراچع", "Reviewed")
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
  LaunchedEffect(path) {
    bitmap = null
    if (!path.isNullOrBlank()) {
      bitmap = withContext(Dispatchers.IO) {
        runCatching { api.downloadStickerImage(path) }.getOrNull() }
    }
  }
  Box(Modifier.size(size.dp).clip(RoundedCornerShape(corner.dp))
      .background(MaterialTheme.colorScheme.surfaceVariant)
      .then(if (onClick != null && bitmap != null) Modifier.clickable { onClick() } else Modifier),
    contentAlignment = Alignment.Center) {
    val bmp = bitmap
    if (bmp != null) {
      Image(bmp.asImageBitmap(), contentDescription = null,
        Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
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
        TextButton(onClick = onDismiss) { Text(t("قفل", "Close")) }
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
              t("جروب", "Group") else t("محادثة مباشرة", "Direct chat"),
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
            Text(t("دوس على الملصق عشان تشوفه كبير", "Tap the sticker to view it larger"),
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
              else onNotice(t("مش قادر أفتح Cipher، الحساب مش موجود في قائمة الأدمن",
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
            Text(t("افتح الحساب في الأدمن", "Open account in Admin"))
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
            Text(t("افتح الجروب في الأدمن", "Open group in Admin"))
          }
        }
        HorizontalDivider()
        Button(onClick = { onStatus("reviewed") }, enabled = !busy,
          modifier = Modifier.fillMaxWidth().height(50.dp),
          shape = RoundedCornerShape(25.dp)) {
          Text(t("اتراچع", "Mark reviewed"))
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
      Text(t("مفيش بلاغات ملصقات", "No sticker reports"), Modifier.padding(24.dp),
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
              else -> t("مش منشورة", "Unpublished") })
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
      Text(t("مفيش حزم ملصقات", "No sticker packs"), Modifier.padding(24.dp),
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
          t("حالة التوثيق بس بتتزامن من السيرفر؛ التثبيت المحلي مش بيتأثر",
            "Only verification state syncs from the server; local installs are untouched"))
      }
      HorizontalDivider(Modifier.padding(top = 10.dp))
      SectionLabel(t("الملصقات", "Stickers") +
        if (stickersLoaded) " (${stickers.size})" else "")
      if (stickersLoaded && stickers.isEmpty()) {
        Text(
          if (blessed) t("معاينة الملصقات لسه مش متزامنة للسيرفر للحزمة المدمجة دي",
              "Sticker preview is not synced to the server yet for this built-in pack")
          else t("مفيش ملصقات في الحزمة دي", "No stickers in this pack"),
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
        Text(t("دوس على أي ملصق عشان تشوفه كبير", "Tap any sticker to view it larger"),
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
            "beta" -> t("هيتبعت في الشات الرسمي لأعضاء Beta المقبولين بس",
              "Sent in the official chat to accepted beta members only")
            "stable" -> t("هيتبعت في الشات الرسمي لمستخدمي الإصدار المستقر بس",
              "Sent in the official chat to stable users only")
            else -> t("هيتبعت في الشات الرسمي لكل المستخدمين",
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
          photoUris.isEmpty() -> t("اختيار صور (لحد 10)", "Choose photos (up to 10)")
          photoUris.size >= 10 -> t("وصلت لحد 10 صور", "10 photos selected (max)")
          else -> t("إضافة صور تانية", "Add more photos")
        })
      }
      if (photoUris.isNotEmpty()) {
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(t("تم اختيار ${photoUris.size} من 10 صور — بالترتيب ده هيوصلوا",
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
        1 -> t("كابشن الصور", "Photos caption")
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
        Text(t("اختيار أكتر من إجابة", "Allow multiple answers"), Modifier.weight(1f))
        Switch(checked = multiple, onCheckedChange = { multiple = it })
      }
    }
    Spacer(Modifier.height(10.dp))
    OutlinedTextField(buttonLabel, { buttonLabel = it }, Modifier.fillMaxWidth(),
      placeholder = { Text(t("نص الزرار (اختياري)", "Button label (optional)")) },
      shape = RoundedCornerShape(16.dp), singleLine = true)
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(buttonAction, { buttonAction = it.trim() }, Modifier.fillMaxWidth(),
      placeholder = { Text(t("رابط الزرار https:// أو cipher:// (اختياري)", "Button link https:// or cipher:// (optional)")) },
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
  "rejected" -> t("اترفض", "Rejected")
  "removed" -> t("اتشال من Beta", "Removed from beta")
  else -> status
}

private fun flagAudienceLabel(audience: String): String = when (audience) {
  "beta" -> t("أعضاء Beta بس", "Beta members only")
  "stable" -> t("المستقر بس", "Stable only")
  "all" -> t("كل المستخدمين", "Everyone")
  else -> t("مقفولة", "Off")
}

/** Beta requests (pending first) + feature-flag audiences, in the same
 *  original row style as Users/Packs. Decisions notify the user in the
 *  official chat (server-side). */
@Composable
private fun BetaScreen(requests: List<JSONObject>, flags: List<JSONObject>, busy: Boolean,
                       onOpenUser: (String) -> Unit,
                       onDecision: (String, String) -> Unit,
                       onFlagAudience: (JSONObject, String) -> Unit,
                       onCreateFlag: (String, String) -> Unit,
                       onDeleteFlag: (String) -> Unit) {
  var newKey by remember { mutableStateOf("") }
  var newTitle by remember { mutableStateOf("") }
  val keyValid = newKey.matches(Regex("^[a-z][a-z0-9_]{2,63}$"))
  LazyColumn(Modifier.fillMaxSize()) {
    item { SectionLabel(t("طلبات ومشتركي Beta", "Beta requests & members")) }
    if (requests.isEmpty()) item {
      Text(t("مفيش طلبات Beta لسه. المستخدم بيطلب من الإعدادات > تحديثات التطبيق.",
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
      Text(t("اضغط على الميزة لتغيير جمهورها: مقفولة، Beta بس، المستقر بس، الكل. المفاتيح اللي التطبيق بيستخدمها في الكود بس هي اللي ليها تأثير.",
             "Tap a flag to change its audience: off, beta only, stable only, everyone. Only keys the app code actually checks have an effect."),
        Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
    }
    if (flags.isEmpty()) item {
      Text(t("مفيش ميزات تجريبية لسه", "No feature flags yet"),
        Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    items(flags, key = { it.optString("flag_key") }) { flag ->
      Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable(enabled = !busy) {
          val next = when (flag.optString("audience")) {
            "off" -> "beta"; "beta" -> "stable"; "stable" -> "all"; else -> "off"
          }
          onFlagAudience(flag, next)
        }) {
          Text(flag.optString("title").ifBlank { flag.optString("flag_key") }, fontSize = 17.sp)
          Text(flag.optString("flag_key") + " · " + flagAudienceLabel(flag.optString("audience")),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        }
        TextButton(onClick = { onDeleteFlag(flag.optString("flag_key")) }, enabled = !busy) {
          Text(t("حذف", "Delete"), color = MaterialTheme.colorScheme.error)
        }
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
        Text(t("مفيش بلاغات مفتوحة", "No open reports"),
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
            enabled = !busy) { Text(t("اتحل", "Resolved")) }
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
              " · " + channel.optLong("admin_count", 1) + " " + t("أدمن", "admins") +
              if (channel.optLong("open_reports") > 0)
                " · " + channel.optLong("open_reports") + " " + t("بلاغ", "reports") else "",
              color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            Text(when (channel.optString("status")) {
              "suspended" -> t("موقوفة", "Suspended")
              "removed" -> t("محذوفة", "Removed")
              else -> t("شغالة", "Active")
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
                      Text(t("مفيش ردود", "No responses"),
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
            Text(t("مفيش منشورات", "No posts"),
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
