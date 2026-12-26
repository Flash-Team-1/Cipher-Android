package org.thoughtcrime.securesms.supabase

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.graphics.Bitmap
import android.graphics.Canvas
import java.io.ByteArrayOutputStream
import org.thoughtcrime.securesms.R
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.signal.core.models.ServiceId
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.crypto.ProfileKeyUtil
import org.thoughtcrime.securesms.database.MessageTypes
import org.thoughtcrime.securesms.profiles.AvatarHelper
import org.thoughtcrime.securesms.profiles.ProfileName
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.model.StoryType
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.database.model.databaseprotos.StoryTextPost
import org.thoughtcrime.securesms.database.model.databaseprotos.BodyRangeList
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.attachments.Attachment
import org.thoughtcrime.securesms.attachments.UriAttachment
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.database.model.databaseprotos.MessageExtras
import org.thoughtcrime.securesms.database.model.databaseprotos.PollTerminate
import org.thoughtcrime.securesms.database.model.databaseprotos.PinnedMessage
import org.thoughtcrime.securesms.database.model.ReactionRecord
import org.thoughtcrime.securesms.mms.PartAuthority
import org.thoughtcrime.securesms.polls.Poll
import org.signal.libsignal.zkgroup.groups.GroupMasterKey
import org.signal.storageservice.storage.protos.groups.AccessControl
import org.signal.storageservice.storage.protos.groups.Member
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroup
import org.signal.storageservice.storage.protos.groups.local.DecryptedMember
import org.signal.storageservice.storage.protos.groups.local.DecryptedModifyMemberRole
import org.signal.storageservice.storage.protos.groups.local.DecryptedTimer
import org.signal.storageservice.storage.protos.groups.local.EnabledState
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroupChange
import org.thoughtcrime.securesms.database.model.databaseprotos.DecryptedGroupV2Context
import org.thoughtcrime.securesms.database.model.databaseprotos.GV2UpdateDescription
import org.signal.archive.proto.GroupAdminStatusUpdate
import org.signal.archive.proto.GroupChangeChatUpdate
import org.signal.archive.proto.GroupMemberAddedUpdate
import org.signal.archive.proto.GroupMemberJoinedByLinkUpdate
import org.signal.archive.proto.GroupMemberJoinedUpdate
import org.signal.archive.proto.GroupMemberLeftUpdate
import org.signal.archive.proto.GroupMemberRemovedUpdate
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.groups.GroupId
import java.nio.ByteBuffer
import org.signal.core.models.recipients.RecipientId
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.graphics.drawable.IconCompat
import android.app.PendingIntent
import org.thoughtcrime.securesms.notifications.MarkReadReceiver
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.NotificationIds
import org.thoughtcrime.securesms.notifications.RemoteReplyReceiver
import org.thoughtcrime.securesms.notifications.ReplyMethod
import org.thoughtcrime.securesms.notifications.v2.ConversationId
import org.thoughtcrime.securesms.notifications.v2.DefaultMessageNotifier
import org.thoughtcrime.securesms.notifications.v2.getContactDrawable
import org.thoughtcrime.securesms.notifications.v2.toLargeBitmap
import org.thoughtcrime.securesms.util.ConversationUtil

/**
 * Cipher account + messaging layer on the owner's Supabase project.
 * Signal protocol (libsignal) does end-to-end encryption on device;
 * Supabase only stores ciphertext, public keys and encrypted attachments.
 */
object CipherBackend {
  const val PRIMARY_DEVICE_ID = 1

  /** This install's Cipher device id: 1 = primary, >1 = linked device
   *  allocated by QR approval. Each device has its own identity/prekeys
   *  and Signal-protocol sessions; senders encrypt per device. */
  fun myDeviceId(context: Context): Int =
    context.getSharedPreferences("cipher_backend", Context.MODE_PRIVATE)
      .getInt("cipher_device_id", PRIMARY_DEVICE_ID).coerceAtLeast(1)

  private fun setMyDeviceId(context: Context, deviceId: Int) {
    context.getSharedPreferences("cipher_backend", Context.MODE_PRIVATE)
      .edit().putInt("cipher_device_id", deviceId).commit()
    runCatching { SignalStore.account.deviceId = deviceId }
  }

  /** True while this install signed in to an account whose primary device
   *  is another phone and QR approval has not happened yet. */
  fun isPendingLink(context: Context): Boolean {
    val prefs = context.getSharedPreferences("cipher_backend", Context.MODE_PRIVATE)
    val uid = client(context).session?.userId ?: return false
    return prefs.getString("pending_link_for", null) == uid && myDeviceId(context) == PRIMARY_DEVICE_ID
  }

  // ------------------------------------------------- single primary session
  // WhatsApp-like: ONE primary signed-in instance per account across
  // main/internal/Business/other phones. A new primary sign-in needs owner
  // confirmation on the current primary (original Material dialog); approve
  // revokes the old primary auth session server-side, deny/timeout revokes
  // the new one. Linked devices (device_id > 1) and Cipher Admin sessions
  // are separate and survive a primary switch. Session end clears ONLY the
  // local session (no chat/key/data wipe) and routes to registration.
  @Volatile private var primaryUiActivity: java.lang.ref.WeakReference<android.app.Activity>? = null
  @Volatile private var shownApprovalRequestId: String? = null
  @Volatile private var shownWaitingRequestId: String? = null
  @Volatile private var waitingDialog: android.app.Dialog? = null
  @Volatile private var lastPrimaryCheckAt = 0L
  @Volatile private var primaryCheckRunning = false

  fun registerPrimarySessionUi(activity: android.app.Activity) {
    primaryUiActivity = java.lang.ref.WeakReference(activity)
  }

  private fun primaryInstallId(context: Context): String {
    val prefs = context.getSharedPreferences("cipher_device", Context.MODE_PRIVATE)
    return prefs.getString("install_id", null) ?: UUID.randomUUID().toString()
      .also { prefs.edit().putString("install_id", it).commit() }
  }

  private fun primaryVariant(context: Context): String = when {
    context.packageName.contains("business", true) -> "business"
    context.packageName.contains("internal", true) -> "internal"
    else -> "main"
  }

  private suspend fun claimPrimarySession(context: Context): JSONObject =
    JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_claim_primary_session",
      JSONObject()
        .put("p_install_id", primaryInstallId(context))
        .put("p_variant", primaryVariant(context))
        .put("p_device_label", android.os.Build.MODEL ?: "")
        .toString(), idempotent = true))

  suspend fun ensurePrimarySession(context: Context, waitForApproval: Boolean): Boolean {
    if (myDeviceId(context) > PRIMARY_DEVICE_ID) return true
    val uid = client(context).session?.userId ?: return false
    val deadline = System.currentTimeMillis() + 190_000
    while (true) {
      val result = claimPrimarySession(context)
      when (val status = result.optString("status")) {
        "active", "linked" -> {
          val prefs = context.getSharedPreferences("cipher_backend", Context.MODE_PRIVATE)
          prefs.edit().putString("primary_claimed_for", uid).apply()
          if (prefs.getString("pending_link_for", null) == uid) {
            prefs.edit().remove("pending_link_for").commit()
          }
          shownWaitingRequestId = null
          runCatching { android.os.Handler(android.os.Looper.getMainLooper()).post { waitingDialog?.dismiss() } }
          val pending = result.optJSONArray("pending_requests")
          if (pending != null && pending.length() > 0) {
            maybeShowApprovalDialog(context, pending.getJSONObject(0))
          }
          return true
        }
        "pending" -> {
          maybeShowWaitingDialog(context, result.optString("request_id"))
          if (!waitForApproval || System.currentTimeMillis() > deadline) return false
          kotlinx.coroutines.delay(2_500)
        }
        "denied", "expired", "revoked", "cancelled" -> {
          onPrimarySessionEnded(context, status)
          throw IllegalStateException("cipher_primary_session_$status")
        }
        else -> return false
      }
    }
  }

  fun checkPrimarySessionAsync(context: Context, force: Boolean = false) {
    val appContext = context.applicationContext
    if (client(appContext).session == null) return
    if (myDeviceId(appContext) > PRIMARY_DEVICE_ID) return
    val now = System.currentTimeMillis()
    synchronized(this) {
      if (primaryCheckRunning) return
      if (!force && now - lastPrimaryCheckAt < 15_000) return
      primaryCheckRunning = true
      lastPrimaryCheckAt = now
    }
    Thread {
      try {
        runBlocking { runCatching { ensurePrimarySession(appContext, waitForApproval = true) } }
      } finally {
        synchronized(this) { primaryCheckRunning = false }
      }
    }.apply { isDaemon = true; name = "cipher-primary-session" }.start()
  }

  private fun sessionNotification(context: Context, titleRes: Int, textRes: Int, openAuth: Boolean) {
    runCatching {
      if (android.os.Build.VERSION.SDK_INT >= 33 &&
        androidx.core.content.ContextCompat.checkSelfPermission(
          context, android.Manifest.permission.POST_NOTIFICATIONS
        ) != android.content.pm.PackageManager.PERMISSION_GRANTED
      ) return
      val intent = if (openAuth) {
        Intent(context, CipherAuthActivity::class.java)
          .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
          .putExtra("cipher_session_ended", true)
      } else {
        org.thoughtcrime.securesms.MainActivity.clearTop(context)
      }
      val pending = PendingIntent.getActivity(
        context, 9917, intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
      val builder = NotificationCompat.Builder(
        context, NotificationChannels.getInstance().messagesChannel)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(context.getString(titleRes))
        .setContentText(context.getString(textRes))
        .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(textRes)))
        .setAutoCancel(true)
        .setContentIntent(pending)
      NotificationManagerCompat.from(context).notify(9917, builder.build())
    }
  }

  fun onPrimarySessionEnded(context: Context, status: String) {
    val appContext = context.applicationContext
    if (client(appContext).session == null) return
    appContext.getSharedPreferences("cipher_backend", Context.MODE_PRIVATE)
      .edit().putString("session_ended_notice", status)
      .remove("primary_claimed_for").commit()
    shownApprovalRequestId = null
    shownWaitingRequestId = null
    runCatching { android.os.Handler(android.os.Looper.getMainLooper()).post { waitingDialog?.dismiss() } }
    stopRealtime()
    runCatching { SignalStore.account.isUnauthorizedReceived = true }
    client(appContext).clearLocalSession()
    sessionNotification(appContext, R.string.cipher_session_ended_title,
      R.string.cipher_session_ended_message, openAuth = true)
    runCatching {
      appContext.startActivity(
        Intent(appContext, CipherAuthActivity::class.java)
          .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
          .putExtra("cipher_session_ended", true))
    }
  }

  private fun maybeShowApprovalDialog(context: Context, request: JSONObject) {
    val requestId = request.optString("id")
    if (requestId.isBlank() || shownApprovalRequestId == requestId) return
    val activity = primaryUiActivity?.get()
    if (activity == null || activity.isFinishing || activity.isDestroyed) {
      sessionNotification(context, R.string.cipher_session_approve_title,
        R.string.cipher_session_approve_notification, openAuth = false)
      return
    }
    shownApprovalRequestId = requestId
    val label = listOf(request.optString("device_label"), request.optString("variant"))
      .filter { it.isNotBlank() }.joinToString(" \u2022 ")
    activity.runOnUiThread {
      if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
      com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
        .setTitle(R.string.cipher_session_approve_title)
        .setMessage(activity.getString(R.string.cipher_session_approve_message, label))
        .setCancelable(false)
        .setPositiveButton(R.string.cipher_session_approve_button) { _, _ ->
          Thread {
            val ok = runCatching {
              runBlocking {
                JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_decide_login_request",
                  JSONObject().put("p_request_id", requestId).put("p_approve", true).toString()))
              }.optString("status") == "approved"
            }.getOrDefault(false)
            shownApprovalRequestId = null
            if (ok) onPrimarySessionEnded(context, "revoked")
            else checkPrimarySessionAsync(context, force = true)
          }.apply { isDaemon = true }.start()
        }
        .setNegativeButton(R.string.cipher_session_deny_button) { _, _ ->
          Thread {
            runCatching {
              runBlocking {
                rest(context, "POST", "/rest/v1/rpc/cipher_decide_login_request",
                  JSONObject().put("p_request_id", requestId).put("p_approve", false).toString())
              }
            }
            shownApprovalRequestId = null
          }.apply { isDaemon = true }.start()
        }
        .show()
    }
  }

  private fun maybeShowWaitingDialog(context: Context, requestId: String) {
    if (requestId.isBlank() || shownWaitingRequestId == requestId) return
    val activity = primaryUiActivity?.get() ?: return
    if (activity.isFinishing || activity.isDestroyed) return
    shownWaitingRequestId = requestId
    activity.runOnUiThread {
      if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
      waitingDialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
        .setTitle(R.string.cipher_session_waiting_title)
        .setMessage(R.string.cipher_session_waiting_message)
        .setCancelable(false)
        .setNegativeButton(R.string.cipher_session_cancel_button) { _, _ ->
          Thread {
            runCatching {
              runBlocking {
                rest(context, "POST", "/rest/v1/rpc/cipher_cancel_login_request",
                  JSONObject().put("p_request_id", requestId).toString())
              }
            }
            onPrimarySessionEnded(context, "cancelled")
          }.apply { isDaemon = true }.start()
        }
        .show()
    }
  }

  private val http = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
  private val jsonType = "application/json; charset=utf-8".toMediaType()

  fun client(context: Context): CipherSupabaseClient {
    // App-start hook (8.38.32): the first backend touch in the
    // process starts the permanent-session keeper timer.
    ensureSessionKeeper(context)
    return CipherSupabaseClient(context)
  }

  // ------------------------------------------------- permanent session
  // After sign-in the session must never die silently, hang, or log
  // the user out: a daemon keeper refreshes silently 5 minutes
  // before expiry (timer + app start + foreground + connectivity
  // return), single-flight through CipherSupabaseClient's mutex.
  // Network failure keeps the session and all local data and retries
  // with backoff forever. The ONLY routes to the original login are
  // explicit user sign-out, an approved new primary session, an
  // admin ban, and a definitively revoked refresh token (which is
  // how the approved-primary/ban revocations arrive) -- all through
  // the existing session-ended path, data preserved.
  @Volatile private var sessionKeeperStarted = false
  @Volatile private var sessionKeeperWakeRequested = false
  @Volatile private var explicitSignOutInProgress = false

  fun ensureSessionKeeper(context: Context) {
    if (sessionKeeperStarted) return
    val appContext = context.applicationContext
    synchronized(this) {
      if (sessionKeeperStarted) return
      sessionKeeperStarted = true
    }
    Thread { sessionKeeperLoop(appContext) }
      .apply { isDaemon = true; name = "cipher-session-keeper" }.start()
  }

  /** Foreground / connectivity return: check the session now instead
   *  of waiting for the timer or a backoff sleep to finish. */
  fun requestSessionKeeperCheck(context: Context) {
    ensureSessionKeeper(context)
    sessionKeeperWakeRequested = true
  }

  private fun sessionKeeperSleep(millis: Long) {
    val deadline = System.currentTimeMillis() + millis
    while (!sessionKeeperWakeRequested) {
      val remaining = deadline - System.currentTimeMillis()
      if (remaining <= 0) return
      Thread.sleep(remaining.coerceAtMost(1_000L))
    }
  }

  private fun sessionKeeperLoop(appContext: Context) {
    var backoffMillis = 5_000L
    while (true) {
      try {
        val client = client(appContext)
        client.retryPendingSessionPersist()
        val session = client.session
        if (session == null) {
          // Signed out (explicitly or session ended): idle, never
          // resurrect, never route anywhere. A later sign-in is
          // picked up on the next tick.
          sessionKeeperWakeRequested = false
          sessionKeeperSleep(2_000L)
          continue
        }
        val nowSeconds = System.currentTimeMillis() / 1000
        val refreshAtSeconds = if (session.expiresAtEpochSeconds == 0L) {
          nowSeconds
        } else {
          session.expiresAtEpochSeconds - 300
        }
        if (!sessionKeeperWakeRequested && nowSeconds < refreshAtSeconds) {
          sessionKeeperSleep(
            ((refreshAtSeconds - nowSeconds) * 1_000L).coerceIn(1_000L, 60_000L))
          continue
        }
        sessionKeeperWakeRequested = false
        try {
          runBlocking { client.refreshSession() }
          backoffMillis = 5_000L
          runCatching { SignalStore.account.isUnauthorizedReceived = false }
        } catch (e: CipherSessionExpiredException) {
          // Definitive revocation (approved new primary / ban):
          // original session-ended login, local data preserved.
          if (!explicitSignOutInProgress) {
            onPrimarySessionEnded(appContext, "expired")
          }
          sessionKeeperSleep(5_000L)
        } catch (e: Exception) {
          // Offline / 402 exceed_egress_quota / 429 / 5xx: keep
          // session + last data, retry
          // with backoff. Never a logout, never a hang: the wake
          // flag (foreground/connectivity) interrupts the sleep.
          sessionKeeperSleep(backoffMillis)
          backoffMillis = (backoffMillis * 2).coerceAtMost(300_000L)
          sessionKeeperWakeRequested = true
        }
      } catch (e: Exception) {
        sessionKeeperSleep(5_000L)
      }
    }
  }

  /** Dead session found by any path (8.38.32): route to the original
   *  session-ended dialog + login instead of the invisible
   *  unauthorized flag (its banner is disabled for Cipher accounts,
   *  so flag-only meant a silently hanging dead session). No-op
   *  during explicit sign-out and after the session already ended,
   *  so parallel callers cannot stack dialogs. Local chats, stories,
   *  channels, profile and caches are preserved. */
  fun onSessionExpired(context: Context) {
    if (explicitSignOutInProgress) return
    if (client(context).session == null) return
    onPrimarySessionEnded(context, "expired")
  }

  /** Global 401/403 helper for direct (non-[rest]) requests:
   *  refresh once, retry the original request once; dead session
   *  routes to the original login, transient failure keeps the
   *  session and surfaces as its IOException. */
  suspend fun <T> withSessionRetry(
    context: Context,
    block: suspend (String) -> T,
  ): T = try {
    client(context).withFreshSessionRetry(block)
  } catch (e: CipherSessionExpiredException) {
    onSessionExpired(context)
    throw e
  } catch (e: CipherSupabaseException) {
    // 402 exceed_egress_quota / 429 / network: session and last
    // data stay, caller keeps its existing error + Retry and the
    // keeper retries refresh with backoff. Only explicit
    // account_banned / session_revoked codes go to original login.
    onBannedOrRevokedCode(context, e)
    throw e
  }

  /** Translate ONLY explicit account_banned / session_revoked
   *  server codes to the original session-ended login. Quota
   *  (402), rate-limit (429) and network failures never reach here
   *  as a logout. */
  private fun onBannedOrRevokedCode(context: Context, e: Throwable) {
    if (explicitSignOutInProgress) return
    val message = e.message.orEmpty().lowercase()
    val status = when {
      message.contains("account_banned") -> "banned"
      message.contains("session_revoked") -> "revoked"
      else -> return
    }
    if (client(context).session == null) return
    onPrimarySessionEnded(context, status)
  }

  private val storySyncMutex = Mutex()
  // One sticker-pack materialization at a time: preview, catalog sync and
  // install used to download+convert the same pack concurrently, which
  // OOM-crashed low-memory phones and raced insertSticker file deletes.
  private val stickerMaterializeMutex = Mutex()
  private val storyPostMutex = Mutex()
  private val messageSyncMutex = Mutex()

  /** PostgREST timestamps carry a +00:00 offset, which Instant.parse rejects;
   *  falling back to "now" made every story sync insert a fresh duplicate. */
  private fun parseInstantMillis(value: String?): Long {
    if (value.isNullOrBlank()) return System.currentTimeMillis()
    return runCatching { java.time.Instant.parse(value).toEpochMilli() }
      .getOrElse {
        runCatching { java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli() }
          .getOrDefault(System.currentTimeMillis())
      }
  }

  private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
  private fun unb64(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)

  // ------------------------------------------------------------ provisioning

  /**
   * After Supabase email sign-in: create local Signal identity (if needed),
   * mark the app registered locally so the full Cipher/Signal UI opens, and
   * publish device + signed/kyber/one-time prekeys to Supabase.
   */
  suspend fun provision(context: Context, username: String?, displayName: String?, forceRepublish: Boolean = false) {
    val client = client(context)
    val session = client.session ?: throw IllegalStateException("cipher_not_signed_in")
    // Single primary session: a new primary sign-in waits here (original
    // preparing screen) for owner confirmation on the current primary;
    // approve takes over device 1, deny/timeout ends this session. The
    // result is authoritative: never publish a device without an active
    // claim (pending timeout / unknown status must stop here, session and
    // data preserved, Retry on the same preparing screen).
    val primaryOk = try {
      ensurePrimarySession(context, waitForApproval = true)
    } catch (e: Exception) {
      if (e.message?.contains("cipher_primary_session_") == true) throw e
      throw IllegalStateException("cipher_primary_claim_failed: ${e.message}", e)
    }
    if (!primaryOk) throw IllegalStateException("cipher_primary_claim_failed")
    // Record phone-login completion server-side (challenge consumed /
    // resolved + phone link last_login_at). Idempotent, best-effort: the
    // exchange bookkeeping must never block provisioning.
    runCatching {
      rest(context, "POST", "/rest/v1/rpc/cipher_record_phone_login", "{}",
        idempotent = true)
    }
    val account = SignalStore.account
    // Account switch on same install: previous Cipher identity must not leak
    // into the new account (self recipient, caches, official flag).
    val previousAci = account.aci?.toString()
    if (previousAci != null && previousAci != session.userId && account.e164 == null) {
      clearLocalCipherState(context, keepSession = true)
    }
    account.generateAciIdentityKeyIfNecessary()
    account.generatePniIdentityKeyIfNecessary()
    if (account.registrationId == 0) account.registrationId = SecureRandom().nextInt(16380) + 1
    if (account.pniRegistrationId == 0) account.pniRegistrationId = SecureRandom().nextInt(16380) + 1
    account.deviceId = myDeviceId(context)
    runCatching { account.setAci(ServiceId.ACI.parseOrThrow(session.userId)) }
    runCatching { account.isUnauthorizedReceived = false }
    SignalStore.registration.hasPromptedPushRegistration = true
    runCatching { SignalStore.registration.markRegistrationComplete() }
    if (!account.isRegistered) account.setRegistered(true)

    if (!username.isNullOrBlank() || !displayName.isNullOrBlank()) {
      // Surface username conflicts instead of silently keeping a wrong profile.
      try {
        client.upsertProfile(username?.trim()?.lowercase()?.ifBlank { null }, displayName?.trim()?.ifBlank { null }, null)
      } catch (e: Exception) {
        // Known profile failures get their own message and (for username
        // problems) a route back to the username step; never the generic
        // preparing error. Retry stays on the same session.
        val msg = e.message.orEmpty()
        throw IllegalStateException(
          when {
            !username.isNullOrBlank() &&
              (msg.contains("23505") || msg.contains("duplicate", true) ||
                msg.contains("unique", true)) -> "cipher_username_taken"
            !username.isNullOrBlank() && msg.contains("reserved", true) ->
              "cipher_username_reserved"
            !username.isNullOrBlank() &&
              (msg.contains("22023") || msg.contains("Invalid username", true)) ->
              "cipher_username_invalid"
            else -> "cipher_profile_save_failed: $msg"
          }, e)
      }
    }

    // Provision local self so the real main UI (ConversationList/settings/
    // profile) opens with the Cipher profile instead of an empty Signal one.
    runCatching { syncProfileInternal(context, displayName, username) }
    // ProfileKey: create + persist + refresh self so group/profile flows never NPE.
    runCatching {
      ProfileKeyUtil.getSelfProfileKey()
      Recipient.self().live().refresh()
    }

    val prefs = context.getSharedPreferences("cipher_backend", Context.MODE_PRIVATE)
    val identity = account.aciIdentityKey
    val myDevice = myDeviceId(context)
    if (myDevice > PRIMARY_DEVICE_ID) {
      // Linked device: if the primary revoked us, stop and sign out locally
      // instead of silently re-publishing keys.
      val status = runCatching {
        JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_my_device_status",
          JSONObject().put("p_device_id", myDevice).toString())).optString("status")
      }.getOrNull()
      if (status == "revoked" || status == "unknown") {
        prefs.edit().putBoolean("device_revoked_notice", true).commit()
        runCatching { client(context).signOut() }
        clearLocalCipherState(context)
        throw IllegalStateException("الجهاز ده اتلغى ربطه من الجهاز الأساسي • This device was unlinked")
      }
    } else if (prefs.getString("published_for", null) != session.userId &&
      prefs.getString("primary_claimed_for", null) != session.userId) {
      // First sign-in of this install. If the account already has a primary
      // device with a different identity that was active recently, this
      // phone is a NEW device: it must be linked by QR approval from the
      // primary instead of overwriting device 1 (which would break the
      // primary's sessions). A primary inactive for 30+ days is treated as
      // lost/reinstalled and this install reclaims device 1, so a wiped
      // only phone is never locked out.
      val existing = runCatching {
        JSONArray(rest(context, "POST", "/rest/v1/rpc/cipher_list_user_devices",
          JSONObject().put("p_user_ids", JSONArray().put(session.userId)).toString()))
      }.getOrNull()
      val primary = existing?.let { arr ->
        (0 until arr.length()).map { arr.getJSONObject(it) }
          .firstOrNull { it.optInt("device_id") == PRIMARY_DEVICE_ID }
      }
      val primaryUpdatedAt = primary?.optString("updated_at")
        ?.let { parseInstantMillis(it) } ?: 0L
      if (primary != null &&
        primary.optString("identity_key_public") != b64(identity.publicKey.serialize()) &&
        System.currentTimeMillis() - primaryUpdatedAt < 30L * 24 * 60 * 60_000) {
        prefs.edit().putString("pending_link_for", session.userId).commit()
        return
      }
    }
    if (prefs.getString("pending_link_for", null) == session.userId &&
      myDevice > PRIMARY_DEVICE_ID) {
      prefs.edit().remove("pending_link_for").commit()
    }
    val store = AppDependencies.protocolStore.aci()
    val signedId = prefs.getInt("signed_prekey_id", 0)
    val kyberId = prefs.getInt("kyber_prekey_id", 0)
    val alreadyPublishedFor = prefs.getString("published_for", null)
    // The published device is only usable while the matching private keys
    // still exist locally. Identity matching alone is not enough: after a
    // reinstall/account repair the server row can point at signed/kyber
    // prekeys whose private halves are gone, and every incoming prekey
    // message then fails to decrypt forever while provision early-returns.
    val localKeysPresent = signedId != 0 && kyberId != 0 &&
      runCatching { store.containsSignedPreKey(signedId) }.getOrDefault(false) &&
      runCatching { store.containsKyberPreKey(kyberId) }.getOrDefault(false)
    if (!forceRepublish && alreadyPublishedFor == session.userId && localKeysPresent) {
      // Agree with the server: if the published device row is missing or
      // carries a different identity (reinstall/account repair), republish.
      val serverDevice = runCatching {
        JSONArray(rest(context, "GET",
          "/rest/v1/cipher_devices?user_id=eq.${session.userId}&device_id=eq.${myDeviceId(context)}&select=identity_key_public", null))
      }.getOrNull()
      val serverIdentity = serverDevice?.optJSONObject(0)?.optString("identity_key_public")
      if (serverIdentity == b64(identity.publicKey.serialize())) return
    }

    val newSignedId = SecureRandom().nextInt(1_000_000) + 1
    val signedPair = ECKeyPair.generate()
    val signedSig = identity.privateKey.calculateSignature(signedPair.publicKey.serialize())
    store.storeSignedPreKey(newSignedId, SignedPreKeyRecord(newSignedId, System.currentTimeMillis(), signedPair, signedSig))

    val newKyberId = SecureRandom().nextInt(1_000_000) + 1
    val kyberPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
    val kyberSig = identity.privateKey.calculateSignature(kyberPair.publicKey.serialize())
    store.storeKyberPreKey(newKyberId, KyberPreKeyRecord(newKyberId, System.currentTimeMillis(), kyberPair, kyberSig))

    val deviceRow = JSONObject()
      .put("user_id", session.userId).put("device_id", myDeviceId(context))
      .put("registration_id", account.registrationId)
      .put("identity_key_public", b64(identity.publicKey.serialize()))
      .put("signed_prekey_id", newSignedId)
      .put("signed_prekey_public", b64(signedPair.publicKey.serialize()))
      .put("signed_prekey_signature", b64(signedSig))
      .put("kyber_prekey_id", newKyberId)
      .put("kyber_prekey_public", b64(kyberPair.publicKey.serialize()))
      .put("kyber_prekey_signature", b64(kyberSig))
    val devices = try {
      rest(context, "POST", "/rest/v1/cipher_devices?on_conflict=user_id,device_id",
        JSONArray().put(deviceRow).toString(), "resolution=merge-duplicates,return=representation")
    } catch (e: Exception) {
      throw IllegalStateException("cipher_device_publish_failed: ${e.message}", e)
    }
    val deviceRef = JSONArray(devices).getJSONObject(0).getString("id")

    val prekeys = JSONArray()
    repeat(50) {
      val id = SecureRandom().nextInt(1_000_000) + 1
      val pair = ECKeyPair.generate()
      store.storePreKey(id, PreKeyRecord(id, pair))
      prekeys.put(JSONObject().put("device_ref", deviceRef).put("prekey_id", id)
        .put("public_key", b64(pair.publicKey.serialize())))
    }
    try {
      rest(context, "POST", "/rest/v1/cipher_one_time_prekeys?on_conflict=device_ref,prekey_id",
        prekeys.toString(), "resolution=ignore-duplicates,return=minimal")
    } catch (e: Exception) {
      throw IllegalStateException("cipher_device_publish_failed: ${e.message}", e)
    }
    prefs.edit().putInt("signed_prekey_id", newSignedId).putInt("kyber_prekey_id", newKyberId)
      .putString("published_for", session.userId).apply()
  }

  // ------------------------------------------------------------------- REST

  /** Read-only RPCs that are safe to retry after a transient failure
   *  (8.38.23). PostgREST reads in this app are POSTs, so the old
   *  GET-only retry never covered them: one network blip turned
   *  Explore / contacts refresh into a dead error screen even though
   *  the server was healthy. ONLY add an RPC here after verifying it
   *  has no server-side writes. Writes (create/send/follow/report/
   *  set/delete, get-or-create like cipher_direct_conversation,
   *  presence/view markers) are never retried here; their callers own
   *  any retry so a request that actually landed is not duplicated. */
  private val idempotentReadRpcs = setOf(
    "cipher_backup_plan",
    "cipher_billing_status",
    "cipher_call_ice_servers",
    "cipher_channel_owner_stats",
    "cipher_discover_channels",
    "cipher_get_channel",
    "cipher_get_channel_info",
    "cipher_group_join_info",
    "cipher_group_member_changes",
    "cipher_link_pairing_status",
    "cipher_list_channel_admins",
    "cipher_list_channel_followers",
    "cipher_list_channel_posts",
    "cipher_list_channel_question_responses",
    "cipher_list_linked_devices",
    "cipher_list_user_devices",
    "cipher_my_beta_status",
    "cipher_my_channels",
    "cipher_my_contact_state",
    "cipher_my_device_status",
    "cipher_my_feature_flags",
    "cipher_my_pending_groups",
    "cipher_passkey_status",
    "cipher_search_profiles",
    "cipher_story_repost_info"
  )

  private fun isIdempotentRead(method: String, path: String): Boolean {
    if (method == "GET") return true
    if (method != "POST") return false
    val rpc = path.substringBefore('?').removePrefix("/rest/v1/rpc/")
    return rpc != path.substringBefore('?') && rpc in idempotentReadRpcs
  }

  /** Beta gate (8.38.31): PostgREST 403 with SQLSTATE 42501 from
   *  private.cipher_require_beta(). This alone does NOT prove the
   *  account is non-beta: a stale/rotated JWT can produce it for an
   *  accepted account, so [rest] force-refreshes the session once and
   *  retries a channel read with the fresh JWT before any caller may
   *  hide Channels. Only a beta gate that survives that fresh-JWT
   *  retry reaches the UI, and only then is it a real non-beta. */
  fun isBetaGateError(e: Throwable): Boolean {
    val ex = e as? CipherSupabaseException ?: return false
    if (ex.statusCode != 403) return false
    val message = ex.message.orEmpty()
    return message.contains("42501") ||
      message.contains("accepted beta", ignoreCase = true)
  }

  /** Dead session (refresh token rejected / no session), distinct
   *  from a transient network failure: callers must route this to
   *  the original session-ended / re-login path, never to the
   *  generic connection error, and must not hide Channels or clear
   *  the beta cache for it. */
  fun isSessionExpiredError(e: Throwable): Boolean =
    e is CipherSessionExpiredException

  /** Status + PostgREST code only. Never the token, never the body:
   *  the body can carry server detail that does not belong in logs. */
  private fun logRestFailure(e: Throwable) {
    val ex = e as? CipherSupabaseException
    val code = ex?.let {
      runCatching {
        JSONObject(it.message.orEmpty()).optString("code").ifBlank { null }
      }.getOrNull()
    }
    Log.w("CipherBackend",
      "rest failed status=${ex?.statusCode ?: -1} code=${code ?: "none"}")
  }

  /**
   * [idempotent] marks POST RPCs that are safe to replay verbatim
   * (read-only RPCs, get-or-create, membership/contact set-add, group
   * create carrying a client_create_id). Only those get the transient
   * retry; other writes are retried by their send jobs, never blindly.
   */
  suspend fun rest(
    context: Context, method: String, path: String, body: String?,
    prefer: String? = null, idempotent: Boolean = false,
  ): String {
    val client = client(context)
    var refreshed = false
    var transientAttempts = 0
    while (true) {
      val token = try {
        client.validAccessToken()
      } catch (e: CipherSessionExpiredException) {
        onSessionExpired(context)
        throw e
      }
      try {
        return restOnce(context, method, path, body, prefer, token)
      } catch (e: CipherSessionExpiredException) {
        onSessionExpired(context)
        throw e
      } catch (e: CipherSupabaseException) {
        // ANY 401/403 (8.38.32, superseding the 8.38.31 beta-gate
        // read-only scope): force ONE single-flight session refresh
        // and retry the original request once with the fresh JWT.
        // A 401/403 request was rejected, not applied, so replaying
        // a write cannot duplicate it; a beta gate that survives the
        // fresh-JWT retry still reaches the caller as a real
        // non-beta, exactly as in 8.38.31. A dead refresh token
        // routes to the original session-ended login; a refresh that
        // cannot reach the server (offline/429/5xx) surfaces as its
        // IOException, keeping the session, the beta cache and all
        // local data, with the caller's existing error + Retry.
        if (!refreshed && (e.statusCode == 401 || e.statusCode == 403)) {
          refreshed = true
          if (isBetaGateError(e)) logRestFailure(e)
          try {
            client.refreshSession(force = true, failedAccessToken = token)
          } catch (expired: CipherSessionExpiredException) {
            onSessionExpired(context)
            throw expired
          } catch (refreshError: java.io.IOException) {
            logRestFailure(refreshError)
            throw refreshError
          }
          continue
        }
        // 402 exceed_egress_quota: the restricted project rejected
        // the request at the gateway, it was not applied, so any
        // method may replay after backoff; session and last data
        // stay, never a logout. 429/5xx backoff only on
        // safe-to-replay reads; other writes are never blindly
        // replayed after a transient failure (the request may have
        // landed), their jobs/callers own that retry.
        if (transientAttempts < 3 &&
          (e.statusCode == 402 ||
            ((method == "GET" || idempotent || isIdempotentRead(method, path)) &&
              e.statusCode in setOf(429, 502, 503, 504)))
        ) {
          transientAttempts++
          kotlinx.coroutines.delay(
            when (transientAttempts) { 1 -> 400L; 2 -> 1_200L; else -> 3_000L })
          continue
        }
        logRestFailure(e)
        onBannedOrRevokedCode(context, e)
        throw e
      } catch (e: java.io.IOException) {
        if ((method == "GET" || idempotent || isIdempotentRead(method, path)) &&
          transientAttempts < 3
        ) {
          transientAttempts++
          kotlinx.coroutines.delay(
            when (transientAttempts) { 1 -> 400L; 2 -> 1_200L; else -> 3_000L })
          continue
        }
        throw e
      }
    }
  }

  private suspend fun restOnce(
    context: Context, method: String, path: String, body: String?,
    prefer: String? = null, token: String,
  ): String {
    return withContext(Dispatchers.IO) {
      val builder = Request.Builder().url(CipherSupabaseConfig.url + path)
        .header("apikey", CipherSupabaseConfig.publishableKey)
        .header("Authorization", "Bearer $token")
        .header("Content-Type", "application/json")
      if (prefer != null) builder.header("Prefer", prefer)
      val rb = body?.toRequestBody(jsonType)
      when (method) {
        "GET" -> builder.get()
        "POST" -> builder.post(rb ?: "{}".toRequestBody(jsonType))
        "PATCH" -> builder.patch(rb ?: "{}".toRequestBody(jsonType))
        "DELETE" -> builder.delete(rb)
        else -> builder.method(method, rb)
      }
      http.newCall(builder.build()).execute().use { response ->
        val text = response.body?.string().orEmpty()
        if (!response.isSuccessful) throw CipherSupabaseException(response.code, text.ifBlank { response.message })
        text
      }
    }
  }

  suspend fun findProfileByUsername(context: Context, username: String): JSONObject? {
    val clean = username.trim().lowercase().removePrefix("@")
    if (!isValidUsername(clean.substringBefore("."))) return null
    // Server search RPC: any signed-in Cipher user can find any Cipher
    // username (exact first, then prefix), case/@ insensitive.
    val arr = JSONArray(rest(context, "POST", "/rest/v1/rpc/cipher_search_profiles",
      JSONObject().put("p_query", clean).toString(), idempotent = true))
    for (i in 0 until arr.length()) {
      val row = arr.getJSONObject(i)
      if (row.optStringOrNull("username")?.equals(clean, ignoreCase = true) == true ||
          fullUsername(row).equals(clean, ignoreCase = true) ||
          (row.optBoolean("is_official") && clean == "cipher.81")) return row
    }
    // Exact only: returning a prefix match here could add/message the
    // wrong person when a stale recipient username no longer resolves.
    return null
  }

  suspend fun myProfile(context: Context): JSONObject? {
    val uid = client(context).session?.userId ?: return null
    val arr = JSONArray(rest(context, "GET",
      "/rest/v1/cipher_profiles_visible?user_id=eq.$uid&select=user_id,username,discriminator,display_name,about,avatar_path,avatar_visibility,is_official,is_verified,verified_expires_at,is_official_label,is_banned,can_contact_official", null))
    return if (arr.length() > 0) arr.getJSONObject(0) else null
  }

  /** Profile photo privacy: everyone / contacts / nobody (server-enforced). */
  suspend fun myAvatarVisibility(context: Context): String =
    myProfile(context)?.optStringOrNull("avatar_visibility") ?: "everyone"

  suspend fun setMyAvatarVisibility(context: Context, value: String) {
    rest(context, "POST", "/rest/v1/rpc/cipher_set_avatar_visibility",
      JSONObject().put("p_value", value).toString())
  }

  // ---- Beta program (8.38.9): request/approval, feature flags ----
  // Beta is NOT instant opt-in: the user requests, an admin accepts /
  // rejects / removes in Cipher Admin, and only status 'accepted' gets
  // beta updates, beta feature flags, or beta announcements. Server
  // state lives in cipher_beta_subscribers / cipher_feature_flags
  // (migration 202612190002); this device only caches it in backendPrefs
  // (cleared with the rest of local Cipher state on account switch).
  // Dormant-safe before the migration: refresh fails soft to the cache,
  // which defaults to 'none' (stable).

  /** Cached beta status: none | pending | accepted | rejected | removed. */
  fun cachedBetaStatus(context: Context): String =
    backendPrefs(context).getString("beta_status", "none") ?: "none"

  /** True only for admin-accepted beta subscribers. Pending/rejected/
   *  removed users are on the stable channel, exactly like non-members. */
  fun cachedBetaOptedIn(context: Context): Boolean =
    cachedBetaStatus(context) == "accepted"

  /** Feature-flag keys the server enabled for this account (already
   *  audience-filtered server-side: beta/stable/all, beta = accepted). */
  fun cachedFeatureFlags(context: Context): Set<String> =
    backendPrefs(context).getStringSet("feature_flags", emptySet()) ?: emptySet()

  /** Gate a feature on a server flag: `if (CipherBackend.isFeatureEnabled(ctx, "my_feature"))`.
   *  Unknown/absent flags are off, so shipping the gate before creating
   *  the flag in Cipher Admin keeps the feature hidden for everyone. */
  fun isFeatureEnabled(context: Context, flagKey: String): Boolean =
    flagKey in cachedFeatureFlags(context)

  private fun cacheBetaState(context: Context, status: String, flags: Set<String>?) {
    val edit = backendPrefs(context).edit().putString("beta_status", status)
    if (flags != null) edit.putStringSet("feature_flags", flags)
    edit.apply()
  }

  private suspend fun fetchFeatureFlags(context: Context): Set<String>? =
    runCatching {
      val arr = JSONArray(rest(context, "POST", "/rest/v1/rpc/cipher_my_feature_flags", "{}"))
      (0 until arr.length()).mapNotNull { i ->
        arr.optJSONObject(i)?.optStringOrNull("key")
      }.toSet()
    }.getOrNull()

  /** Refresh beta status + feature flags from the server and cache them.
   *  Returns the status, or null when it could not be read (offline,
   *  signed out, migration not applied yet) — callers then use
   *  [cachedBetaStatus]. Never throws. */
  suspend fun refreshBetaStatus(context: Context): String? {
    if (client(context).session == null) return null
    val status = runCatching {
      JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_my_beta_status", "{}"))
    }.getOrNull() ?: return null
    val result = status.optString("status").ifBlank { "none" }
    cacheBetaState(context, result, fetchFeatureFlags(context))
    return result
  }

  /** Send a beta join request (grants nothing until an admin accepts).
   *  Throws on failure so the settings row can show an error. */
  suspend fun requestBeta(context: Context): String {
    val status = JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_request_beta",
      JSONObject().put("p_locale", java.util.Locale.getDefault().language).toString()))
    val result = status.optString("status").ifBlank { "pending" }
    cacheBetaState(context, result, fetchFeatureFlags(context))
    return result
  }

  /** Cancel a pending request / leave beta / clear rejected-removed.
   *  Throws on failure so the settings row can show an error. */
  suspend fun cancelBeta(context: Context): String {
    val status = JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_cancel_beta", "{}"))
    val result = status.optString("status").ifBlank { "none" }
    cacheBetaState(context, result, fetchFeatureFlags(context))
    return result
  }


  // ---- Channels (Beta-only): WhatsApp-like one-way channels ----
  // Server: migration 202612190003 (incl. poll/quiz/question posts). Every channel RPC requires
  // cipher_beta_subscribers.status = 'accepted' server-side
  // (private.cipher_require_beta) and the tables have no direct client
  // access at all, so a non-beta account cannot read or write channels
  // even with a modified client. The UI gate below (accepted cache +
  // 'channels' feature flag) only decides whether entry points show.
  // Channel posts are broadcast content stored server-readable (like
  // announcements/stories), not E2E; media sits in the private
  // cipher-channels bucket, readable by accepted beta only.

  /** UI gate for every Channels entry point. Server re-checks on
   *  every RPC; this only hides the feature from non-beta users. */
  fun formattingVisible(context: Context): Boolean =
    cachedBetaOptedIn(context) && isFeatureEnabled(context, "formatting")

  fun channelsVisible(context: Context): Boolean =
    cachedBetaOptedIn(context) && isFeatureEnabled(context, "channels")

  /** Drop the stale beta cache after a beta gate that survived the
   *  forced session refresh + fresh-JWT retry in [rest] (8.38.31):
   *  the fresh identity really is not accepted, so Channels hides
   *  instead of showing a misleading connection error. Other cached
   *  flags and all local data are preserved. Never call this for a
   *  stale-token beta gate or a dead/transient session. */
  fun clearBetaCache(context: Context) {
    cacheBetaState(context, "none",
      cachedFeatureFlags(context) - setOf("channels", "business_channels"))
  }

  /** Channels load found the session dead even after the forced
   *  refresh in [rest] (8.38.31): reuse the original session-ended
   *  dialog + re-login activity instead of a connection error.
   *  Local data and the beta cache are preserved -- only the dead
   *  local session is cleared by [onPrimarySessionEnded], which is
   *  also a no-op if a parallel list already handled it. */
  fun onChannelsSessionExpired(context: Context) {
    onSessionExpired(context)
  }

  /** UI gate for Business Channels entry points (Settings > Business
   *  hub row, customer catalog row). Same accepted-beta + flag
   *  pattern; every business-channel RPC re-checks accepted-beta
   *  server-side (migration 202612190005), so this only hides UI. */
  fun businessChannelsVisible(context: Context): Boolean =
    channelsVisible(context) && isFeatureEnabled(context, "business_channels")

  data class CipherChannel(
    val id: String, val handle: String, val name: String,
    val description: String?, val avatarPath: String?, val status: String,
    val ownerId: String, val ownerName: String?,
    val ownerVerified: Boolean, val ownerOfficialLabel: Boolean,
    val isMine: Boolean, val followerCount: Long, val following: Boolean,
    val notify: Boolean, val lastPostAtMillis: Long, val createdAtMillis: Long,
    // Owner or appointed admin (can post / manage / see insights).
    val isAdmin: Boolean = false, val adminCount: Long = 1,
    // Business link (migration 202612190005): set only while the
    // linked business profile is active. isBusinessVerified is the
    // admin-granted verified-business flag, distinct from the blue
    // badge (ownerVerified) and the official label.
    val isBusinessChannel: Boolean = false,
    val businessOwnerId: String? = null,
    val businessName: String? = null,
    val businessCategory: String? = null,
    val isBusinessVerified: Boolean = false,
    // Updates-row preview + unread (migration 202612190008).
    val lastPostPreview: String? = null, val lastPostKind: String? = null,
    val unreadCount: Long = 0,
    val reactionsEnabled: Boolean = true,
    val allowedReactions: List<String> =
      listOf("👍", "❤️", "😂", "😮", "😢", "🙏"),
    // WhatsApp-style reaction mode (migration 202612220001):
    // "any" | "default" (only the six above) | "none".
    val reactionsMode: String = "default"
  )

  /** Settings > Business channel state (cipher_business_my_channel). */
  data class CipherBusinessChannelState(
    val hasBusiness: Boolean, val businessName: String?,
    val isBusinessVerified: Boolean, val channel: CipherChannel?
  )

  /**
   * A channel member as clients may see them. PRIVACY: display name +
   * avatar ONLY — no user id, username, phone, email, or contact
   * field exists here or in the server payload. [refId] is an opaque
   * follow/admin row reference used only to promote/remove admins.
   */
  data class CipherChannelMember(
    val refId: String?, val displayName: String?, val avatarPath: String?,
    val badge: String?, val isContact: Boolean, val isYou: Boolean
  )

  data class CipherChannelInfo(
    val channel: CipherChannel, val mediaCount: Long, val linksCount: Long,
    // Admin-only; null for followers.
    val accountsReached30d: Long?, val netFollows30d: Long?
  )

  data class CipherChannelReaction(val emoji: String, val count: Long)
  data class CipherChannelPollOption(val id: String, val text: String, val votes: Long)

  data class CipherChannelPost(
    val id: String, val channelId: String, val kind: String,
    val body: String?, val mediaPath: String?, val mediaMime: String?,
    val mediaSize: Long, val viewCount: Long, val createdAtMillis: Long,
    val forwardCount: Long = 0,
    val reactions: List<CipherChannelReaction>, val myReaction: String?,
    val pollOptions: List<CipherChannelPollOption>, val myVote: String?,
    // Quiz: correct option position, server-revealed to the owner and
    // to followers only after they answer. Null otherwise.
    val quizCorrectPosition: Int? = null,
    // Question: response count is owner-only (null for followers);
    // myResponse / myResponseOwnerReply are the caller's own only.
    val responseCount: Long? = null,
    val myResponse: String? = null,
    val myResponseOwnerReply: String? = null
  )

  /**
   * One question response as the channel owner may see it. PRIVACY:
   * display name + avatar ONLY — the server RPC returns no user id,
   * username, email, phone, or contact field, and this type has no
   * field that could carry one. Never add one.
   */
  data class CipherQuestionResponse(
    val id: String, val displayName: String?, val avatarPath: String?,
    val body: String, val starred: Boolean, val isContact: Boolean,
    val ownerReply: String?, val ownerReplyAtMillis: Long,
    val createdAtMillis: Long, val updatedAtMillis: Long
  )

  data class CipherQuestionResponses(
    val total: Long, val allCount: Long, val contactsCount: Long,
    val repliedCount: Long, val starredCount: Long,
    val responses: List<CipherQuestionResponse>
  )

  private fun channelFromJson(row: JSONObject) = CipherChannel(
    id = row.optString("id"), handle = row.optString("handle"),
    name = row.optString("name"), description = row.optStringOrNull("description"),
    avatarPath = row.optStringOrNull("avatar_path"),
    status = row.optString("status").ifBlank { "active" },
    ownerId = row.optString("owner_id"),
    ownerName = row.optStringOrNull("owner_name"),
    ownerVerified = row.optBoolean("owner_is_verified"),
    ownerOfficialLabel = row.optBoolean("owner_is_official_label"),
    isMine = row.optBoolean("is_mine"),
    followerCount = row.optLong("follower_count"),
    following = row.optBoolean("following"), notify = row.optBoolean("notify"),
    lastPostAtMillis = parseInstantMillis(row.optStringOrNull("last_post_at")),
    createdAtMillis = parseInstantMillis(row.optStringOrNull("created_at")),
    isAdmin = row.optBoolean("is_admin"), adminCount = row.optLong("admin_count", 1),
    isBusinessChannel = row.optBoolean("is_business_channel"),
    businessOwnerId = row.optStringOrNull("business_owner_id"),
    businessName = row.optStringOrNull("business_name"),
    businessCategory = row.optStringOrNull("business_category"),
    isBusinessVerified = row.optBoolean("is_business_verified"),
    lastPostPreview = row.optStringOrNull("last_post_preview"),
    lastPostKind = row.optStringOrNull("last_post_kind"),
    unreadCount = row.optLong("unread_count"),
    reactionsEnabled = row.optBoolean("reactions_enabled", true),
    allowedReactions = row.optStringOrNull("allowed_reactions")
      ?.split(",")?.filter { it.isNotBlank() }
      ?.takeIf { it.isNotEmpty() }
      ?: listOf("👍", "❤️", "😂", "😮", "😢", "🙏"),
    reactionsMode = row.optStringOrNull("reactions_mode")
      ?.takeIf { it == "any" || it == "default" || it == "none" }
      ?: if (row.optBoolean("reactions_enabled", true)) "default"
         else "none"
  )

  private fun channelMemberFromJson(row: JSONObject) = CipherChannelMember(
    refId = row.optStringOrNull("ref_id"),
    displayName = row.optStringOrNull("display_name"),
    avatarPath = row.optStringOrNull("avatar_path"),
    badge = row.optStringOrNull("badge"),
    isContact = row.optBoolean("is_contact"),
    isYou = row.optBoolean("is_you")
  )

  private fun channelMembersFromJson(text: String): List<CipherChannelMember> {
    val arr = JSONArray(text)
    return (0 until arr.length()).mapNotNull { i ->
      arr.optJSONObject(i)?.let { channelMemberFromJson(it) }
    }
  }

  private fun channelPostFromJson(row: JSONObject): CipherChannelPost {
    val reactions = row.optJSONArray("reactions") ?: JSONArray()
    val options = row.optJSONArray("poll_options") ?: JSONArray()
    return CipherChannelPost(
      id = row.optString("id"), channelId = row.optString("channel_id"),
      kind = row.optString("kind"), body = row.optStringOrNull("body"),
      mediaPath = row.optStringOrNull("media_path"),
      mediaMime = row.optStringOrNull("media_mime"),
      mediaSize = row.optLong("media_size"), viewCount = row.optLong("view_count"),
      forwardCount = row.optLong("forward_count"),
      createdAtMillis = parseInstantMillis(row.optStringOrNull("created_at")),
      reactions = (0 until reactions.length()).mapNotNull { i ->
        reactions.optJSONObject(i)?.let {
          CipherChannelReaction(it.optString("emoji"), it.optLong("count"))
        }
      },
      myReaction = row.optStringOrNull("my_reaction"),
      pollOptions = (0 until options.length()).mapNotNull { i ->
        options.optJSONObject(i)?.let {
          CipherChannelPollOption(it.optString("id"), it.optString("text"), it.optLong("votes"))
        }
      },
      myVote = row.optStringOrNull("my_vote"),
      quizCorrectPosition = if (row.isNull("quiz_correct_position")) null
        else row.optInt("quiz_correct_position"),
      responseCount = if (row.isNull("response_count")) null
        else row.optLong("response_count"),
      myResponse = row.optStringOrNull("my_response"),
      myResponseOwnerReply = row.optStringOrNull("my_response_owner_reply")
    )
  }

  private fun questionResponseFromJson(row: JSONObject) = CipherQuestionResponse(
    id = row.optString("id"),
    displayName = row.optStringOrNull("display_name"),
    avatarPath = row.optStringOrNull("avatar_path"),
    body = row.optString("body"),
    starred = row.optBoolean("starred"),
    isContact = row.optBoolean("is_contact"),
    ownerReply = row.optStringOrNull("owner_reply"),
    ownerReplyAtMillis = parseInstantMillis(row.optStringOrNull("owner_reply_at")),
    createdAtMillis = parseInstantMillis(row.optStringOrNull("created_at")),
    updatedAtMillis = parseInstantMillis(row.optStringOrNull("updated_at"))
  )

  private fun channelListFromJson(text: String): List<CipherChannel> {
    val arr = JSONArray(text)
    return (0 until arr.length()).mapNotNull { i ->
      arr.optJSONObject(i)?.let { channelFromJson(it) }
    }
  }

  suspend fun myChannels(context: Context): List<CipherChannel> =
    channelListFromJson(rest(context, "POST", "/rest/v1/rpc/cipher_my_channels", "{}"))

  suspend fun discoverChannels(
    context: Context, query: String? = null, limit: Int = 50, offset: Int = 0
  ): List<CipherChannel> = channelListFromJson(rest(
    context, "POST", "/rest/v1/rpc/cipher_discover_channels",
    JSONObject().put("p_query", query?.ifBlank { null } ?: JSONObject.NULL)
      .put("p_limit", limit).put("p_offset", offset).toString()))

  suspend fun createChannel(
    context: Context, handle: String, name: String, description: String?
  ): CipherChannel = channelFromJson(JSONObject(rest(
    context, "POST", "/rest/v1/rpc/cipher_create_channel",
    JSONObject().put("p_handle", handle.trim().lowercase())
      .put("p_name", name.trim())
      .put("p_description", description?.trim()?.ifBlank { null } ?: JSONObject.NULL)
      .toString())))

  // ---- Business Channels (Beta-only, migration 202612190005) ----
  // One existing channel linked to the caller's business profile;
  // posting/following/reactions/views/mute/discover/deep link are
  // the ordinary channel RPCs above. All of these require accepted
  // beta server-side, exactly like every other channel RPC.

  suspend fun businessMyChannel(context: Context): CipherBusinessChannelState {
    val row = JSONObject(rest(context, "POST",
      "/rest/v1/rpc/cipher_business_my_channel", "{}"))
    return CipherBusinessChannelState(
      hasBusiness = row.optBoolean("has_business"),
      businessName = row.optStringOrNull("business_name"),
      isBusinessVerified = row.optBoolean("is_business_verified"),
      channel = row.optJSONObject("channel")?.let { channelFromJson(it) }
    )
  }

  /** Create the business channel; blank name/description default to
   *  the business profile's server-side. */
  suspend fun createBusinessChannel(
    context: Context, handle: String, name: String?, description: String?
  ): CipherChannel = channelFromJson(JSONObject(rest(
    context, "POST", "/rest/v1/rpc/cipher_business_create_channel",
    JSONObject().put("p_handle", handle.trim().lowercase())
      .put("p_name", name?.trim()?.ifBlank { null } ?: JSONObject.NULL)
      .put("p_description", description?.trim()?.ifBlank { null } ?: JSONObject.NULL)
      .toString())))

  /** Link an existing own channel as the business channel. */
  suspend fun linkBusinessChannel(
    context: Context, channelId: String
  ): CipherChannel = channelFromJson(JSONObject(rest(
    context, "POST", "/rest/v1/rpc/cipher_business_link_channel",
    JSONObject().put("p_channel_id", channelId).toString())))

  suspend fun unlinkBusinessChannel(context: Context) {
    rest(context, "POST", "/rest/v1/rpc/cipher_business_unlink_channel", "{}")
  }

  /** Customer view: channel linked to a business, or null (none,
   *  inactive business, suspended for non-admins, or removed). */
  suspend fun businessChannelFor(
    context: Context, businessOwnerId: String
  ): CipherChannel? {
    val text = rest(context, "POST", "/rest/v1/rpc/cipher_business_get_channel",
      JSONObject().put("p_business_owner_id", businessOwnerId).toString())
    if (text.isBlank() || text.trim() == "null") return null
    return channelFromJson(JSONObject(text))
  }

  suspend fun updateChannel(
    context: Context, channelId: String, name: String, description: String?,
    avatarPath: String? = null
  ): CipherChannel = channelFromJson(JSONObject(rest(
    context, "POST", "/rest/v1/rpc/cipher_update_channel",
    JSONObject().put("p_channel_id", channelId).put("p_name", name.trim())
      .put("p_description", description?.trim()?.ifBlank { null } ?: JSONObject.NULL)
      .put("p_avatar_path", avatarPath ?: JSONObject.NULL)
      .toString())))

  suspend fun deleteChannel(context: Context, channelId: String) {
    rest(context, "POST", "/rest/v1/rpc/cipher_delete_channel",
      JSONObject().put("p_channel_id", channelId).toString())
  }

  suspend fun followChannel(context: Context, channelId: String): CipherChannel =
    channelFromJson(JSONObject(rest(context, "POST",
      "/rest/v1/rpc/cipher_follow_channel",
      JSONObject().put("p_channel_id", channelId).toString())))

  suspend fun unfollowChannel(context: Context, channelId: String) {
    rest(context, "POST", "/rest/v1/rpc/cipher_unfollow_channel",
      JSONObject().put("p_channel_id", channelId).toString())
  }

  /** Owner/admin reaction mode: "any" | "default" | "none"
   *  (WhatsApp channel settings). Server-enforced for every
   *  follower in the react RPC and a table trigger. */
  suspend fun setChannelReactionMode(
    context: Context, channelId: String, mode: String
  ): CipherChannel = channelFromJson(JSONObject(rest(context, "POST",
    "/rest/v1/rpc/cipher_set_channel_reaction_mode",
    JSONObject().put("p_channel_id", channelId).put("p_mode", mode)
      .toString())))

  /** Legacy owner/admin reaction settings; the server maps
   *  enabled/disabled onto default/none. Kept for older callers. */
  suspend fun setChannelReactions(
    context: Context, channelId: String, enabled: Boolean,
    emojis: List<String>
  ): CipherChannel = channelFromJson(JSONObject(rest(context, "POST",
    "/rest/v1/rpc/cipher_set_channel_reactions",
    JSONObject().put("p_channel_id", channelId).put("p_enabled", enabled)
      .put("p_emojis", emojis.joinToString(",")).toString())))

  suspend fun setChannelNotify(context: Context, channelId: String, notify: Boolean) {
    rest(context, "POST", "/rest/v1/rpc/cipher_set_channel_notify",
      JSONObject().put("p_channel_id", channelId).put("p_notify", notify).toString())
  }

  suspend fun channelPosts(
    context: Context, channelId: String, beforeMillis: Long? = null,
    limit: Int = 50, query: String? = null
  ): List<CipherChannelPost> {
    val arr = JSONArray(rest(context, "POST",
      "/rest/v1/rpc/cipher_list_channel_posts",
      JSONObject().put("p_channel_id", channelId)
        .put("p_before", beforeMillis?.let {
          java.time.Instant.ofEpochMilli(it).toString()
        } ?: JSONObject.NULL)
        .put("p_limit", limit)
        .put("p_query", query?.trim()?.ifBlank { null } ?: JSONObject.NULL)
        .toString()))
    return (0 until arr.length()).mapNotNull { i ->
      arr.optJSONObject(i)?.let { channelPostFromJson(it) }
    }
  }

  /** Upload post media to the private cipher-channels bucket under
   *  {my_uid}/{channel_id}/... (storage RLS: accepted beta, own folder).
   *  Returns the object path for cipher_create_channel_post. */
  suspend fun uploadChannelMedia(
    context: Context, channelId: String, bytes: ByteArray, mime: String
  ): String {
    val uid = client(context).session?.userId
      ?: throw IllegalStateException("Not signed in")
    val ext = when (mime) {
      "image/png" -> "png"; "image/webp" -> "webp"; "image/gif" -> "gif"
      "video/quicktime" -> "mov"; "video/webm" -> "webm"
      "video/mp4" -> "mp4"; else -> "jpg"
    }
    val path = "$uid/$channelId/${UUID.randomUUID()}.$ext"
    withSessionRetry(context) { token ->
      withContext(Dispatchers.IO) {
        val request = Request.Builder()
          .url("${CipherSupabaseConfig.url}/storage/v1/object/cipher-channels/$path")
          .header("apikey", CipherSupabaseConfig.publishableKey)
          .header("Authorization", "Bearer $token")
          .header("Content-Type", mime)
          .post(bytes.toRequestBody(mime.toMediaType()))
          .build()
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) {
            throw CipherSupabaseException(response.code, response.body?.string().orEmpty())
          }
        }
      }
    }
    return path
  }

  /** Download channel media (private bucket: token required, server
   *  allows accepted beta only). */
  suspend fun downloadChannelMedia(context: Context, mediaPath: String): ByteArray {
    require(mediaPath.matches(Regex("[A-Za-z0-9._/-]+")) && !mediaPath.contains("..")) {
      "Invalid channel media path"
    }
    return withSessionRetry(context) { token ->
      withContext(Dispatchers.IO) {
        val request = Request.Builder()
          .url("${CipherSupabaseConfig.url}/storage/v1/object/cipher-channels/$mediaPath")
          .header("apikey", CipherSupabaseConfig.publishableKey)
          .header("Authorization", "Bearer $token")
          .build()
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) {
            throw CipherSupabaseException(response.code, response.body?.string().orEmpty())
          }
          response.body?.bytes() ?: throw IllegalStateException("Empty channel media")
        }
      }
    }
  }

  /** kind: text | photo | video | poll | quiz | question. Quiz takes
   *  pollOptions + quizCorrectPosition (0-based). Question takes body. */
  suspend fun createChannelPost(
    context: Context, channelId: String, kind: String, body: String?,
    mediaPath: String? = null, mediaMime: String? = null,
    mediaSize: Long? = null, pollOptions: List<String>? = null,
    quizCorrectPosition: Int? = null
  ): CipherChannelPost = channelPostFromJson(JSONObject(rest(
    context, "POST", "/rest/v1/rpc/cipher_create_channel_post",
    JSONObject().put("p_channel_id", channelId).put("p_kind", kind)
      .put("p_body", body?.trim()?.ifBlank { null } ?: JSONObject.NULL)
      .put("p_media_path", mediaPath ?: JSONObject.NULL)
      .put("p_media_mime", mediaMime ?: JSONObject.NULL)
      .put("p_media_size", mediaSize ?: JSONObject.NULL)
      .put("p_poll_options", pollOptions?.let { JSONArray(it) } ?: JSONObject.NULL)
      .put("p_client_post_id", UUID.randomUUID().toString())
      .put("p_quiz_correct_position", quizCorrectPosition ?: JSONObject.NULL)
      .toString())))

  suspend fun deleteChannelPost(context: Context, postId: String) {
    rest(context, "POST", "/rest/v1/rpc/cipher_delete_channel_post",
      JSONObject().put("p_post_id", postId).toString())
  }

  suspend fun reactChannelPost(
    context: Context, postId: String, emoji: String?
  ): CipherChannelPost = channelPostFromJson(JSONObject(rest(
    context, "POST", "/rest/v1/rpc/cipher_react_channel_post",
    JSONObject().put("p_post_id", postId)
      .put("p_emoji", emoji ?: JSONObject.NULL).toString())))

  suspend fun voteChannelPoll(
    context: Context, postId: String, optionId: String
  ): CipherChannelPost = channelPostFromJson(JSONObject(rest(
    context, "POST", "/rest/v1/rpc/cipher_vote_channel_poll",
    JSONObject().put("p_post_id", postId).put("p_option_id", optionId).toString())))

  suspend fun markChannelPostsViewed(context: Context, postIds: List<String>) {
    if (postIds.isEmpty()) return
    rest(context, "POST", "/rest/v1/rpc/cipher_mark_channel_posts_viewed",
      JSONObject().put("p_post_ids", JSONArray(postIds)).toString())
  }

  suspend fun reportChannel(
    context: Context, channelId: String, postId: String?, reason: String
  ) {
    rest(context, "POST", "/rest/v1/rpc/cipher_report_channel",
      JSONObject().put("p_channel_id", channelId)
        .put("p_post_id", postId ?: JSONObject.NULL)
        .put("p_reason", reason.trim()).toString())
  }

  // ---- Question posts (server: answer = follower-only own answer;
  // list/star/reply = channel-owner only, display name + avatar only) ----

  suspend fun answerChannelQuestion(
    context: Context, postId: String, body: String
  ): CipherChannelPost = channelPostFromJson(JSONObject(rest(
    context, "POST", "/rest/v1/rpc/cipher_answer_channel_question",
    JSONObject().put("p_post_id", postId).put("p_body", body.trim()).toString())))

  suspend fun deleteChannelQuestionResponse(
    context: Context, postId: String
  ): CipherChannelPost = channelPostFromJson(JSONObject(rest(
    context, "POST", "/rest/v1/rpc/cipher_delete_channel_question_response",
    JSONObject().put("p_post_id", postId).toString())))

  /** Owner only. filter: all | contacts | replied | starred. */
  suspend fun listChannelQuestionResponses(
    context: Context, postId: String, filter: String = "all",
    query: String? = null, limit: Int = 100, offset: Int = 0
  ): CipherQuestionResponses {
    val row = JSONObject(rest(context, "POST",
      "/rest/v1/rpc/cipher_list_channel_question_responses",
      JSONObject().put("p_post_id", postId).put("p_filter", filter)
        .put("p_query", query?.trim()?.ifBlank { null } ?: JSONObject.NULL)
        .put("p_limit", limit).put("p_offset", offset).toString()))
    val counts = row.optJSONObject("counts") ?: JSONObject()
    val arr = row.optJSONArray("responses") ?: JSONArray()
    return CipherQuestionResponses(
      total = row.optLong("total"),
      allCount = counts.optLong("all"),
      contactsCount = counts.optLong("contacts"),
      repliedCount = counts.optLong("replied"),
      starredCount = counts.optLong("starred"),
      responses = (0 until arr.length()).mapNotNull { i ->
        arr.optJSONObject(i)?.let { questionResponseFromJson(it) }
      }
    )
  }

  suspend fun starChannelQuestionResponse(
    context: Context, responseId: String, starred: Boolean
  ): CipherQuestionResponse = questionResponseFromJson(JSONObject(rest(
    context, "POST", "/rest/v1/rpc/cipher_star_channel_question_response",
    JSONObject().put("p_response_id", responseId)
      .put("p_starred", starred).toString())))

  /** Owner reply to a response; null/blank clears it. */
  suspend fun replyChannelQuestionResponse(
    context: Context, responseId: String, body: String?
  ): CipherQuestionResponse = questionResponseFromJson(JSONObject(rest(
    context, "POST", "/rest/v1/rpc/cipher_reply_channel_question_response",
    JSONObject().put("p_response_id", responseId)
      .put("p_body", body?.trim()?.ifBlank { null } ?: JSONObject.NULL)
      .toString())))

  /** Avatar bytes for a response row (path already masked server-side
   *  by the responder's avatar_visibility; null path = initial). */
  suspend fun downloadAvatarBytes(avatarPath: String): ByteArray? {
    val url = avatarPublicUrl(avatarPath) ?: return null
    return withContext(Dispatchers.IO) {
      runCatching {
        http.newCall(Request.Builder().url(url).get().build()).execute().use { r ->
          if (r.isSuccessful) r.body?.bytes() else null
        }
      }.getOrNull()
    }
  }

  // ---- Channel info / members / admins (masked name + avatar only) ----

  /** Deep link cipher://channel/<id> target. Server gates accepted
   *  beta + suspended visibility; throws for everyone else. */
  suspend fun getChannel(context: Context, channelId: String): CipherChannel =
    channelFromJson(JSONObject(rest(context, "POST",
      "/rest/v1/rpc/cipher_get_channel",
      JSONObject().put("p_channel_id", channelId)
        .put("p_handle", JSONObject.NULL).toString())))

  fun channelDeepLink(channelId: String): String = "cipher://channel/$channelId"

  suspend fun forwardChannelPost(
    context: Context, postId: String
  ): CipherChannelPost = channelPostFromJson(JSONObject(rest(
    context, "POST", "/rest/v1/rpc/cipher_forward_channel_post",
    JSONObject().put("p_post_id", postId).toString())))

  suspend fun channelInfo(context: Context, channelId: String): CipherChannelInfo {
    val row = JSONObject(rest(context, "POST",
      "/rest/v1/rpc/cipher_get_channel_info",
      JSONObject().put("p_channel_id", channelId).toString()))
    val insights = row.optJSONObject("insights")
    return CipherChannelInfo(
      channel = channelFromJson(row.getJSONObject("channel")),
      mediaCount = row.optLong("media_count"),
      linksCount = row.optLong("links_count"),
      accountsReached30d = insights?.optLong("accounts_reached_30d"),
      netFollows30d = insights?.optLong("net_follows_30d")
    )
  }

  suspend fun channelAdmins(
    context: Context, channelId: String, query: String? = null
  ): List<CipherChannelMember> = channelMembersFromJson(rest(
    context, "POST", "/rest/v1/rpc/cipher_list_channel_admins",
    JSONObject().put("p_channel_id", channelId)
      .put("p_query", query?.trim()?.ifBlank { null } ?: JSONObject.NULL)
      .toString()))

  /** Visible followers only (caller's contacts + admins, own row
   *  excluded server-side) plus the total follower count. */
  suspend fun channelFollowers(
    context: Context, channelId: String, query: String? = null
  ): Pair<Long, List<CipherChannelMember>> {
    val row = JSONObject(rest(context, "POST",
      "/rest/v1/rpc/cipher_list_channel_followers",
      JSONObject().put("p_channel_id", channelId)
        .put("p_query", query?.trim()?.ifBlank { null } ?: JSONObject.NULL)
        .put("p_limit", 200).put("p_offset", 0).toString()))
    return row.optLong("follower_count") to
      channelMembersFromJson((row.optJSONArray("followers") ?: JSONArray()).toString())
  }

  /** Owner promotes a follower by opaque follow-row reference. */
  suspend fun addChannelAdmin(
    context: Context, channelId: String, followRefId: String
  ): List<CipherChannelMember> = channelMembersFromJson(rest(
    context, "POST", "/rest/v1/rpc/cipher_add_channel_admin",
    JSONObject().put("p_channel_id", channelId)
      .put("p_follow_ref_id", followRefId).toString()))

  suspend fun removeChannelAdmin(
    context: Context, channelId: String, adminRefId: String
  ): List<CipherChannelMember> = channelMembersFromJson(rest(
    context, "POST", "/rest/v1/rpc/cipher_remove_channel_admin",
    JSONObject().put("p_channel_id", channelId)
      .put("p_admin_ref_id", adminRefId).toString()))

  suspend fun dismissChannelAdmin(context: Context, channelId: String) {
    rest(context, "POST", "/rest/v1/rpc/cipher_dismiss_channel_admin",
      JSONObject().put("p_channel_id", channelId).toString())
  }

  suspend fun channelOwnerStats(context: Context, channelId: String): JSONObject =
    JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_channel_owner_stats",
      JSONObject().put("p_channel_id", channelId).toString()))

  /** Update own Cipher profile (display name + about). Username/badges are server-controlled. */
  suspend fun updateMyProfile(context: Context, displayName: String, about: String) {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    val body = JSONObject().put("display_name", displayName.trim()).put("about", about.trim())
    rest(context, "PATCH", "/rest/v1/cipher_profiles?user_id=eq.$uid", body.toString(), "return=minimal")
    nameCache.remove(uid)
    withContext(Dispatchers.IO) {
      val selfId = Recipient.self().id
      if (displayName.isNotBlank()) {
        SignalDatabase.recipients.setProfileName(selfId, ProfileName.fromParts(displayName.trim(), ""))
        runCatching { SignalDatabase.recipients.setSystemContactName(selfId, "") }
      }
      Recipient.self().live().refresh()
    }
  }

  // ---- Account security: Supabase Auth TOTP MFA (original screens) ----

  data class TotpEnrollment(val factorId: String, val uri: String, val secret: String)
  data class TwoFactorEntry(val id: Long, val name: String, val createdAtMillis: Long)

  private fun mfaPrefs(context: Context) =
    context.getSharedPreferences("cipher_mfa", Context.MODE_PRIVATE)

  /** Stable local Long id for a Supabase factor UUID (original UI uses Long). */
  private fun factorLocalId(context: Context, factorId: String): Long {
    val prefs = mfaPrefs(context)
    val existing = prefs.getLong("id_$factorId", 0L)
    if (existing != 0L) return existing
    val created = (factorId.hashCode().toLong() and 0x7fffffffL) + 1L
    prefs.edit().putLong("id_$factorId", created).putString("uuid_$created", factorId).apply()
    return created
  }

  suspend fun beginTotpEnrollment(context: Context): TotpEnrollment {
    val json = client(context).enrollTotp("Cipher authenticator")
    val factorId = json.getString("id")
    val totp = json.optJSONObject("totp") ?: JSONObject()
    mfaPrefs(context).edit().putString("pending_factor", factorId).apply()
    return TotpEnrollment(
      factorId = factorId,
      uri = totp.optString("uri"),
      secret = totp.optString("secret")
    )
  }

  /** Verify pending enrollment code; session rises to AAL2 on success. */
  suspend fun confirmTotpEnrollment(context: Context, code: String): Long {
    val factorId = mfaPrefs(context).getString("pending_factor", null)
      ?: throw IllegalStateException("No pending authenticator setup")
    val challenge = client(context).challengeFactor(factorId)
    client(context).verifyFactor(factorId, challenge.getString("id"), code)
    mfaPrefs(context).edit().remove("pending_factor").apply()
    return factorLocalId(context, factorId)
  }

  suspend fun listTwoFactorEntries(context: Context): List<TwoFactorEntry> {
    val factors = client(context).listFactors()
    val result = mutableListOf<TwoFactorEntry>()
    for (i in 0 until factors.length()) {
      val f = factors.getJSONObject(i)
      if (f.optString("status") != "verified") continue
      val factorId = f.getString("id")
      val localName = mfaPrefs(context).getString("name_$factorId", null)
      result.add(TwoFactorEntry(
        id = factorLocalId(context, factorId),
        name = localName ?: f.optString("friendly_name").ifBlank { "Authenticator" },
        createdAtMillis = parseInstantMillis(f.optString("created_at"))
      ))
    }
    return result
  }

  suspend fun removeTwoFactorEntry(context: Context, localId: Long) {
    val factorId = mfaPrefs(context).getString("uuid_$localId", null)
      ?: throw IllegalStateException("Unknown two-factor method")
    client(context).unenrollFactor(factorId)
    mfaPrefs(context).edit().remove("uuid_$localId").remove("id_$factorId")
      .remove("name_$factorId").apply()
  }

  fun renameTwoFactorEntry(context: Context, localId: Long, name: String) {
    val factorId = mfaPrefs(context).getString("uuid_$localId", null) ?: return
    mfaPrefs(context).edit().putString("name_$factorId", name.trim()).apply()
  }

  /** True when password sign-in succeeded at AAL1 but a verified TOTP factor exists. */
  suspend fun needsMfaStepUp(context: Context): Boolean {
    if (client(context).session == null) return false
    if (client(context).currentAal() == "aal2") return false
    val factors = runCatching { client(context).listFactors() }.getOrNull() ?: return false
    for (i in 0 until factors.length()) {
      if (factors.getJSONObject(i).optString("status") == "verified") return true
    }
    return false
  }

  suspend fun verifyMfaStepUp(context: Context, code: String) {
    val factors = client(context).listFactors()
    var factorId: String? = null
    for (i in 0 until factors.length()) {
      val f = factors.getJSONObject(i)
      if (f.optString("status") == "verified") { factorId = f.getString("id"); break }
    }
    val id = factorId ?: throw IllegalStateException("No authenticator enrolled")
    val challenge = client(context).challengeFactor(id)
    client(context).verifyFactor(id, challenge.getString("id"), code)
  }

  suspend fun changeAccountPassword(context: Context, newPassword: String) =
    client(context).updatePassword(newPassword)

  suspend fun changeAccountEmail(context: Context, newEmail: String) =
    client(context).updateEmail(newEmail)

  suspend fun signOutOtherSessions(context: Context) =
    client(context).signOutOtherSessions()


  /** Partial profile update from the real EditProfile screens (name/about/avatar). */
  suspend fun updateMyProfileFields(context: Context, displayName: String? = null, about: String? = null) {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    val body = JSONObject()
    if (displayName != null) body.put("display_name", displayName.trim())
    if (about != null) body.put("about", about.trim())
    if (body.length() == 0) return
    rest(context, "PATCH", "/rest/v1/cipher_profiles?user_id=eq.$uid", body.toString(), "return=minimal")
    nameCache.remove(uid)
    withContext(Dispatchers.IO) {
      val selfId = Recipient.self().id
      if (displayName != null) SignalDatabase.recipients.setProfileName(selfId, ProfileName.fromParts(displayName.trim(), ""))
      if (about != null) runCatching { SignalDatabase.recipients.setAbout(selfId, about.trim(), null) }
      Recipient.self().live().refresh()
    }
  }

  fun avatarPublicUrl(avatarPath: String?): String? =
    avatarPath?.ifBlank { null }?.let { "${CipherSupabaseConfig.url}/storage/v1/object/public/cipher-avatars/$it" }

  /** Download a server avatar and register it as the recipient's profile
   *  avatar. Writing the file alone is not enough: the original UI only
   *  renders it when profileAvatar is set in the recipient row, otherwise
   *  it falls back to the plain initial (the plain "C" bug). Official
   *  accounts fall back to the bundled Cipher logo when no photo is set. */
  fun syncRecipientAvatar(context: Context, recipientId: RecipientId, profile: JSONObject) {
    val isOfficial = profile.optBoolean("is_official")
    // Defense in depth: the server masks avatar_path in the visible view
    // and search, but a raw profile payload (contact-state / join-preview
    // members / realtime record) must never resurrect a "nobody" photo
    // after the masked mirror cleared it. Owner and official /
    // official-label accounts keep the server exception (always visible).
    val isSelf = profile.optStringOrNull("user_id") != null &&
      profile.optStringOrNull("user_id") == client(context).session?.userId
    val hiddenByPrivacy = profile.optStringOrNull("avatar_visibility") == "nobody" &&
      !isSelf && !isOfficial && !profile.optBoolean("is_official_label")
    val avatarPath = if (hiddenByPrivacy) null else profile.optStringOrNull("avatar_path")
    if (avatarPath == null && !isOfficial) {
      // Photo hidden by owner privacy (or removed): clear any cached copy
      // so chat list/header/profile/group/story stop showing it.
      if (profile.has("avatar_path") || hiddenByPrivacy) {
        runCatching {
          AvatarHelper.delete(context, recipientId)
          SignalDatabase.recipients.setProfileAvatar(recipientId, null, true)
          context.getSharedPreferences("cipher_avatar_sync", Context.MODE_PRIVATE)
            .edit().remove(recipientId.serialize()).apply()
          Recipient.resolved(recipientId).live().refresh()
        }
      }
      return
    }
    val cacheKey = avatarPath ?: "bundled-cipher-logo-v1"
    val prefs = context.getSharedPreferences("cipher_avatar_sync", Context.MODE_PRIVATE)
    if (prefs.getString(recipientId.serialize(), null) == cacheKey &&
      AvatarHelper.hasAvatar(context, recipientId)
    ) {
      runCatching { SignalDatabase.recipients.setProfileAvatar(recipientId, cacheKey, true) }
      return
    }
    val bytes = if (avatarPath != null) {
      avatarPublicUrl(avatarPath)?.let { url ->
        runCatching {
          http.newCall(Request.Builder().url(url).get().build()).execute().use { r ->
            if (r.isSuccessful) r.body?.bytes() else null
          }
        }.getOrNull()
      }
    } else {
      runCatching {
        val drawable = context.getDrawable(R.mipmap.ic_launcher) ?: return@runCatching null
        val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        ByteArrayOutputStream().use { out ->
          bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
          out.toByteArray()
        }
      }.getOrNull()
    }
    if (bytes == null || bytes.isEmpty()) return
    runCatching {
      AvatarHelper.setAvatar(context, recipientId, ByteArrayInputStream(bytes))
      SignalDatabase.recipients.setProfileAvatar(recipientId, cacheKey, true)
      Recipient.resolved(recipientId).live().refresh()
      prefs.edit().putString(recipientId.serialize(), cacheKey).apply()
    }
  }

  /** Upload avatar to the public cipher-avatars bucket, save avatar_path, mirror locally. */
  suspend fun uploadMyAvatar(context: Context, data: ByteArray, contentType: String?) {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    val ext = when {
      contentType?.contains("png") == true -> "png"
      contentType?.contains("webp") == true -> "webp"
      else -> "jpg"
    }
    val path = "$uid/avatar.$ext"
    withSessionRetry(context) { token ->
      withContext(Dispatchers.IO) {
        val request = Request.Builder()
          .url("${CipherSupabaseConfig.url}/storage/v1/object/cipher-avatars/$path")
          .header("apikey", CipherSupabaseConfig.publishableKey)
          .header("Authorization", "Bearer $token")
          .header("x-upsert", "true")
          .header("Content-Type", contentType ?: "image/jpeg")
          .post(data.toRequestBody((contentType ?: "image/jpeg").toMediaType()))
          .build()
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) throw CipherSupabaseException(response.code, response.body?.string().orEmpty())
        }
      }
    }
    withContext(Dispatchers.IO) {
      AvatarHelper.setAvatar(context, Recipient.self().id, ByteArrayInputStream(data))
      SignalDatabase.recipients.setProfileAvatar(Recipient.self().id, path, true)
      Recipient.self().live().refresh()
    }
    rest(context, "PATCH", "/rest/v1/cipher_profiles?user_id=eq.$uid",
      JSONObject().put("avatar_path", path).toString(), "return=minimal")
    backendPrefs(context).edit().putString("avatar_path", path).apply()
  }

  suspend fun clearMyAvatar(context: Context) {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    rest(context, "PATCH", "/rest/v1/cipher_profiles?user_id=eq.$uid",
      JSONObject().put("avatar_path", JSONObject.NULL).toString(), "return=minimal")
    withContext(Dispatchers.IO) {
      runCatching {
        AvatarHelper.delete(context, Recipient.self().id)
        SignalDatabase.recipients.setProfileAvatar(Recipient.self().id, null, true)
      }
      Recipient.self().live().refresh()
    }
    backendPrefs(context).edit().remove("avatar_path").apply()
  }

  fun backendPrefs(context: Context) =
    context.getSharedPreferences("cipher_backend", Context.MODE_PRIVATE)

  fun cachedUsername(context: Context): String? = backendPrefs(context).getString("cipher_username", null)?.ifBlank { null }
  @JvmStatic
  fun isSignedIn(context: Context): Boolean =
    runCatching { client(context).session != null }.getOrDefault(false)

  fun cachedOfficial(context: Context): Boolean = backendPrefs(context).getBoolean("is_official", false)
  fun cachedVerified(context: Context): Boolean = backendPrefs(context).getBoolean("is_verified", false)
  fun cachedAvatarPath(context: Context): String? = backendPrefs(context).getString("avatar_path", null)

  fun isValidUsername(username: String): Boolean =
    username.length in 3..32 && username.all { it.isLetterOrDigit() || it == '_' || it == '.' } &&
      username.first().isLetterOrDigit()

  private suspend fun syncProfileInternal(context: Context, displayName: String? = null, username: String? = null): JSONObject? {
    val profile = myProfile(context) ?: return null
    val display = displayName?.trim()?.ifBlank { null }
      ?: profile.optStringOrNull("display_name")
      ?: profile.optStringOrNull("username")
      ?: username?.trim()?.ifBlank { null }
    withContext(Dispatchers.IO) {
      val selfId = Recipient.self().id
      if (!display.isNullOrBlank()) {
        SignalDatabase.recipients.setProfileName(selfId, ProfileName.fromParts(display, ""))
        // The name the user chose on Cipher must show as-is; a stale system
        // contact name must not turn it into "Name (Cipher)" style labels.
        runCatching { SignalDatabase.recipients.setSystemContactName(selfId, "") }
      }
      profile.optStringOrNull("about")?.let {
        runCatching { SignalDatabase.recipients.setAbout(selfId, it, null) }
      }
      val fullUsername = fullUsername(profile)
      runCatching { SignalDatabase.recipients.setUsername(selfId, fullUsername) }
      runCatching {
        SignalStore.account.username = fullUsername
        if (!fullUsername.isNullOrBlank()) {
          SignalStore.uiHints.markHasDismissedSetUpUsernameBanner()
        }
      }
      // Original Note to Self: self must look like a registered original
      // contact (registered + profile sharing) or the original picker
      // query hides it, and its thread must exist unarchived.
      runCatching {
        client(context).session?.userId?.let { uid ->
          SignalDatabase.recipients.markRegistered(selfId, ServiceId.ACI.parseOrThrow(uid))
        }
        SignalDatabase.recipients.setProfileSharing(selfId, true)
        val selfThreadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.self())
        SignalDatabase.threads.unarchiveConversation(selfThreadId)
      }
      markVerified(context, selfId, false)
      markOfficial(context, selfId, false)
      Recipient.self().live().refresh()
    }
    // Beta status may have been decided by an admin or changed on another device;
    // keep the update-channel cache current with the profile sync.
    runCatching { refreshBetaStatus(context) }
    backendPrefs(context).edit()
      .putBoolean("is_official", profile.optBoolean("is_official"))
      .putBoolean("is_verified", profile.optBoolean("is_verified"))
      .putBoolean("is_banned", profile.optBoolean("is_banned"))
      .putString("cipher_username", fullUsername(profile))
      .putString("avatar_path", profile.optStringOrNull("avatar_path"))
      .apply()
    // Avatar down-sync into the original recipient profile avatar.
    runCatching {
      withContext(Dispatchers.IO) { syncRecipientAvatar(context, Recipient.self().id, profile) }
    }
    return profile
  }

  private var lastSyncAt = 0L

  /** Lightweight resync on cold start / Main / settings resume (throttled).
   *  Serialized with Realtime-triggered sync so a websocket event and the
   *  fallback poll can never insert the same server message twice. */
  suspend fun syncProfile(context: Context, force: Boolean = false) {
    val mirrored = realtimeSyncMutex.withLock { syncProfileLocked(context, force) }
    if (!mirrored) return
    // Housekeeping after the mirror, outside the message lane lock, so a
    // slow prekey/contact/resend pass cannot delay the next message.
    runCatching { checkDeviceRevoked(context) }
    runCatching { processResendRequests(context) }
    runCatching { replenishPrekeysIfLow(context) }
    runCatching { syncCipherContacts(context) }
  }

  @Volatile private var lastDeviceStatusCheckAt = 0L

  /** Linked device: notice revocation promptly (5-minute throttle) and
   *  sign out locally; the server already refuses its sends/envelopes. */
  private suspend fun checkDeviceRevoked(context: Context) {
    val myDevice = myDeviceId(context)
    if (myDevice <= PRIMARY_DEVICE_ID) return
    val now = System.currentTimeMillis()
    if (now - lastDeviceStatusCheckAt < 5 * 60_000) return
    lastDeviceStatusCheckAt = now
    val status = JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_my_device_status",
      JSONObject().put("p_device_id", myDevice).toString())).optString("status")
    if (status == "revoked" || status == "unknown") {
      context.getSharedPreferences("cipher_backend", Context.MODE_PRIVATE)
        .edit().putBoolean("device_revoked_notice", true).commit()
      runCatching { client(context).signOut() }
      clearLocalCipherState(context)
    }
  }

  private suspend fun syncProfileLocked(context: Context, force: Boolean = false): Boolean {
    if (!CipherMode.isCipherAccount() && client(context).session == null) return false
    // Not yet linked: no message sync until the primary approves the QR
    // (Settings > Linked devices shows it). Syncing now would request
    // history resends for a device that has no session yet.
    if (isPendingLink(context)) return false
    val now = System.currentTimeMillis()
    // The fallback loop runs every 30s; a 60s throttle silently halved it
    // and, because lastSyncAt was stamped before the work, one failed
    // mirror suppressed the next two polls as well. Stamp only on success.
    if (!force && now - lastSyncAt < 25_000) return false
    val profile = syncProfileInternal(context)
    if (profile?.optBoolean("is_banned") == true) {
      // Admin ban (8.38.32): original session-ended login, local
      // data preserved, instead of a silently hanging banned session.
      if (!explicitSignOutInProgress) {
        onPrimarySessionEnded(context, "banned")
      }
      throw IllegalStateException("الحساب ده محظور من إدارة Cipher")
    }
    // Messages first: prekey/contact/resend housekeeping must never sit
    // in front of the mirror that makes new bubbles visible.
    mirrorConversations(context, listConversations(context), authoritative = true)
    lastSyncAt = System.currentTimeMillis()
    return true
  }

  @Volatile private var notificationLoopStarted = false

  // ---------------------------------------------------------- Realtime sync
  // Supabase Realtime (postgres_changes over websocket, authorized by the
  // same RLS SELECT policies as REST) triggers the existing idempotent
  // mirror/sync immediately, so group/direct messages, edits, pins/unpins,
  // poll votes, receipts and stories appear in the original UI near-
  // instantly while the app process is alive and a conversation is open.
  // The 30s poll below stays as fallback for dropped sockets / missed
  // events; a catch-up sync also runs on every (re)join. True killed-app
  // push still needs FCM, which is not configured.
  private val realtimeSyncMutex = Mutex()
  private val realtimeLock = Any()
  @Volatile private var realtimeSocket: WebSocket? = null
  @Volatile private var realtimeUserId: String? = null
  @Volatile private var realtimeToken: String? = null
  @Volatile private var realtimeConnected = false
  @Volatile private var realtimeJoinSentAt = 0L
  @Volatile private var realtimeLastMessageAt = 0L
  @Volatile private var realtimeBackoffMs = 1_000L
  @Volatile private var connectivityCallbackRegistered = false
  private val peerPresence = mutableMapOf<String, Pair<Boolean, Long>>()

  /** Last known presence for a peer (online, lastSeenMillis), if seen. */
  fun peerPresence(userId: String): Pair<Boolean, Long>? =
    synchronized(peerPresence) { peerPresence[userId] }

  /** Heartbeat to cipher_presence so peers/server know this device is
   *  reachable; last_seen is stamped server-side. Best-effort. */
  fun touchPresenceAsync(context: Context, online: Boolean) {
    val appContext = context.applicationContext
    if (client(appContext).session == null) return
    Thread {
      runCatching {
        runBlocking {
          rest(appContext, "POST", "/rest/v1/rpc/cipher_touch_presence",
            JSONObject().put("p_online", online).toString())
        }
      }
    }.apply { isDaemon = true; name = "cipher-presence" }.start()
  }

  /** Foreground warm-up: connectivity watcher + presence + catch-up sync +
   *  conversation/token prefetch, so the first message after opening the
   *  app does not pay cold-start costs or wait on a dead socket. */
  @Volatile private var foregroundSyncScheduledAt = 0L

  @JvmStatic
  fun onForeground(context: Context) {
    val appContext = context.applicationContext
    // Permanent session: foreground always wakes the keeper, even
    // when the sync warm-up below coalesces this resume away.
    requestSessionKeeperCheck(appContext)
    registerConnectivityCallback(appContext)
    // Startup: the original local chat list must render before any Cipher
    // network/sync/profile/story/presence work competes for the database
    // and main thread. Defer and coalesce repeated resumes into one pass.
    val now = System.currentTimeMillis()
    synchronized(realtimeLock) {
      if (now - foregroundSyncScheduledAt < 10_000) return
      foregroundSyncScheduledAt = now
    }
    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
      startNotificationSync(appContext)
      touchPresenceAsync(appContext, online = true)
      if (client(appContext).session == null) return@postDelayed
      if (System.currentTimeMillis() - lastSyncAt > 10_000 || !realtimeConnected) {
        scheduleRealtimeSync(appContext, stories = true)
      }
      Thread {
        runCatching {
          runBlocking {
            runCatching { client(appContext).validAccessToken() }
            if (conversationCache.isEmpty()) runCatching { listConversations(appContext) }
          }
        }
      }.apply { isDaemon = true; name = "cipher-warmup" }.start()
    }, 900)
  }

  private fun registerConnectivityCallback(context: Context) {
    if (connectivityCallbackRegistered) return
    connectivityCallbackRegistered = true
    val appContext = context.applicationContext
    runCatching {
      val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return
      cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onConnectivityRestored(appContext)
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
          if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            onConnectivityRestored(appContext)
          }
        }
        override fun onLost(network: Network) {
          // Network gone: the socket is dead even if OkHttp has not
          // noticed yet. Close it so reconnect starts clean on return.
          realtimeConnected = false
          runCatching { realtimeSocket?.close(1011, "network lost") }
          realtimeSocket = null
        }
      })
    }
  }

  private fun onConnectivityRestored(context: Context) {
    // Network is back: refresh/retry now, not after the backoff.
    requestSessionKeeperCheck(context)
    realtimeBackoffMs = 1_000L
    touchPresenceAsync(context, online = true)
    // Half-open socket (join never answered / silent for over a minute):
    // kill it so the realtime loop reconnects immediately.
    val now = System.currentTimeMillis()
    val stale = realtimeSocket != null &&
      ((!realtimeConnected && now - realtimeJoinSentAt > 10_000) ||
        (realtimeConnected && now - realtimeLastMessageAt > 70_000))
    if (stale) {
      realtimeConnected = false
      runCatching { realtimeSocket?.close(1011, "stale socket") }
      realtimeSocket = null
    }
    if (client(context).session != null) {
      scheduleRealtimeSync(context, stories = true)
    }
  }
  @Volatile private var realtimeSyncPending = false
  @Volatile private var realtimeStoriesPending = false
  @Volatile private var realtimeStickersPending = false
  @Volatile private var realtimeSyncRunning = false
  @Volatile private var conversationCache: Map<String, Conversation> = emptyMap()
  private val realtimeTargetConvIds = mutableSetOf<String>()
  @Volatile private var tombstoneMessages: Set<String> = emptySet()
  @Volatile private var tombstoneStories: Set<String> = emptySet()
  @Volatile private var clearCutoffs: Map<String, Long> = emptyMap()
  @Volatile private var tombstonesFetchedAt = 0L

  private fun localTombstones(context: Context) =
    context.getSharedPreferences("cipher_deleted_items", Context.MODE_PRIVATE)

  private fun isTombstoned(context: Context, kind: String, itemId: String): Boolean =
    localTombstones(context).getBoolean("$kind:$itemId", false) ||
      (kind == "message" && itemId in tombstoneMessages) ||
      (kind == "story" && itemId in tombstoneStories)

  private fun clearCutoff(context: Context, convId: String): Long = maxOf(
    clearCutoffs[convId] ?: 0L,
    localTombstones(context).getLong("conversation_clear:$convId", 0L)
  )

  /** Persist a delete-for-me tombstone locally (committed) and on the
   *  server (per-user RLS row), so sync/realtime/relogin/reinstall can
   *  never resurrect the item. Fire-and-forget server push; the local
   *  tombstone is authoritative on this device immediately and the
   *  server row is re-pushed on the next refresh if it failed. */
  private fun addTombstone(
    context: Context, kind: String, itemId: String,
    conversationId: String? = null, deletedAtMillis: Long = System.currentTimeMillis()
  ) {
    val prefs = localTombstones(context)
    val editor = prefs.edit()
    if (kind == "conversation_clear") {
      if (deletedAtMillis > prefs.getLong("conversation_clear:$itemId", 0L)) {
        editor.putLong("conversation_clear:$itemId", deletedAtMillis)
      }
    } else {
      editor.putBoolean("$kind:$itemId", true)
    }
    editor.commit()
    when (kind) {
      "message" -> tombstoneMessages = tombstoneMessages + itemId
      "story" -> tombstoneStories = tombstoneStories + itemId
      "conversation_clear" -> clearCutoffs = clearCutoffs + (itemId to deletedAtMillis)
    }
    val uid = client(context).session?.userId ?: return
    CoroutineScope(Dispatchers.IO).launch {
      runCatching {
        rest(context, "POST",
          "/rest/v1/cipher_deleted_items?on_conflict=user_id,item_kind,item_id",
          JSONArray().put(JSONObject()
            .put("user_id", uid).put("item_kind", kind).put("item_id", itemId)
            .put("conversation_id", conversationId ?: JSONObject.NULL)
            .put("deleted_at", java.time.Instant.ofEpochMilli(deletedAtMillis).toString())
          ).toString(),
          "resolution=merge-duplicates,return=minimal")
      }
    }
  }

  private suspend fun refreshTombstones(context: Context, force: Boolean = false) {
    if (!force && System.currentTimeMillis() - tombstonesFetchedAt < 10_000) return
    val uid = client(context).session?.userId ?: return
    val rows = runCatching {
      JSONArray(rest(context, "GET",
        "/rest/v1/cipher_deleted_items?user_id=eq.$uid&select=item_kind,item_id,conversation_id,deleted_at&limit=10000", null))
    }.getOrNull() ?: return
    val messages = mutableSetOf<String>()
    val stories = mutableSetOf<String>()
    val clears = mutableMapOf<String, Long>()
    val editor = localTombstones(context).edit()
    for (i in 0 until rows.length()) {
      val row = rows.getJSONObject(i)
      val kind = row.optString("item_kind")
      val itemId = row.optString("item_id")
      when (kind) {
        "message" -> { messages.add(itemId); editor.putBoolean("message:$itemId", true) }
        "story" -> { stories.add(itemId); editor.putBoolean("story:$itemId", true) }
        "conversation_clear" -> {
          val at = parseInstantMillis(row.optString("deleted_at"))
          clears[itemId] = maxOf(clears[itemId] ?: 0L, at)
          editor.putLong("conversation_clear:$itemId", at)
        }
      }
    }
    editor.commit()
    tombstoneMessages = messages
    tombstoneStories = stories
    clearCutoffs = clears
    tombstonesFetchedAt = System.currentTimeMillis()
    // Re-push local tombstones the server does not have yet (offline delete).
    val local = localTombstones(context).all
    for ((key, value) in local) {
      val parts = key.split(":", limit = 2)
      if (parts.size != 2) continue
      val (kind, itemId) = parts
      val onServer = when (kind) {
        "message" -> itemId in messages
        "story" -> itemId in stories
        "conversation_clear" -> itemId in clears
        else -> true
      }
      if (!onServer) {
        addTombstone(context, kind, itemId,
          deletedAtMillis = (value as? Long) ?: System.currentTimeMillis())
      }
    }
  }
  @Volatile private var realtimeFullPending = false
  @Volatile private var realtimeResendPending = false

  private val realtimeTables = listOf(
    "cipher_messages", "cipher_message_receipts", "cipher_conversations",
    "cipher_conversation_members", "cipher_stories", "cipher_story_views",
    "cipher_message_resend_requests", "cipher_profiles",
    "cipher_group_bans", "cipher_group_join_requests", "cipher_typing",
    "cipher_supporter_badges", "cipher_sticker_packs", "cipher_stickers", "cipher_sticker_installs",
    "cipher_deleted_items", "cipher_presence",
    "cipher_contacts", "cipher_message_requests", "cipher_blocks",
    "cipher_group_notices", "cipher_message_tombstones",
    "cipher_call_signals", "cipher_group_member_events",
    "cipher_primary_sessions", "cipher_login_requests"
  )

  // Slow lanes (stories / sticker heal / badges) run on their own thread
  // and mutex: a 13-sticker APNG heal must never sit in front of a new
  // message in the serialized message lane (the delayed-arrival bug).
  private val backgroundSyncMutex = Mutex()
  @Volatile private var backgroundStoriesPending = false
  @Volatile private var backgroundStickersPending = false
  @Volatile private var backgroundSyncRunning = false

  private fun scheduleBackgroundSync(context: Context, stories: Boolean, stickers: Boolean) {
    val appContext = context.applicationContext
    synchronized(realtimeLock) {
      if (stories) backgroundStoriesPending = true
      if (stickers) backgroundStickersPending = true
      if (backgroundSyncRunning) return
      backgroundSyncRunning = true
    }
    Thread {
      var done = false
      while (!done) {
        var doStories = false
        var doStickers = false
        synchronized(realtimeLock) {
          if (!backgroundStoriesPending && !backgroundStickersPending) {
            backgroundSyncRunning = false
            done = true
          } else {
            doStories = backgroundStoriesPending
            backgroundStoriesPending = false
            doStickers = backgroundStickersPending
            backgroundStickersPending = false
          }
        }
        if (done) break
        runBlocking {
          backgroundSyncMutex.withLock {
            if (client(appContext).session != null) {
              if (doStories) runCatching { syncStories(appContext, force = true) }
              if (doStickers) runCatching { syncCipherStickerPacks(appContext) }
            }
          }
        }
      }
    }.apply { isDaemon = true; name = "cipher-background-sync" }.start()
  }

  /** Coalesce bursts of websocket events into one serialized sync; events
   *  arriving mid-sync mark a follow-up pass instead of racing it. */
  private fun scheduleRealtimeSync(
    context: Context, stories: Boolean,
    conversationId: String? = null, resendOnly: Boolean = false,
    stickers: Boolean = false
  ) {
    val appContext = context.applicationContext
    synchronized(realtimeLock) {
      realtimeSyncPending = true
      if (stories) realtimeStoriesPending = true
      if (stickers) realtimeStickersPending = true
      if (resendOnly) realtimeResendPending = true
      if (!conversationId.isNullOrBlank()) realtimeTargetConvIds.add(conversationId)
      else if (!stories && !resendOnly && !stickers) realtimeFullPending = true
      if (realtimeSyncRunning) return
      realtimeSyncRunning = true
    }
    Thread {
      // Tiny coalesce only: a burst in one chat becomes one targeted pass,
      // the message itself is never held behind a full mirror.
      Thread.sleep(30)
      var done = false
      while (!done) {
        var doStories = false
        var doStickers = false
        var doFull = false
        var doResend = false
        var targets: List<String> = emptyList()
        synchronized(realtimeLock) {
          if (!realtimeSyncPending) {
            realtimeSyncRunning = false
            done = true
          } else {
            realtimeSyncPending = false
            doStories = realtimeStoriesPending
            realtimeStoriesPending = false
            doStickers = realtimeStickersPending
            realtimeStickersPending = false
            doFull = realtimeFullPending
            realtimeFullPending = false
            doResend = realtimeResendPending
            realtimeResendPending = false
            targets = realtimeTargetConvIds.toList()
            realtimeTargetConvIds.clear()
          }
        }
        if (done) break
        runBlocking {
          realtimeSyncMutex.withLock {
            if (client(appContext).session != null) {
              if (doResend) runCatching { processResendRequests(appContext) }
              // Targeted fast path: a message/receipt event syncs only its
              // own conversation (latest 40 rows), never every chat, never
              // resend-request processing, never profile/contact housekeeping.
              var targetedOk = targets.isNotEmpty()
              if (targets.any { conversationCache[it] == null }) {
                runCatching { listConversations(appContext) }
              }
              for (convId in targets) {
                val conv = conversationCache[convId]
                val threadId = appContext
                  .getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
                  .all.entries.firstOrNull { it.key.startsWith("thread_") && it.value == convId }
                  ?.key?.removePrefix("thread_")?.toLongOrNull()
                if (conv == null || threadId == null) { targetedOk = false; break }
                val ok = runCatching {
                  syncConversationMessages(appContext, conv, threadId, fast = true)
                  withContext(Dispatchers.IO) {
                    SignalDatabase.threads.update(threadId, true, false)
                    SignalDatabase.rawDatabase.execSQL(
                      "UPDATE thread SET meaningful_messages = 1, archived = 0 WHERE _id = ? AND (meaningful_messages = 0 OR archived = 1)",
                      arrayOf<Any>(threadId)
                    )
                  }
                }.isSuccess
                if (!ok) { targetedOk = false; break }
              }
              if (doFull || (targets.isNotEmpty() && !targetedOk)) {
                // Full conversation mirror runs on its own lane: it is
                // the slowest pass (list + mirror every chat) and used
                // to hold realtimeSyncMutex while new targeted messages
                // queued behind it. A message for a brand-new thread
                // still lands via the mirror's own sync; messages for
                // known threads no longer wait for it.
                scheduleFullMirror(appContext)
              }
              if (doFull) {
                Thread {
                  runCatching { runBlocking { syncSupporterBadges(appContext) } }
                }.apply { isDaemon = true; name = "cipher-badge-sync" }.start()
              }
              // Stories and sticker publish/heal work update live on the
              // background lane, never blocking new-message visibility.
              if (doStories || doStickers) {
                scheduleBackgroundSync(appContext, doStories, doStickers)
              }
              lastSyncAt = System.currentTimeMillis()
            }
          }
        }
      }
    }.apply { isDaemon = true; name = "cipher-realtime-sync" }.start()
  }

  private val fullMirrorMutex = Mutex()
  @Volatile private var fullMirrorPending = false
  @Volatile private var fullMirrorRunning = false

  private fun scheduleFullMirror(context: Context) {
    val appContext = context.applicationContext
    synchronized(realtimeLock) {
      fullMirrorPending = true
      if (fullMirrorRunning) return
      fullMirrorRunning = true
    }
    Thread {
      var done = false
      while (!done) {
        synchronized(realtimeLock) {
          if (!fullMirrorPending) {
            fullMirrorRunning = false
            done = true
          } else {
            fullMirrorPending = false
          }
        }
        if (done) break
        runBlocking {
          fullMirrorMutex.withLock {
            if (client(appContext).session != null) {
              val mirrored = runCatching {
                mirrorConversations(appContext, listConversations(appContext), authoritative = true)
              }
              if (mirrored.isFailure) {
                Thread.sleep(1_000)
                runCatching {
                  mirrorConversations(appContext, listConversations(appContext), authoritative = true)
                }
              }
              lastSyncAt = System.currentTimeMillis()
            }
          }
        }
      }
    }.apply { isDaemon = true; name = "cipher-full-mirror" }.start()
  }

  private fun stopRealtime() {
    realtimeConnected = false
    realtimeUserId = null
    runCatching { realtimeSocket?.close(1000, "account change") }
    realtimeSocket = null
  }

  private fun startRealtimeSync(context: Context) {
    val appContext = context.applicationContext
    Thread {
      Thread.sleep(700)
      var lastHeartbeatAt = 0L
      var heartbeatRef = 0
      while (true) {
        val session = client(appContext).session
        if (session == null) {
          if (realtimeSocket != null) stopRealtime()
          Thread.sleep(2_000)
          continue
        }
        val socket = realtimeSocket
        if (socket != null && realtimeUserId == session.userId) {
          // Watchdog: a socket whose join was never answered, or that has
          // been silent through several heartbeats, is half-open dead.
          // Close it so the loop reconnects instead of waiting forever
          // (the "online but nothing arrives / first message delayed" bug).
          val nowMs = System.currentTimeMillis()
          val stale = (!realtimeConnected && nowMs - realtimeJoinSentAt > 12_000) ||
            (realtimeConnected && realtimeLastMessageAt > 0 &&
              nowMs - realtimeLastMessageAt > 70_000)
          if (stale) {
            stopRealtime()
            Thread.sleep(500)
            continue
          }
          // Heartbeat keeps the Phoenix channel alive; refresh the JWT
          // before expiry and hand the new token to the channel.
          val now = System.currentTimeMillis()
          if (now - lastHeartbeatAt >= 25_000) {
            lastHeartbeatAt = now
            heartbeatRef++
            val sent = runCatching {
              socket.send(
                JSONObject().put("topic", "phoenix").put("event", "heartbeat")
                  .put("payload", JSONObject()).put("ref", "hb-$heartbeatRef").toString()
              )
            }.getOrDefault(false)
            if (!sent) {
              stopRealtime()
              Thread.sleep(500)
              continue
            }
          }
          // Push the current JWT whenever it rotated (keeper timer,
          // 401/403 helper, foreground) or is inside the proactive
          // 5-minute window. A transient refresh failure keeps the
          // socket and the session and retries next loop; only a
          // definitive revocation ends the session (8.38.32).
          val liveSession = client(appContext).session
          if (liveSession != null &&
            (liveSession.accessToken != realtimeToken ||
              liveSession.expiresAtEpochSeconds in 1..(now / 1000 + 300))
          ) {
            try {
              val refreshed = runBlocking {
                client(appContext).refreshSession()
              }
              if (refreshed.accessToken != realtimeToken) {
                realtimeToken = refreshed.accessToken
                runCatching {
                  socket.send(
                    JSONObject().put("topic", "realtime:cipher-live")
                      .put("event", "access_token")
                      .put("payload", JSONObject()
                        .put("access_token", refreshed.accessToken))
                      .put("ref", "token-$heartbeatRef").toString()
                  )
                }
              }
            } catch (e: CipherSessionExpiredException) {
              onSessionExpired(appContext)
              stopRealtime()
            } catch (e: Exception) {
              // Offline/5xx: keep socket, session and last data.
              requestSessionKeeperCheck(appContext)
            }
          }
          if (realtimeConnected) realtimeBackoffMs = 1_000L
          Thread.sleep(1_000)
          continue
        }
        if (socket != null) stopRealtime()
        // (Re)connect with the signed-in user's JWT; RLS decides which
        // rows this socket may see, exactly like REST.
        val token = try {
          runBlocking { client(appContext).validAccessToken() }
        } catch (e: CipherSessionExpiredException) {
          // Definitive revocation: original login, not a reconnect
          // loop hanging on a dead session forever.
          onSessionExpired(appContext)
          Thread.sleep(5_000L)
          continue
        } catch (e: Exception) {
          null
        }
        if (token == null) {
          // Transient: keep session + last data, backoff reconnect.
          Thread.sleep(realtimeBackoffMs)
          realtimeBackoffMs = (realtimeBackoffMs * 2).coerceAtMost(5_000L)
          continue
        }
        val wsUrl = CipherSupabaseConfig.url.replaceFirst("https://", "wss://") +
          "/realtime/v1/websocket?apikey=" + CipherSupabaseConfig.publishableKey + "&vsn=1.0.0"
        val changes = JSONArray()
        for (table in realtimeTables) {
          changes.put(
            JSONObject().put("event", "*").put("schema", "public").put("table", table)
          )
        }
        val joinPayload = JSONObject()
          .put("topic", "realtime:cipher-live")
          .put("event", "phx_join")
          .put(
            "payload",
            JSONObject()
              .put(
                "config",
                JSONObject()
                  .put("broadcast", JSONObject().put("self", false))
                  .put("presence", JSONObject().put("key", ""))
                  .put("postgres_changes", changes)
              )
              .put("access_token", token)
          )
          .put("ref", "1")
          .put("join_ref", "1")
        realtimeUserId = session.userId
        realtimeToken = token
        realtimeJoinSentAt = System.currentTimeMillis()
        realtimeLastMessageAt = realtimeJoinSentAt
        lastHeartbeatAt = System.currentTimeMillis()
        val wsHttp = http.newBuilder().pingInterval(20, TimeUnit.SECONDS).build()
        realtimeSocket = wsHttp.newWebSocket(
          Request.Builder().url(wsUrl).build(),
          object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
              realtimeLastMessageAt = System.currentTimeMillis()
              webSocket.send(joinPayload.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
              realtimeLastMessageAt = System.currentTimeMillis()
              val json = runCatching { JSONObject(text) }.getOrNull() ?: return
              when (json.optString("event")) {
                "phx_reply" -> {
                  val status = json.optJSONObject("payload")?.optString("status")
                  if (status == "ok" && json.optString("ref") == "1") {
                    realtimeConnected = true
                    // Catch up anything missed while disconnected,
                    // including a call offer that rang while offline.
                    CipherCallSignaling.fetchAndDispatchAsync(appContext)
                    scheduleRealtimeSync(appContext, stories = true, stickers = true)
                  } else if (status == "error") {
                    realtimeConnected = false
                    runCatching { webSocket.close(1011, "join error") }
                  }
                }
                "postgres_changes" -> {
                  val data = json.optJSONObject("payload")?.optJSONObject("data")
                  val table = data?.optString("table").orEmpty()
                  if (table == "cipher_primary_sessions" || table == "cipher_login_requests") {
                    checkPrimarySessionAsync(appContext, force = true)
                    return
                  }
                  if (table == "cipher_call_signals") {
                    val rec = data?.optJSONObject("record")
                    val toUser = rec?.optString("to_user").orEmpty()
                    if (toUser.isBlank() || toUser == client(appContext).session?.userId) {
                      CipherCallSignaling.fetchAndDispatchAsync(appContext)
                    }
                    return
                  }
                  if (table == "cipher_typing") {
                    handleTypingEvent(appContext, data?.optJSONObject("record"))
                    return
                  }
                  if (table == "cipher_presence") {
                    val rec = data?.optJSONObject("record")
                    val peerId = rec?.optString("user_id").orEmpty()
                    if (peerId.isNotBlank()) {
                      synchronized(peerPresence) {
                        peerPresence[peerId] = (rec?.optBoolean("online") == true) to
                          parseInstantMillis(rec?.optString("last_seen_at").orEmpty())
                      }
                    }
                    return
                  }
                  if (table == "cipher_profiles") {
                    // Name/avatar/badge change: materialize immediately so
                    // an open chat header/profile updates in place and a
                    // first-open unsaved person never stays "null".
                    val rec = data?.optJSONObject("record")
                    val peerId = rec?.optString("user_id").orEmpty()
                    if (rec != null && peerId.isNotBlank() &&
                      peerId != client(appContext).session?.userId) {
                      nameCache.remove(peerId)
                      Thread {
                        runCatching {
                          val known = runCatching {
                            SignalDatabase.recipients
                              .getByAci(ServiceId.ACI.parseOrThrow(peerId)).isPresent
                          }.getOrDefault(false)
                          if (known || rec.optBoolean("is_official") ||
                            rec.optBoolean("is_official_label")) {
                            // Refetch through the masked view: the realtime
                            // record carries raw avatar_path and must not
                            // bypass profile-photo privacy.
                            val masked = runBlocking {
                              runCatching {
                                val arr = JSONArray(rest(appContext, "GET",
                                  "/rest/v1/cipher_profiles_visible?user_id=eq.$peerId&select=user_id,username,discriminator,display_name,about,avatar_path,avatar_visibility,is_official,is_verified,verified_expires_at,is_official_label,is_banned", null))
                                if (arr.length() > 0) arr.getJSONObject(0) else null
                              }.getOrNull()
                            }
                            // Explicit null (not remove): syncRecipientAvatar
                            // only clears the cached photo when avatar_path
                            // is present-but-null or visibility is nobody.
                            materializeProfileRecipient(appContext, masked ?: rec.apply {
                              put("avatar_path", JSONObject.NULL)
                            })
                          }
                        }
                      }.apply { isDaemon = true; name = "cipher-profile-event" }.start()
                    }
                    Thread {
                      runCatching { runBlocking { syncSupporterBadges(appContext) } }
                    }.apply { isDaemon = true; name = "cipher-badge-event" }.start()
                    // No full mirror for a profile row: the recipient
                    // materialization above updates name/avatar/badge
                    // in place; a full list+mirror here used to stall
                    // targeted message sync behind housekeeping.
                    return
                  }
                  if (table == "cipher_supporter_badges") {
                    Thread {
                      runCatching { runBlocking { syncSupporterBadges(appContext) } }
                    }.apply { isDaemon = true; name = "cipher-badge-event" }.start()
                    return
                  }
                  val record = data?.optJSONObject("record")
                    ?: data?.optJSONObject("old_record")
                  if (table == "cipher_conversation_members" ||
                    table == "cipher_conversations") {
                    synchronized(memberCacheLock) { memberCache.clear() }
                  }
                  when (table) {
                    "cipher_messages", "cipher_message_receipts" ->
                      scheduleRealtimeSync(
                        appContext, stories = false,
                        conversationId = record?.optString("conversation_id")
                          ?.takeIf { it.isNotBlank() }
                      )
                    "cipher_deleted_items" -> {
                      tombstonesFetchedAt = 0L
                      scheduleRealtimeSync(
                        appContext, stories = true,
                        conversationId = record?.optString("conversation_id")
                          ?.takeIf { it.isNotBlank() }
                      )
                    }
                    "cipher_message_resend_requests" ->
                      scheduleRealtimeSync(appContext, stories = false, resendOnly = true)
                    "cipher_stories", "cipher_story_views" ->
                      scheduleRealtimeSync(appContext, stories = true)
                    // Member-change system row: full authoritative sync
                    // (not the targeted message lane) so the event
                    // materializes with current membership/title and
                    // dedupes against removal notices in one pass.
                    "cipher_group_member_events" ->
                      scheduleRealtimeSync(appContext, stories = false)
                    "cipher_sticker_packs", "cipher_stickers",
                    "cipher_sticker_installs" ->
                      scheduleRealtimeSync(
                        appContext, stories = false, stickers = true
                      )
                    else -> scheduleRealtimeSync(appContext, stories = false)
                  }
                }
                "phx_error", "phx_close" -> {
                  realtimeConnected = false
                  runCatching { webSocket.close(1011, "channel error") }
                }
              }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
              if (realtimeSocket === webSocket) {
                realtimeSocket = null
                realtimeConnected = false
                realtimeBackoffMs = 1_000L
                // Catch up over REST now instead of waiting for the
                // reconnect + next poll to surface missed messages.
                scheduleRealtimeSync(appContext, stories = false)
              }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
              if (realtimeSocket === webSocket) {
                realtimeSocket = null
                realtimeConnected = false
                realtimeBackoffMs = 1_000L
                scheduleRealtimeSync(appContext, stories = false)
              }
            }
          }
        )
        Thread.sleep(realtimeBackoffMs)
        realtimeBackoffMs = (realtimeBackoffMs * 2).coerceAtMost(5_000L)
      }
    }.apply { isDaemon = true; name = "cipher-realtime" }.start()
  }

  /**
   * Keep Cipher in sync while the app process is alive: Realtime websocket
   * for near-instant delivery plus a 30s fallback poll, so new messages
   * and stories surface in the original UI and as original Android
   * notifications. Killed-app push: FCM data message (cipher_push) wakes
   * the app, which syncs and raises the same original notification; the
   * server sender drains cipher_push_outbox once the Firebase
   * service-account key is configured as a Supabase secret.
   */
  @JvmStatic
  fun startNotificationSync(context: Context) {
    if (notificationLoopStarted) return
    notificationLoopStarted = true
    val appContext = context.applicationContext
    registerFcmTokenAsync(appContext)
    registerConnectivityCallback(appContext)
    startRealtimeSync(appContext)
    Thread {
      // Let the first local frame/list win on cold start.
      Thread.sleep(2_500)
      while (true) {
        runCatching {
          if (client(appContext).session != null) {
            checkPrimarySessionAsync(appContext)
            touchPresenceAsync(appContext, online = true)
            // Message fallback FIRST: if the websocket died silently or
            // no sync landed recently, catch up now. Profile/story sync
            // used to run before this check, so a slow story pass could
            // push message catch-up a whole loop (or more) later.
            if (!realtimeConnected ||
              System.currentTimeMillis() - lastSyncAt > 15_000) {
              scheduleRealtimeSync(appContext, stories = false)
            }
            CipherCallSignaling.fetchAndDispatchAsync(appContext)
            runBlocking {
              runCatching { sweepPendingOutbox(appContext) }
            }
            scheduleBackgroundSync(appContext, stories = true, stickers = false)
            Thread {
              runCatching { runBlocking { syncProfile(appContext) } }
            }.apply { isDaemon = true; name = "cipher-profile-loop" }.start()
          }
        }
        Thread.sleep(10_000)
      }
    }.apply { isDaemon = true; name = "cipher-notification-sync" }.start()
  }

  /**
   * Register this device's FCM token on the Cipher server
   * (cipher_push_tokens, RLS own-rows). Best-effort and idempotent: a
   * missing Play services / token never blocks sync.
   */
  @JvmStatic
  fun registerFcmTokenAsync(context: Context, knownToken: String? = null) {
    val appContext = context.applicationContext
    Thread {
      runCatching {
        if (client(appContext).session == null) return@runCatching
        val token = knownToken?.ifBlank { null }
          ?: org.thoughtcrime.securesms.gcm.FcmUtil.getToken(appContext)
            .orElse(null)
          ?: return@runCatching
        val prefs = appContext.getSharedPreferences(
          "cipher_fcm", Context.MODE_PRIVATE)
        val uid = client(appContext).session?.userId ?: return@runCatching
        val stamp = "$uid:${token.hashCode()}"
        if (prefs.getString("registered", null) == stamp) return@runCatching
        runBlocking {
          client(appContext).registerPushToken(myDeviceId(appContext), "fcm", token)
        }
        prefs.edit().putString("registered", stamp).apply()
      }
    }.apply { isDaemon = true; name = "cipher-fcm-register" }.start()
  }

  /**
   * Killed-app FCM wake (data-only, no body): sync from the Cipher
   * server; the normal sync path raises the original notification for
   * the new message. Also refreshes the token registration.
   */
  @JvmStatic
  fun handleFcmPushAsync(context: Context, conversationId: String?, kind: String? = null) {
    val appContext = context.applicationContext
    Thread {
      runCatching {
        if (client(appContext).session == null) return@runCatching
        if (kind == "session_login" || kind == "session_revoked") {
          checkPrimarySessionAsync(appContext, force = true)
        }
        registerFcmTokenAsync(appContext)
        startNotificationSync(appContext)
        scheduleRealtimeSync(
          appContext, stories = kind == "story",
          conversationId = conversationId?.ifBlank { null })
      }
    }.apply { isDaemon = true; name = "cipher-fcm-push" }.start()
  }

  /**
   * Original-style Android notification for a newly synced Cipher item.
   *
   * Cipher messages never enter the original MessageNotifier state (they
   * are materialized straight into the local thread DB by sync), so this
   * builder must reproduce the original notification itself: MessagingStyle
   * with sender Person + avatar, per-recipient channel, shortcut/locus id,
   * privacy preference, and the original actions -- Reply (RemoteInput ->
   * RemoteReplyReceiver -> MessageSender -> IndividualSendJobV2 /
   * PushGroupSendJob, both intercepted by [handleOriginalSend], so a
   * notification reply is a real Cipher send), Mark as read and Mute
   * (MarkReadReceiver Cipher actions -> [handleNotificationMarkRead] /
   * [handleNotificationMute]). The same builder serves realtime, polling
   * and killed-app FCM wake, because FCM is data-only and funnels into the
   * same sync; dedupe is the seen-mapping plus [dedupeKey] here, and one
   * notification id per thread (original NotificationIds range) so a burst
   * accumulates in one MessagingStyle instead of stacking duplicates.
   */
  private fun notifyCipherItem(
    context: Context, notificationId: Int, title: String, text: String,
    threadId: Long? = null, recipientId: RecipientId? = null,
    senderName: String? = null, senderId: RecipientId? = null,
    isGroup: Boolean = false, canReply: Boolean = false,
    showMute: Boolean = true, timestamp: Long = System.currentTimeMillis(),
    dedupeKey: String? = null, localMessageId: Long? = null,
    storyRecipientId: RecipientId? = null, storyLocalId: Long? = null
  ) {
    runCatching {
      if (android.os.Build.VERSION.SDK_INT >= 33 &&
        androidx.core.content.ContextCompat.checkSelfPermission(
          context, android.Manifest.permission.POST_NOTIFICATIONS
        ) != android.content.pm.PackageManager.PERMISSION_GRANTED
      ) return
      // Chat already open: the original notifier suppresses its own
      // notification for the visible thread; do the same instead of
      // alerting over the conversation the user is reading.
      if (threadId != null &&
        AppDependencies.messageNotifier.visibleThread.orElse(null)?.threadId == threadId
      ) return
      if (!dedupeKey.isNullOrBlank()) {
        val notified = context.getSharedPreferences(
          "cipher_notified_messages", Context.MODE_PRIVATE)
        if (notified.contains(dedupeKey)) return
        val editor = notified.edit().putLong(dedupeKey, System.currentTimeMillis())
        if (notified.all.size > 500) {
          val cutoff = System.currentTimeMillis() - 7 * 24 * 60 * 60_000L
          for ((key, value) in notified.all) {
            if ((value as? Long ?: 0L) < cutoff) editor.remove(key)
          }
        }
        // Committed before notifying: realtime + FCM + poll racing the
        // same server message can never raise it twice.
        editor.commit()
      }
      val recipient = recipientId?.let {
        runCatching { Recipient.resolved(it) }.getOrNull()
      }
      val sender = senderId?.let {
        runCatching { Recipient.resolved(it) }.getOrNull()
      }
      val privacy = SignalStore.settings.messageNotificationsPrivacy
      val displayContact = privacy.isDisplayContact
      val displayMessage = privacy.isDisplayMessage
      val shownTitle = when {
        !displayContact ->
          context.getString(R.string.SingleRecipientNotificationBuilder_signal)
        title.isNotBlank() -> title
        else -> context.getString(R.string.SingleRecipientNotificationBuilder_signal)
      }
      val shownText = when {
        !displayMessage ->
          context.getString(R.string.SingleRecipientNotificationBuilder_new_message)
        text.isNotBlank() -> text
        else -> context.getString(R.string.SingleRecipientNotificationBuilder_new_message)
      }
      val shownSender = if (displayContact) {
        senderName?.takeIf { it.isNotBlank() } ?: shownTitle
      } else shownTitle
      val id = if (threadId != null) {
        NotificationIds.getNotificationIdForThread(ConversationId.forConversation(threadId))
      } else notificationId
      // Tap target: the exact conversation (1:1 / group / official) or
      // the exact story in the original viewer -- never the chat list.
      // The uniqueness data URI must stay on the original "custom://"
      // scheme (NotificationConversation.makeUniqueToPreventMerging):
      // a "cipher://" URI here is consumed by CipherDeepLinks in
      // MainActivity.handleDeepLinkIntent BEFORE
      // handleConversationIntent runs, which dropped the recipient /
      // thread extras and landed every tap on home. Likewise the
      // builder's CLEAR_TOP | NEW_TASK | SINGLE_TOP flags are kept
      // as built; overwriting them dropped SINGLE_TOP and recreated
      // MainActivity instead of reusing it via onNewIntent.
      val pendingFlags =
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      val pending = when {
        storyLocalId != null && storyLocalId > 0 && storyRecipientId != null -> {
          val storyRecipient = runCatching {
            Recipient.resolved(storyRecipientId)
          }.getOrNull()
          val storyIntent =
            org.thoughtcrime.securesms.stories.viewer.StoryViewerActivity
              .createIntent(
                context,
                org.thoughtcrime.securesms.stories.StoryViewerArgs(
                  recipientId = storyRecipientId,
                  isInHiddenStoryMode = storyRecipient?.shouldHideStory ?: false,
                  storyId = storyLocalId,
                  isFromNotification = true
                )
              ).apply {
                data = android.net.Uri.parse("custom://cipher-notification/$id/open")
              }
          // Same synthesized back stack as the original story
          // notification (NotificationConversation.getStoryPendingIntent):
          // viewer first, MainActivity underneath for Back.
          runCatching {
            androidx.core.app.TaskStackBuilder.create(context)
              .addNextIntentWithParentStack(storyIntent)
              .getPendingIntent(id, pendingFlags)
          }.getOrNull() ?: PendingIntent.getActivity(
            context, id,
            storyIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), pendingFlags)
        }
        threadId != null && threadId > 0 && recipientId != null -> {
          val intent = org.thoughtcrime.securesms.conversation.ConversationIntents
            .createBuilderSync(context, recipientId, threadId).build()
            .apply {
              data = android.net.Uri.parse("custom://cipher-notification/$id/open")
            }
          PendingIntent.getActivity(context, id, intent, pendingFlags)
        }
        else -> {
          // No resolvable chat/story (defensive only): original clear-top
          // home intent, still without a cipher:// data URI.
          val intent = org.thoughtcrime.securesms.MainActivity.clearTop(context)
            .apply {
              data = android.net.Uri.parse("custom://cipher-notification/$id/open")
            }
          PendingIntent.getActivity(context, id, intent, pendingFlags)
        }
      }
      // Avatar: conversation recipient (group photo / peer) as the large
      // icon, message author as the MessagingStyle Person, both through
      // the original contact-drawable path (photo or fallback initials).
      val largeIcon = if (displayContact) {
        runCatching { recipient?.getContactDrawable(context).toLargeBitmap(context) }
          .getOrNull()
      } else null
      val senderIcon = if (displayContact) {
        runCatching {
          (sender ?: recipient)?.getContactDrawable(context).toLargeBitmap(context)
        }.getOrNull()
      } else null
      val person = Person.Builder()
        .setName(shownSender)
        .setKey(senderId?.let { ConversationUtil.getShortcutId(it) }
          ?: recipientId?.let { ConversationUtil.getShortcutId(it) })
        .apply { senderIcon?.let { setIcon(IconCompat.createWithBitmap(it)) } }
        .build()
      // Accumulate into the notification already showing for this thread
      // (WhatsApp/original behaviour) instead of replacing it with only
      // the latest message.
      val style = runCatching {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
          as android.app.NotificationManager
        manager.activeNotifications.firstOrNull { it.id == id }?.notification?.let {
          NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it)
        }
      }.getOrNull() ?: NotificationCompat.MessagingStyle(
        Person.Builder()
          .setName(context.getString(R.string.SingleRecipientNotificationBuilder_you))
          .build()
      )
      style.setConversationTitle(if (isGroup && displayContact) shownTitle else null)
      style.isGroupConversation = isGroup
      style.addMessage(shownText, timestamp, person)
      while (style.messages.size > 25) style.messages.removeAt(0)
      val channelId = recipient?.notificationChannel
        ?: NotificationChannels.getInstance().messagesChannel
      val builder = NotificationCompat.Builder(context, channelId)
        .setSmallIcon(R.drawable.ic_notification)
        .setColor(androidx.core.content.ContextCompat.getColor(
          context, R.color.notification_background_ultramarine))
        .setContentTitle(shownTitle)
        .setContentText(
          if (isGroup && displayContact && displayMessage) "$shownSender: $shownText"
          else shownText)
        .setStyle(style)
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setPriority(SignalStore.settings.messageNotificationPriority)
        .setWhen(timestamp)
        .setShowWhen(true)
        .setNumber(style.messages.size)
        .setAutoCancel(true)
        .setContentIntent(pending)
      largeIcon?.let { builder.setLargeIcon(it) }
      if (recipientId != null) {
        val shortcutId = ConversationUtil.getShortcutId(recipientId)
        builder.setShortcutId(shortcutId)
        builder.setLocusId(androidx.core.content.LocusIdCompat(shortcutId))
        person.let { builder.addPerson(it) }
      }
      if (threadId != null && recipientId != null) {
        addCipherNotificationActions(
          context, builder, id, threadId, recipientId, recipient, canReply, showMute)
      }
      NotificationManagerCompat.from(context).notify(id, builder.build())
      // Mark the local bubble notified so the original MessageNotifier
      // state (unread + unnotified) does not later repost its own version
      // over this one -- same notification id, but without Mute and with
      // mark-read receipts that never reach the Cipher server.
      if (localMessageId != null && localMessageId > 0) {
        runCatching {
          SignalDatabase.messages.setNotifiedTimestamp(
            System.currentTimeMillis(), listOf(localMessageId))
        }
      }
    }
  }

  /** Cancel a thread's Cipher notification (new id + pre-8.38.7 id). */
  private fun cancelCipherThreadNotification(context: Context, threadId: Long) {
    runCatching {
      val manager = NotificationManagerCompat.from(context)
      manager.cancel(NotificationIds.getNotificationIdForThread(
        ConversationId.forConversation(threadId)))
      manager.cancel((threadId and 0x3fffffff).toInt())
    }
  }

  /** Reply / Mark as read / Mute, original icons and strings. */
  private fun addCipherNotificationActions(
    context: Context, builder: NotificationCompat.Builder, notificationId: Int,
    threadId: Long, recipientId: RecipientId, recipient: Recipient?,
    canReply: Boolean, showMute: Boolean
  ) {
    if (canReply) {
      val replyMethod = recipient?.let { ReplyMethod.forRecipient(it) }
        ?: ReplyMethod.SecureMessage
      val replyIntent = Intent(context, RemoteReplyReceiver::class.java)
        .setAction(RemoteReplyReceiver.REPLY_ACTION)
        .setData(android.net.Uri.parse("custom://cipher-notification/$notificationId/reply"))
        .putExtra(RemoteReplyReceiver.RECIPIENT_EXTRA, recipientId)
        .putExtra(RemoteReplyReceiver.REPLY_METHOD, replyMethod)
        .putExtra(RemoteReplyReceiver.EARLIEST_TIMESTAMP, System.currentTimeMillis())
        .putExtra(RemoteReplyReceiver.GROUP_STORY_ID_EXTRA, Long.MIN_VALUE)
      // Mutable: RemoteInput fills the typed reply into this intent.
      val replyPending = PendingIntent.getBroadcast(
        context, notificationId * 4 + 1, replyIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
      val label = context.getString(
        if (replyMethod == ReplyMethod.GroupMessage) R.string.MessageNotifier_reply
        else R.string.MessageNotifier_signal_message)
      builder.addAction(
        NotificationCompat.Action.Builder(
          R.drawable.symbol_reply_36,
          context.getString(R.string.MessageNotifier_reply), replyPending)
          .addRemoteInput(
            RemoteInput.Builder(DefaultMessageNotifier.EXTRA_REMOTE_REPLY)
              .setLabel(label).build())
          .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
          .setShowsUserInterface(false)
          .build())
    }
    val markReadIntent = Intent(context, MarkReadReceiver::class.java)
      .setAction(MarkReadReceiver.CIPHER_MARK_READ_ACTION)
      .setData(android.net.Uri.parse("custom://cipher-notification/$notificationId/mark-read"))
      .putExtra(MarkReadReceiver.CIPHER_THREAD_ID_EXTRA, threadId)
      .putExtra(MarkReadReceiver.CIPHER_RECIPIENT_ID_EXTRA, recipientId)
      .putExtra(MarkReadReceiver.NOTIFICATION_ID_EXTRA, notificationId)
    builder.addAction(
      NotificationCompat.Action.Builder(
        org.signal.core.ui.R.drawable.symbol_check_24,
        context.getString(R.string.MessageNotifier_mark_read),
        PendingIntent.getBroadcast(
          context, notificationId * 4 + 2, markReadIntent,
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
        .setShowsUserInterface(false)
        .build())
    if (showMute && recipient?.isMuted != true) {
      val muteIntent = Intent(context, MarkReadReceiver::class.java)
        .setAction(MarkReadReceiver.CIPHER_MUTE_ACTION)
        .setData(android.net.Uri.parse("custom://cipher-notification/$notificationId/mute"))
        .putExtra(MarkReadReceiver.CIPHER_THREAD_ID_EXTRA, threadId)
        .putExtra(MarkReadReceiver.CIPHER_RECIPIENT_ID_EXTRA, recipientId)
        .putExtra(MarkReadReceiver.NOTIFICATION_ID_EXTRA, notificationId)
      builder.addAction(
        NotificationCompat.Action.Builder(
          R.drawable.symbol_bell_slash_24,
          context.getString(R.string.ConversationListFragment_mute),
          PendingIntent.getBroadcast(
            context, notificationId * 4 + 3, muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
          .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MUTE)
          .setShowsUserInterface(false)
          .build())
    }
  }

  private fun conversationForThread(
    context: Context, threadId: Long, recipientId: RecipientId?
  ): Conversation? {
    val recipient = recipientId?.let {
      runCatching { Recipient.resolved(it) }.getOrNull()
    } ?: runCatching {
      SignalDatabase.threads.getRecipientForThreadId(threadId)
    }.getOrNull()
    val conversations = runBlocking {
      runCatching { cachedConversations(context) }.getOrDefault(emptyList())
    }
    if (recipient != null) {
      resolveConversationStrict(context, threadId, recipient, conversations)
        ?.let { return it }
    }
    val convId = context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
      .getString("thread_$threadId", null) ?: return null
    return conversations.firstOrNull { it.id == convId }
  }

  /** Notification "Mark as read": local read state + Cipher read receipts. */
  @JvmStatic
  fun handleNotificationMarkRead(
    context: Context, threadId: Long, recipientId: RecipientId?, notificationId: Int
  ) {
    val appContext = context.applicationContext
    Thread {
      runCatching {
        SignalDatabase.threads.setRead(threadId)
        NotificationManagerCompat.from(appContext).cancel(notificationId)
        AppDependencies.messageNotifier
          .removeStickyThread(ConversationId.forConversation(threadId))
        val conv = conversationForThread(appContext, threadId, recipientId)
        if (conv != null) {
          runBlocking { markReadReceiptsForThread(appContext, conv, threadId) }
        }
        AppDependencies.messageNotifier.updateNotification(appContext)
      }
    }.apply { isDaemon = true; name = "cipher-notification-mark-read" }.start()
  }

  /**
   * Notification "Mute": original recipient mute (the same flag the chat
   * list / sync notify check reads) for 8 hours, one of the original
   * MuteDialog durations; unmute stays in the original chat UI.
   */
  @JvmStatic
  fun handleNotificationMute(
    context: Context, threadId: Long, recipientId: RecipientId?, notificationId: Int
  ) {
    val appContext = context.applicationContext
    Thread {
      runCatching {
        val target = recipientId ?: SignalDatabase.threads
          .getRecipientForThreadId(threadId)?.id
        if (target != null) {
          SignalDatabase.recipients.setMuted(
            target, System.currentTimeMillis() + 8 * 60 * 60_000L)
        }
        NotificationManagerCompat.from(appContext).cancel(notificationId)
        AppDependencies.messageNotifier
          .removeStickyThread(ConversationId.forConversation(threadId))
        AppDependencies.messageNotifier.updateNotification(appContext)
      }
    }.apply { isDaemon = true; name = "cipher-notification-mute" }.start()
  }

  /** After a RemoteInput reply is enqueued: clear + read-receipt the thread. */
  @JvmStatic
  fun onNotificationReplySent(context: Context, threadId: Long) {
    val appContext = context.applicationContext
    val notificationId = NotificationIds.getNotificationIdForThread(
      ConversationId.forConversation(threadId))
    NotificationManagerCompat.from(appContext).cancel(notificationId)
    Thread {
      runCatching {
        val conv = conversationForThread(appContext, threadId, null)
        if (conv != null) {
          runBlocking { markReadReceiptsForThread(appContext, conv, threadId) }
        }
      }
    }.apply { isDaemon = true; name = "cipher-notification-reply-read" }.start()
  }

  /**
   * Defence in depth for RemoteReplyReceiver: a stale notification must
   * never reply into an official/no-reply direct chat, an announcement
   * group the user cannot post in, or a suspended/terminated group.
   * Unresolvable (Note to Self, non-Cipher) stays on the original path;
   * the send job and server enforce the same rules again.
   */
  @JvmStatic
  fun isNotificationReplyBlocked(context: Context, recipientId: RecipientId): Boolean {
    val appContext = context.applicationContext
    return runCatching {
      val recipient = Recipient.resolved(recipientId)
      val conversations = runBlocking { cachedConversations(appContext) }
      val conv = conversations.firstOrNull {
        recipientMatchesConversation(recipient, it)
      } ?: return@runCatching false
      !canReplyToConversation(appContext, conv)
    }.getOrDefault(false)
  }

  private fun canReplyToConversation(context: Context, conv: Conversation): Boolean {
    if (conv.readOnly || conv.isOfficial || conv.isOfficialLabel) return false
    if (conv.terminated || conv.suspendedPermanent ||
      conv.suspendedUntilMillis > System.currentTimeMillis()) return false
    if (conv.kind == "group" && conv.announcementOnly) {
      val uid = client(context).session?.userId
      return uid != null && (uid in conv.adminIds || uid == conv.createdBy)
    }
    return true
  }

  @JvmStatic
  fun syncProfileAsync(context: Context) {
    Thread { runCatching { runBlocking { syncProfile(context.applicationContext) } } }.start()
  }

  private suspend fun replenishPrekeysIfLow(context: Context) {
    val uid = client(context).session?.userId ?: return
    val devices = JSONArray(rest(context, "GET",
      "/rest/v1/cipher_devices?user_id=eq.$uid&device_id=eq.${myDeviceId(context)}&select=id", null))
    if (devices.length() == 0) return
    val deviceRef = devices.getJSONObject(0).getString("id")
    val remaining = JSONArray(rest(context, "GET",
      "/rest/v1/cipher_one_time_prekeys?device_ref=eq.$deviceRef&consumed_at=is.null&select=id&limit=100", null))
    if (remaining.length() >= 20) return
    val store = AppDependencies.protocolStore.aci()
    val prekeys = JSONArray()
    repeat(50) {
      val id = SecureRandom().nextInt(1_000_000) + 1
      val pair = ECKeyPair.generate()
      store.storePreKey(id, PreKeyRecord(id, pair))
      prekeys.put(JSONObject().put("device_ref", deviceRef).put("prekey_id", id)
        .put("public_key", b64(pair.publicKey.serialize())))
    }
    rest(context, "POST", "/rest/v1/cipher_one_time_prekeys?on_conflict=device_ref,prekey_id",
      prekeys.toString(), "resolution=ignore-duplicates,return=minimal")
  }

  /** Clear every local trace of the Cipher account (logout / account switch). */
  fun clearLocalCipherState(context: Context, keepSession: Boolean = false) {
    stopRealtime()
    // Account switch during provisioning: the primary claim was just made
    // for the NEW account and the pending profile is what the user just
    // typed; wiping either re-arms the pending-link guard / loses the
    // name+username on Retry. Preserve both across a keep-session clear.
    val keptClaim = if (keepSession) {
      runCatching { backendPrefs(context).getString("primary_claimed_for", null) }.getOrNull()
    } else null
    val keptPending = if (keepSession) {
      runCatching {
        val p = context.getSharedPreferences("cipher_pending_profile", Context.MODE_PRIVATE)
        p.getString("username", null) to p.getString("display_name", null)
      }.getOrNull()
    } else null
    runCatching { backendPrefs(context).edit().clear().apply() }
    if (keptClaim != null) {
      runCatching {
        backendPrefs(context).edit().putString("primary_claimed_for", keptClaim).apply()
      }
    }
    runCatching { context.getSharedPreferences("cipher_message_cache", Context.MODE_PRIVATE).edit().clear().apply() }
    runCatching { context.getSharedPreferences("cipher_verified", Context.MODE_PRIVATE).edit().clear().apply() }
    runCatching { context.getSharedPreferences("cipher_official", Context.MODE_PRIVATE).edit().clear().apply() }
    runCatching {
      val edit = context.getSharedPreferences("cipher_pending_profile", Context.MODE_PRIVATE)
        .edit().clear()
      keptPending?.first?.let { edit.putString("username", it) }
      keptPending?.second?.let { edit.putString("display_name", it) }
      edit.apply()
    }
    runCatching { context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE).edit().clear().apply() }
    runCatching { context.getSharedPreferences("cipher_receipts_done", Context.MODE_PRIVATE).edit().clear().apply() }
    // Seen/resend/story mappings are per-account: keeping them across an
    // account switch made the next account skip messages it never received
    // (the sender's seen row matched the same local thread).
    for (name in listOf(
      "cipher_thread_seen", "cipher_decrypt_repair", "cipher_avatar_sync",
      "cipher_stories_seen", "cipher_story_map", "cipher_story_pending", "cipher_deleted_items",
      "cipher_resend_requested", "cipher_peer_device", "cipher_group_added_notified",
      "cipher_notified_messages",
      "cipher_pending_group_create"
    )) {
      runCatching { context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().apply() }
    }
    nameCache.clear()
    verifiedCache.clear()
    officialCache.clear()
    flagCachesLoaded = false
    lastSyncAt = 0L
    lastStorySyncAt = 0L
    foregroundSyncScheduledAt = 0L
    runCatching {
      val account = SignalStore.account
      if (account.e164 == null) account.clearCipherLocalAccount()
    }
    runCatching { AppDependencies.recipientCache.clearSelf() }
    if (!keepSession) {
      // Session prefs cleared by CipherSupabaseClient.signOut()
    }
  }

  /**
   * Delete this Cipher account on the server (original Delete account
   * screen): remove own storage objects, then the idempotent RPC deletes
   * profile/data/username and the Auth user. Local state is cleared;
   * the caller wipes app data like the original flow.
   */
  suspend fun deleteMyAccount(context: Context) {
    val uid = client(context).session?.userId
      ?: throw IllegalStateException("Not signed in")
    runCatching {
      rest(context, "POST", "/rest/v1/rpc/cipher_touch_presence",
        JSONObject().put("p_online", false).toString())
    }
    // Own storage objects first (best-effort; the RPC is authoritative
    // for account/data deletion and username release).
    runCatching {
      val byBucket = mutableMapOf<String, MutableList<String>>()
      fun add(bucket: String, path: String?) {
        val clean = path?.trim()?.takeIf { it.isNotBlank() && it != "null" } ?: return
        byBucket.getOrPut(bucket) { mutableListOf() }.add(clean)
      }
      val profile = runCatching { myProfile(context) }.getOrNull()
      add("cipher-avatars", profile?.optStringOrNull("avatar_path"))
      val stories = runCatching {
        JSONArray(rest(context, "GET",
          "/rest/v1/cipher_stories?author_id=eq.$uid&select=media_path", null))
      }.getOrNull()
      if (stories != null) for (i in 0 until stories.length()) {
        add("cipher-stories", stories.getJSONObject(i).optStringOrNull("media_path"))
      }
      val packs = runCatching {
        JSONArray(rest(context, "GET",
          "/rest/v1/cipher_sticker_packs?created_by=eq.$uid&select=id,cover_path", null))
      }.getOrNull()
      if (packs != null) for (i in 0 until packs.length()) {
        val pack = packs.getJSONObject(i)
        add("cipher-stickers", pack.optStringOrNull("cover_path"))
        val stickers = runCatching {
          JSONArray(rest(context, "GET",
            "/rest/v1/cipher_stickers?pack_id=eq.${pack.optString("id")}&select=object_path", null))
        }.getOrNull()
        if (stickers != null) for (j in 0 until stickers.length()) {
          add("cipher-stickers", stickers.getJSONObject(j).optStringOrNull("object_path"))
        }
      }
      for (bucket in listOf("cipher-avatars", "cipher-stories", "cipher-announcements", "cipher-stickers")) {
        runCatching {
          for (path in client(context).listStoragePaths(bucket, uid)) add(bucket, path)
        }
      }
      for ((bucket, paths) in byBucket) {
        runCatching { client(context).deleteStoragePaths(bucket, paths.distinct()) }
      }
    }
    val result = rest(context, "POST", "/rest/v1/rpc/cipher_delete_my_account", "{}")
    if (result.trim() == "false") {
      throw IllegalStateException("الحساب مش موجود على السيرفر")
    }
    stopRealtime()
    client(context).clearLocalSession()
    clearLocalCipherState(context)
  }

  suspend fun logout(context: Context) {
    // Explicit user sign-out: no session-ended dialog, no keeper
    // resurrection while the cleanup calls below run.
    explicitSignOutInProgress = true
    try {
    runCatching {
      val uid = client(context).session?.userId
      if (uid != null) {
        rest(context, "DELETE",
          "/rest/v1/cipher_push_tokens?user_id=eq.$uid&provider=eq.fcm", null)
      }
      context.getSharedPreferences("cipher_fcm", Context.MODE_PRIVATE)
        .edit().clear().apply()
    }
    runCatching {
      rest(context, "POST", "/rest/v1/rpc/cipher_touch_presence",
        JSONObject().put("p_online", false).toString())
    }
    runCatching {
      rest(context, "POST", "/rest/v1/rpc/cipher_release_primary_session", "{}")
    }
    runCatching { client(context).signOut() }
    clearLocalCipherState(context)
    } finally {
      explicitSignOutInProgress = false
    }
  }

  @JvmStatic
  fun logoutAsync(context: Context, after: Runnable) {
    Thread {
      runCatching { runBlocking { logout(context.applicationContext) } }
      android.os.Handler(android.os.Looper.getMainLooper()).post(after)
    }.start()
  }

  /** PostgREST JSON null -> optString returns the literal "null"; never leak it to UI. */
  private fun JSONObject.optStringOrNull(key: String): String? =
    if (isNull(key)) null else optString(key).trim().takeIf { it.isNotBlank() && it != "null" }

  /** Never let a JSON-null leak ("null") or a blank become a visible name. */
  private fun cleanCipherText(value: String?): String? =
    value?.trim()?.takeIf { it.isNotBlank() && it != "null" }

  /** Chosen display name first, then full username, then a safe fallback. */
  private fun profileDisplayName(profile: JSONObject): String =
    profile.optStringOrNull("display_name")
      ?: fullUsername(profile)
      ?: profile.optStringOrNull("username")
      ?: if (profile.optBoolean("is_official")) "Cipher"
         else profile.optStringOrNull("user_id")?.take(8) ?: "Cipher"

  data class Conversation(
    val id: String, val kind: String, val title: String, val memberIds: List<String>,
    val readOnly: Boolean = false, val peerId: String? = null, val peerUsername: String? = null,
    val isOfficial: Boolean = false, val isVerified: Boolean = false,
    val isOfficialLabel: Boolean = false, val avatarPath: String? = null,
    val lastSnippet: String? = null, val lastAtMillis: Long = 0L, val unread: Int = 0,
    val createdBy: String? = null, val adminIds: Set<String> = emptySet(),
    val memberLabels: Map<String, Pair<String, String>> = emptyMap(),
    val memberLabelAccess: String = "member",
    val membershipAccess: String = "member",
    val attributesAccess: String = "member",
    val announcementOnly: Boolean = false,
    val description: String? = null,
    val descriptionFormatting: String? = null,
    val creatorName: String? = null,
    val groupAvatarPath: String? = null,
    val terminated: Boolean = false,
    val disappearingTimer: Int = 0,
    val inviteEnabled: Boolean = false,
    val inviteApproval: Boolean = false,
    val bannedIds: Set<String> = emptySet(),
    val requestingIds: Set<String> = emptySet(),
    val myJoinedAt: String = "",
    val createdAtMillis: Long = 0L,
    val suspendedUntilMillis: Long = 0L,
    val suspensionReason: String? = null,
    val suspendedPermanent: Boolean = false,
    val invitePassword: String? = null,
    val pendingJoin: Boolean = false,
    val memberProfiles: Map<String, JSONObject> = emptyMap(),
    // Contacts privacy: peer is in my saved contacts / has a pending
    // incoming message request / is blocked by me (server state).
    val peerIsContact: Boolean = false,
    val peerRequestIncoming: Boolean = false,
    val peerBlockedByMe: Boolean = false
  )

  /** Hot-path conversation list: send/typing/reaction/pin/poll-vote must
   *  not pay the full 8-query listConversations before acting. Membership
   *  is re-fetched inside sendMessage, so a cached Conversation is safe
   *  for routing; full sync refreshes the cache constantly. */
  private suspend fun cachedConversations(context: Context): List<Conversation> {
    val cached = conversationCache.values.toList()
    return if (cached.isNotEmpty()) cached else listConversations(context)
  }

  suspend fun listConversations(context: Context): List<Conversation> {
    val uid = client(context).session?.userId ?: return emptyList()
    val mine = JSONArray(rest(context, "GET",
      "/rest/v1/cipher_conversation_members?user_id=eq.$uid&select=conversation_id&limit=10000", null))
    val convIds = (0 until mine.length()).map { mine.getJSONObject(it).getString("conversation_id") }
    if (convIds.isEmpty()) {
      val pendingOnly = pendingJoinConversations(context, uid)
      conversationCache = pendingOnly.associateBy { it.id }
      return pendingOnly
    }
    val inList = convIds.joinToString(",")
    // Batched queries (no per-conversation N+1, official ids resolved once).
    val convRows = JSONArray(rest(context, "GET",
      "/rest/v1/cipher_conversations?id=in.($inList)&select=id,kind,title,created_by,member_label_access,membership_access,attributes_access,announcement_only,description,description_formatting,avatar_path,terminated,disappearing_timer,invite_enabled,invite_approval,created_at,suspended_until,suspension_reason,suspended_permanent,invite_password&limit=10000", null))
    // Membership is authoritative: a partial conversation response must
    // fail the whole sync instead of looking like groups were removed.
    val returnedConvIds = (0 until convRows.length())
      .map { convRows.getJSONObject(it).getString("id") }.toSet()
    if (returnedConvIds != convIds.toSet()) {
      throw IllegalStateException("قائمة المحادثات رجعت ناقصة من السيرفر، هنعيد المزامنة")
    }
    val memberRows = JSONArray(rest(context, "GET",
      "/rest/v1/cipher_conversation_members?conversation_id=in.($inList)&select=conversation_id,user_id,role,label_text,label_emoji,joined_at&limit=10000", null))
    val membersByConv = mutableMapOf<String, MutableList<String>>()
    val myJoinedByConv = mutableMapOf<String, String>()
    val adminsByConv = mutableMapOf<String, MutableSet<String>>()
    val labelsByConv = mutableMapOf<String, MutableMap<String, Pair<String, String>>>()
    val allUserIds = mutableSetOf<String>()
    for (i in 0 until memberRows.length()) {
      val row = memberRows.getJSONObject(i)
      membersByConv.getOrPut(row.getString("conversation_id")) { mutableListOf() }.add(row.getString("user_id"))
      if (row.getString("user_id") == uid) {
        myJoinedByConv[row.getString("conversation_id")] = row.optString("joined_at")
      }
      val labelText = row.optStringOrNull("label_text")
      if (labelText != null) {
        labelsByConv.getOrPut(row.getString("conversation_id")) { mutableMapOf() }[
          row.getString("user_id")] = labelText to (row.optStringOrNull("label_emoji") ?: "")
      }
      if (row.optString("role") in setOf("owner", "admin")) {
        adminsByConv.getOrPut(row.getString("conversation_id")) { mutableSetOf() }
          .add(row.getString("user_id"))
      }
      allUserIds.add(row.getString("user_id"))
    }
    if (convIds.any { uid !in membersByConv[it].orEmpty() }) {
      throw IllegalStateException("عضوية محادثة رجعت ناقصة من السيرفر، هنعيد المزامنة")
    }
    val bannedByConv = mutableMapOf<String, MutableSet<String>>()
    runCatching {
      val rows = JSONArray(rest(context, "GET",
        "/rest/v1/cipher_group_bans?conversation_id=in.($inList)&select=conversation_id,user_id", null))
      for (i in 0 until rows.length()) {
        val row = rows.getJSONObject(i)
        bannedByConv.getOrPut(row.getString("conversation_id")) { mutableSetOf() }
          .add(row.getString("user_id"))
        allUserIds.add(row.getString("user_id"))
      }
    }
    val requestingByConv = mutableMapOf<String, MutableSet<String>>()
    runCatching {
      val rows = JSONArray(rest(context, "GET",
        "/rest/v1/cipher_group_join_requests?conversation_id=in.($inList)&select=conversation_id,user_id", null))
      for (i in 0 until rows.length()) {
        val row = rows.getJSONObject(i)
        requestingByConv.getOrPut(row.getString("conversation_id")) { mutableSetOf() }
          .add(row.getString("user_id"))
        allUserIds.add(row.getString("user_id"))
      }
    }
    // Independent of profiles: fetch latest-message + receipt rows in
    // parallel with the profile query below instead of serially after it.
    val recentDeferred = CoroutineScope(Dispatchers.IO).async {
      runCatching {
        JSONArray(rest(context, "GET",
          "/rest/v1/cipher_messages?conversation_id=in.($inList)&select=id,conversation_id,sender_id,ciphertext,sent_at,kind,expires_at&order=sent_at.desc&limit=500", null))
      }.getOrNull()
    }
    val receiptsDeferred = CoroutineScope(Dispatchers.IO).async {
      runCatching {
        JSONArray(rest(context, "GET",
          "/rest/v1/cipher_message_receipts?user_id=eq.$uid&select=message_id&limit=1000", null))
      }.getOrNull()
    }
    val tombstoneDeferred = CoroutineScope(Dispatchers.IO).async {
      runCatching { refreshTombstones(context, force = true) }
    }
    for (i in 0 until convRows.length()) {
      convRows.getJSONObject(i).optStringOrNull("created_by")?.let { allUserIds.add(it) }
    }
    val profiles = mutableMapOf<String, JSONObject>()
    if (allUserIds.isNotEmpty()) {
      val rows = JSONArray(rest(context, "GET",
        "/rest/v1/cipher_profiles_visible?user_id=in.(${allUserIds.joinToString(",")})&select=user_id,username,discriminator,display_name,about,avatar_path,avatar_visibility,is_official,is_verified,verified_expires_at,is_official_label,is_banned", null))
      for (i in 0 until rows.length()) {
        val row = rows.getJSONObject(i)
        profiles[row.getString("user_id")] = row
      }
    }
    // Contact relationships (never the whole directory): who is my saved
    // contact, who has a pending request to me, who I blocked.
    val contactState = runCatching {
      JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_my_contact_state", "{}"))
    }.getOrNull()
    fun stateIds(key: String): Set<String> {
      val arr = contactState?.optJSONArray(key) ?: return emptySet()
      return (0 until arr.length()).mapNotNull {
        arr.optJSONObject(it)?.optString("user_id")?.ifBlank { null }
      }.toSet()
    }
    val myContactIds = stateIds("contacts")
    val incomingRequestIds = stateIds("incoming_requests")
    val blockedIds = contactState?.optJSONArray("blocked_ids")?.let { arr ->
      (0 until arr.length()).mapNotNull { arr.optString(it).ifBlank { null } }.toSet()
    } ?: emptySet()
    // Latest messages + unread estimate in two batched queries.
    runCatching { tombstoneDeferred.await() }
    val lastByConv = mutableMapOf<String, JSONObject>()
    val recentByConv = mutableMapOf<String, MutableList<JSONObject>>()
    runCatching {
      val rows = recentDeferred.await() ?: JSONArray()
      for (i in 0 until rows.length()) {
        val row = rows.getJSONObject(i)
        val cid = row.getString("conversation_id")
        val expired = !row.isNull("expires_at") &&
          parseInstantMillis(row.optString("expires_at")) <= System.currentTimeMillis()
        if (expired) continue
        if (row.optString("id") in tombstoneMessages) continue
        if (parseInstantMillis(row.optString("sent_at")) <= (clearCutoffs[cid] ?: 0L)) continue
        if (cid !in lastByConv) lastByConv[cid] = row
        recentByConv.getOrPut(cid) { mutableListOf() }.add(row)
      }
    }
    val readIds = mutableSetOf<String>()
    runCatching {
      val rows = receiptsDeferred.await() ?: JSONArray()
      for (i in 0 until rows.length()) readIds.add(rows.getJSONObject(i).getString("message_id"))
    }

    val result = mutableListOf<Conversation>()
    for (i in 0 until convRows.length()) {
      val row = convRows.getJSONObject(i)
      val cid = row.getString("id")
      val kind = row.optString("kind", "direct")
      val ids = membersByConv[cid].orEmpty()
      val others = ids.filter { it != uid }
      val peerId = if (kind == "direct") others.firstOrNull() else null
      val peer = peerId?.let { profiles[it] }
      val isOfficialPeer = peer?.optBoolean("is_official") == true
      val isOfficialLabelPeer = peer?.optBoolean("is_official_label") == true
      // One-way for direct official chats (configured Cipher account and
      // official-label accounts like @v_4_y.09), never a group containing
      // an official account. Server RLS enforces the same rule.
      val readOnly = kind == "direct" && (isOfficialPeer || isOfficialLabelPeer)
      var title = row.optStringOrNull("title").orEmpty()
      if (title.isBlank()) {
        title = others.map { id ->
          val prof = profiles[id]
          prof?.let { profileDisplayName(it) } ?: id.take(8)
        }.joinToString(", ").ifBlank {
          if (isOfficialPeer) "Cipher" else peerId?.take(8) ?: "Group"
        }
      }
      val last = lastByConv[cid]
      var snippet: String? = null
      var lastAt = 0L
      if (last != null) {
        lastAt = parseInstantMillis(last.optString("sent_at"))
        snippet = snippetFor(context, last, uid)
      }
      val unread = recentByConv[cid].orEmpty().count {
        it.optString("sender_id") != uid && it.optString("id") !in readIds
      }
      result.add(
        Conversation(
          id = cid, kind = kind, title = title, memberIds = ids, readOnly = readOnly,
          peerId = peerId, peerUsername = peer?.let { fullUsername(it) },
          isOfficial = isOfficialPeer, isVerified = peer?.let { isVerifiedProfile(it) } == true,
          isOfficialLabel = peer?.optBoolean("is_official_label") == true,
          avatarPath = peer?.optStringOrNull("avatar_path"),
          lastSnippet = snippet, lastAtMillis = lastAt, unread = unread,
          createdBy = row.optStringOrNull("created_by"),
          adminIds = adminsByConv[cid].orEmpty(),
          memberLabels = labelsByConv[cid].orEmpty(),
          memberLabelAccess = row.optStringOrNull("member_label_access") ?: "member",
          membershipAccess = row.optStringOrNull("membership_access") ?: "member",
          attributesAccess = row.optStringOrNull("attributes_access") ?: "member",
          announcementOnly = row.optBoolean("announcement_only"),
          description = row.optStringOrNull("description"),
          descriptionFormatting = row.opt("description_formatting")?.takeIf { it != JSONObject.NULL }?.toString(),
          creatorName = row.optStringOrNull("created_by")?.let { creatorId ->
            profiles[creatorId]?.let { profileDisplayName(it) }
          },
          groupAvatarPath = row.optStringOrNull("avatar_path"),
          terminated = row.optBoolean("terminated"),
          disappearingTimer = row.optInt("disappearing_timer"),
          inviteEnabled = row.optBoolean("invite_enabled"),
          inviteApproval = row.optBoolean("invite_approval"),
          bannedIds = bannedByConv[cid].orEmpty(),
          requestingIds = requestingByConv[cid].orEmpty(),
          myJoinedAt = myJoinedByConv[cid].orEmpty(),
          createdAtMillis = parseInstantMillis(row.optString("created_at")),
          suspendedUntilMillis = parseInstantMillis(row.optString("suspended_until")),
          suspensionReason = row.optStringOrNull("suspension_reason"),
          suspendedPermanent = row.optBoolean("suspended_permanent"),
          invitePassword = row.optStringOrNull("invite_password"),
          memberProfiles = if (kind == "group") ids.mapNotNull { id -> profiles[id]?.let { id to it } }.toMap() else emptyMap(),
          peerIsContact = peerId != null && peerId in myContactIds,
          peerRequestIncoming = peerId != null && peerId in incomingRequestIds,
          peerBlockedByMe = peerId != null && peerId in blockedIds
        )
      )
    }
    // Groups we only requested to join: keep the correct pending identity
    // mirrored (name/photo/members/requesting state) until approval, when
    // the membership row above takes over the same deterministic group.
    val memberIds = result.map { it.id }.toSet()
    result.addAll(pendingJoinConversations(context, uid).filter { it.id !in memberIds })
    val sorted = result.sortedWith(compareByDescending<Conversation> { it.isOfficial }.thenByDescending { it.lastAtMillis })
    conversationCache = sorted.associateBy { it.id }
    cacheGroupOwnerInfo(context, sorted)
    cacheGroupSuspensions(context, sorted)
    return sorted
  }

  /** Conversation mirror built from a join-preview payload (invite link or
   *  pending request). Member profiles travel with it so the original
   *  member list shows real names/photos, never Unknown. */
  private fun conversationFromJoinPreview(info: JSONObject, uid: String): Conversation {
    val members = info.optJSONArray("members") ?: JSONArray()
    val memberIds = mutableListOf<String>()
    val adminIds = mutableSetOf<String>()
    val labels = mutableMapOf<String, Pair<String, String>>()
    val profiles = mutableMapOf<String, JSONObject>()
    for (i in 0 until members.length()) {
      val member = members.optJSONObject(i) ?: continue
      val memberId = member.optString("user_id").ifBlank { continue }
      memberIds.add(memberId)
      if (member.optString("role") in setOf("owner", "admin")) adminIds.add(memberId)
      member.optStringOrNull("label_text")?.let { label ->
        labels[memberId] = label to (member.optStringOrNull("label_emoji") ?: "")
      }
      profiles[memberId] = member
    }
    val pending = info.optBoolean("pending")
    val createdBy = info.optStringOrNull("created_by")
    return Conversation(
      id = info.optString("conversation_id"),
      kind = "group",
      title = info.optStringOrNull("title") ?: "Cipher",
      memberIds = memberIds,
      createdBy = createdBy,
      adminIds = adminIds,
      memberLabels = labels,
      announcementOnly = info.optBoolean("announcement_only"),
      description = info.optStringOrNull("description"),
      descriptionFormatting = info.opt("description_formatting")
        ?.takeIf { it != JSONObject.NULL }?.toString(),
      creatorName = createdBy?.let { profiles[it]?.let { p -> profileDisplayName(p) } },
      groupAvatarPath = info.optStringOrNull("avatar_path"),
      disappearingTimer = info.optInt("disappearing_timer"),
      inviteEnabled = true,
      inviteApproval = info.optBoolean("approval"),
      requestingIds = if (pending) setOf(uid) else emptySet(),
      createdAtMillis = parseInstantMillis(info.optString("created_at")),
      pendingJoin = pending,
      memberProfiles = profiles
    )
  }

  private suspend fun pendingJoinConversations(context: Context, uid: String): List<Conversation> =
    runCatching {
      val rows = JSONArray(rest(context, "POST", "/rest/v1/rpc/cipher_my_pending_groups", "{}"))
      (0 until rows.length()).mapNotNull { i ->
        rows.optJSONObject(i)?.takeIf { it.optString("conversation_id").isNotBlank() }
          ?.let { conversationFromJoinPreview(it, uid) }
      }
    }.getOrDefault(emptyList())

  /** Local bubble body for a server message we already synced (own messages
   *  sent from this device have no self envelope in older builds). */
  private fun localBodyForServerMessage(context: Context, serverId: String): String? {
    if (serverId.isBlank()) return null
    val seen = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    val localId = seen.getLong("s_$serverId", -1L)
    if (localId <= 0) return null
    return runCatching {
      SignalDatabase.messages.getMessageRecordOrNull(localId)?.body?.takeIf { it.isNotBlank() }
    }.getOrNull()
  }

  /** Localized label for one attachment payload (original resources). */
  private fun attachmentPreviewLabel(context: Context, item: JSONObject?): String {
    val mime = item?.optString("mime").orEmpty().lowercase()
    val name = item?.optString("name").orEmpty()
    return when {
      item?.optBoolean("voice_note") == true ->
        context.getString(R.string.ThreadRecord_voice_message)
      item?.optBoolean("video_gif") == true || mime == "image/gif" ->
        context.getString(R.string.ThreadRecord_gif)
      item?.optBoolean("borderless") == true || mime == "image/webp" && name.contains("sticker", true) ->
        context.getString(R.string.ThreadRecord_sticker)
      mime.startsWith("image/") -> context.getString(R.string.ThreadRecord_photo)
      mime.startsWith("video/") -> context.getString(R.string.ThreadRecord_video)
      mime.startsWith("audio/") -> context.getString(R.string.Slide_audio)
      mime.contains("vcard") || mime.contains("contact") ->
        context.getString(R.string.AttachmentKeyboard_contact)
      mime.contains("location") -> context.getString(R.string.AttachmentKeyboard_location)
      name.isNotBlank() -> name
      else -> context.getString(R.string.ThreadRecord_file)
    }
  }

  /**
   * Chat-list / notification preview for a decrypted Cipher payload.
   * Every label comes from original localized string resources in the
   * app's current language; nothing localized is stored on the server.
   * Deleted previews match the in-chat text exactly.
   */
  private fun previewForPayload(context: Context, text: String, deletedByMe: Boolean): String {
    val parsed = runCatching { JSONObject(text) }.getOrNull()
      ?: return displayBody(text).take(120)
    return when {
      parsed.optBoolean("cipher_attachment") -> {
        val caption = parsed.optString("caption")
        caption.ifBlank { attachmentPreviewLabel(context, parsed) }
      }
      parsed.optBoolean("cipher_attachments") -> {
        val caption = parsed.optString("caption")
        if (caption.isNotBlank()) caption else {
          val items = parsed.optJSONArray("items")
          val label = attachmentPreviewLabel(context, items?.optJSONObject(0))
          val count = items?.length() ?: 0
          if (count > 1) context.getString(R.string.CipherPreview__album, label, count)
          else label
        }
      }
      parsed.optBoolean("cipher_quote") -> previewForPayload(context, parsed.optString("text"), deletedByMe)
      parsed.optBoolean("cipher_mentions") -> parsed.optString("text")
      parsed.optBoolean("cipher_story_reply") -> previewForPayload(context, parsed.optString("text"), deletedByMe)
      parsed.optBoolean("cipher_edit") -> previewForPayload(context, parsed.optString("text"), deletedByMe)
      parsed.optBoolean("cipher_poll") ->
        context.getString(R.string.Poll__poll_question, parsed.optString("question"))
      parsed.optBoolean("cipher_poll_vote") ->
        context.getString(R.string.CipherPreview__poll_vote)
      parsed.optBoolean("cipher_delete") -> context.getString(
        if (deletedByMe) R.string.ThreadRecord_you_deleted_this_message
        else R.string.ThreadRecord_this_message_was_deleted
      )
      parsed.optBoolean("cipher_admin_delete") -> context.getString(
        R.string.ThreadRecord_this_message_was_deleted
      )
      parsed.optBoolean("cipher_group_notice") -> {
        val removed = cleanCipherText(parsed.optString("removed_name")) ?: ""
        val actor = cleanCipherText(parsed.optString("actor_name")) ?: ""
        when {
          removed.isNotBlank() && actor.isNotBlank() ->
            context.getString(R.string.MessageRecord_s_removed_s, actor, removed)
          removed.isNotBlank() ->
            context.getString(R.string.MessageRecord_s_is_no_longer_in_the_group, removed)
          else -> context.getString(R.string.MessageRecord_group_updated)
        }
      }
      parsed.optBoolean("cipher_reaction") -> parsed.optString("emoji").ifBlank { "❤️" }
      parsed.optBoolean("cipher_pin") ->
        context.getString(R.string.CipherPreview__pinned_message)
      parsed.optBoolean("cipher_unpin") ->
        context.getString(R.string.CipherPreview__unpinned_message)
      parsed.optBoolean("cipher_sticker") ->
        context.getString(R.string.ThreadRecord_sticker)
      parsed.optBoolean("cipher_location") ->
        context.getString(R.string.AttachmentKeyboard_location)
      parsed.optBoolean("cipher_contact") || parsed.optBoolean("cipher_shared_contact") ->
        context.getString(R.string.AttachmentKeyboard_contact)
      else -> displayBody(text).take(120)
    }
  }

  private fun snippetFor(context: Context, row: JSONObject, uid: String): String? {
    val kind = row.optString("kind")
    // The chat-list snippet must come from the decrypted local bubble (or
    // the plaintext cache written when that bubble was synced), never from
    // decrypting here: decrypting in the list pass consumed the ratchet /
    // one-time prekey before the message sync ran, and on failure this
    // stamped a "رسالة مشفرة" snippet on the thread while no bubble was
    // ever inserted inside the chat. Unknown yet -> null, so the mirror
    // keeps the previous snippet and the post-sync thread update renders
    // the real latest bubble.
    val text = when {
      kind in setOf("welcome", "admin_delete", "group_notice") -> runCatching {
        String(Base64.decode(row.getString("ciphertext"), Base64.NO_WRAP), Charsets.UTF_8)
      }.getOrNull()
      else -> cachedPlaintext(context, row.optString("id"))
        ?: localBodyForServerMessage(context, row.optString("id"))
    } ?: return null
    return previewForPayload(context, text, deletedByMe = row.optString("sender_id") == uid)
  }

  /**
   * Mirror Supabase conversations into the local thread DB so the real
   * ConversationList renders them. Direct: recipient ACI = peer Supabase id.
   * Group: recipient ACI = conversation id (pseudo-recipient named as group;
   * clicking is intercepted to the Cipher chat). Official chat pinned.
   */
  private val mirrorMutex = Mutex()

  /**
   * Mirror server conversations into the original local thread DB.
   *
   * [authoritative] must be true only for the complete membership list
   * from [listConversations]. Partial mirrors (opening one chat, editing
   * one group, adding a member) previously reconciled every other known
   * group as "removed" and archived it, which is why groups kept
   * disappearing after ordinary actions. Partial mirrors now only
   * upsert the conversations they were given.
   */
  suspend fun mirrorConversations(
    context: Context, conversations: List<Conversation>, authoritative: Boolean = false
  ) {
    mirrorMutex.withLock { mirrorConversationsLocked(context, conversations, authoritative) }
  }

  private suspend fun mirrorConversationsLocked(
    context: Context, conversations: List<Conversation>, authoritative: Boolean
  ) {
    runCatching { cleanSelfIdentityAndStuckMessages(context) }
    runCatching { repairMentionsSelf(context) }
    runCatching { cleanupDecryptPlaceholders(context) }
    if (authoritative && client(context).session != null) {
      // Member-change system rows first (joined/added/left/removed/
      // promoted/demoted/username): materializing them before the
      // removal-notice pass lets that pass dedupe against the event row
      // instead of inserting a second "X removed you" update, and before
      // reconcile so a removed group stays visible with its notice
      // instead of being archived as a group we simply left.
      runCatching { syncGroupMemberEvents(context, conversations) }
      runCatching { syncGroupNotices(context) }
      // Reconcile groups we are no longer a member of (left / removed /
      // banned) only against the complete server membership list.
      runCatching { reconcileRemovedGroups(context, conversations) }
    }
    if (conversations.isEmpty()) return
    val syncPairs = mutableListOf<Pair<Conversation, Long>>()
    val claimedThreadIds = mutableSetOf<Long>()
    val knownGroupIds = context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
      .all.keys.filter { it.startsWith("kind_") }
      .map { it.removePrefix("kind_") }.toSet()
    val newlyAddedGroups = mutableListOf<Conversation>()
    withContext(Dispatchers.IO) {
      val map = context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE).edit()
      for (conv in conversations) {
        runCatching {
          val recipient = if (conv.kind == "group") {
            ensureGroupRecipient(context, conv)
          } else {
            Recipient.externalPush(ServiceId.ACI.parseOrThrow(conv.peerId ?: conv.id))
          }
          if (conv.kind == "group" || conv.isOfficial || conv.isOfficialLabel ||
            conv.peerIsContact) {
            runCatching { SignalDatabase.recipients.setProfileSharing(recipient.id, true) }
          } else if (!recipient.isSystemContact && !recipient.isProfileSharing) {
            // Never un-share someone already accepted/saved: that re-blurs
            // their avatar and restarts the stuck loading placeholder.
            runCatching { SignalDatabase.recipients.setProfileSharing(recipient.id, false) }
          }
          run {
            // Never overwrite a real name with a fallback ("Cipher" for a
            // non-official peer, an id prefix, or the username) when the
            // peer profile was not readable this pass: that is the name
            // flicker users saw. Keep the last real name instead.
            val candidate = cleanCipherText(conv.title)
            val isFallback = candidate == null ||
              (candidate == "Cipher" && !conv.isOfficial && !conv.isOfficialLabel) ||
              candidate == conv.peerId?.take(8) ||
              (conv.kind == "direct" && candidate == conv.peerUsername &&
                cleanCipherText(recipient.getDisplayName(context)) != null &&
                recipient.getDisplayName(context) != candidate)
            if (!isFallback && candidate != null) {
              SignalDatabase.recipients.setProfileName(recipient.id, ProfileName.fromParts(candidate, ""))
            }
          }
          if (conv.peerUsername != null) {
            runCatching { SignalDatabase.recipients.setUsername(recipient.id, conv.peerUsername) }
          }
          if (conv.isOfficialLabel) {
            runCatching { SignalDatabase.recipients.setAbout(recipient.id, officialLabel(context), null) }
          }
          if (conv.isOfficial) {
            runCatching { SignalStore.releaseChannel.setReleaseChannelRecipientId(recipient.id) }
          }
          markVerified(context, recipient.id, conv.isVerified)
          markOfficial(context, recipient.id, conv.isOfficial || conv.isOfficialLabel)
          if (conv.kind == "group") {
            // Real member identities for the original member list (also
            // while our join request is still pending approval).
            for ((memberId, profile) in conv.memberProfiles) {
              runCatching {
                val memberRecipient = Recipient.externalPush(
                  ServiceId.ACI.parseOrThrow(memberId))
                SignalDatabase.recipients.setProfileName(
                  memberRecipient.id,
                  ProfileName.fromParts(profileDisplayName(profile), ""))
                fullUsername(profile)?.let { username ->
                  runCatching { SignalDatabase.recipients.setUsername(memberRecipient.id, username) }
                }
                markVerified(context, memberRecipient.id, isVerifiedProfile(profile))
                syncRecipientAvatar(context, memberRecipient.id, profile)
              }
            }
          }
          syncRecipientAvatar(
            context, recipient.id,
            JSONObject().put("avatar_path",
                (if (conv.kind == "group") conv.groupAvatarPath else conv.avatarPath)
                  ?: JSONObject.NULL)
              .put("is_official", conv.isOfficial)
          )
          // Strict binding: never mirror/sync a conversation into a thread
          // whose recipient identity does not provably match it, and never
          // let two server conversations claim the same local thread in one
          // pass (that overwrite is how groups cross-contaminate).
          if (!recipientMatchesConversation(recipient, conv)) return@runCatching
          val existingThreadId = SignalDatabase.threads.getThreadIdFor(recipient.id)
          // No message yet + not my contact + I did not create it: an
          // unsolicited empty direct conversation must not appear in my
          // chat list. It surfaces as a message request on first message.
          if (conv.kind == "direct" && existingThreadId == null &&
            conv.lastAtMillis == 0L && !conv.isOfficial && !conv.isOfficialLabel &&
            !conv.peerIsContact &&
            conv.createdBy != null &&
            conv.createdBy != client(context).session?.userId) {
            return@runCatching
          }
          val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(recipient)
          val threadRecipient = SignalDatabase.threads.getRecipientForThreadId(threadId)
          if (threadRecipient == null || !recipientMatchesConversation(threadRecipient, conv)) {
            return@runCatching
          }
          if (!claimedThreadIds.add(threadId)) return@runCatching
          if (conv.kind == "direct" && (conv.isOfficial || conv.isOfficialLabel)) {
            dedupeOfficialAcceptMessages(threadId)
          }
          if (conv.kind == "group") {
            // Archive old pseudo-recipient and legacy V1 group threads;
            // history re-syncs into the V2 thread (thread-mismatch check).
            val pseudo = Recipient.externalPush(ServiceId.ACI.parseOrThrow(conv.id))
            val pseudoThreadId = SignalDatabase.threads.getThreadIdFor(pseudo.id)
            if (pseudoThreadId != null && pseudoThreadId != threadId) {
              runCatching { SignalDatabase.threads.archiveConversation(pseudoThreadId) }
            }
            val uuid = UUID.fromString(conv.id)
            val v1Bytes = ByteBuffer.allocate(16)
              .putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array()
            val legacyRecipient = Recipient.externalGroupExact(GroupId.v1(v1Bytes))
            val legacyThreadId = SignalDatabase.threads.getThreadIdFor(legacyRecipient.id)
            if (legacyThreadId != null && legacyThreadId != threadId) {
              runCatching { SignalDatabase.threads.archiveConversation(legacyThreadId) }
            }
          }
          syncPairs.add(conv to threadId)
          // Only a group with no local thread at all is "newly added";
          // a known group re-mirroring (realtime/poll/reconnect, cleared
          // prefs) must never re-notify.
          val isNewGroup = conv.kind == "group" && !conv.pendingJoin && conv.id !in knownGroupIds &&
            existingThreadId == null
          if (isNewGroup) newlyAddedGroups.add(conv)
          // Server membership is authoritative for visibility: a group
          // (or direct/official chat) we belong to must stay in the
          // original list across reopen/relogin/reinstall, even before
          // its first decryptable bubble exists. Only leave/remove/ban
          // (authoritative reconcile above) may hide it.
          // Bulk delete / clear chat detection: a conversation we knew
          // (thread map + synced messages) whose thread row is gone was
          // deleted locally; tombstone its history up to now so sync
          // never brings it back. Newer messages still surface the chat.
          val cutoff0 = clearCutoff(context, conv.id)
          if (existingThreadId == null && conv.id in knownGroupIds && cutoff0 == 0L) {
            val seenPrefs = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
            val hadMessages = seenPrefs.all.any {
              it.key.startsWith("c_") && it.value == conv.id
            }
            if (hadMessages) addTombstone(context, "conversation_clear", conv.id, conv.id)
          }
          val cutoff = clearCutoff(context, conv.id)
          val clearedEmpty = cutoff > 0 && conv.lastAtMillis <= cutoff
          runCatching {
            if (clearedEmpty) {
              SignalDatabase.rawDatabase.execSQL(
                "UPDATE thread SET meaningful_messages = 0, archived = 1 WHERE _id = ?",
                arrayOf<Any>(threadId)
              )
            } else {
              SignalDatabase.rawDatabase.execSQL(
                "UPDATE thread SET meaningful_messages = 1, archived = 0 WHERE _id = ? AND (meaningful_messages = 0 OR archived = 1)",
                arrayOf<Any>(threadId)
              )
            }
          }
          // Ordering stability: sync/realtime/poll must not touch the
          // thread date/snippet (and thus list order) unless there is a
          // genuinely newer server message. Previously every mirror
          // rewrote the snippet, empty groups were stamped with
          // System.currentTimeMillis() on every pass (jumping to the
          // top), then threads.update recomputed an old/zero date
          // (dropping back down) — rows visibly oscillated up/down.
          val currentThread = runCatching {
            SignalDatabase.rawDatabase.rawQuery(
              "SELECT snippet, date FROM thread WHERE _id = ?",
              arrayOf(threadId.toString())
            ).use { cursor ->
              if (cursor.moveToFirst()) {
                (if (cursor.isNull(0)) null else cursor.getString(0)) to cursor.getLong(1)
              } else null
            }
          }.getOrNull()
          val snippet = conv.lastSnippet
          if (snippet != null && conv.lastAtMillis > 0) {
            val currentDate = currentThread?.second ?: 0L
            val newer = conv.lastAtMillis > currentDate
            val sameInstantChanged = conv.lastAtMillis == currentDate &&
              snippet != currentThread?.first
            if (newer || sameInstantChanged || currentDate == 0L) {
              SignalDatabase.threads.updateSnippet(
                threadId, snippet, null, conv.lastAtMillis,
                MessageTypes.BASE_INBOX_TYPE.toLong(), true
              )
            }
          } else if (currentThread?.first.isNullOrBlank()) {
            // No messages yet: stamp once with a stable server-derived
            // date (group creation / my join), never "now" on each sync.
            val stableDate = maxOf(
              conv.createdAtMillis, parseInstantMillis(conv.myJoinedAt)
            ).takeIf { it > 0 } ?: 1L
            SignalDatabase.threads.updateSnippet(
              threadId, conv.title, null, stableDate,
              MessageTypes.BASE_INBOX_TYPE.toLong(), true
            )
          }
          if (conv.isOfficial &&
            threadId !in runCatching { SignalDatabase.threads.getPinnedThreadIds() }
              .getOrDefault(emptyList())) {
            // Pin once only: re-pinning on every mirror refreshed the
            // pin timestamp and shuffled pinned ordering each sync.
            runCatching { SignalDatabase.threads.pinConversations(listOf(threadId)) }
          }
          // Dedupe: drop stale thread mappings for this conversation
          // (legacy V1/pseudo threads from older installs).
          for ((key, value) in context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE).all) {
            if (key.startsWith("thread_") && value == conv.id &&
              key.removePrefix("thread_").toLongOrNull() != threadId
            ) {
              map.remove(key)
            }
          }
          map.putString("thread_$threadId", conv.id)
            .putString("kind_${conv.id}", conv.kind)
            .putString("title_${conv.id}", conv.title)
            .putString("members_${conv.id}", conv.memberIds.joinToString(","))
            .putBoolean("readonly_${conv.id}", conv.readOnly)
            .putBoolean("official_${conv.id}", conv.isOfficial)
            .putBoolean("official_label_${conv.id}", conv.isOfficialLabel)
            .putBoolean("verified_${conv.id}", conv.isVerified)
            .putString("peer_${conv.id}", conv.peerId)
            .putString("peer_username_${conv.id}", conv.peerUsername)
            .putString("avatar_${conv.id}", conv.avatarPath)
            .putString("recipient_${conv.id}", recipient.id.serialize())
        }
      }
      map.commit()
    }
    for ((conv, threadId) in syncPairs) {
      fun localFingerprint(): String = runCatching {
        SignalDatabase.rawDatabase.rawQuery(
          "SELECT COUNT(*), COALESCE(MAX(_id),0), COALESCE(MAX(date_sent),0) " +
            "FROM message WHERE thread_id = ?",
          arrayOf(threadId.toString())
        ).use { cursor ->
          if (cursor.moveToFirst()) {
            "${cursor.getLong(0)}:${cursor.getLong(1)}:${cursor.getLong(2)}"
          } else "0:0:0"
        }
      }.getOrDefault("?")
      val before = withContext(Dispatchers.IO) { localFingerprint() }
      // A pending join request must never pull group history; messages
      // sync only once approval makes us a real member (server RLS too).
      if (!conv.pendingJoin) {
        runCatching { syncConversationMessages(context, conv, threadId) }
      }
      val after = withContext(Dispatchers.IO) { localFingerprint() }
      // Only a genuinely changed local message set may recompute the
      // snippet/date/order. threads.update on every poll/realtime pass
      // (and on empty groups, where it can delete the thread) is what
      // made rows jump around and groups vanish/reappear.
      if (before != after && !after.startsWith("0:")) {
        runCatching {
          withContext(Dispatchers.IO) {
            SignalDatabase.threads.update(threadId, true, false)
            SignalDatabase.rawDatabase.execSQL(
              "UPDATE thread SET meaningful_messages = 1, archived = 0 WHERE _id = ? AND (meaningful_messages = 0 OR archived = 1)",
              arrayOf<Any>(threadId)
            )
          }
        }
      }
    }
    // Notify once when a group first appears for this account (added by
    // someone else, invite approved, or link join on another device).
    val myUid = client(context).session?.userId
    val notifiedPrefs = context.getSharedPreferences("cipher_group_added_notified", Context.MODE_PRIVATE)
    for (conv in newlyAddedGroups) {
      if (conv.createdBy != null && conv.createdBy == myUid) continue
      // Persisted once-only dedupe per membership event
      // (user + conversation + joined_at), committed before notifying so
      // realtime/poll/reconnect/process death can never spam it again.
      // Re-adding after leaving carries a new joined_at, so that genuine
      // new membership still notifies exactly once.
      val eventKey = "${myUid}:${conv.id}:${conv.myJoinedAt}"
      if (notifiedPrefs.getBoolean(eventKey, false)) continue
      notifiedPrefs.edit().putBoolean(eventKey, true).commit()
      val threadId = syncPairs.firstOrNull { it.first.id == conv.id }?.second ?: continue
      val recipient = runCatching {
        Recipient.externalGroupExact(cipherGroupId(conv.id))
      }.getOrNull() ?: continue
      notifyCipherItem(
        context, (threadId and 0x3fffffff).toInt(), conv.title,
        context.getString(R.string.CipherPreview__added_to_group), threadId, recipient.id,
        senderName = conv.title, senderId = recipient.id, isGroup = true,
        dedupeKey = "group_added_${conv.id}_${conv.myJoinedAt}"
      )
    }
  }

  /** Archive + clear local membership for groups the server no longer
   *  lists us in (left, removed, or banned), whatever form the removal
   *  took. Server data is untouched; re-adding re-mirrors the group. */
  private suspend fun reconcileRemovedGroups(
    context: Context, conversations: List<Conversation>
  ) {
    val prefs = context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
    val currentIds = conversations.map { it.id }.toSet()
    val knownGroupIds = prefs.all.entries
      .filter { it.key.startsWith("kind_") && it.value == "group" }
      .map { it.key.removePrefix("kind_") }
    val removed = knownGroupIds.filter { it !in currentIds }
    if (removed.isEmpty()) return
    withContext(Dispatchers.IO) {
      val editor = prefs.edit()
      for (convId in removed) {
        runCatching {
          val groupId = cipherGroupId(convId)
          val recipient = Recipient.externalGroupExact(groupId)
          if (hasRemovalNotice(context, convId)) {
            // Removed from this group: keep the thread visible with the
            // removal notice, group inactive, bindings kept so reopening
            // it never resurrects membership.
            SignalDatabase.threads.getThreadIdFor(recipient.id)?.let { threadId ->
              runCatching { SignalDatabase.threads.unarchiveConversation(threadId) }
            }
            runCatching { SignalDatabase.groups.setMember(groupId, false) }
          } else {
            SignalDatabase.threads.getThreadIdFor(recipient.id)?.let { threadId ->
              runCatching { SignalDatabase.threads.archiveConversation(threadId) }
              editor.remove("thread_$threadId")
            }
            runCatching { SignalDatabase.groups.setMember(groupId, false) }
          }
        }
        for (prefix in listOf(
          "kind_", "title_", "members_", "readonly_", "official_",
          "official_label_", "verified_", "peer_", "peer_username_",
          "avatar_", "recipient_"
        )) {
          editor.remove("$prefix$convId")
        }
      }
      editor.apply()
    }
  }

  /**
   * Note to Self must never carry the official badge/label (the official
   * account may be the signed-in account itself, and stale state can persist
   * across account switches), and any self messages stuck in sending state
   * from before the send-constraint fix complete immediately.
   */
  private suspend fun cleanSelfIdentityAndStuckMessages(context: Context) {
    withContext(Dispatchers.IO) {
      val self = Recipient.self()
      markVerified(context, self.id, false)
      markOfficial(context, self.id, false)
      if (SignalStore.releaseChannel.releaseChannelRecipientId == self.id) {
        SignalStore.releaseChannel.clearReleaseChannelRecipientId()
      }
      val about = self.about
      if (about == officialLabel(context) || about == "Official account" || about == "حساب رسمي") {
        runCatching { SignalDatabase.recipients.setAbout(self.id, null, null) }
      }
      val selfThreadId = SignalDatabase.threads.getThreadIdFor(self.id)
      if (selfThreadId != null) {
        for (messageId in SignalDatabase.messages.getPendingOutgoingMessageIds(selfThreadId)) {
          val outgoing = SignalDatabase.messages.getOutgoingMessageOrNull(messageId) ?: continue
          runCatching {
            org.thoughtcrime.securesms.jobs.PushSendJob.markAttachmentsUploaded(messageId, outgoing)
          }
          SignalDatabase.messages.markAsSent(messageId)
          SignalDatabase.messages.incrementDeliveryReceiptCount(
            outgoing.sentTimeMillis, self.id, System.currentTimeMillis())
          SignalDatabase.messages.incrementReadReceiptCount(
            outgoing.sentTimeMillis, self.id, System.currentTimeMillis())
          SignalDatabase.messages.incrementViewedReceiptCount(
            outgoing.sentTimeMillis, self.id, System.currentTimeMillis())
        }
        // Heal voice/photo/file bubbles recorded before 8.38.4: self
        // attachments never upload, so STARTED/PENDING in the self
        // thread is always stuck, never legitimately in-flight. Mark
        // DONE (notifies listeners) so the old spinner clears and the
        // note plays without delete/resend/clearing data.
        runCatching {
          val stuck = mutableListOf<Pair<Long, Long>>()
          SignalDatabase.rawDatabase.rawQuery(
            "SELECT a.message_id, a._id FROM attachment a " +
              "JOIN message m ON m._id = a.message_id " +
              "WHERE m.thread_id = ? AND a.transfer_state IN (?, ?) " +
              "AND a.data_file IS NOT NULL LIMIT 500",
            arrayOf(
              selfThreadId.toString(),
              AttachmentTable.TRANSFER_PROGRESS_STARTED.toString(),
              AttachmentTable.TRANSFER_PROGRESS_PENDING.toString()
            )
          ).use { c ->
            while (c.moveToNext()) stuck.add(c.getLong(0) to c.getLong(1))
          }
          for ((mid, aid) in stuck) {
            runCatching {
              SignalDatabase.attachments.setTransferState(
                mid,
                org.signal.core.models.database.AttachmentId(aid),
                AttachmentTable.TRANSFER_PROGRESS_DONE
              )
            }
          }
        }
      }
      runCatching { self.live().refresh() }
    }
  }

  /** Remove repeated "couldn't decrypt" placeholder rows inserted by older
   *  builds and clear their seen mappings so the real messages can sync
   *  again once decryptable. */
  private fun cleanupDecryptPlaceholders(context: Context) {
    val ids = mutableListOf<Long>()
    SignalDatabase.rawDatabase.rawQuery(
      "SELECT _id FROM message WHERE body LIKE '%مش قادر أفكها%'", null
    ).use { cursor -> while (cursor.moveToNext()) ids.add(cursor.getLong(0)) }
    if (ids.isEmpty()) return
    val seen = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    val editor = seen.edit()
    for ((key, value) in seen.all) {
      if ((value as? Long) in ids) editor.remove(key)
    }
    editor.apply()
    for (id in ids) runCatching { SignalDatabase.messages.deleteMessage(id) }
  }

  /** Mention badge (original mentions_self) must be set only when the
   *  mentioned user is the current user. Repair rows synced before the
   *  structured-mention fix, in both directions. */
  private fun repairMentionsSelf(context: Context) {
    val selfId = Recipient.self().id.toLong()
    val uid = client(context).session?.userId
      ?: Recipient.self().aci.orElse(null)?.toString()
    SignalDatabase.rawDatabase.execSQL(
      "UPDATE message SET mentions_self = CASE WHEN EXISTS (" +
        "SELECT 1 FROM mention WHERE mention.message_id = message._id AND (" +
        "mention.recipient_id = ? OR mention.recipient_id IN " +
        "(SELECT _id FROM recipient WHERE aci = ?))) THEN 1 ELSE 0 END " +
        "WHERE story_type = 0",
      arrayOf<Any>(selfId, uid ?: "")
    )
  }

  /** Deterministic V2 master key for a Cipher server group (same on all devices). */
  private fun cipherGroupMasterKey(convId: String): GroupMasterKey {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
      .digest("cipher-group-v2:$convId".toByteArray(Charsets.UTF_8))
    return GroupMasterKey(digest)
  }

  fun cipherGroupId(convId: String): GroupId.V2 = GroupId.v2(cipherGroupMasterKey(convId))

  private fun legacyCipherGroupId(convId: String): GroupId.V1 {
    val uuid = UUID.fromString(convId)
    val bytes = ByteBuffer.allocate(16)
      .putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array()
    return GroupId.v1(bytes)
  }

  /**
   * Strict conversation identity: a local recipient belongs to a server
   * conversation only when its deterministic identity matches exactly
   * (group: V2 group id derived from the server conversation UUID, or the
   * legacy V1 id derived from the same UUID; direct: peer ACI). Titles,
   * member sets and the thread-map cache are never identity evidence:
   * several groups can share the title "Cipher" and the same members,
   * and trusting a stale cache sent messages to the wrong group.
   */
  private fun recipientMatchesConversation(recipient: Recipient, conv: Conversation): Boolean =
    if (conv.kind == "group") {
      recipient.groupId.orElse(null)?.let {
        it == cipherGroupId(conv.id) || it == legacyCipherGroupId(conv.id)
      } == true
    } else {
      conv.peerId != null && recipient.aci.orElse(null)?.toString() == conv.peerId
    }

  /**
   * Resolve the server conversation for a local thread by deterministic
   * recipient identity only. A conflicting thread-map cache entry is
   * repaired to the deterministic conversation; when no conversation
   * matches deterministically this returns null (fail closed) instead of
   * trusting the cache, so a message can never be routed to a group the
   * opened thread does not provably belong to.
   */
  private fun resolveConversationStrict(
    context: Context, threadId: Long, recipient: Recipient,
    conversations: List<Conversation>
  ): Conversation? {
    val deterministic = conversations.filter { recipientMatchesConversation(recipient, it) }
    if (deterministic.size != 1) return null
    val conv = deterministic.single()
    val prefs = context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
    if (prefs.getString("thread_$threadId", null) != conv.id) {
      prefs.edit().putString("thread_$threadId", conv.id)
        .putString("kind_${conv.id}", conv.kind).apply()
    }
    return conv
  }

  /**
   * Original Groups V2 recipient for a Cipher server group: real V2 type
   * (no Legacy label), members/roles/access control from the server state,
   * original group settings/permissions UI. Server remains source of truth.
   */
  private fun ensureGroupRecipient(context: Context, conv: Conversation): Recipient {
    val masterKey = cipherGroupMasterKey(conv.id)
    val groupId = GroupId.v2(masterKey)
    val uid = client(context).session?.userId
    // Creator/owner identity comes from the server, never from "self":
    // the signed-in account is admin only when it actually created/owns
    // the group. groups.update below rewrites existing local groups too.
    val adminIds = conv.adminIds + listOfNotNull(conv.createdBy)
    val members = conv.memberIds.distinct().map { memberId ->
      DecryptedMember(
        aciBytes = ServiceId.ACI.parseOrThrow(memberId).toByteString(),
        role = if (memberId in adminIds) Member.Role.ADMINISTRATOR else Member.Role.DEFAULT,
        joinedAtRevision = 0,
        labelString = conv.memberLabels[memberId]?.first?.takeIf { it != "null" }.orEmpty(),
        labelEmoji = conv.memberLabels[memberId]?.second?.takeIf { it != "null" }.orEmpty()
      )
    }
    fun accessRequired(value: String) = when (value) {
      "administrator" -> AccessControl.AccessRequired.ADMINISTRATOR
      "unsatisfiable" -> AccessControl.AccessRequired.UNSATISFIABLE
      else -> AccessControl.AccessRequired.MEMBER
    }
    val invitePassword = context.getSharedPreferences("cipher_invite_link", Context.MODE_PRIVATE)
      .getString("pw_${conv.id}", null)
      ?.let { runCatching { unb64(it) }.getOrNull() }
      ?: conv.invitePassword?.let { runCatching { unb64(it) }.getOrNull() }
    val state = DecryptedGroup(
      title = conv.title,
      description = conv.description ?: "",
      isAnnouncementGroup = if (conv.announcementOnly) EnabledState.ENABLED
        else EnabledState.DISABLED,
      disappearingMessagesTimer = DecryptedTimer(duration = conv.disappearingTimer),
      accessControl = AccessControl(
        attributes = accessRequired(conv.attributesAccess),
        members = accessRequired(conv.membershipAccess),
        addFromInviteLink = when {
          !conv.inviteEnabled -> AccessControl.AccessRequired.UNSATISFIABLE
          conv.inviteApproval -> AccessControl.AccessRequired.ADMINISTRATOR
          else -> AccessControl.AccessRequired.ANY
        },
        memberLabel = accessRequired(conv.memberLabelAccess)
      ),
      revision = 0,
      members = members,
      requestingMembers = conv.requestingIds.map { requesterId ->
        org.signal.storageservice.storage.protos.groups.local.DecryptedRequestingMember(
          aciBytes = ServiceId.ACI.parseOrThrow(requesterId).toByteString(),
          timestamp = System.currentTimeMillis()
        )
      },
      bannedMembers = conv.bannedIds.map { bannedId ->
        org.signal.storageservice.storage.protos.groups.local.DecryptedBannedMember(
          serviceIdBytes = ServiceId.ACI.parseOrThrow(bannedId).toByteString(),
          timestamp = System.currentTimeMillis()
        )
      },
      inviteLinkPassword = invitePassword?.let { okio.ByteString.of(*it) }
        ?: okio.ByteString.EMPTY,
      terminated = conv.terminated
    )
    if (!SignalDatabase.groups.groupExists(groupId)) {
      SignalDatabase.groups.create(
        masterKey, state, null,
        org.thoughtcrime.securesms.database.GroupTable.computeVerifiedNameHash(conv.title)
      )
    } else {
      SignalDatabase.groups.update(groupId, state, null, null, true)
    }
    val recipient = Recipient.externalGroupExact(groupId)
    runCatching { SignalDatabase.recipients.setProfileSharing(recipient.id, true) }
    // The composer reads the disappearing timer from the recipient row,
    // not the DecryptedGroup: without this every group message was sent
    // with expiresIn = 0 and the countdown never appeared or decreased.
    runCatching {
      SignalDatabase.recipients.setExpireMessagesForGroup(recipient.id, conv.disappearingTimer)
    }
    runCatching { SignalDatabase.groups.setMember(groupId, !conv.pendingJoin) }
    return recipient
  }

  private fun displayBody(text: String): String {
    val parsed = runCatching { JSONObject(text) }.getOrNull() ?: return text
    return when {
      parsed.optBoolean("cipher_attachment") || parsed.optBoolean("cipher_attachments") ->
        parsed.optString("caption")
      parsed.optBoolean("cipher_quote") -> displayBody(parsed.optString("text"))
      parsed.optBoolean("cipher_mentions") -> parsed.optString("text")
      parsed.optBoolean("cipher_poll") -> parsed.optString("question")
      parsed.optBoolean("cipher_welcome") -> parsed.optString("text")
      parsed.optBoolean("cipher_story_reply") -> displayBody(parsed.optString("text"))
      parsed.optBoolean("cipher_edit") -> displayBody(parsed.optString("text"))
      // Control payloads carry no bubble body; previews render the
      // localized label at display time (previewForPayload).
      parsed.optBoolean("cipher_delete") -> ""
      parsed.optBoolean("cipher_admin_delete") -> ""
      parsed.optBoolean("cipher_group_notice") -> ""
      parsed.optBoolean("cipher_reaction") -> parsed.optString("emoji").ifBlank { "❤️" }
      parsed.optBoolean("cipher_pin") -> ""
      parsed.optBoolean("cipher_unpin") -> ""
      parsed.optBoolean("cipher_sticker") -> ""
      parsed.optBoolean("cipher_poll_vote") -> ""
      parsed.optBoolean("cipher_location") -> ""
      parsed.optBoolean("cipher_contact") || parsed.optBoolean("cipher_shared_contact") -> ""
      else -> text
    }
  }

  private fun pollFromPayload(text: String, authorId: Long): Poll? {
    val parsed = runCatching { JSONObject(text) }.getOrNull() ?: return null
    if (!parsed.optBoolean("cipher_poll")) return null
    val options = parsed.optJSONArray("options") ?: return null
    return Poll(
      question = parsed.optString("question"),
      allowMultipleVotes = parsed.optBoolean("allow_multiple"),
      pollOptions = (0 until options.length()).map { options.optString(it) },
      authorId = authorId
    )
  }

  /** Attachment payloads in a decrypted message (v2 bundle or legacy single). */
  private fun attachmentPayloads(text: String): List<JSONObject> {
    val parsed = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
    if (parsed.optBoolean("cipher_attachments")) {
      val arr = parsed.optJSONArray("items") ?: return emptyList()
      return (0 until arr.length()).map { arr.getJSONObject(it) }
    }
    return if (parsed.optBoolean("cipher_attachment")) listOf(parsed) else emptyList()
  }

  /**
   * Download + decrypt Cipher attachments and materialize them as original
   * local attachment files, so the original bubbles/viewer/player render
   * them (photo/video/file/voice) with no filename-text substitute.
   */
  private suspend fun materializeAttachments(
    context: Context, conv: Conversation, payloads: List<JSONObject>,
    downloadConversationId: String = conv.id
  ): List<Attachment> {
    // Announcement albums (up to 10 posters) download one by one: holding
    // every image's bytes in parallel can OOM low-memory phones. Order is
    // preserved either way; ordinary multi-media keeps the parallel path.
    val announcementAlbum = payloads.any {
      it.optString("bucket") == "cipher-announcements" && it.optBoolean("public")
    }
    if (payloads.size > 1 && !announcementAlbum) {
      return coroutineScope {
        payloads.map { payload ->
          async(Dispatchers.IO) { materializeAttachments(context, conv, listOf(payload), downloadConversationId) }
        }.flatMap { it.await() }
      }
    }
    val result = mutableListOf<Attachment>()
    for (payload in payloads) {
      val name = sanitizeFileName(payload.optString("name").ifBlank { "file" })
      val mime = payload.optString("mime").ifBlank { "application/octet-stream" }
      val cacheKey = UUID.nameUUIDFromBytes(
        "${conv.id}:${payload.optString("object")}".toByteArray(Charsets.UTF_8)
      ).toString()
      val cachedFile = File(File(context.cacheDir, "cipher_attachments"), "$cacheKey-$name")
      val embedded = payload.optString("data_b64")
      val bytes = if (embedded.isNotBlank()) {
        Base64.decode(embedded, Base64.NO_WRAP)
      } else if (cachedFile.exists() && cachedFile.length() > 0) {
        withContext(Dispatchers.IO) { cachedFile.readBytes() }
      } else {
        downloadAttachment(context, downloadConversationId, payload)
      }
      val file = withContext(Dispatchers.IO) {
        cachedFile.parentFile?.mkdirs()
        if (!cachedFile.exists() || cachedFile.length() != bytes.size.toLong()) {
          cachedFile.writeBytes(bytes)
        }
        cachedFile
      }
      var width = payload.optInt("width")
      var height = payload.optInt("height")
      if ((width <= 0 || height <= 0) && mime.startsWith("image/")) {
        runCatching {
          val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
          android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
          width = opts.outWidth; height = opts.outHeight
        }
      }
      result.add(
        UriAttachment(
          dataUri = android.net.Uri.fromFile(file),
          contentType = mime,
          transferState = AttachmentTable.TRANSFER_PROGRESS_DONE,
          size = bytes.size.toLong(),
          width = width.coerceAtLeast(0),
          height = height.coerceAtLeast(0),
          fileName = name,
          fastPreflightId = null,
          voiceNote = payload.optBoolean("voice_note"),
          borderless = payload.optBoolean("borderless"),
          videoGif = payload.optBoolean("video_gif"),
          quote = false,
          quoteTargetContentType = null,
          caption = payload.optString("caption").ifBlank { null },
          stickerLocator = payload.optJSONObject("sticker")?.let { st ->
            org.thoughtcrime.securesms.stickers.StickerLocator(
              st.optString("pack_id"), st.optString("pack_key"),
              st.optInt("sticker_id"), st.optString("emoji").ifBlank { null })
          },
          blurHash = null,
          audioHash = null,
          transformProperties = null
        )
      )
    }
    return result
  }

  /** Pull Cipher server messages into the original local thread (direct/group/official). */
  private val lastConversationSyncAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

  private val conversationSyncMutexes =
    java.util.concurrent.ConcurrentHashMap<String, Mutex>()

  suspend fun syncConversationMessages(context: Context, conv: Conversation, threadId: Long, fast: Boolean = false) {
    // Serialize every sync of one conversation (realtime, polling, chat
    // open, post-send): parallel passes both saw a message as unseen and
    // inserted duplicate bubbles for text/media/polls/reactions alike.
    val mutex = conversationSyncMutexes.getOrPut(conv.id) { Mutex() }
    mutex.withLock { syncConversationMessagesLocked(context, conv, threadId, fast) }
  }

  private suspend fun syncConversationMessagesLocked(context: Context, conv: Conversation, threadId: Long, fast: Boolean = false) {
    if (!fast) {
      val last = lastConversationSyncAt[conv.id] ?: 0L
      if (System.currentTimeMillis() - last < 12_000) return
    }
    lastConversationSyncAt[conv.id] = System.currentTimeMillis()
    val seen = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    val recipient = withContext(Dispatchers.IO) {
      SignalDatabase.threads.getRecipientForThreadId(threadId)
    } ?: return
    // Quarantine a mismapped thread instead of inserting this
    // conversation's messages into another group's thread.
    if (!recipientMatchesConversation(recipient, conv)) {
      val prefs = context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
      if (prefs.getString("thread_$threadId", null) == conv.id) {
        prefs.edit().remove("thread_$threadId").apply()
      }
      return
    }
    runCatching { refreshTombstones(context) }
    for (msg in fetchMessages(context, conv, if (fast) 15 else 200)) {
      if (isTombstoned(context, "message", msg.id) ||
        parseInstantMillis(msg.sentAt) <= clearCutoff(context, conv.id)) {
        // Deleted for me (here or another device): remove any local copy,
        // clean snippet/badge/notification, never re-insert.
        val localId = seen.getLong("s_${msg.id}", -1L)
        if (localId > 0) {
          withContext(Dispatchers.IO) {
            val record = SignalDatabase.messages.getMessageRecordOrNull(localId)
            if (record != null && record.threadId == threadId) {
              runCatching { SignalDatabase.messages.deleteMessage(localId) }
              runCatching { SignalDatabase.threads.update(threadId, true, false) }
            }
          }
          cancelCipherThreadNotification(context, threadId)
        }
        continue
      }
      if (msg.conversationId != conv.id) continue
      val parsed = runCatching { JSONObject(msg.text) }.getOrNull()
      if (parsed?.optBoolean("cipher_delete") == true ||
        parsed?.optBoolean("cipher_admin_delete") == true) {
        val isAdminDelete = parsed.optBoolean("cipher_admin_delete")
        val targetConv = seen.getString("c_${parsed.optString("target")}", null)
        if (targetConv != null && targetConv != conv.id) continue
        if (!seen.contains("s_${msg.id}")) {
          val targetLocalId = seen.getLong("s_${parsed.optString("target")}", -1L)
          if (targetLocalId <= 0) continue
          val author = if (msg.mine) Recipient.self()
            else Recipient.externalPush(ServiceId.ACI.parseOrThrow(msg.senderId))
          withContext(Dispatchers.IO) {
            val target = SignalDatabase.messages.getMessageRecordOrNull(targetLocalId)
            if (target != null && target.threadId == threadId) {
              // Sender rules: a plain delete-for-everyone is only honoured
              // from the message's own author. Admin deletes arrive as
              // server-created admin_delete rows (RPC-enforced owner/admin
              // + creator protection, direct inserts blocked by trigger),
              // so the deleter legitimately differs from the author and
              // the original UI renders "<admin> deleted this message".
              val fromAuthor = target.fromRecipient.id == author.id ||
                (msg.mine && target.isOutgoing)
              if (isAdminDelete || fromAuthor) {
                if (!target.isRemoteDelete) {
                  SignalDatabase.messages.markAsRemoteDelete(target, author.id)
                }
              }
            }
          }
          seen.edit().putLong("s_${msg.id}", targetLocalId)
            .putString("c_${msg.id}", conv.id)
            .putLong("t_${msg.id}", parseInstantMillis(msg.sentAt)).commit()
        }
        continue
      }
      if (parsed?.optBoolean("cipher_group_notice") == true) {
        if (!seen.contains("s_${msg.id}")) {
          val actorId = parsed.optString("actor_id").ifBlank { msg.senderId }
          val removedId = parsed.optString("removed_user_id")
          if (removedId.isBlank()) continue
          // 8.38.8: the member-events table is the single source for new
          // removals. If its row already materialized (same group, actor,
          // removed member, ~same instant), this legacy group_notice
          // message must not insert a second system row.
          val noticeTs = parseInstantMillis(msg.sentAt)
          if (hasGroupMemberEventMarker(context, "removed", conv.id, actorId, removedId, noticeTs)) {
            seen.edit().putLong("s_${msg.id}", -2L)
              .putString("c_${msg.id}", conv.id)
              .putLong("t_${msg.id}", noticeTs).commit()
            continue
          }
          val localId = runCatching {
            insertGroupRemovalNotice(
              context, conv.id, conv.title,
              actorId, parsed.optString("actor_name"),
              removedId, parsed.optString("removed_name"),
              timestamp = parseInstantMillis(msg.sentAt)
                .takeIf { it > 0 } ?: System.currentTimeMillis(),
              serverGuid = msg.id
            )
          }.getOrDefault(-1L)
          if (localId <= 0) continue
          // Marker so the member-events sync can dedupe the same removal
          // if this legacy row landed first (targeted realtime message
          // sync can beat the authoritative event sync).
          markGroupMemberEvent(context, "removed", conv.id, actorId, removedId,
            parseInstantMillis(msg.sentAt))
          seen.edit().putLong("s_${msg.id}", localId)
            .putString("c_${msg.id}", conv.id)
            .putLong("t_${msg.id}", parseInstantMillis(msg.sentAt)).commit()
        }
        continue
      }
      if (parsed?.optBoolean("cipher_reaction") == true) {
        val targetConv = seen.getString("c_${parsed.optString("target")}", null)
        if (targetConv != null && targetConv != conv.id) continue
        if (!seen.contains("s_${msg.id}")) {
          val targetLocalId = seen.getLong("s_${parsed.optString("target")}", -1L)
          if (targetLocalId <= 0) continue
          val author = if (msg.mine) Recipient.self()
            else Recipient.externalPush(ServiceId.ACI.parseOrThrow(msg.senderId))
          val sentAt = parseInstantMillis(msg.sentAt)
          withContext(Dispatchers.IO) {
            if (parsed.optBoolean("remove")) {
              SignalDatabase.reactions.deleteReaction(MessageId(targetLocalId), author.id)
            } else {
              SignalDatabase.reactions.addReaction(
                MessageId(targetLocalId),
                ReactionRecord(
                  emoji = parsed.optString("emoji").ifBlank { "❤️" },
                  author = author.id,
                  dateSent = sentAt,
                  dateReceived = System.currentTimeMillis()
                )
              )
            }
          }
          seen.edit().putLong("s_${msg.id}", targetLocalId)
            .putString("c_${msg.id}", conv.id)
            .putLong("t_${msg.id}", sentAt).commit()
        }
        continue
      }
      if (parsed?.optBoolean("cipher_poll_vote") == true) {
        val targetConv = seen.getString("c_${parsed.optString("target")}", null)
        if (targetConv != null && targetConv != conv.id) continue
        if (!seen.contains("s_${msg.id}")) {
          val targetLocalId = seen.getLong("s_${parsed.optString("target")}", -1L)
          if (targetLocalId > 0) {
            runCatching {
              withContext(Dispatchers.IO) {
                val pollId = SignalDatabase.polls.getPollId(targetLocalId)
                if (pollId != null) {
                  val voter = if (msg.mine) Recipient.self()
                    else Recipient.externalPush(ServiceId.ACI.parseOrThrow(msg.senderId))
                  val voteCount = parsed.optLong("vote_count")
                  if (voteCount > SignalDatabase.polls.getCurrentPollVoteCount(pollId, voter.id.toLong())) {
                    val allOptionIds = SignalDatabase.polls.getPollOptionIds(pollId)
                    val indexes = parsed.optJSONArray("options") ?: JSONArray()
                    val optionIds = (0 until indexes.length())
                      .map { indexes.optInt(it) }
                      .filter { it in allOptionIds.indices }
                      .map { allOptionIds[it] }
                    SignalDatabase.polls.insertVotes(
                      pollId, optionIds, voter.id.toLong(), voteCount, MessageId(targetLocalId))
                  }
                }
              }
            }
            seen.edit().putLong("s_${msg.id}", targetLocalId)
              .putString("c_${msg.id}", conv.id).apply()
          }
        }
        continue
      }
      // Message edit: apply to the original local row through the original
      // edit-revision path, never as a new bubble. If the target has not
      // synced yet, leave this row unseen so a later sync retries it.
      if (parsed?.optBoolean("cipher_edit") == true) {
        val targetConv = seen.getString("c_${parsed.optString("target")}", null)
        if (targetConv != null && targetConv != conv.id) continue
        if (!seen.contains("s_${msg.id}")) {
          val targetLocalId = seen.getLong("s_${parsed.optString("target")}", -1L)
          if (targetLocalId <= 0) continue
          val editSentAt = parseInstantMillis(msg.sentAt)
          val appliedId = withContext(Dispatchers.IO) {
            val target = SignalDatabase.messages.getMessageRecordOrNull(targetLocalId)
              as? org.thoughtcrime.securesms.database.model.MmsMessageRecord
              ?: return@withContext -1L
            if (msg.mine) {
              targetLocalId
            } else {
              val author = Recipient.externalPush(ServiceId.ACI.parseOrThrow(msg.senderId))
              SignalDatabase.messages.insertEditMessageInbox(
                IncomingMessage(
                  type = MessageType.NORMAL,
                  from = author.id,
                  sentTimeMillis = editSentAt,
                  serverTimeMillis = editSentAt,
                  receivedTimeMillis = target.dateReceived,
                  body = displayBody(msg.text),
                  linkPreviews = materializeLinkPreviews(context, conv, msg.text),
                  serverGuid = msg.id,
                  messageRanges = parseRanges(msg.text),
                  mentions = parseMentions(context, conv, msg.text)
                ),
                target
              ).orElse(null)?.messageId ?: -1L
            }
          }
          if (appliedId <= 0) continue
          seen.edit().putLong("s_${msg.id}", appliedId)
            .putString("c_${msg.id}", conv.id)
            .putString("l_$appliedId", msg.id).putLong("t_${msg.id}", editSentAt).commit()
          withContext(Dispatchers.IO) { SignalDatabase.threads.update(threadId, true) }
        }
        continue
      }
      // Pin/unpin: apply through the original pinned-message tables so the
      // original banner/sheet render it. Target must already be synced;
      // otherwise leave unseen and retry on a later sync.
      if (parsed?.optBoolean("cipher_pin") == true || parsed?.optBoolean("cipher_unpin") == true) {
        val targetConv = seen.getString("c_${parsed.optString("target")}", null)
        if (targetConv != null && targetConv != conv.id) continue
        if (!seen.contains("s_${msg.id}")) {
          val targetLocalId = seen.getLong("s_${parsed.optString("target")}", -1L)
          if (targetLocalId <= 0) continue
          val pinSentAt = parseInstantMillis(msg.sentAt)
          val applied = withContext(Dispatchers.IO) {
            val target = SignalDatabase.messages.getMessageRecordOrNull(targetLocalId)
              ?: return@withContext false
            if (msg.mine) {
              true
            } else if (parsed.optBoolean("cipher_unpin")) {
              SignalDatabase.messages.unpinMessage(targetLocalId, target.threadId)
              true
            } else {
              val author = Recipient.externalPush(ServiceId.ACI.parseOrThrow(msg.senderId))
              val duration = parsed.optLong("duration", Long.MAX_VALUE)
              SignalDatabase.messages.insertMessageInbox(
                IncomingMessage(
                  type = MessageType.PINNED_MESSAGE,
                  from = author.id,
                  sentTimeMillis = pinSentAt,
                  serverTimeMillis = pinSentAt,
                  receivedTimeMillis = pinSentAt,
                  serverGuid = msg.id,
                  messageExtras = MessageExtras(
                    pinnedMessage = PinnedMessage(
                      pinnedMessageId = targetLocalId,
                      targetAuthorAci = author.requireAci().toByteString(),
                      targetTimestamp = target.dateSent,
                      pinDurationInSeconds = duration
                    )
                  )
                ),
                candidateThreadId = threadId
              ).orElse(null) != null
            }
          }
          if (!applied) continue
          seen.edit().putLong("s_${msg.id}", targetLocalId)
            .putString("c_${msg.id}", conv.id)
            .putLong("t_${msg.id}", pinSentAt).commit()
          withContext(Dispatchers.IO) { SignalDatabase.threads.update(threadId, true) }
        }
        continue
      }
      val payloads = attachmentPayloads(msg.text)
      val seenLocalId = seen.getLong("s_${msg.id}", -1L)
      if (seenLocalId > 0 && seen.contains("s_${msg.id}")) {
        val existingRecord = withContext(Dispatchers.IO) {
          SignalDatabase.messages.getMessageRecordOrNull(seenLocalId)
        }
        if (existingRecord == null) {
          // We synced this bubble before and it is gone locally: the user
          // deleted it for me (any type: text/media/poll/official/group/
          // direct/note). Tombstone it instead of resurrecting it.
          addTombstone(context, "message", msg.id, conv.id)
          withContext(Dispatchers.IO) {
            runCatching { SignalDatabase.threads.update(threadId, true, false) }
          }
          continue
        }
      }
      val seenRecord = if (seenLocalId > 0) withContext(Dispatchers.IO) {
        SignalDatabase.messages.getMessageRecordOrNull(seenLocalId)
      } else null
      val seenInThisThread = seenRecord?.threadId == threadId
      // Dedupe/repair: a server message already synced into another live
      // thread is cross-group contamination (or a legacy archived thread).
      // Quarantine the mismapped local row only (server data untouched),
      // clear its seen mapping, and re-insert into this correct thread.
      if (seenRecord != null && !seenInThisThread) {
        val mappedConv = seen.getString("c_${msg.id}", null)
        if (mappedConv != null && mappedConv != conv.id) continue
        withContext(Dispatchers.IO) {
          runCatching { SignalDatabase.messages.deleteMessage(seenRecord.id) }
          runCatching { SignalDatabase.threads.update(seenRecord.threadId, true) }
        }
        seen.edit().remove("s_${msg.id}").remove("l_${seenRecord.id}")
          .remove("a_${msg.id}").commit()
      }
      if (seen.contains("s_${msg.id}") && seenInThisThread) {
        // Disappearing message whose server expiry passed: delete the
        // local bubble on this side too (original manager handles rows
        // that carry expiresIn; this covers rows synced before the fix).
        if (msg.expiresAtMillis > 0 && msg.expiresAtMillis <= System.currentTimeMillis()) {
          withContext(Dispatchers.IO) {
            runCatching { SignalDatabase.messages.deleteMessage(seenLocalId) }
            runCatching { SignalDatabase.threads.update(threadId, true) }
          }
          continue
        }
        // Upgrade legacy filename-text bubbles to real original attachments.
        val localId = seen.getLong("s_${msg.id}", -1L)
        if (payloads.isNotEmpty() && localId > 0 && !seen.getBoolean("a_${msg.id}", false)) {
          val existing = withContext(Dispatchers.IO) {
            SignalDatabase.attachments.getAttachmentsForMessage(localId)
          }
          if (existing.isEmpty()) {
            runCatching {
              val attachments = materializeAttachments(context, conv, payloads)
              withContext(Dispatchers.IO) {
                SignalDatabase.attachments.insertAttachmentsForMessage(localId, attachments, emptyList())
                SignalDatabase.messages.updateMessageBody(localId, displayBody(msg.text))
                SignalDatabase.threads.update(threadId, true)
              }
            }.onSuccess { seen.edit().putBoolean("a_${msg.id}", true).apply() }
          } else {
            seen.edit().putBoolean("a_${msg.id}", true).apply()
          }
        }
        // Own message already on the server but local row still pending
        // (process died between insert and markAsSent): complete it
        // instead of leaving the spinner forever.
        if (msg.mine && seenRecord != null &&
          seenRecord.isPending) {
          withContext(Dispatchers.IO) {
            // Server row exists: upload finished, clear the Processing
            // spinner too, not only the message pending state.
            runCatching {
              SignalDatabase.messages.getOutgoingMessageOrNull(seenLocalId)?.let {
                org.thoughtcrime.securesms.jobs.PushSendJob
                  .markAttachmentsUploaded(seenLocalId, it)
              }
            }
            runCatching { SignalDatabase.messages.markAsSent(seenLocalId) }
          }
        }
        // Receipt retry: if the bubble materialized but the receipt POST
        // failed, the seen branch used to skip forever and the sender
        // never saw delivery even though the message was visible here.
        if (!msg.mine) {
          val receipted = context.getSharedPreferences("cipher_receipts_done", Context.MODE_PRIVATE)
          if (!receipted.getBoolean("d_" + msg.id, false)) {
            CoroutineScope(Dispatchers.IO).launch {
              runCatching { client(context).markReceipt(msg.id, delivered = true, read = false) }
                .onSuccess { receipted.edit().putBoolean("d_" + msg.id, true).commit() }
            }
          }
        }
        // Repair replies synced before stable quote identity: point the
        // quote at the exact local original (server id -> date_sent/author)
        // and clear the missing flag; add the quoted attachment if absent.
        runCatching {
          val repairedQuote = parseQuote(context, msg.text)
          val existingQuote = (seenRecord as? org.thoughtcrime.securesms.database.model.MmsMessageRecord)?.quote
          if (repairedQuote != null && seenLocalId > 0 &&
            (existingQuote == null || existingQuote.isOriginalMissing ||
              existingQuote.id != repairedQuote.id ||
              existingQuote.author != repairedQuote.author ||
              existingQuote.displayText?.toString() != repairedQuote.text)
          ) {
            withContext(Dispatchers.IO) {
              SignalDatabase.rawDatabase.execSQL(
                "UPDATE message SET quote_id = ?, quote_author = ?, quote_body = ?, " +
                  "quote_missing = 0, quote_type = ? WHERE _id = ?",
                arrayOf<Any>(
                  repairedQuote.id, repairedQuote.author.serialize(),
                  repairedQuote.text, repairedQuote.type.code, seenLocalId
                )
              )
              runCatching {
                AppDependencies.databaseObserver.notifyMessageUpdateObservers(MessageId(seenLocalId))
              }
            }
          }
          // Link-preview repair: a bubble synced before preview
          // transport (or by an older build) gains the original
          // preview card + thumbnail from the E2E payload.
          runCatching {
            val record = seenRecord as? org.thoughtcrime.securesms.database.model.MmsMessageRecord
            if (record != null && seenLocalId > 0 && record.linkPreviews.isEmpty() &&
              linkPreviewsArray(msg.text) != null &&
              !seen.getBoolean("lp_${msg.id}", false)
            ) {
              val previews = materializeLinkPreviews(context, conv, msg.text)
              if (previews.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                  val thumbs = previews.mapNotNull { it.thumbnail.orElse(null) }
                  val inserted = if (thumbs.isEmpty()) emptyMap() else
                    SignalDatabase.attachments.insertAttachmentsForMessage(
                      seenLocalId, thumbs, emptyList())
                  val serialized = SignalDatabase.messages
                    .getSerializedLinkPreviews(inserted, previews)
                  if (!serialized.isNullOrBlank()) {
                    SignalDatabase.rawDatabase.execSQL(
                      "UPDATE message SET link_previews = ? WHERE _id = ?",
                      arrayOf<Any>(serialized, seenLocalId))
                    AppDependencies.databaseObserver
                      .notifyMessageUpdateObservers(MessageId(seenLocalId))
                  }
                }
                seen.edit().putBoolean("lp_${msg.id}", true).apply()
              }
            }
          }
          // Backfill the reply-directly origin (group conversation +
          // original server id) for bubbles synced before it was stored,
          // so tapping their quote navigates to the group original.
          if (conv.kind == "direct" && seenLocalId > 0) {
            rememberQuoteGroupName(context, seenLocalId, quoteGroupNameFromPayload(msg.text))
            val (originConvId, originalServerId) = quoteOriginFromPayload(msg.text)
            rememberQuoteOrigin(context, seenLocalId, originConvId, originalServerId)
          }
          val quotePayload = quoteAttachmentPayload(msg.text)
          if (quotePayload != null && seenLocalId > 0 &&
            !seen.getBoolean("qa_${msg.id}", false)
          ) {
            val payloadConv = quotePayload.optString("conversation_id")
            val directReplyQuote = conv.kind == "direct" &&
              quoteGroupNameFromPayload(msg.text) != null && payloadConv.isNotBlank()
            if (payloadConv.isBlank() || payloadConv == conv.id || directReplyQuote) {
              val att = runCatching {
                materializeAttachments(
                  context, conv, listOf(quotePayload),
                  downloadConversationId = if (directReplyQuote) payloadConv else conv.id
                ).firstOrNull()
              }.getOrNull()
              if (att != null) {
                withContext(Dispatchers.IO) {
                  val existing = SignalDatabase.attachments.getAttachmentsForMessage(seenLocalId)
                  if (existing.none { it.quote }) {
                    SignalDatabase.attachments.insertAttachmentsForMessage(
                      seenLocalId, emptyList(), listOf(att))
                  }
                  runCatching {
                    AppDependencies.databaseObserver.notifyMessageUpdateObservers(MessageId(seenLocalId))
                  }
                }
                seen.edit().putBoolean("qa_${msg.id}", true).apply()
              }
            }
          }
        }
        continue
      }
      val sentAt = parseInstantMillis(msg.sentAt)
      // Already-expired disappearing message we never saw: never insert it.
      if (msg.expiresAtMillis > 0 && msg.expiresAtMillis <= System.currentTimeMillis()) {
        continue
      }
      // Download/decrypt first; on failure leave unseen so a later sync retries.
      val attachments = if (payloads.isEmpty()) emptyList() else runCatching {
        materializeAttachments(context, conv, payloads)
      }.getOrNull() ?: continue
      val isStoryReply = parsed?.optBoolean("cipher_story_reply") == true
      val storyReplyLocalId = if (isStoryReply) {
        storyMap(context).getLong("s_${parsed?.optString("story")}", -1L)
      } else -1L
      val quoteAttachment = quoteAttachmentPayload(msg.text)?.let { payload ->
        // Strict conversation binding for the quoted attachment, except a
        // reply-directly quote: the quoted media lives in the group
        // conversation, the reply in the direct one. Storage RLS still
        // requires membership of the group to download it.
        val payloadConv = payload.optString("conversation_id")
        val directReplyQuote = conv.kind == "direct" &&
          quoteGroupNameFromPayload(msg.text) != null && payloadConv.isNotBlank()
        if (payloadConv.isNotBlank() && payloadConv != conv.id && !directReplyQuote) null
        else runCatching {
          materializeAttachments(
            context, conv, listOf(payload),
            downloadConversationId = if (directReplyQuote) payloadConv else conv.id
          ).firstOrNull()
        }.getOrNull()
      }
      val mentions = parseMentions(context, conv, msg.text)
      val mentionsSelf = mentions.any { it.recipientId == Recipient.self().id }
      val linkPreviews = materializeLinkPreviews(context, conv, msg.text)
      val isTerminate = parsed?.optBoolean("cipher_poll_terminate") == true
      val terminateTargetLocalId = if (isTerminate) {
        seen.getLong("s_${parsed?.optString("target")}", -1L)
      } else -1L
      if (isTerminate && terminateTargetLocalId <= 0) continue
      // Own server row whose local pending bubble was never mapped
      // (send landed, mapping/markAsSent did not): adopt that exact
      // bubble by deterministic client_message_id instead of inserting
      // a duplicate outbox copy and leaving the original pending.
      if (msg.mine && msg.clientMessageId.isNotBlank()) {
        val uid = client(context).session?.userId
        val pendingLocalId = withContext(Dispatchers.IO) {
          runCatching {
            SignalDatabase.rawDatabase.rawQuery(
              "SELECT _id, date_sent FROM message WHERE thread_id = ?",
              arrayOf(threadId.toString())
            ).use { cursor ->
              var found = -1L
              while (cursor.moveToNext()) {
                val candidateId = cursor.getLong(0)
                val candidateSent = cursor.getLong(1)
                val expected = UUID.nameUUIDFromBytes(
                  "cipher-local:$uid:$threadId:$candidateId:$candidateSent"
                    .toByteArray(Charsets.UTF_8)
                ).toString()
                if (expected == msg.clientMessageId) { found = candidateId; break }
              }
              found
            }
          }.getOrDefault(-1L)
        }
        if (pendingLocalId > 0) {
          seen.edit().putLong("s_${msg.id}", pendingLocalId)
            .putString("c_${msg.id}", conv.id)
            .putString("l_$pendingLocalId", msg.id)
            .putLong("t_${msg.id}", sentAt).commit()
          withContext(Dispatchers.IO) {
            runCatching {
              SignalDatabase.messages.getOutgoingMessageOrNull(pendingLocalId)?.let {
                org.thoughtcrime.securesms.jobs.PushSendJob
                  .markAttachmentsUploaded(pendingLocalId, it)
              }
            }
            runCatching { SignalDatabase.messages.markAsSent(pendingLocalId) }
          }
          continue
        }
      }
      val localId = withContext(Dispatchers.IO) {
        if (msg.mine) {
          val result = SignalDatabase.messages.insertMessageOutbox(
            OutgoingMessage(
              threadRecipient = recipient,
              sentTimeMillis = sentAt,
              body = displayBody(msg.text),
              isSecure = true,
              isGroup = conv.kind == "group",
              attachments = attachments,
              parentStoryId = if (storyReplyLocalId > 0)
                org.thoughtcrime.securesms.database.model.ParentStoryId.DirectReply(storyReplyLocalId)
                else null,
              mentions = mentions,
              bodyRanges = parseRanges(msg.text),
              outgoingQuote = parseQuote(context, msg.text, quoteAttachment),
              linkPreviews = linkPreviews,
              expiresIn = msg.expiresInSeconds * 1000L,
              poll = pollFromPayload(msg.text, Recipient.self().id.toLong()),
              messageExtras = if (isTerminate) MessageExtras(
                pollTerminate = PollTerminate(
                  question = parsed?.optString("question") ?: "",
                  messageId = terminateTargetLocalId,
                  targetTimestamp = seen.getLong("t_${parsed?.optString("target")}", sentAt)
                )
              ) else null
            ), threadId, false, null
          )
          SignalDatabase.messages.markAsSent(result.messageId)
          result.messageId
        } else {
          val author = Recipient.externalPush(ServiceId.ACI.parseOrThrow(msg.senderId))
          SignalDatabase.messages.insertMessageInbox(
            IncomingMessage(
              type = if (isTerminate) MessageType.POLL_TERMINATE else MessageType.NORMAL,
              from = author.id,
              sentTimeMillis = sentAt,
              serverTimeMillis = sentAt,
              receivedTimeMillis = sentAt,
              body = displayBody(msg.text),
              serverGuid = msg.id,
              attachments = attachments,
              parentStoryId = if (storyReplyLocalId > 0)
                org.thoughtcrime.securesms.database.model.ParentStoryId.DirectReply(storyReplyLocalId)
                else null,
              isStoryReaction = isStoryReply && parsed?.optBoolean("reaction") == true,
              mentions = mentions,
              messageRanges = parseRanges(msg.text),
              quote = parseQuote(context, msg.text, quoteAttachment),
              linkPreviews = linkPreviews,
              expiresIn = msg.expiresInSeconds * 1000L,
              poll = pollFromPayload(msg.text, author.id.toLong()),
              messageExtras = if (isTerminate) MessageExtras(
                pollTerminate = PollTerminate(
                  question = parsed?.optString("question") ?: "",
                  messageId = terminateTargetLocalId,
                  targetTimestamp = seen.getLong("t_${parsed?.optString("target")}", sentAt)
                )
              ) else null
            ),
            candidateThreadId = threadId
          ).orElse(null)?.messageId ?: -1L
        }
      }
      if (localId <= 0) {
        // insertMessageInbox returns empty when a row with this server
        // guid already exists (e.g. synced into a legacy thread). Adopt
        // that row into this thread instead of retrying forever with a
        // placeholder preview and no bubble in the opened chat.
        val existingId = withContext(Dispatchers.IO) {
          runCatching {
            SignalDatabase.rawDatabase.rawQuery(
              "SELECT _id, thread_id FROM message WHERE server_guid = ? LIMIT 1",
              arrayOf(msg.id)
            ).use { cursor ->
              if (cursor.moveToFirst()) cursor.getLong(0) to cursor.getLong(1) else null
            }
          }.getOrNull()
        }
        if (existingId != null) {
          withContext(Dispatchers.IO) {
            if (existingId.second != threadId) {
              runCatching {
                SignalDatabase.rawDatabase.execSQL(
                  "UPDATE message SET thread_id = ? WHERE _id = ?",
                  arrayOf<Any>(threadId, existingId.first)
                )
              }
              runCatching { SignalDatabase.threads.update(existingId.second, true, false) }
            }
            runCatching { SignalDatabase.threads.update(threadId, true, false) }
          }
          seen.edit().putLong("s_${msg.id}", existingId.first)
            .putString("c_${msg.id}", conv.id)
            .putString("l_${existingId.first}", msg.id)
            .putLong("t_${msg.id}", sentAt).commit()
        }
        continue
      }
      seen.edit().putLong("s_${msg.id}", localId)
        .putString("c_${msg.id}", conv.id)
        .putString("l_$localId", msg.id).putLong("t_${msg.id}", sentAt)
        .putBoolean("a_${msg.id}", payloads.isNotEmpty()).commit()
      if (conv.kind == "direct") {
        rememberQuoteGroupName(context, localId, quoteGroupNameFromPayload(msg.text))
        val (originConvId, originalServerId) = quoteOriginFromPayload(msg.text)
        rememberQuoteOrigin(context, localId, originConvId, originalServerId)
      }
      if (!msg.mine) {
        runCatching {
          AppDependencies.typingStatusRepository.onTypingStopped(
            threadId,
            Recipient.externalPush(ServiceId.ACI.parseOrThrow(msg.senderId)), 1, false
          )
        }
      }
      // Receipt only after the bubble is materialized locally; receipting
      // at fetch time told the sender "delivered" for messages that never
      // appeared inside the chat.
      if (!msg.mine) {
        val receipted = context.getSharedPreferences("cipher_receipts_done", Context.MODE_PRIVATE)
        if (!receipted.getBoolean("d_" + msg.id, false)) {
          CoroutineScope(Dispatchers.IO).launch {
            runCatching { client(context).markReceipt(msg.id, delivered = true, read = false) }
              .onSuccess { receipted.edit().putBoolean("d_" + msg.id, true).commit() }
          }
        }
      }
      if (!msg.mine && System.currentTimeMillis() - sentAt < 10 * 60_000 &&
        (!recipient.isMuted || mentionsSelf)
      ) {
        val senderName = runCatching { profileName(context, msg.senderId) }
          .getOrDefault(conv.title)
        val title = if (conv.kind == "group") conv.title else senderName
        val text = previewForPayload(context, msg.text, deletedByMe = msg.mine).ifBlank {
          if (payloads.isNotEmpty()) context.getString(R.string.CipherPreview__attachment)
          else context.getString(R.string.SingleRecipientNotificationBuilder_new_message)
        }
        notifyCipherItem(
          context, (threadId and 0x3fffffff).toInt(), title,
          if (mentionsSelf && conv.kind == "group") {
            context.getString(R.string.CipherPreview__mentioned_you, senderName, text)
          } else text,
          threadId, recipient.id,
          senderName = senderName,
          senderId = runCatching {
            Recipient.externalPush(ServiceId.ACI.parseOrThrow(msg.senderId)).id
          }.getOrNull(),
          isGroup = conv.kind == "group",
          // Official/no-reply direct, announcement group without posting
          // rights, suspended/terminated group: Mark as read + Mute only.
          canReply = canReplyToConversation(context, conv),
          timestamp = sentAt,
          dedupeKey = "msg_${msg.id}", localMessageId = localId
        )
      }
    }
    // Receipts are tick bookkeeping: run them off this conversation's
    // sync mutex so the next incoming message is never queued behind
    // receipt REST calls. A try-lock keeps concurrent receipt passes
    // from double-incrementing; the next sync reconciles anyway.
    CoroutineScope(Dispatchers.IO).launch {
      if (receiptSyncMutex.tryLock()) {
        try {
          runCatching { syncReceipts(context, conv, fast) }
          runCatching { markReadReceiptsForThread(context, conv, threadId) }
        } finally {
          receiptSyncMutex.unlock()
        }
      }
    }
  }

  private val receiptSyncMutex = Mutex()

  /** Read tick only when the original UI has actually marked incoming
   *  messages read (chat opened), never on mere delivery/materialize.
   *  Groups aggregate per member on the sender side via syncReceipts. */
  private suspend fun markReadReceiptsForThread(context: Context, conv: Conversation, threadId: Long) {
    val seen = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    val done = context.getSharedPreferences("cipher_receipts_done", Context.MODE_PRIVATE)
    val serverIds = seen.all.keys.filter { it.startsWith("s_") }
      .map { it.removePrefix("s_") }
      .filter { seen.getString("c_$it", null) == conv.id && !done.getBoolean("r_$it", false) }
    if (serverIds.isEmpty()) return
    val uid = client(context).session?.userId ?: return
    for (serverId in serverIds) {
      val localId = seen.getLong("s_$serverId", -1L)
      if (localId <= 0) continue
      val isReadIncoming = withContext(Dispatchers.IO) {
        runCatching {
          SignalDatabase.rawDatabase.rawQuery(
            "SELECT read, from_recipient_id FROM message WHERE _id = ? AND thread_id = ?",
            arrayOf(localId.toString(), threadId.toString())
          ).use { cursor ->
            cursor.moveToFirst() && cursor.getInt(0) == 1 &&
              Recipient.resolved(
                org.signal.core.models.recipients.RecipientId.from(cursor.getLong(1))
              ).aci.orElse(null)?.toString() != uid
          }
        }.getOrDefault(false)
      }
      if (!isReadIncoming) continue
      runCatching { client(context).markReceipt(serverId, delivered = true, read = true) }
        .onSuccess { done.edit().putBoolean("r_$serverId", true)
          .putBoolean("d_$serverId", true).commit() }
    }
  }

  /** Apply server delivery/read receipts to original outgoing messages. */
  private suspend fun syncReceipts(context: Context, conv: Conversation, fast: Boolean = false) {
    val seen = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    var myServerIds = seen.all.keys.filter { it.startsWith("s_") }
      .map { it.removePrefix("s_") }
      .filter { seen.getString("c_$it", null).let { c -> c == null || c == conv.id } }
    if (fast) {
      // Receipt ticks only matter for recent sends; the full pass (poll)
      // still reconciles everything.
      myServerIds = myServerIds.sortedByDescending { seen.getLong("t_$it", 0L) }.take(60)
    }
    if (myServerIds.isEmpty()) return
    val rows = runCatching {
      JSONArray(rest(context, "GET",
        "/rest/v1/cipher_message_receipts?message_id=in.(${myServerIds.joinToString(",")})" +
          "&select=message_id,user_id,delivered_at,read_at", null))
    }.getOrNull() ?: return
    val uid = client(context).session?.userId
    for (i in 0 until rows.length()) {
      val row = rows.getJSONObject(i)
      val serverId = row.optString("message_id")
      val authorId = row.optString("user_id")
      if (authorId == uid) continue
      val sentAt = seen.getLong("t_$serverId", 0L)
      if (sentAt == 0L) continue
      val author = withContext(Dispatchers.IO) {
        Recipient.externalPush(ServiceId.ACI.parseOrThrow(authorId))
      }
      if (!row.isNull("delivered_at") && !seen.getBoolean("d_${serverId}_$authorId", false)) {
        withContext(Dispatchers.IO) {
          SignalDatabase.messages.incrementDeliveryReceiptCount(sentAt, author.id, System.currentTimeMillis())
        }
        seen.edit().putBoolean("d_${serverId}_$authorId", true).apply()
      }
      if (!row.isNull("read_at") && !seen.getBoolean("r_${serverId}_$authorId", false)) {
        withContext(Dispatchers.IO) {
          // Colored ticks imply delivered: never show read without the
          // second tick if the delivery receipt was missed/reordered.
          if (!seen.getBoolean("d_${serverId}_$authorId", false)) {
            SignalDatabase.messages.incrementDeliveryReceiptCount(sentAt, author.id, System.currentTimeMillis())
          }
          SignalDatabase.messages.incrementReadReceiptCount(sentAt, author.id, System.currentTimeMillis())
        }
        seen.edit().putBoolean("r_${serverId}_$authorId", true)
          .putBoolean("d_${serverId}_$authorId", true).apply()
      }
    }
  }

  private val outboxMutex = Mutex()
  @Volatile private var lastOutboxSweepAt = 0L

  /**
   * Recover outgoing messages stranded in the local outbox (send job
   * died, lifespan expired, queue blocked behind a long backoff, or the
   * process was killed mid-send). Idempotent: the server insert keys on
   * (sender, device, client_message_id), so a message that actually
   * landed is adopted, never duplicated. Runs on the sync loop and on
   * realtime reconnect; per-thread order is preserved by stopping that
   * thread at its first failure.
   */
  suspend fun sweepPendingOutbox(context: Context) {
    if (client(context).session?.userId == null) return
    val now = System.currentTimeMillis()
    if (now - lastOutboxSweepAt < 10_000) return
    lastOutboxSweepAt = now
    if (!outboxMutex.tryLock()) return
    try {
      val pending = withContext(Dispatchers.IO) {
        runCatching {
          SignalDatabase.rawDatabase.rawQuery(
            "SELECT _id, thread_id FROM message " +
              "WHERE (type & 31) IN (21, 22) AND date_sent < ? " +
              "AND COALESCE(scheduled_date, -1) <= 0 " +
              "ORDER BY date_sent ASC, _id ASC LIMIT 50",
            arrayOf((now - 15_000).toString())
          ).use { cursor ->
            val rows = mutableListOf<Pair<Long, Long>>()
            while (cursor.moveToNext()) rows.add(cursor.getLong(0) to cursor.getLong(1))
            rows
          }
        }.getOrDefault(emptyList())
      }
      if (pending.isEmpty()) return
      val seen = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
      val failedThreads = mutableSetOf<Long>()
      for ((messageId, threadId) in pending) {
        if (threadId in failedThreads) continue
        if (seen.getString("l_$messageId", null) != null) {
          withContext(Dispatchers.IO) {
            runCatching { SignalDatabase.messages.markAsSent(messageId) }
          }
          continue
        }
        val ok = runCatching { handleOriginalSend(context, messageId) }
          .getOrDefault(false)
        if (!ok) failedThreads.add(threadId)
      }
    } finally {
      outboxMutex.unlock()
    }
  }

  /**
   * Original send-job intercept: direct/group/note messages composed in the
   * original ConversationActivity are delivered via Cipher Supabase, then the
   * original job completes (sent state + receipts). Returns false when the
   * message is not a Cipher/self message.
   */
  private suspend fun uploadOneAttachment(
    context: Context, conv: Conversation,
    attachment: org.thoughtcrime.securesms.attachments.Attachment,
    objectName: String
  ): JSONObject {
    val uri = attachment.uri ?: throw IllegalStateException("مش قادر أقرأ الملف")
    if (attachment.size > 95L * 1024 * 1024) {
      throw IllegalStateException("الملف أكبر من ٩٥ ميجا")
    }
    val bytes = withContext(Dispatchers.IO) {
      val stream = runCatching { PartAuthority.getAttachmentStream(context, uri) }
        .getOrNull() ?: context.contentResolver.openInputStream(uri)
      stream?.use { input ->
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
          val read = input.read(buffer)
          if (read < 0) break
          total += read
          if (total > 95L * 1024 * 1024) {
            throw IllegalStateException("الملف أكبر من ٩٥ ميجا")
          }
          output.write(buffer, 0, read)
        }
        output.toByteArray()
      }
    } ?: throw IllegalStateException("مش قادر أقرأ الملف")
    if (bytes.isEmpty()) throw IllegalStateException("مش قادر أقرأ الملف")
    return JSONObject(uploadAttachment(
      context, conv.id,
      sanitizeFileName(attachment.fileName ?: "file"),
      attachment.contentType ?: "application/octet-stream", bytes,
      voiceNote = attachment.voiceNote,
      borderless = attachment.borderless || attachment.stickerLocator != null,
      videoGif = attachment.videoGif,
      width = attachment.width,
      height = attachment.height,
      caption = attachment.caption,
      objectName = objectName
    )).apply {
      attachment.stickerLocator?.let { loc ->
        put("sticker", JSONObject()
          .put("pack_id", loc.packId).put("pack_key", loc.packKey)
          .put("sticker_id", loc.stickerId).put("emoji", loc.emoji ?: ""))
      }
    }
  }

  suspend fun handleOriginalSend(context: Context, messageId: Long): Boolean {
    val record = withContext(Dispatchers.IO) {
      SignalDatabase.messages.getMessageRecordOrNull(messageId)
    } ?: return false
    val outgoing = withContext(Dispatchers.IO) {
      SignalDatabase.messages.getOutgoingMessageOrNull(messageId)
    } ?: return false
    guardSuspendedStickers(context, outgoing)
    // Group stories arrive here via PushGroupSendJob: publish as a story
    // on the Cipher server, never as a group attachment message.
    if (outgoing.storyType.isStory) {
      if (!postStory(context, messageId)) {
        throw IllegalStateException("مش قادر أنشر الاستوري، حاول تاني")
      }
      withContext(Dispatchers.IO) { SignalDatabase.messages.markAsSent(messageId) }
      return true
    }
    if (outgoing.threadRecipient.isSelf) {
      withContext(Dispatchers.IO) {
        // Note to Self never uploads: without this the attachment row
        // stays TRANSFER_PROGRESS_STARTED and the original voice/photo
        // bubble spins forever even though ticks show delivered/read.
        runCatching {
          org.thoughtcrime.securesms.jobs.PushSendJob.markAttachmentsUploaded(messageId, outgoing)
        }
        SignalDatabase.messages.markAsSent(messageId)
        SignalDatabase.messages.incrementDeliveryReceiptCount(
          outgoing.sentTimeMillis, Recipient.self().id, System.currentTimeMillis())
        SignalDatabase.messages.incrementReadReceiptCount(
          outgoing.sentTimeMillis, Recipient.self().id, System.currentTimeMillis())
        SignalDatabase.messages.incrementViewedReceiptCount(
          outgoing.sentTimeMillis, Recipient.self().id, System.currentTimeMillis())
      }
      return true
    }
    val prefs = context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
    val conversations = cachedConversations(context)
    // Strict binding: the opened thread's recipient identity decides the
    // server conversation. A stale thread-map cache pointing at another
    // group (e.g. Official) is repaired, never obeyed; with no exact
    // deterministic match the send fails closed instead of landing in
    // the wrong group or falling through to Signal transport.
    val threadRecipient = withContext(Dispatchers.IO) {
      SignalDatabase.threads.getRecipientForThreadId(record.threadId)
    }
    fun resolveFrom(list: List<Conversation>): Conversation? =
      threadRecipient?.let {
        resolveConversationStrict(context, record.threadId, it, list)
      } ?: resolveConversationStrict(
        context, record.threadId, outgoing.threadRecipient, list
      )
    // A stale conversation cache must never strand the outbox: refresh
    // the authoritative list once and resolve again before failing.
    val conv = resolveFrom(conversations)
      ?: resolveFrom(runCatching { listConversations(context) }.getOrDefault(emptyList()))
      ?: throw IllegalStateException(
        "مش قادر أحدد المحادثة الصح للإرسال، اقفل الشات وافتحه تاني"
      )
    if (threadRecipient != null && !recipientMatchesConversation(threadRecipient, conv)) {
      throw IllegalStateException("مش قادر أحدد المحادثة الصح للإرسال، اقفل الشات وافتحه تاني")
    }
    if (conv.kind == "group" && conv.announcementOnly) {
      val uid = client(context).session?.userId
      if (uid == null || (uid !in conv.adminIds && uid != conv.createdBy)) {
        throw IllegalStateException("الأدمن فقط يقدر يبعت في الجروب ده")
      }
    }
    if (conv.kind == "group" && (conv.suspendedPermanent || conv.suspendedUntilMillis > System.currentTimeMillis())) {
      // Admin-suspended group: nobody writes (server enforces too).
      throw IllegalStateException("الجروب ده متوقّف مؤقتًا ومحدش يقدر يكتب فيه دلوقتي")
    }
    // Repair the thread map so future sends/syncs resolve directly.
    prefs.edit().putString("thread_${record.threadId}", conv.id)
      .putString("kind_${conv.id}", conv.kind).apply()
    val serverIds = mutableListOf<String>()
    // Stable across send-job retries of this exact local message.
    val clientMessageId = UUID.nameUUIDFromBytes(
      "cipher-local:${client(context).session?.userId}:${record.threadId}:$messageId:${outgoing.sentTimeMillis}"
        .toByteArray(Charsets.UTF_8)
    ).toString()
    val parentStoryLocalId = outgoing.parentStoryId?.asMessageId()?.id ?: -1L
    val parentStoryServerId = if (parentStoryLocalId > 0) {
      storyMap(context).getString("l_$parentStoryLocalId", null)
    } else null
    if (parentStoryServerId != null && (conv.isOfficial || conv.isOfficialLabel)) {
      // No replies to the official account's stories (server enforces too).
      throw IllegalStateException("لا يمكن الرد على استوري الحساب الرسمي")
    }
    fun wrapStoryReply(text: String): String {
      if (parentStoryServerId == null) return text
      return JSONObject()
        .put("cipher_story_reply", true)
        .put("story", parentStoryServerId)
        .put("reaction", outgoing.isStoryReaction)
        .put("text", text)
        .toString()
    }
    val terminate = outgoing.messageExtras?.pollTerminate
    if (outgoing.isMessageEdit) {
      // Original edit flow: send an edit payload targeting the original
      // server message so the other side revises the same bubble instead
      // of receiving a second, separate message.
      val seenPrefs = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
      val targetServerId = seenPrefs.getString("l_${outgoing.messageToEdit}", null)
        ?: throw IllegalStateException("الرسالة الأصلية مش متزامنة مع السيرفر لسه")
      val targetConv = seenPrefs.getString("c_$targetServerId", null)
      if (targetConv != null && targetConv != conv.id) {
        throw IllegalStateException("الرسالة دي من محادثة تانية")
      }
      val payload = JSONObject()
        .put("cipher_edit", true)
        .put("target", targetServerId)
        .put("text", mentionPayload(context, outgoing))
      serverIds.add(sendMessage(context, conv, payload.toString(), kind = "edit", clientMessageId = clientMessageId))
    } else if (outgoing.poll != null) {
      val poll = outgoing.poll
      val payload = JSONObject()
        .put("cipher_poll", true)
        .put("question", poll.question)
        .put("allow_multiple", poll.allowMultipleVotes)
        .put("options", JSONArray(poll.pollOptions))
        .put("ranges", rangesJsonFor(context, outgoing))
      serverIds.add(sendMessage(context, conv, payload.toString(), kind = "poll",
        expiresInSeconds = (outgoing.expiresIn / 1000).toInt()
          .takeIf { it > 0 } ?: conv.disappearingTimer,
        clientMessageId = clientMessageId))
    } else if (terminate != null) {
      val seenPrefs = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
      val targetServerId = seenPrefs.getString("l_${terminate.messageId}", null)
        ?: throw IllegalStateException("الاستطلاع مش متزامن مع السيرفر لسه")
      val targetConv = seenPrefs.getString("c_$targetServerId", null)
      if (targetConv != null && targetConv != conv.id) {
        throw IllegalStateException("الاستطلاع ده من محادثة تانية")
      }
      val payload = JSONObject()
        .put("cipher_poll_terminate", true)
        .put("target", targetServerId)
        .put("question", terminate.question ?: "")
      serverIds.add(sendMessage(context, conv, payload.toString(), kind = "poll_terminate", clientMessageId = clientMessageId))
    } else if (outgoing.attachments.isNotEmpty()) {
      val items = JSONArray()
      val uploadedItems = coroutineScope {
        outgoing.attachments.mapIndexed { index, attachment ->
          async(Dispatchers.IO) {
            // Deterministic per local message + attachment: a send-job
            // retry reuses/upserts the same encrypted object instead of
            // orphaning a new upload on every attempt.
            val objectName = UUID.nameUUIDFromBytes(
              "cipher-attachment:$clientMessageId:$index".toByteArray(Charsets.UTF_8)
            ).toString()
            uploadOneAttachment(context, conv, attachment, objectName)
          }
        }.map { it.await() }
      }
      for (item in uploadedItems) { items.put(item) }
      if (false) for (attachment in outgoing.attachments) {
        val uri = attachment.uri ?: continue
        val bytes = withContext(Dispatchers.IO) {
          runCatching { PartAuthority.getAttachmentStream(context, uri).use { it.readBytes() } }
            .getOrNull()
            ?: context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } ?: throw IllegalStateException("مش قادر أقرأ الملف")
        if (bytes.size > 95 * 1024 * 1024) throw IllegalStateException("الملف أكبر من ٩٥ ميجا")
        items.put(JSONObject(uploadAttachment(
          context, conv.id,
          sanitizeFileName(attachment.fileName ?: "file"),
          attachment.contentType ?: "application/octet-stream", bytes,
          voiceNote = attachment.voiceNote,
          borderless = attachment.borderless,
          videoGif = attachment.videoGif,
          width = attachment.width,
          height = attachment.height,
          caption = attachment.caption
        )))
      }
      if (items.length() == 0) throw IllegalStateException("مش قادر أقرأ الملف")
      val bundle = JSONObject()
        .put("cipher_attachments", true)
        .put("items", items)
        .put("caption", expandMentions(context, outgoing))
        .put("mentions", mentionsJson(context, outgoing))
        .put("ranges", rangesJsonFor(context, outgoing))
      quoteJson(context, outgoing)?.let { bundle.put("quote", it) }
      val bundlePreviews = linkPreviewsJson(context, outgoing)
      if (bundlePreviews.length() > 0) bundle.put("link_previews", bundlePreviews)
      serverIds.add(sendMessage(context, conv, bundle.toString(), kind = "attachment",
        expiresInSeconds = (outgoing.expiresIn / 1000).toInt()
          .takeIf { it > 0 } ?: conv.disappearingTimer,
        clientMessageId = clientMessageId,
        stickerPackIds = outgoing.attachments.mapNotNull { it.stickerLocator?.packId }))
    } else {
      serverIds.add(sendMessage(
        context, conv, wrapStoryReply(mentionPayload(context, outgoing)),
        kind = if (parentStoryServerId != null) "story_reply" else "text",
        expiresInSeconds = (outgoing.expiresIn / 1000).toInt()
          .takeIf { it > 0 } ?: conv.disappearingTimer,
        clientMessageId = clientMessageId))
    }
    val seen = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE).edit()
    for (serverId in serverIds) {
      seen.putLong("s_$serverId", messageId)
        .putString("c_$serverId", conv.id)
        .putString("l_$messageId", serverId)
        .putLong("t_$serverId", outgoing.sentTimeMillis)
    }
    seen.commit()
    if (conv.kind == "direct") {
      rememberQuoteGroupName(
        context, messageId, quoteGroupNameForOutgoing(context, outgoing))
      rememberQuoteOrigin(
        context, messageId,
        quoteOriginConversationId(context, outgoing),
        quoteOriginalServerId(context, outgoing))
    }
    withContext(Dispatchers.IO) {
      // Clear the original Processing overlay only after the encrypted
      // object and the E2E message both reached the Cipher server.
      runCatching {
        org.thoughtcrime.securesms.jobs.PushSendJob.markAttachmentsUploaded(messageId, outgoing)
      }
      SignalDatabase.messages.markAsSent(messageId)
    }
    // Fire-and-forget catch-up: awaiting it held the send job (and
    // every queued message behind it) behind a full sync pass.
    CoroutineScope(Dispatchers.IO).launch {
      runCatching { syncConversationMessages(context, conv, record.threadId, fast = true) }
    }
    return true
  }

  /** Expand original mention placeholders to @name for Cipher transport. */
  private fun expandMentions(context: Context, outgoing: OutgoingMessage): String {
    var body = outgoing.body
    if (outgoing.mentions.isEmpty()) return body
    for (mention in outgoing.mentions.sortedByDescending { it.start }) {
      val name = runCatching {
        cleanCipherText(Recipient.resolved(mention.recipientId).getDisplayName(context)) ?: "Cipher"
      }.getOrDefault("Cipher")
      val start = mention.start.coerceIn(0, body.length)
      val end = (mention.start + mention.length).coerceIn(start, body.length)
      body = body.replaceRange(start, end, "@$name")
    }
    return body
  }

  /** Mention ranges + Cipher user ids for transport, ranges in expanded text. */
  private fun mentionsJson(context: Context, outgoing: OutgoingMessage): JSONArray {
    val result = JSONArray()
    var shift = 0
    for (mention in outgoing.mentions.sortedBy { it.start }) {
      val recipient = runCatching { Recipient.resolved(mention.recipientId) }.getOrNull()
        ?: continue
      val userId = recipient.aci.orElse(null)?.toString() ?: continue
      val name = cleanCipherText(runCatching { recipient.getDisplayName(context) }.getOrNull()) ?: "Cipher"
      val expandedLength = name.length + 1
      result.put(JSONObject()
        .put("user_id", userId)
        .put("start", mention.start + shift)
        .put("length", expandedLength))
      shift += expandedLength - mention.length
    }
    return result
  }

  /** Original text formatting (bold/italic/strike/mono/spoiler/link/button)
   *  as transport JSON, ranges shifted for mention expansion so they line
   *  up with the expanded text the other side renders. */
  private fun rangesJson(
    ranges: BodyRangeList?, mentions: List<Mention>, expandedNames: Map<Int, Int>
  ): JSONArray {
    val result = JSONArray()
    if (ranges == null) return result
    for (range in ranges.ranges) {
      var shift = 0
      var lengthDelta = 0
      for (mention in mentions) {
        val delta = (expandedNames[mention.start] ?: mention.length) - mention.length
        if (mention.start + mention.length <= range.start) shift += delta
        else if (mention.start >= range.start &&
          mention.start + mention.length <= range.start + range.length) lengthDelta += delta
      }
      val item = JSONObject()
        .put("start", range.start + shift)
        .put("length", range.length + lengthDelta)
      range.style?.let { item.put("style", it.name) }
      range.link?.let { item.put("link", it) }
      range.button?.let {
        item.put("button_label", it.label).put("button_action", it.action)
      }
      if (item.has("style") || item.has("link") || item.has("button_label")) {
        result.put(item)
      }
    }
    return result
  }

  private fun expandedMentionLengths(context: Context, outgoing: OutgoingMessage): Map<Int, Int> =
    outgoing.mentions.associate { mention ->
      val name = runCatching {
        cleanCipherText(Recipient.resolved(mention.recipientId).getDisplayName(context)) ?: "Cipher"
      }.getOrDefault("Cipher")
      mention.start to (name.length + 1)
    }

  private fun rangesJsonFor(context: Context, outgoing: OutgoingMessage): JSONArray =
    rangesJson(outgoing.bodyRanges, outgoing.mentions, expandedMentionLengths(context, outgoing))

  /** Parse transport formatting back into the original BodyRangeList,
   *  wherever it rides: text/mentions wrapper, quote wrapper, attachment
   *  caption bundle, poll, edit, story reply, story caption/text. */
  private fun parseRanges(text: String): BodyRangeList? {
    val parsed = runCatching { JSONObject(text) }.getOrNull() ?: return null
    val array = parsed.optJSONArray("ranges")
      ?: runCatching { JSONObject(parsed.optString("text")) }.getOrNull()
        ?.optJSONArray("ranges")
      ?: return null
    if (array.length() == 0) return null
    val bodyLength = displayBody(text).length
    val builder = BodyRangeList.Builder()
    var any = false
    for (i in 0 until array.length()) {
      val item = array.optJSONObject(i) ?: continue
      val start = item.optInt("start", -1)
      val length = item.optInt("length", 0)
      if (start < 0 || length <= 0 || start + length > bodyLength) continue
      val style = runCatching {
        BodyRangeList.BodyRange.Style.valueOf(item.optString("style"))
      }.getOrNull()
      val link = item.optString("link").ifBlank { null }
      val buttonLabel = item.optString("button_label").ifBlank { null }
      builder.ranges += BodyRangeList.BodyRange(
        style = style,
        link = link,
        button = buttonLabel?.let {
          BodyRangeList.BodyRange.Button(
            label = it, action = item.optString("button_action")
          )
        },
        start = start, length = length
      )
      any = true
    }
    return if (any) builder.build() else null
  }

  /** Group name a quoted message came from (reply directly), or null. */
  private fun quoteGroupNameForOutgoing(context: Context, outgoing: OutgoingMessage): String? {
    val quote = outgoing.outgoingQuote ?: return null
    val pending = context.getSharedPreferences("cipher_quote_groups", Context.MODE_PRIVATE)
      .getString("pending_${quote.id}_${quote.author.serialize()}", null)
    cleanCipherText(pending)?.let { return it }
    val quotedRecord = runCatching {
      SignalDatabase.messages.getMessageFor(quote.id, quote.author)
    }.getOrNull() ?: return null
    val threadRecipient = runCatching {
      SignalDatabase.threads.getRecipientForThreadId(quotedRecord.threadId)
    }.getOrNull() ?: return null
    if (!threadRecipient.isGroup) return null
    return cleanCipherText(threadRecipient.getDisplayName(context))
  }

  private fun quoteGroupNameFromPayload(text: String): String? {
    val parsed = runCatching { JSONObject(text) }.getOrNull() ?: return null
    val quote = parsed.optJSONObject("quote")
      ?: parsed.optJSONObject("cipher_quote")?.optJSONObject("quote")
      ?: return null
    return cleanCipherText(quote.optString("group_name"))
  }

  /**
   * Server conversation id of the group a quoted message came from
   * (reply directly), or null for a same-thread quote. The local group
   * thread id is meaningless on the recipient's device, so the stable
   * server conversation id rides in the E2E quote payload instead and
   * is mapped back to the local group thread there.
   */
  private fun quoteOriginConversationId(
    context: Context, outgoing: OutgoingMessage
  ): String? {
    val quote = outgoing.outgoingQuote ?: return null
    val pending = context.getSharedPreferences("cipher_quote_groups", Context.MODE_PRIVATE)
      .getString("pending_origin_${quote.id}_${quote.author.serialize()}", null)
    if (!pending.isNullOrBlank()) return pending
    val quotedRecord = runCatching {
      SignalDatabase.messages.getMessageFor(quote.id, quote.author)
    }.getOrNull() ?: return null
    val threadRecipient = runCatching {
      SignalDatabase.threads.getRecipientForThreadId(quotedRecord.threadId)
    }.getOrNull() ?: return null
    if (!threadRecipient.isGroup) return null
    return context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
      .getString("thread_${quotedRecord.threadId}", null)
      ?.takeIf { it.isNotBlank() }
  }

  /** (group conversation id, original server message id) from a quote payload. */
  private fun quoteOriginFromPayload(text: String): Pair<String?, String?> {
    val parsed = runCatching { JSONObject(text) }.getOrNull() ?: return null to null
    val quote = parsed.optJSONObject("quote")
      ?: parsed.optJSONObject("cipher_quote")?.optJSONObject("quote")
      ?: return null to null
    val convId = quote.optString("group_conversation_id").takeIf { it.isNotBlank() }
    val serverId = quote.optString("original_server_id").takeIf { it.isNotBlank() }
      ?: quote.optString("server_id").takeIf { it.isNotBlank() }
    return convId to serverId
  }

  /** Server id of the quoted original, for exact local resolution later. */
  private fun quoteOriginalServerId(
    context: Context, outgoing: OutgoingMessage
  ): String? {
    val quote = outgoing.outgoingQuote ?: return null
    val quotedRecord = runCatching {
      SignalDatabase.messages.getMessageFor(quote.id, quote.author)
    }.getOrNull() ?: return null
    return context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
      .getString("l_${quotedRecord.id}", null)?.takeIf { it.isNotBlank() }
  }

  private fun quoteJson(context: Context, outgoing: OutgoingMessage): JSONObject? {
    val quote = outgoing.outgoingQuote ?: return null
    val authorId = runCatching {
      Recipient.resolved(quote.author).aci.orElse(null)?.toString()
    }.getOrNull()
    // Stable identity of the quoted message: the server id + server send
    // time. The local quote id is this device's date_sent, which differs
    // on the other side for own messages, so the recipient could not find
    // the original and rendered it as missing.
    val seen = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    val quotedRecord = runCatching {
      SignalDatabase.messages.getMessageFor(quote.id, quote.author)
    }.getOrNull()
    val serverId = quotedRecord?.let { seen.getString("l_${it.id}", null) }
    val serverTimestamp = serverId?.let { seen.getLong("t_$it", 0L) }?.takeIf { it > 0 }
    val authorName = cleanCipherText(
      runCatching { Recipient.resolved(quote.author).getDisplayName(context) }.getOrNull())
    val result = JSONObject()
      .put("id", serverTimestamp ?: quote.id)
      .put("server_id", serverId ?: "")
      .put("server_timestamp", serverTimestamp ?: 0L)
      .put("author_id", authorId ?: "")
      .put("author_name", authorName ?: "")
      .put("text", quote.text)
      .put("type", quote.type.code)
      .put("ranges", rangesJson(quote.bodyRanges, emptyList(), emptyMap()))
      .put("mentions", JSONArray().apply {
        for (mention in quote.mentions) {
          val userId = runCatching {
            Recipient.resolved(mention.recipientId).aci.orElse(null)?.toString()
          }.getOrNull() ?: continue
          put(JSONObject().put("user_id", userId)
            .put("start", mention.start).put("length", mention.length))
        }
      })
    // Quoted attachment: carry the original encrypted-attachment payload
    // (from the cached plaintext of the quoted server message) so the
    // other side materializes the same thumbnail/file in the quote.
    val originalPlain = serverId?.let { cachedPlaintext(context, it) }
    val quoteAttachment = originalPlain?.let { attachmentPayloads(it).firstOrNull() }
      ?: originalPlain?.let { plain ->
        linkPreviewsArray(plain)?.optJSONObject(0)?.optJSONObject("thumbnail")
      }
    if (quoteAttachment != null) result.put("attachment", quoteAttachment)
    // Reply directly: group origin inside the E2E quote payload so the
    // direct-chat quote header shows author + group, like upstream, and
    // tapping the quote can navigate back to the exact original message
    // in that group (group conversation id + original server id/time).
    // Older clients ignore the extra fields.
    quoteGroupNameForOutgoing(context, outgoing)?.let {
      result.put("group_name", it)
    }
    quoteOriginConversationId(context, outgoing)?.let {
      result.put("group_conversation_id", it)
    }
    if (!serverId.isNullOrBlank()) result.put("original_server_id", serverId)
    result.put("original_timestamp", serverTimestamp ?: quote.id)
    return result
  }

  private fun quoteAttachmentPayload(text: String): JSONObject? {
    val parsed = runCatching { JSONObject(text) }.getOrNull() ?: return null
    return parsed.optJSONObject("quote")?.optJSONObject("attachment")
  }

  private fun parseQuote(
    context: Context, text: String, materializedAttachment: Attachment? = null
  ): QuoteModel? {
    val parsed = runCatching { JSONObject(text) }.getOrNull() ?: return null
    val quote = parsed.optJSONObject("quote") ?: return null
    val authorId = quote.optString("author_id")
    val uid = client(context).session?.userId
    // Resolve the exact local original by server id when it is already
    // synced here: its date_sent + author are what the original UI looks
    // up for the quote jump, on both sides.
    val seen = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    val serverId = quote.optString("server_id")
    val localOriginal = if (serverId.isNotBlank()) {
      val localId = seen.getLong("s_$serverId", -1L)
      if (localId > 0) runCatching {
        SignalDatabase.messages.getMessageRecordOrNull(localId)
      }.getOrNull() else null
    } else null
    val author = when {
      localOriginal != null -> localOriginal.fromRecipient.id
      authorId.isBlank() -> Recipient.self().id
      authorId == uid -> Recipient.self().id
      else -> runCatching {
        Recipient.externalPush(ServiceId.ACI.parseOrThrow(authorId)).id
      }.getOrNull() ?: return null
    }
    // Materialize the author row with a real name so the quote header
    // never renders "null" for a person not saved yet.
    cleanCipherText(quote.optString("author_name"))?.let { authorName ->
      runCatching {
        val existing = Recipient.resolved(author)
        if (cleanCipherText(existing.getDisplayName(context)) == null) {
          SignalDatabase.recipients.setProfileName(author, ProfileName.fromParts(authorName, ""))
          existing.live().refresh()
        }
      }
    }
    val quoteText = quote.optString("text")
    val rangesArray = quote.optJSONArray("ranges")
    val ranges = if (rangesArray != null && rangesArray.length() > 0) {
      val builder = BodyRangeList.Builder()
      var any = false
      for (i in 0 until rangesArray.length()) {
        val item = rangesArray.optJSONObject(i) ?: continue
        val start = item.optInt("start", -1)
        val length = item.optInt("length", 0)
        if (start < 0 || length <= 0 || start + length > quoteText.length) continue
        builder.ranges += BodyRangeList.BodyRange(
          style = runCatching {
            BodyRangeList.BodyRange.Style.valueOf(item.optString("style"))
          }.getOrNull(),
          link = item.optString("link").ifBlank { null },
          start = start, length = length
        )
        any = true
      }
      if (any) builder.build() else null
    } else null
    val mentionsArray = quote.optJSONArray("mentions")
    val mentions = if (mentionsArray == null) emptyList() else
      (0 until mentionsArray.length()).mapNotNull { i ->
        val item = mentionsArray.optJSONObject(i) ?: return@mapNotNull null
        val userId = item.optString("user_id")
        val recipientId = when {
          userId.isBlank() -> null
          userId == uid -> Recipient.self().id
          else -> runCatching {
            Recipient.externalPush(ServiceId.ACI.parseOrThrow(userId)).id
          }.getOrNull()
        } ?: return@mapNotNull null
        Mention(recipientId, item.optInt("start"), item.optInt("length"))
      }
    val serverTimestamp = quote.optLong("server_timestamp")
    return QuoteModel(
      id = localOriginal?.dateSent
        ?: serverTimestamp.takeIf { it > 0 }
        ?: quote.optLong("id"),
      author = author,
      text = quoteText,
      // The transported quote (author + body + attachment) is complete;
      // it is not "original missing" just because the original sits
      // outside the currently synced window.
      isOriginalMissing = false,
      attachment = materializedAttachment,
      mentions = mentions,
      type = runCatching { QuoteModel.Type.fromCode(quote.optInt("type")) }.getOrDefault(QuoteModel.Type.NORMAL),
      bodyRanges = ranges
    )
  }

  /**
   * Link previews travel inside the E2E-encrypted message payload
   * (url/title/description/date + thumbnail bytes, capped), so the
   * recipient materializes the original link-preview UI and the server
   * only ever sees ciphertext.
   */
  private fun linkPreviewsJson(context: Context, outgoing: OutgoingMessage): JSONArray {
    val result = JSONArray()
    for (preview in outgoing.linkPreviews.take(1)) {
      val item = JSONObject()
        .put("url", preview.url)
        .put("title", preview.title)
        .put("description", preview.description)
        .put("date", preview.date)
      val thumb = preview.thumbnail.orElse(null)
      val uri = thumb?.uri
      if (thumb != null && uri != null) {
        val bytes = runCatching {
          PartAuthority.getAttachmentStream(context, uri).use { it.readBytes() }
        }.getOrNull() ?: runCatching {
          context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull()
        if (bytes != null && bytes.isNotEmpty() && bytes.size <= 256 * 1024) {
          item.put("thumbnail", JSONObject()
            .put("cipher_attachment", true)
            .put("name", sanitizeFileName(thumb.fileName ?: "link-preview.jpg"))
            .put("mime", thumb.contentType ?: "image/jpeg")
            .put("object", "linkpreview-" + UUID.nameUUIDFromBytes(
              preview.url.toByteArray(Charsets.UTF_8)).toString())
            .put("width", thumb.width).put("height", thumb.height)
            .put("data_b64", Base64.encodeToString(bytes, Base64.NO_WRAP)))
        }
      }
      result.put(item)
    }
    return result
  }

  private fun linkPreviewsArray(text: String): JSONArray? {
    val parsed = runCatching { JSONObject(text) }.getOrNull() ?: return null
    parsed.optJSONArray("link_previews")?.let { if (it.length() > 0) return it }
    val nested = runCatching { JSONObject(parsed.optString("text")) }.getOrNull()
    return nested?.optJSONArray("link_previews")?.takeIf { it.length() > 0 }
  }

  /** Materialize original LinkPreview objects from an E2E payload. */
  private suspend fun materializeLinkPreviews(
    context: Context, conv: Conversation, text: String
  ): List<org.thoughtcrime.securesms.linkpreview.LinkPreview> {
    val array = linkPreviewsArray(text) ?: return emptyList()
    val result = mutableListOf<org.thoughtcrime.securesms.linkpreview.LinkPreview>()
    for (i in 0 until array.length()) {
      val item = array.optJSONObject(i) ?: continue
      val url = item.optString("url")
      if (url.isBlank()) continue
      val thumbPayload = item.optJSONObject("thumbnail")
      val thumb = thumbPayload?.let { payload ->
        payload.put("conversation_id", conv.id)
        runCatching { materializeAttachments(context, conv, listOf(payload)).firstOrNull() }
          .getOrNull()
      }
      result += org.thoughtcrime.securesms.linkpreview.LinkPreview(
        url,
        item.optString("title"),
        item.optString("description"),
        item.optLong("date"),
        java.util.Optional.ofNullable(thumb)
      )
    }
    return result
  }

  private fun mentionPayload(context: Context, outgoing: OutgoingMessage): String {
    val text = expandMentions(context, outgoing)
    val ranges = rangesJsonFor(context, outgoing)
    val quote = quoteJson(context, outgoing)
    val previews = linkPreviewsJson(context, outgoing)
    if (outgoing.mentions.isEmpty() && ranges.length() == 0 && quote == null &&
      previews.length() == 0) return text
    val payload = JSONObject()
      .put("cipher_mentions", true)
      .put("text", text)
      .put("mentions", mentionsJson(context, outgoing))
    if (ranges.length() > 0) payload.put("ranges", ranges)
    if (quote != null) payload.put("quote", quote)
    if (previews.length() > 0) payload.put("link_previews", previews)
    return payload.toString()
  }

  /** Mentions for an incoming Cipher message: structured payload when the
   *  sender included it, else legacy "@Name" matching against group members
   *  so older messages still highlight and badge correctly. */
  private suspend fun parseMentions(
    context: Context, conv: Conversation, text: String
  ): List<Mention> {
    val parsed = runCatching { JSONObject(text) }.getOrNull()
    val structured = when {
      parsed?.optBoolean("cipher_mentions") == true -> parsed.optJSONArray("mentions")
      parsed?.optBoolean("cipher_attachments") == true -> parsed.optJSONArray("mentions")
      parsed?.optBoolean("cipher_story_reply") == true ||
        parsed?.optBoolean("cipher_edit") == true ->
        runCatching { JSONObject(parsed.optString("text")) }.getOrNull()
          ?.takeIf { it.optBoolean("cipher_mentions") }?.optJSONArray("mentions")
      else -> null
    }
    val body = displayBody(text)
    if (structured != null && structured.length() > 0) {
      val uid = client(context).session?.userId
        ?: Recipient.self().aci.orElse(null)?.toString()
      return (0 until structured.length()).mapNotNull { i ->
        val item = structured.optJSONObject(i) ?: return@mapNotNull null
        val userId = item.optString("user_id")
        val start = item.optInt("start", -1)
        val length = item.optInt("length", 0)
        if (userId.isBlank() || start < 0 || length <= 0 ||
          start + length > body.length) return@mapNotNull null
        val recipientId = if (userId == uid) Recipient.self().id
          else runCatching {
            Recipient.externalPush(ServiceId.ACI.parseOrThrow(userId)).id
          }.getOrNull() ?: return@mapNotNull null
        Mention(recipientId, start, length)
      }
    }
    if (conv.kind != "group" || !body.contains('@')) return emptyList()
    val result = mutableListOf<Mention>()
    for (memberId in conv.memberIds) {
      val name = runCatching { profileName(context, memberId) }.getOrNull()
        ?.takeIf { it.isNotBlank() } ?: continue
      val needle = "@$name"
      var index = body.indexOf(needle)
      while (index >= 0) {
        val recipientId = if (memberId == (client(context).session?.userId
            ?: Recipient.self().aci.orElse(null)?.toString()))
          Recipient.self().id
        else runCatching {
          Recipient.externalPush(ServiceId.ACI.parseOrThrow(memberId)).id
        }.getOrNull()
        if (recipientId != null) result.add(Mention(recipientId, index, needle.length))
        index = body.indexOf(needle, index + needle.length)
      }
    }
    return result.sortedBy { it.start }
  }

  @JvmStatic
  fun handleOriginalSendBlocking(context: Context, messageId: Long): Boolean =
    runBlocking { handleOriginalSend(context.applicationContext, messageId) }

  /**
   * Original PollVoteJob intercept: votes in Cipher direct/group chats are
   * sent as E2E Cipher server messages; original poll UI/results update from
   * the local poll tables. Returns false when not a Cipher/self poll.
   */
  suspend fun handlePollVote(
    context: Context, messageId: Long, voteCount: Int, isRemoval: Boolean, optionId: Long
  ): Boolean {
    val record = withContext(Dispatchers.IO) {
      SignalDatabase.messages.getMessageRecordOrNull(messageId)
    } ?: return false
    val poll = withContext(Dispatchers.IO) { SignalDatabase.polls.getPoll(messageId) }
      ?: return false
    val recipient = withContext(Dispatchers.IO) {
      SignalDatabase.threads.getRecipientForThreadId(record.threadId)
    }
    if (recipient?.isSelf == true) {
      withContext(Dispatchers.IO) {
        if (isRemoval) {
          SignalDatabase.polls.markPendingAsRemoved(poll.id, Recipient.self().id.toLong(), voteCount, poll.messageId, optionId)
        } else {
          SignalDatabase.polls.markPendingAsAdded(poll.id, Recipient.self().id.toLong(), voteCount, poll.messageId, optionId)
        }
      }
      return true
    }
    val seenPrefs = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    val targetServerId = seenPrefs.getString("l_$messageId", null)
      ?: throw IllegalStateException("الاستطلاع مش متزامن مع السيرفر لسه")
    val conv = recipient?.let {
      resolveConversationStrict(context, record.threadId, it, cachedConversations(context))
    } ?: throw IllegalStateException("مش قادر أحدد المحادثة الصح للتصويت")
    val targetConv = seenPrefs.getString("c_$targetServerId", null)
    if (targetConv != null && targetConv != conv.id) {
      throw IllegalStateException("الاستطلاع ده من محادثة تانية")
    }
    val indexes = withContext(Dispatchers.IO) {
      SignalDatabase.polls.getVotes(poll.id, poll.allowMultipleVotes, voteCount)
    }
    val payload = JSONObject()
      .put("cipher_poll_vote", true)
      .put("target", targetServerId)
      .put("options", JSONArray(indexes))
      .put("vote_count", voteCount)
    val serverId = sendMessage(context, conv, payload.toString(), kind = "poll_vote")
    seenPrefs.edit().putLong("s_$serverId", messageId)
      .putString("c_$serverId", conv.id).apply()
    withContext(Dispatchers.IO) {
      if (isRemoval) {
        SignalDatabase.polls.markPendingAsRemoved(poll.id, Recipient.self().id.toLong(), voteCount, poll.messageId, optionId)
      } else {
        SignalDatabase.polls.markPendingAsAdded(poll.id, Recipient.self().id.toLong(), voteCount, poll.messageId, optionId)
      }
    }
    return true
  }


  /**
   * Original pin/unpin intercept: pin state is sent as an E2E Cipher server
   * message (kind pin/unpin) so the other member sees it in the original
   * pinned banner/sheet. Returns false when the thread is not a Cipher
   * thread (original Signal path then applies). Note to Self pins locally.
   */
  suspend fun sendPin(context: Context, threadId: Long, targetLocalId: Long, durationSeconds: Long): Boolean =
    sendPinState(context, threadId, targetLocalId, pin = true, durationSeconds = durationSeconds)

  suspend fun sendUnpin(context: Context, threadId: Long, targetLocalId: Long): Boolean =
    sendPinState(context, threadId, targetLocalId, pin = false, durationSeconds = 0L)

  private suspend fun sendPinState(
    context: Context, threadId: Long, targetLocalId: Long, pin: Boolean, durationSeconds: Long
  ): Boolean {
    if (client(context).session == null) return false
    val recipient = withContext(Dispatchers.IO) {
      SignalDatabase.threads.getRecipientForThreadId(threadId)
    }
    if (recipient?.isSelf == true) return true
    val conv = recipient?.let {
      resolveConversationStrict(context, threadId, it, listConversations(context))
    } ?: return false
    val seenPrefs = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    val targetServerId = seenPrefs.getString("l_$targetLocalId", null)
      ?: throw IllegalStateException("الرسالة مش متزامنة مع السيرفر لسه")
    val targetConv = seenPrefs.getString("c_$targetServerId", null)
    if (targetConv != null && targetConv != conv.id) {
      throw IllegalStateException("الرسالة دي من محادثة تانية")
    }
    val payload = JSONObject()
      .put(if (pin) "cipher_pin" else "cipher_unpin", true)
      .put("target", targetServerId)
    if (pin) payload.put("duration", durationSeconds)
    val serverId = sendMessage(context, conv, payload.toString(), kind = if (pin) "pin" else "unpin")
    seenPrefs.edit().putLong("s_$serverId", targetLocalId)
      .putString("c_$serverId", conv.id)
      .putLong("t_$serverId", System.currentTimeMillis()).apply()
    return true
  }

  @JvmStatic
  fun sendPinBlocking(context: Context, threadId: Long, targetLocalId: Long, durationSeconds: Long): Boolean =
    runBlocking { sendPin(context.applicationContext, threadId, targetLocalId, durationSeconds) }

  @JvmStatic
  fun sendUnpinBlocking(context: Context, threadId: Long, targetLocalId: Long): Boolean =
    runBlocking { sendUnpin(context.applicationContext, threadId, targetLocalId) }

  /** Original ReactionSendJob intercept: message reactions in Cipher
   *  direct/group chats travel as E2E Cipher server messages and apply to
   *  the original reaction table on the other side. */
  suspend fun sendReaction(
    context: Context, messageId: Long, emoji: String, remove: Boolean
  ): Boolean {
    if (client(context).session == null) return false
    val record = withContext(Dispatchers.IO) {
      SignalDatabase.messages.getMessageRecordOrNull(messageId)
    } ?: return false
    val recipient = withContext(Dispatchers.IO) {
      SignalDatabase.threads.getRecipientForThreadId(record.threadId)
    } ?: return false
    if (recipient.isSelf) return true
    val conv = resolveConversationStrict(
      context, record.threadId, recipient, listConversations(context)
    ) ?: return false
    val seenPrefs = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    val targetServerId = seenPrefs.getString("l_$messageId", null)
      ?: throw IllegalStateException("الرسالة مش متزامنة مع السيرفر لسه")
    val targetConv = seenPrefs.getString("c_$targetServerId", null)
    if (targetConv != null && targetConv != conv.id) {
      throw IllegalStateException("الرسالة دي من محادثة تانية")
    }
    val payload = JSONObject()
      .put("cipher_reaction", true)
      .put("target", targetServerId)
      .put("emoji", emoji)
      .put("remove", remove)
    val serverId = sendMessage(context, conv, payload.toString(), kind = "reaction")
    seenPrefs.edit().putLong("s_$serverId", messageId)
      .putString("c_$serverId", conv.id)
      .putLong("t_$serverId", System.currentTimeMillis()).apply()
    return true
  }

  @JvmStatic
  fun sendReactionBlocking(
    context: Context, messageId: Long, emoji: String, remove: Boolean
  ): Boolean = runBlocking {
    sendReaction(context.applicationContext, messageId, emoji, remove)
  }

  @JvmStatic
  fun handlePollVoteBlocking(
    context: Context, messageId: Long, voteCount: Int, isRemoval: Boolean, optionId: Long
  ): Boolean = runBlocking {
    handlePollVote(context.applicationContext, messageId, voteCount, isRemoval, optionId)
  }

  /** Pull official welcome/announcements into the original local thread. */
  suspend fun syncOfficialThread(context: Context, convId: String, threadId: Long) {
    val conv = listConversations(context).firstOrNull { it.id == convId } ?: return
    mirrorConversations(context, listOf(conv))
    syncConversationMessages(context, conv, threadId)
  }

  /**
   * ConversationList click intercept. Returns true if [threadId] is a
   * mirrored Cipher chat. The recipient/thread pair is always resolved from
   * the database after mirroring, so legacy V1/pseudo threads left over from
   * older installs can never open a conversation with a mismatched
   * recipient (the "Thread X belongs to RecipientIdA, opened for
   * RecipientIdB" crash).
   */
  /** Server conversation id for a local Cipher group, or null. */
  private fun cipherConversationIdForGroup(context: Context, groupId: GroupId.V2): String? {
    val prefs = context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
    // Cache is only a hint: accept it solely when its conversation UUID
    // deterministically derives this exact group id.
    val recipientId = runCatching {
      Recipient.externalGroupExact(groupId).id.serialize()
    }.getOrNull()
    if (recipientId != null) {
      for ((key, value) in prefs.all) {
        if (key.startsWith("recipient_") && value == recipientId) {
          val cachedConvId = key.removePrefix("recipient_")
          if (runCatching { cipherGroupId(cachedConvId) == groupId }.getOrDefault(false)) {
            return cachedConvId
          }
        }
      }
    }
    // Fallback: deterministic master key per server conversation id.
    for ((key, _) in prefs.all) {
      if (key.startsWith("kind_")) {
        val convId = key.removePrefix("kind_")
        if (runCatching { cipherGroupId(convId) == groupId }.getOrDefault(false)) {
          return convId
        }
      }
    }
    return null
  }

  // ---- Original group/member actions (server-wired, strict identity) ----

  private fun sha256Hex(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
      .joinToString("") { "%02x".format(it) }

  private suspend fun groupConversationOrNull(
    context: Context, groupId: GroupId.V2
  ): Conversation? {
    val convId = cipherConversationIdForGroup(context, groupId)
    val conversations = runCatching { listConversations(context) }
      .getOrDefault(emptyList())
    if (convId != null) {
      conversations.firstOrNull { it.id == convId && it.kind == "group" }
        ?.let { return it }
    }
    // Cache missing/stale (fresh install, cleared prefs): resolve by the
    // deterministic group identity alone so leave/timer/admin actions
    // still reach the server instead of silently falling through.
    conversations.firstOrNull {
      it.kind == "group" && runCatching { cipherGroupId(it.id) == groupId }
        .getOrDefault(false)
    }?.let { return it }
    // Already left / list failed / membership row gone: the deterministic
    // id alone still identifies the Cipher group, so id-only RPCs (leave
    // is a server no-op when already out) succeed instead of falling
    // through to the dead Signal network path ("network error" toast).
    if (convId != null && client(context).session != null) {
      val title = context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
        .getString("title_$convId", null) ?: ""
      return Conversation(id = convId, kind = "group", title = title, memberIds = emptyList())
    }
    return null
  }

  /** One row of the group member-changes history (last 60 days).
   *  [event] is joined / left / removed / username_created /
   *  username_changed / username_deleted. Admin promotion/demotion is
   *  deliberately not recorded here; it stays a group system message.
   *  Names/usernames are event-time snapshots; [recipient] carries the
   *  current avatar (server-masked by photo privacy) when the profile
   *  still exists. */
  data class GroupMemberChange(
    val id: String,
    val event: String,
    val recipient: Recipient,
    val subjectName: String?,
    val actorName: String?,
    val actorIsSubject: Boolean,
    val oldUsername: String?,
    val newUsername: String?,
    val createdAtMillis: Long
  )

  /** Server-backed member changes for a Cipher group. Current members
   *  only (enforced server-side); throws when not a member / offline. */
  suspend fun groupMemberChanges(
    context: Context, groupId: GroupId.V2
  ): List<GroupMemberChange> {
    val conv = groupConversationOrNull(context, groupId)
      ?: throw IllegalStateException("Not a Cipher group")
    val rows = JSONArray(rest(context, "POST",
      "/rest/v1/rpc/cipher_group_member_changes",
      JSONObject().put("p_conversation_id", conv.id).toString()))
    return withContext(Dispatchers.IO) {
      val recipients = mutableMapOf<String, Recipient>()
      (0 until rows.length()).mapNotNull { i ->
        val row = rows.optJSONObject(i) ?: return@mapNotNull null
        val subjectId = row.optStringOrNull("subject_id") ?: return@mapNotNull null
        val recipient = recipients.getOrPut(subjectId) {
          val profile = row.optJSONObject("profile")
          if (profile != null && profile.optStringOrNull("user_id") == subjectId) {
            // Materialize name/username/avatar into the original
            // recipient row so AvatarImage renders exactly as in the
            // member list. asContact = null: never change contact /
            // profile-sharing state from a history view.
            runCatching { materializeProfileRecipient(context, profile, asContact = null) }
              .getOrElse { Recipient.externalPush(ServiceId.ACI.parseOrThrow(subjectId)) }
          } else {
            // Deleted account: snapshot name only, initial avatar.
            Recipient.externalPush(ServiceId.ACI.parseOrThrow(subjectId))
          }
        }
        GroupMemberChange(
          id = row.optString("id"),
          event = row.optString("event"),
          recipient = recipient,
          subjectName = row.optStringOrNull("subject_name"),
          actorName = row.optStringOrNull("actor_name"),
          actorIsSubject = row.optStringOrNull("actor_id") == subjectId,
          oldUsername = row.optStringOrNull("old_username"),
          newUsername = row.optStringOrNull("new_username"),
          createdAtMillis = parseInstantMillis(row.optStringOrNull("created_at"))
        )
      }
    }
  }

  private suspend fun remirrorGroup(context: Context, convId: String) {
    val conv = listConversations(context).firstOrNull { it.id == convId }
    if (conv != null) mirrorConversations(context, listOf(conv))
  }

  private suspend fun resolveCipherUserId(
    context: Context, recipientId: RecipientId
  ): String? {
    val recipient = withContext(Dispatchers.IO) { Recipient.resolved(recipientId) }
    var failure: java.io.IOException? = null
    val aci = recipient.aci.orElse(null)?.toString()
    if (aci != null) {
      val profile = runCatching {
        JSONArray(rest(context, "GET",
          "/rest/v1/cipher_profiles?user_id=eq.$aci&select=user_id,is_banned", null))
          .optJSONObject(0)
      }.onFailure {
        if (it is java.io.IOException) failure = it
      }.getOrNull()
      if (profile != null && !profile.optBoolean("is_banned")) return aci
    }
    val username = recipient.username.orElse(null)?.removePrefix("@")
    if (!username.isNullOrBlank()) {
      val profile = runCatching { findProfileByUsername(context, username) }
        .onFailure {
          if (it is java.io.IOException) failure = it
        }.getOrNull()
      val found = profile?.optString("user_id")?.ifBlank { null }
      if (found != null && profile.optBoolean("is_banned") != true) return found
    }
    // Lookup could not reach the server: retryable, not "not Cipher".
    failure?.let { throw it }
    return null
  }

  @JvmStatic
  fun isCipherGroupBlocking(context: Context, groupId: GroupId.V2): Boolean =
    runCatching { runBlocking { groupConversationOrNull(context, groupId) != null } }
      .getOrDefault(false)

  private fun cacheGroupSuspensions(context: Context, conversations: List<Conversation>) {
    val prefs = context.getSharedPreferences("cipher_group_suspension", Context.MODE_PRIVATE)
    val editor = prefs.edit()
    for (conv in conversations) {
      if (conv.kind != "group") continue
      if (conv.suspendedPermanent || conv.suspendedUntilMillis > System.currentTimeMillis()) {
        editor.putLong("until_${conv.id}", conv.suspendedUntilMillis)
        editor.putBoolean("permanent_${conv.id}", conv.suspendedPermanent)
        editor.putString("reason_${conv.id}", conv.suspensionReason)
      } else {
        editor.remove("until_${conv.id}")
        editor.remove("permanent_${conv.id}")
        editor.remove("reason_${conv.id}")
      }
    }
    editor.apply()
  }

  data class GroupSuspension(val untilMillis: Long, val reason: String?, val permanent: Boolean = false)

  /** Active admin suspension for a Cipher group, or null. Reads the local
   *  cache refreshed by every sync/realtime pass; expiry is time-based so
   *  the composer restores itself even before the next sync. */
  @JvmStatic
  fun groupSuspension(context: Context, groupId: GroupId.V2): GroupSuspension? {
    val convId = cipherConversationIdForGroup(context, groupId) ?: return null
    val prefs = context.getSharedPreferences("cipher_group_suspension", Context.MODE_PRIVATE)
    val until = prefs.getLong("until_$convId", 0L)
    val permanent = prefs.getBoolean("permanent_$convId", false)
    if (!permanent && until <= System.currentTimeMillis()) return null
    return GroupSuspension(until, prefs.getString("reason_$convId", null), permanent)
  }

  @JvmStatic
  fun cycleGroupInvitePasswordBlocking(context: Context, groupId: GroupId.V2): ByteArray? =
    runBlocking {
      val conv = groupConversationOrNull(context, groupId) ?: return@runBlocking null
      setGroupInviteBlocking(context, groupId, conv.inviteEnabled, conv.inviteApproval, true)
    }

  /** Make admin / remove admin from the original member sheet. */
  @JvmStatic
  fun setMemberAdminBlocking(
    context: Context, groupId: GroupId.V2, recipientId: RecipientId, admin: Boolean
  ): Boolean = runBlocking {
    val conv = groupConversationOrNull(context, groupId) ?: return@runBlocking false
    val userId = resolveCipherUserId(context, recipientId)
      ?: throw IllegalStateException("العضو ده مش حساب Cipher")
    rest(context, "POST", "/rest/v1/rpc/cipher_group_set_member_role",
      JSONObject().put("p_conversation_id", conv.id).put("p_user_id", userId)
        .put("p_admin", admin).toString())
    remirrorGroup(context, conv.id)
    true
  }

  /** Add members from the original add-members flow. Returns added count, -1 if not Cipher group. */
  @JvmStatic
  fun addGroupMembersBlocking(
    context: Context, groupId: GroupId.V2, recipientIds: Collection<RecipientId>
  ): Int = runBlocking {
    // Refresh Cipher contacts first so the original picker selection
    // resolves by ACI/username against current server profiles.
    runCatching { syncCipherContacts(context) }
    val conv = groupConversationOrNull(context, groupId)
      ?: if (client(context).session != null) {
        throw IllegalStateException("الجروب ده مش موجود على سيرفر Cipher أو انت مش عضو فيه")
      } else return@runBlocking -1
    val toAdd = mutableListOf<String>()
    for (recipientId in recipientIds) {
      val userId = resolveCipherUserId(context, recipientId)
        ?: throw IllegalStateException("العضو المختار مش حساب Cipher معروف")
      if (userId !in conv.memberIds && userId !in toAdd) toAdd.add(userId)
    }
    for (userId in toAdd) {
      rest(context, "POST", "/rest/v1/rpc/cipher_add_conversation_member",
        JSONObject().put("p_conversation_id", conv.id).put("p_user_id", userId)
          .put("p_role", "member").toString(), idempotent = true)
    }
    // Verify against the server; a mirror/sync hiccup after a successful
    // add must not report the whole add as a network failure.
    val verified = runCatching {
      listConversations(context).firstOrNull { it.id == conv.id }
    }.getOrNull()
    val added = if (verified != null) {
      toAdd.count { it in verified.memberIds }
    } else toAdd.size
    if (toAdd.isNotEmpty() && added == 0) {
      throw IllegalStateException("الإضافة ما اتأكدتش على السيرفر، حاول تاني")
    }
    runCatching { remirrorGroup(context, conv.id) }
    added
  }

  /** Remove member (optionally ban) from the original member sheet. */
  @JvmStatic
  fun removeGroupMemberBlocking(
    context: Context, groupId: GroupId.V2, recipientId: RecipientId, ban: Boolean
  ): Boolean = runBlocking {
    val conv = groupConversationOrNull(context, groupId) ?: return@runBlocking false
    val userId = resolveCipherUserId(context, recipientId)
      ?: throw IllegalStateException("العضو ده مش حساب Cipher")
    rest(context, "POST", "/rest/v1/rpc/cipher_group_remove_member",
      JSONObject().put("p_conversation_id", conv.id).put("p_user_id", userId)
        .put("p_ban", ban).toString())
    remirrorGroup(context, conv.id)
    true
  }

  @JvmStatic
  fun banGroupMemberBlocking(
    context: Context, groupId: GroupId.V2, recipientId: RecipientId, ban: Boolean
  ): Boolean = runBlocking {
    val conv = groupConversationOrNull(context, groupId) ?: return@runBlocking false
    val userId = resolveCipherUserId(context, recipientId)
      ?: throw IllegalStateException("العضو ده مش حساب Cipher")
    rest(context, "POST", "/rest/v1/rpc/cipher_group_ban",
      JSONObject().put("p_conversation_id", conv.id).put("p_user_id", userId)
        .put("p_ban", ban).toString())
    remirrorGroup(context, conv.id)
    true
  }

  private suspend fun leaveGroupInternal(context: Context, groupId: GroupId.V2): Boolean {
    val conv = groupConversationOrNull(context, groupId) ?: return false
    rest(context, "POST", "/rest/v1/rpc/cipher_group_leave",
      JSONObject().put("p_conversation_id", conv.id).toString())
    withContext(Dispatchers.IO) {
      val recipient = Recipient.externalGroupExact(groupId)
      SignalDatabase.threads.getThreadIdFor(recipient.id)?.let { threadId ->
        runCatching { SignalDatabase.messages.deleteScheduledMessages(recipient.id) }
        runCatching { SignalDatabase.threads.archiveConversation(threadId) }
      }
      runCatching { SignalDatabase.groups.setMember(groupId, false) }
      // Drop every cached binding for this conversation so a later stale
      // mirror pass cannot unarchive/resurrect the group we just left.
      val prefs = context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
      val editor = prefs.edit()
      for ((key, value) in prefs.all) {
        if (value == conv.id && key.startsWith("thread_")) editor.remove(key)
      }
      for (prefix in listOf(
        "kind_", "title_", "members_", "readonly_", "official_",
        "official_label_", "verified_", "peer_", "peer_username_",
        "avatar_", "recipient_"
      )) {
        editor.remove("$prefix${conv.id}")
      }
      editor.apply()
    }
    return true
  }

  @JvmStatic
  fun leaveGroupBlocking(context: Context, groupId: GroupId.V2): Boolean = runBlocking {
    leaveGroupInternal(context, groupId)
  }

  @JvmStatic
  fun addAdminsAndLeaveGroupBlocking(
    context: Context, groupId: GroupId.V2, newAdmins: Collection<RecipientId>
  ): Boolean = runBlocking {
    val conv = groupConversationOrNull(context, groupId) ?: return@runBlocking false
    for (recipientId in newAdmins) {
      val userId = resolveCipherUserId(context, recipientId)
        ?: throw IllegalStateException("مش قادر أوصل لحساب الأدمن الجديد على سيرفر Cipher")
      rest(context, "POST", "/rest/v1/rpc/cipher_group_set_member_role",
        JSONObject().put("p_conversation_id", conv.id).put("p_user_id", userId)
          .put("p_admin", true).toString())
    }
    leaveGroupInternal(context, groupId)
  }

  @JvmStatic
  fun terminateGroupBlocking(context: Context, groupId: GroupId.V2): Boolean = runBlocking {
    val conv = groupConversationOrNull(context, groupId) ?: return@runBlocking false
    rest(context, "POST", "/rest/v1/rpc/cipher_group_terminate",
      JSONObject().put("p_conversation_id", conv.id).toString())
    remirrorGroup(context, conv.id)
    true
  }

  @JvmStatic
  fun setGroupTimerBlocking(
    context: Context, groupId: GroupId.V2, seconds: Int
  ): Boolean = runBlocking {
    val conv = groupConversationOrNull(context, groupId) ?: return@runBlocking false
    rest(context, "POST", "/rest/v1/rpc/cipher_group_set_timer",
      JSONObject().put("p_conversation_id", conv.id).put("p_seconds", seconds).toString())
    withContext(Dispatchers.IO) {
      runCatching {
        val recipient = Recipient.externalGroupExact(groupId)
        SignalDatabase.recipients.setExpireMessagesForGroup(recipient.id, seconds)
      }
    }
    remirrorGroup(context, conv.id)
    true
  }

  /** Invite link enable/disable/approval/reset. Returns link password bytes, null if not Cipher group. */
  @JvmStatic
  fun setGroupInviteBlocking(
    context: Context, groupId: GroupId.V2, enabled: Boolean, approval: Boolean,
    resetPassword: Boolean
  ): ByteArray? = runBlocking {
    val conv = groupConversationOrNull(context, groupId) ?: return@runBlocking null
    val prefs = context.getSharedPreferences("cipher_invite_link", Context.MODE_PRIVATE)
    var password = prefs.getString("pw_${conv.id}", null)
      ?.let { runCatching { unb64(it) }.getOrNull() }
    if (password == null || resetPassword) {
      password = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
      prefs.edit().putString("pw_${conv.id}", b64(password)).apply()
    }
    rest(context, "POST", "/rest/v1/rpc/cipher_group_set_invite",
      JSONObject().put("p_conversation_id", conv.id)
        .put("p_enabled", enabled).put("p_approval", approval)
        .put("p_master_hash", sha256Hex(cipherGroupMasterKey(conv.id).serialize()))
        .put("p_password_hash", sha256Hex(password))
        .put("p_password", b64(password)).toString())
    remirrorGroup(context, conv.id)
    password
  }

  data class GroupJoinInfo(
    val conversationId: String, val title: String, val description: String,
    val memberCount: Int, val approval: Boolean, val announcementOnly: Boolean,
    val avatarPath: String? = null
  )

  @JvmStatic
  fun groupJoinInfoBlocking(
    context: Context, masterKey: ByteArray, password: ByteArray
  ): GroupJoinInfo? = runBlocking {
    if (client(context).session == null) return@runBlocking null
    val info = runCatching {
      JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_group_join_info",
        JSONObject().put("p_master_hash", sha256Hex(masterKey))
          .put("p_password_hash", sha256Hex(password)).toString()))
    }.getOrNull() ?: return@runBlocking null
    GroupJoinInfo(
      conversationId = info.optString("conversation_id"),
      title = info.optStringOrNull("title") ?: "Cipher",
      description = info.optString("description"),
      memberCount = info.optInt("member_count"),
      approval = info.optBoolean("approval"),
      announcementOnly = info.optBoolean("announcement_only"),
      avatarPath = info.optStringOrNull("avatar_path")
    )
  }

  /** Group photo bytes for the original invite preview sheet. Cipher group
   *  avatars are plain objects in the public cipher-avatars bucket, so they
   *  are downloaded directly instead of through Signal's encrypted CDN. */
  @JvmStatic
  fun groupJoinAvatarBytesBlocking(
    context: Context, masterKey: ByteArray, password: ByteArray
  ): ByteArray? = runBlocking {
    val avatarPath = groupJoinInfoBlocking(context, masterKey, password)?.avatarPath
      ?: return@runBlocking null
    val url = avatarPublicUrl(avatarPath) ?: return@runBlocking null
    withContext(Dispatchers.IO) {
      runCatching {
        http.newCall(Request.Builder().url(url).get().build()).execute().use { r ->
          if (r.isSuccessful) r.body?.bytes()?.takeIf { it.isNotEmpty() } else null
        }
      }.getOrNull()
    }
  }

  /** Join via invite link. Returns conversation id, or null if not Cipher link. */
  @JvmStatic
  fun joinGroupByLinkBlocking(
    context: Context, masterKey: ByteArray, password: ByteArray
  ): String? = runBlocking {
    if (client(context).session == null) return@runBlocking null
    val result = JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_group_join",
      JSONObject().put("p_master_hash", sha256Hex(masterKey))
        .put("p_password_hash", sha256Hex(password)).toString()))
    val convId = result.optString("conversation_id").ifBlank { null }
      ?: return@runBlocking null
    val uid = client(context).session?.userId ?: return@runBlocking convId
    if (result.optBoolean("joined")) {
      remirrorGroup(context, convId)
    } else if (result.optBoolean("pending")) {
      // Request sent, awaiting admin approval: mirror the real group
      // (name/photo/description/members) in the original requesting
      // state instead of opening an empty Unknown conversation.
      mirrorConversations(context, listOf(conversationFromJoinPreview(result, uid)))
    }
    convId
  }

  @JvmStatic
  fun approveJoinRequestsBlocking(
    context: Context, groupId: GroupId.V2,
    recipientIds: Collection<RecipientId>, approve: Boolean
  ): Boolean = runBlocking {
    val conv = groupConversationOrNull(context, groupId) ?: return@runBlocking false
    for (recipientId in recipientIds) {
      val userId = resolveCipherUserId(context, recipientId)
        ?: throw IllegalStateException("مش قادر أوصل لحساب طالب الانضمام على سيرفر Cipher")
      rest(context, "POST", "/rest/v1/rpc/cipher_group_approve_join",
        JSONObject().put("p_conversation_id", conv.id).put("p_user_id", userId)
          .put("p_approve", approve).toString())
    }
    remirrorGroup(context, conv.id)
    true
  }

  /** Report a Cipher group into the Cipher Admin reports inbox. */
  @JvmStatic
  fun reportGroupBlocking(context: Context, groupId: GroupId.V2, reason: String): Boolean =
    runCatching {
      runBlocking {
        val conv = groupConversationOrNull(context, groupId) ?: return@runBlocking false
        report(context, "group", conv.id, reason, JSONObject()
          .put("group_id", conv.id)
          .put("group_title", conv.title)
          .put("member_count", conv.memberIds.size)
          .put("source", "report_spam"))
        true
      }
    }.getOrDefault(false)

  @JvmStatic
  fun cancelJoinRequestBlocking(context: Context, groupId: GroupId.V2): Boolean = runBlocking {
    val conv = groupConversationOrNull(context, groupId) ?: return@runBlocking false
    rest(context, "POST", "/rest/v1/rpc/cipher_group_cancel_join",
      JSONObject().put("p_conversation_id", conv.id).toString())
    runCatching { mirrorConversations(context, listConversations(context), authoritative = true) }
    true
  }

  // ---- Typing indicators (ephemeral server rows + Realtime) ----

  private val lastTypingSentAt = mutableMapOf<String, Long>()

  @JvmStatic
  fun sendTypingBlocking(context: Context, threadId: Long, typing: Boolean): Boolean {
    return runCatching {
      runBlocking {
        if (client(context).session == null) return@runBlocking false
        val recipient = withContext(Dispatchers.IO) {
          SignalDatabase.threads.getRecipientForThreadId(threadId)
        } ?: return@runBlocking false
        if (recipient.isSelf) return@runBlocking true
        val conv = resolveConversationStrict(
          context, threadId, recipient, cachedConversations(context)
        ) ?: return@runBlocking false
        val now = System.currentTimeMillis()
        synchronized(lastTypingSentAt) {
          val last = lastTypingSentAt[conv.id] ?: 0L
          if (typing && now - last < 8_000) return@runBlocking true
          lastTypingSentAt[conv.id] = now
        }
        val uid = client(context).session?.userId ?: return@runBlocking false
        rest(context, "POST",
          "/rest/v1/cipher_typing?on_conflict=conversation_id,user_id",
          JSONArray().put(
            JSONObject().put("conversation_id", conv.id).put("user_id", uid)
              .put("typing", typing)
              .put("updated_at", java.time.Instant.now().toString())
          ).toString(),
          "resolution=merge-duplicates,return=minimal")
        true
      }
    }.getOrDefault(false)
  }

  private fun handleTypingEvent(context: Context, record: JSONObject?) {
    if (record == null) return
    runCatching {
      val uid = client(context).session?.userId ?: return
      val senderId = record.optString("user_id")
      if (senderId.isBlank() || senderId == uid) return
      val convId = record.optString("conversation_id")
      val updatedAt = parseInstantMillis(record.optString("updated_at"))
      if (System.currentTimeMillis() - updatedAt > 15_000) return
      val prefs = context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
      val threadId = prefs.all.entries
        .firstOrNull { it.key.startsWith("thread_") && it.value == convId }
        ?.key?.removePrefix("thread_")?.toLongOrNull() ?: return
      val threadRecipient = SignalDatabase.threads.getRecipientForThreadId(threadId) ?: return
      val kind = prefs.getString("kind_$convId", null)
      val peerId = prefs.getString("peer_$convId", null)
      val matches = when {
        kind == "group" -> threadRecipient.groupId.orElse(null) == cipherGroupId(convId)
        kind == "direct" -> threadRecipient.aci.orElse(null)?.toString() == peerId
        else -> false
      }
      if (!matches) return
      val sender = Recipient.externalPush(ServiceId.ACI.parseOrThrow(senderId))
      if (record.optBoolean("typing")) {
        AppDependencies.typingStatusRepository.onTypingStarted(context, threadId, sender, 1)
      } else {
        AppDependencies.typingStatusRepository.onTypingStopped(threadId, sender, 1, false)
      }
    }
  }

  // ---- Delete for everyone ----

  @JvmStatic
  fun sendRemoteDeleteBlocking(context: Context, messageId: Long): Boolean = runBlocking {
    if (client(context).session == null) return@runBlocking false
    val record = withContext(Dispatchers.IO) {
      SignalDatabase.messages.getMessageRecordOrNull(messageId)
    } ?: return@runBlocking false
    // Story delete: remove the server story row (author-only RLS).
    val storyServerId = storyMap(context).getString("l_$messageId", null)
    val isStory = (record as? org.thoughtcrime.securesms.database.model.MmsMessageRecord)
      ?.storyType?.isStory == true
    if (isStory && storyServerId != null) {
      addTombstone(context, "story", storyServerId)
      rest(context, "DELETE", "/rest/v1/cipher_stories?id=eq.$storyServerId", null)
      storyMap(context).edit().remove("l_$messageId").remove("s_$storyServerId").apply()
      return@runBlocking true
    }
    val recipient = withContext(Dispatchers.IO) {
      SignalDatabase.threads.getRecipientForThreadId(record.threadId)
    } ?: return@runBlocking false
    if (recipient.isSelf) return@runBlocking true
    val conv = resolveConversationStrict(
      context, record.threadId, recipient, listConversations(context)
    ) ?: return@runBlocking false
    val seenPrefs = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    val targetServerId = seenPrefs.getString("l_$messageId", null)
      ?: throw IllegalStateException("الرسالة مش متزامنة مع السيرفر لسه")
    val targetConv = seenPrefs.getString("c_$targetServerId", null)
    if (targetConv != null && targetConv != conv.id) {
      throw IllegalStateException("الرسالة دي من محادثة تانية")
    }
    addTombstone(context, "message", targetServerId, conv.id)
    val payload = JSONObject()
      .put("cipher_delete", true).put("target", targetServerId)
    val serverId = sendMessage(context, conv, payload.toString(), kind = "delete")
    seenPrefs.edit().putLong("s_$serverId", messageId)
      .putString("c_$serverId", conv.id)
      .putLong("t_$serverId", System.currentTimeMillis()).apply()
    true
  }



  /**
   * Admin remove+delete (original DeleteDialog "Delete for everyone" for
   * someone else's group message), wired to the Cipher server. The RPC
   * enforces owner/admin, creator protection and admin-vs-admin rules;
   * the tombstone system row then reaches every member through normal
   * message sync. Returns false when this is not a Cipher group message.
   */
  @JvmStatic
  fun sendAdminDeleteBlocking(context: Context, messageId: Long): Boolean = runBlocking {
    if (client(context).session == null) return@runBlocking false
    val record = withContext(Dispatchers.IO) {
      SignalDatabase.messages.getMessageRecordOrNull(messageId)
    } ?: return@runBlocking false
    val recipient = withContext(Dispatchers.IO) {
      SignalDatabase.threads.getRecipientForThreadId(record.threadId)
    } ?: return@runBlocking false
    if (!recipient.isGroup) return@runBlocking false
    val conv = resolveConversationStrict(
      context, record.threadId, recipient, listConversations(context)
    ) ?: return@runBlocking false
    if (conv.kind != "group") return@runBlocking false
    val seenPrefs = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    val targetServerId = seenPrefs.getString("l_$messageId", null)
      ?: throw IllegalStateException("الرسالة مش متزامنة مع السيرفر لسه")
    val targetConv = seenPrefs.getString("c_$targetServerId", null)
    if (targetConv != null && targetConv != conv.id) {
      throw IllegalStateException("الرسالة دي من محادثة تانية")
    }
    val rowId = rest(context, "POST", "/rest/v1/rpc/cipher_group_admin_delete_message",
      JSONObject().put("p_conversation_id", conv.id)
        .put("p_target_message_id", targetServerId).toString())
      .trim().trim('"')
    if (rowId.isNotBlank() && rowId != "null") {
      seenPrefs.edit().putLong("s_$rowId", messageId)
        .putString("c_$rowId", conv.id)
        .putLong("t_$rowId", System.currentTimeMillis()).apply()
    }
    withContext(Dispatchers.IO) {
      val target = SignalDatabase.messages.getMessageRecordOrNull(messageId)
      if (target != null && !target.isRemoteDelete) {
        SignalDatabase.messages.markAsRemoteDelete(target, Recipient.self().id)
      }
      SignalDatabase.messages.markAsSentAdminDelete(messageId)
      runCatching { SignalDatabase.threads.update(record.threadId, false, false) }
    }
    true
  }

  // ---- Group member-change system messages (8.38.8) ----
  //
  // Server source of truth: cipher_group_member_events (migration
  // 202612190001, child B). One row per member change with a stable id;
  // the client materializes exactly one original system row per event id
  // in the local group thread:
  //   joined / added / left / removed / promoted / demoted
  //     -> original GV2 group-update row (GroupChangeChatUpdate), so the
  //        text, glyph, collapse behaviour and every shipped locale come
  //        from the original MessageRecord_* strings at render time.
  //   username_changed
  //     -> original profile-change row (PROFILE_CHANGE_TYPE) carrying
  //        ProfileChangeDetails.usernameChange; rendered with the new
  //        CipherGroup__username_changed_* strings in the app language.
  // Promoted/demoted are system-message-only by product decision: they
  // never appear in the Member changes list/history.
  // Dedupe is keyed by event id three ways (prefs marker, message
  // server_guid = "cipher-event-<id>", and legacy-removal proximity
  // markers), so realtime + poll + FCM + reconnect + offline catch-up
  // can all race without duplicating a row.

  private data class GroupMemberEvent(
    val id: String,
    val conversationId: String,
    val type: String,
    val actorId: String?,
    val targetId: String,
    val actorName: String?,
    val targetName: String?,
    val groupTitle: String?,
    val oldUsername: String?,
    val newUsername: String?,
    val via: String?,
    val timestampMillis: Long
  )

  private fun groupMemberEventPrefs(context: Context) =
    context.getSharedPreferences("cipher_group_member_events_seen", Context.MODE_PRIVATE)

  /** Proximity marker for one materialized member change, used only to
   *  dedupe the legacy removal paths (group_notice message rows and
   *  cipher_group_notices) against the events-table row for the same
   *  removal when the server did not link them by id. */
  private fun markGroupMemberEvent(
    context: Context, type: String, convId: String,
    actorId: String?, targetId: String, timestampMillis: Long
  ) {
    groupMemberEventPrefs(context).edit()
      .putLong("m_${type}_${convId}_${actorId.orEmpty()}_$targetId", timestampMillis)
      .apply()
  }

  private fun hasGroupMemberEventMarker(
    context: Context, type: String, convId: String,
    actorId: String?, targetId: String, timestampMillis: Long
  ): Boolean {
    val marked = groupMemberEventPrefs(context)
      .getLong("m_${type}_${convId}_${actorId.orEmpty()}_$targetId", 0L)
    return marked > 0 && kotlin.math.abs(marked - timestampMillis) <= 120_000L
  }

  private fun normalizeGroupMemberEventType(raw: String): String? =
    when (raw.trim().lowercase()) {
      "joined", "join", "member_joined" -> "joined"
      "added", "add", "member_added" -> "added"
      "left", "leave", "member_left" -> "left"
      "removed", "remove", "member_removed", "kicked", "banned" -> "removed"
      "promoted", "promote", "admin_granted", "role_admin" -> "promoted"
      "demoted", "demote", "admin_revoked", "role_member" -> "demoted"
      "username_changed", "username_change", "username", "username_created", "username_deleted" -> "username_changed"
      else -> null
    }

  /** Tolerant row parsing: canonical column names are the contract in
   *  NOTES.md; a few aliases are accepted so a naming drift on the
   *  server side degrades to a working sync instead of silent loss. */
  private fun parseGroupMemberEvent(row: JSONObject): GroupMemberEvent? {
    fun firstString(vararg keys: String): String? {
      for (key in keys) row.optStringOrNull(key)?.let { return it }
      return null
    }
    val id = firstString("id", "event_id") ?: return null
    val convId = firstString("conversation_id", "group_id") ?: return null
    val type = normalizeGroupMemberEventType(
      firstString("event_type", "type", "kind", "event").orEmpty()) ?: return null
    val targetId = firstString("target_id", "subject_id", "target_user_id", "user_id", "member_id")
      ?: return null
    var actorId = firstString("actor_id", "actor_user_id", "editor_id", "created_by")
    // Self-actions carry actor == target; a missing actor there is not
    // "unknown editor", it is the member themself.
    if (actorId.isNullOrBlank() && type in setOf("joined", "left", "username_changed")) {
      actorId = targetId
    }
    val metadata = row.optJSONObject("metadata")
    val via = firstString("via", "source")
      ?: metadata?.optStringOrNull("via") ?: metadata?.optStringOrNull("source")
    val createdAt = firstString("created_at", "occurred_at", "event_at")
    // parseInstantMillis falls back to "now" on blank input, which would
    // stamp a fresh duplicate on every sync; require a real timestamp.
    if (createdAt.isNullOrBlank()) return null
    return GroupMemberEvent(
      id = id,
      conversationId = convId,
      type = type,
      actorId = actorId?.takeIf { it.isNotBlank() },
      targetId = targetId,
      actorName = firstString("actor_name"),
      targetName = firstString("target_name", "subject_name"),
      groupTitle = firstString("group_title"),
      oldUsername = firstString("old_username", "previous_username"),
      newUsername = firstString("new_username", "username"),
      via = via?.trim()?.lowercase(),
      timestampMillis = parseInstantMillis(createdAt)
    )
  }

  /**
   * Insert one original system row for a member change into the local
   * group thread. Actor/target identities are materialized as real
   * recipients (snapshot names only fill a blank local name, never
   * overwrite a newer one), so the original renderer resolves "You …"
   * vs names and click targets correctly in the app's current language.
   * Returns the local message id, or -1 on failure.
   */
  private suspend fun insertGroupMemberEventRow(
    context: Context, event: GroupMemberEvent, serverGuid: String
  ): Long = withContext(Dispatchers.IO) {
    val uid = client(context).session?.userId
    val groupId = cipherGroupId(event.conversationId)
    val groupRecipient = Recipient.externalGroupExact(groupId)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(groupRecipient)
    fun materialize(userId: String, name: String?): Recipient {
      if (userId == uid) return Recipient.self()
      val recipient = Recipient.externalPush(ServiceId.ACI.parseOrThrow(userId))
      cleanCipherText(name)?.let { clean ->
        runCatching {
          if (cleanCipherText(recipient.getDisplayName(context)) == null) {
            SignalDatabase.recipients.setProfileName(
              recipient.id, ProfileName.fromParts(clean, ""))
            recipient.live().refresh()
          }
        }
      }
      return recipient
    }
    val actor = event.actorId?.let { materialize(it, event.actorName) }
    val target = materialize(event.targetId, event.targetName)
    if (event.type == "username_changed") {
      val newUsername = cleanCipherText(event.newUsername)?.removePrefix("@")
      if (!newUsername.isNullOrBlank()) {
        runCatching { SignalDatabase.recipients.setUsername(target.id, newUsername) }
      }
      val localId = SignalDatabase.messages.insertUsernameChangeMessage(
        threadId = threadId,
        recipient = target,
        previousUsername = cleanCipherText(event.oldUsername)?.removePrefix("@"),
        newUsername = newUsername,
        timestampMillis = event.timestampMillis,
        serverGuid = serverGuid
      )
      if (localId > 0) {
        runCatching { SignalDatabase.threads.update(threadId, true, false) }
      }
      return@withContext localId
    }
    val actorBytes = event.actorId?.let {
      ServiceId.ACI.parseOrThrow(it).toByteString()
    }
    val targetBytes = ServiceId.ACI.parseOrThrow(event.targetId).toByteString()
    val joinedViaLink = event.via in setOf("link", "invite_link", "group_link")
    // Exact original update per event. Building GroupChangeChatUpdate
    // directly (instead of only a DecryptedGroupChange diff) keeps
    // joined vs joined-via-link vs added-by-someone distinct, which the
    // diff converter cannot express for an approved join request.
    val update: GroupChangeChatUpdate.Update = when (event.type) {
      "joined" -> when {
        joinedViaLink -> GroupChangeChatUpdate.Update(
          groupMemberJoinedByLinkUpdate =
            GroupMemberJoinedByLinkUpdate(newMemberAci = targetBytes))
        event.actorId != null && event.actorId != event.targetId ->
          GroupChangeChatUpdate.Update(
            groupMemberAddedUpdate = GroupMemberAddedUpdate(
              updaterAci = actorBytes, newMemberAci = targetBytes,
              hadOpenInvitation = false))
        else -> GroupChangeChatUpdate.Update(
          groupMemberJoinedUpdate =
            GroupMemberJoinedUpdate(newMemberAci = targetBytes))
      }
      "added" -> if (event.actorId == null || event.actorId == event.targetId) {
        if (joinedViaLink) {
          GroupChangeChatUpdate.Update(
            groupMemberJoinedByLinkUpdate =
              GroupMemberJoinedByLinkUpdate(newMemberAci = targetBytes))
        } else {
          GroupChangeChatUpdate.Update(
            groupMemberJoinedUpdate =
              GroupMemberJoinedUpdate(newMemberAci = targetBytes))
        }
      } else {
        GroupChangeChatUpdate.Update(
          groupMemberAddedUpdate = GroupMemberAddedUpdate(
            updaterAci = actorBytes, newMemberAci = targetBytes,
            hadOpenInvitation = false))
      }
      "left" -> GroupChangeChatUpdate.Update(
        groupMemberLeftUpdate = GroupMemberLeftUpdate(aci = targetBytes))
      "removed" -> GroupChangeChatUpdate.Update(
        groupMemberRemovedUpdate = GroupMemberRemovedUpdate(
          removerAci = actorBytes, removedAci = targetBytes))
      "promoted", "demoted" -> GroupChangeChatUpdate.Update(
        groupAdminStatusUpdate = GroupAdminStatusUpdate(
          updaterAci = actorBytes, memberAci = targetBytes,
          wasAdminStatusGranted = event.type == "promoted"))
      else -> return@withContext -1L
    }
    // The DecryptedGroupChange half is kept populated exactly like the
    // existing removal row, for consumers that read the diff form
    // (self-created check, join-request checks, description updates).
    val change = DecryptedGroupChange(
      editorServiceIdBytes = actorBytes ?: okio.ByteString.EMPTY,
      newMembers = if (event.type in setOf("joined", "added")) {
        listOf(DecryptedMember(
          aciBytes = targetBytes, role = Member.Role.DEFAULT,
          joinedAtRevision = 0))
      } else emptyList(),
      deleteMembers = if (event.type in setOf("left", "removed")) {
        listOf(targetBytes)
      } else emptyList(),
      modifyMemberRoles = if (event.type in setOf("promoted", "demoted")) {
        listOf(DecryptedModifyMemberRole(
          aciBytes = targetBytes,
          role = if (event.type == "promoted") Member.Role.ADMINISTRATOR
            else Member.Role.DEFAULT))
      } else emptyList(),
      revision = 1
    )
    val groupContext = DecryptedGroupV2Context(
      context = org.whispersystems.signalservice.internal.push.GroupContextV2(
        masterKey = okio.ByteString.of(
          *cipherGroupMasterKey(event.conversationId).serialize()),
        revision = 1
      ),
      groupState = DecryptedGroup(
        title = cleanCipherText(event.groupTitle)
          ?: groupRecipient.getDisplayName(context),
        revision = 1
      ),
      change = change
    )
    val updateDescription = GV2UpdateDescription(
      gv2ChangeDescription = groupContext,
      groupChangeUpdate = GroupChangeChatUpdate(updates = listOf(update))
    )
    val localId = if (event.actorId != null && event.actorId == uid) {
      // My own action (I added/removed/promoted someone, or I left):
      // original outgoing group-update row, already sent on the server.
      val outgoing = OutgoingMessage.groupUpdateMessage(
        groupRecipient, updateDescription, event.timestampMillis, false)
      val result = SignalDatabase.messages.insertMessageOutbox(
        outgoing, threadId, false, null)
      SignalDatabase.messages.markAsSent(result.messageId)
      // Outgoing rows carry no server guid; stamp the event guid so the
      // dedupe check survives a prefs clear exactly like incoming rows.
      runCatching {
        SignalDatabase.rawDatabase.execSQL(
          "UPDATE message SET server_guid = ? WHERE _id = ?",
          arrayOf<Any>(serverGuid, result.messageId))
      }
      result.messageId
    } else {
      SignalDatabase.messages.insertMessageInbox(
        IncomingMessage.groupUpdate(
          (actor ?: target).id, event.timestampMillis, groupId,
          updateDescription,
          // Only being removed notifies (and counts unread), matching
          // the original client; joins/leaves/role changes are silent
          // system rows. Added-to-group already notifies once from the
          // newly-added-group path in the mirror.
          isNotifiable = event.type == "removed" && event.targetId == uid,
          serverGuid = serverGuid, receivedTime = event.timestampMillis
        )
      ).orElse(null)?.messageId ?: -1L
    }
    if (localId > 0) {
      runCatching { SignalDatabase.threads.update(threadId, true, false) }
      if (event.type == "removed" && event.targetId == uid) {
        // Removed: the group stays visible with the notice, inactive.
        runCatching { SignalDatabase.groups.setMember(groupId, false) }
        runCatching { SignalDatabase.threads.unarchiveConversation(threadId) }
      }
    }
    localId
  }

  /**
   * Insert the original GV2 member-removed update message ("X removed Y" /
   * "X removed you from the group" / "You removed Y") into the local group
   * thread. Used for the legacy group_notice system row (remaining
   * members) and for the removed user's own cipher_group_notices row.
   * New removals arrive through [syncGroupMemberEvents] instead; both
   * paths dedupe against each other (see markers above).
   */
  private suspend fun insertGroupRemovalNotice(
    context: Context, convId: String, groupTitle: String?,
    actorId: String, actorName: String?,
    removedId: String, removedName: String?,
    timestamp: Long, serverGuid: String?
  ): Long = insertGroupMemberEventRow(
    context,
    GroupMemberEvent(
      id = serverGuid ?: "legacy-$convId-$removedId-$timestamp",
      conversationId = convId,
      type = "removed",
      actorId = actorId,
      targetId = removedId,
      actorName = actorName,
      targetName = removedName,
      groupTitle = groupTitle,
      oldUsername = null,
      newUsername = null,
      via = null,
      timestampMillis = timestamp
    ),
    serverGuid = serverGuid ?: "cipher-legacy-removal-$convId-$removedId-$timestamp"
  )

  private val groupMemberEventMutex = Mutex()

  /**
   * Offline/realtime catch-up for member-change system rows. Runs on
   * every authoritative mirror (poll, realtime full sync, FCM wake,
   * foreground), before removal notices and removed-group reconcile.
   * A per-account watermark with a 5-minute overlap window bounds the
   * fetch; event-id dedupe makes the overlap harmless. If the events
   * table does not exist yet (pre-migration), this is a silent no-op
   * and the legacy removal paths keep working unchanged.
   */
  suspend fun syncGroupMemberEvents(
    context: Context, conversations: List<Conversation>
  ) {
    val uid = client(context).session?.userId ?: return
    groupMemberEventMutex.withLock {
      val prefs = groupMemberEventPrefs(context)
      val watermarkKey = "wm_$uid"
      val storedWatermark = prefs.getLong(watermarkKey, 0L)
      // First run on this install: bound the backfill. The events table
      // starts at its migration; anything older than 90 days would land
      // far above the synced message history anyway.
      var cursorMillis = if (storedWatermark > 0) {
        storedWatermark - 5 * 60_000L
      } else {
        System.currentTimeMillis() - 90L * 24 * 60 * 60_000L
      }
      val convById = conversations
        .filter { it.kind == "group" }.associateBy { it.id }
      var maxSeenMillis = storedWatermark
      var minDeferredMillis = Long.MAX_VALUE
      var pages = 0
      while (pages < 10) {
        pages++
        val sinceIso = java.time.Instant.ofEpochMilli(cursorMillis).toString()
        val rows = runCatching {
          JSONArray(rest(context, "GET",
            "/rest/v1/cipher_group_member_events?select=*" +
              "&created_at=gte.${URLEncoder.encode(sinceIso, "UTF-8")}" +
              "&order=created_at.asc,id.asc&limit=500", null))
        }.getOrNull() ?: return@withLock
        if (rows.length() == 0) break
        var lastRowMillis = cursorMillis
        for (i in 0 until rows.length()) {
          val event = parseGroupMemberEvent(rows.getJSONObject(i)) ?: continue
          if (event.via == "backfill") { lastRowMillis = maxOf(lastRowMillis, event.timestampMillis); continue }
          lastRowMillis = maxOf(lastRowMillis, event.timestampMillis)
          maxSeenMillis = maxOf(maxSeenMillis, event.timestampMillis)
          // Already materialized (prefs marker or durable server_guid).
          if (prefs.contains("e_${event.id}")) continue
          val alreadyInDb = withContext(Dispatchers.IO) {
            runCatching {
              SignalDatabase.rawDatabase.rawQuery(
                "SELECT _id FROM message WHERE server_guid = ? LIMIT 1",
                arrayOf("cipher-event-${event.id}")
              ).use { it.moveToFirst() }
            }.getOrDefault(false)
          }
          if (alreadyInDb) {
            prefs.edit().putLong("e_${event.id}", -2L).apply()
            continue
          }
          // Legacy removal row for the same removal already landed.
          if (event.type == "removed" && hasGroupMemberEventMarker(
              context, "removed", event.conversationId,
              event.actorId, event.targetId, event.timestampMillis)) {
            prefs.edit().putLong("e_${event.id}", -2L).apply()
            continue
          }
          val conv = convById[event.conversationId]
          if (conv?.pendingJoin == true) {
            // No group history before approval; the joined event itself
            // is the approval, after which pendingJoin clears. Defer
            // without advancing the watermark past this event.
            minDeferredMillis = minOf(minDeferredMillis, event.timestampMillis)
            continue
          }
          if (conv == null && event.targetId != uid) {
            // Not a current member and the change is not about me: only
            // materialize into a thread this device already knows (e.g.
            // joined + left while offline). Anything else is not ours
            // to show and must not create a thread.
            val knownThread = withContext(Dispatchers.IO) {
              runCatching {
                SignalDatabase.threads.getThreadIdFor(
                  Recipient.externalGroupExact(
                    cipherGroupId(event.conversationId)).id) != null
              }.getOrDefault(false)
            }
            if (!knownThread) {
              prefs.edit().putLong("e_${event.id}", -2L).apply()
              continue
            }
          }
          // Pre-join history is not shown: changes from before I joined
          // (other than my own join) stay out of my thread.
          val myJoinedMillis = conv?.let { parseInstantMillis(it.myJoinedAt) } ?: 0L
          if (conv != null && myJoinedMillis > 0 &&
            event.targetId != uid &&
            event.timestampMillis < myJoinedMillis - 60_000L) {
            prefs.edit().putLong("e_${event.id}", -2L).apply()
            continue
          }
          // Chat cleared / deleted for me after the event: never
          // resurrect a system row above the clear cutoff.
          if (event.timestampMillis <= clearCutoff(context, event.conversationId)) {
            prefs.edit().putLong("e_${event.id}", -2L).apply()
            continue
          }
          val titled = if (cleanCipherText(event.groupTitle) == null &&
            conv != null) {
            event.copy(groupTitle = conv.title)
          } else event
          val localId = runCatching {
            insertGroupMemberEventRow(
              context, titled, serverGuid = "cipher-event-${event.id}")
          }.getOrDefault(-1L)
          if (localId <= 0) {
            minDeferredMillis = minOf(minDeferredMillis, event.timestampMillis)
            continue
          }
          prefs.edit().putLong("e_${event.id}", localId).commit()
          markGroupMemberEvent(
            context, event.type, event.conversationId,
            event.actorId, event.targetId, event.timestampMillis)
          if (event.type == "removed" && event.targetId == uid) {
            // Keep the thread visible/inactive through reconcile, and
            // notify exactly once here; the legacy notice pass dedupes
            // against this row and will not notify again.
            context.getSharedPreferences(
              "cipher_group_notices_seen", Context.MODE_PRIVATE)
              .edit().putBoolean("conv_${event.conversationId}", true).apply()
            val threadId = withContext(Dispatchers.IO) {
              SignalDatabase.threads.getThreadIdFor(
                Recipient.externalGroupExact(
                  cipherGroupId(event.conversationId)).id)
            }
            val actorName = cleanCipherText(event.actorName)
            notifyCipherItem(
              context, (event.conversationId.hashCode() and 0x3fffffff),
              cleanCipherText(titled.groupTitle) ?: "Cipher",
              if (actorName != null) {
                context.getString(
                  R.string.MessageRecord_s_removed_you_from_the_group,
                  actorName)
              } else {
                context.getString(
                  R.string.MessageRecord_you_are_no_longer_in_the_group)
              },
              threadId,
              Recipient.externalGroupExact(
                cipherGroupId(event.conversationId)).id,
              senderName = cleanCipherText(titled.groupTitle) ?: "Cipher",
              isGroup = true, showMute = false,
              dedupeKey = "group_notice_${event.id}",
              localMessageId = localId
            )
          }
        }
        if (rows.length() < 500) break
        if (minDeferredMillis != Long.MAX_VALUE) break
        cursorMillis = lastRowMillis
      }
      val newWatermark = if (minDeferredMillis != Long.MAX_VALUE) {
        minOf(maxSeenMillis, minDeferredMillis - 1)
      } else if (maxSeenMillis > storedWatermark) {
        maxSeenMillis
      } else {
        // No rows: advance to now; the 5-minute overlap on the next
        // fetch covers commit-vs-created_at skew.
        System.currentTimeMillis()
      }
      if (newWatermark > storedWatermark) {
        prefs.edit().putLong(watermarkKey, newWatermark).apply()
      }
    }
  }

  /**
   * Removal notices addressed to me (cipher_group_notices). The removed
   * user loses message RLS access with membership, so this row is their
   * only server signal; render it as the original group update message,
   * notify once, then acknowledge. Idempotent via local prefs.
   */
  suspend fun syncGroupNotices(context: Context) {
    val uid = client(context).session?.userId ?: return
    // event_id links a notice to its cipher_group_member_events row
    // (8.38.8). Selecting a column that does not exist yet fails the
    // whole PostgREST query, so fall back to the pre-8.38.8 column set
    // until the migration lands; dedupe then uses proximity markers.
    val rows = runCatching {
      JSONArray(rest(context, "GET",
        "/rest/v1/cipher_group_notices?user_id=eq.$uid&acknowledged_at=is.null" +
          "&select=id,conversation_id,actor_id,event,group_title,actor_name,created_at,event_id" +
          "&order=created_at.asc&limit=50", null))
    }.getOrElse {
      JSONArray(rest(context, "GET",
        "/rest/v1/cipher_group_notices?user_id=eq.$uid&acknowledged_at=is.null" +
          "&select=id,conversation_id,actor_id,event,group_title,actor_name,created_at" +
          "&order=created_at.asc&limit=50", null))
    }
    if (rows.length() == 0) return
    val prefs = context.getSharedPreferences("cipher_group_notices_seen", Context.MODE_PRIVATE)
    for (i in 0 until rows.length()) {
      val row = rows.getJSONObject(i)
      val noticeId = row.optString("id")
      val convId = row.optString("conversation_id")
      val actorId = row.optString("actor_id")
      if (noticeId.isBlank() || convId.isBlank() || actorId.isBlank()) continue
      // 8.38.8: if the member-events sync already materialized this
      // removal (linked by event_id, by shared id, or by proximity
      // marker), acknowledge the notice without a second row or a
      // second notification.
      val linkedEventId = row.optStringOrNull("event_id")
      val noticeTs = parseInstantMillis(row.optString("created_at"))
      val eventPrefs = groupMemberEventPrefs(context)
      if ((linkedEventId != null && eventPrefs.contains("e_$linkedEventId")) ||
        eventPrefs.contains("e_$noticeId") ||
        hasGroupMemberEventMarker(context, "removed", convId, actorId, uid, noticeTs)) {
        prefs.edit().putBoolean("n_$noticeId", true)
          .putBoolean("conv_$convId", true).apply()
        runCatching {
          rest(context, "PATCH", "/rest/v1/cipher_group_notices?id=eq.$noticeId",
            JSONObject().put("acknowledged_at",
              java.time.Instant.now().toString()).toString())
        }
        continue
      }
      if (!prefs.getBoolean("n_$noticeId", false)) {
        val title = cleanCipherText(row.optString("group_title"))
        val actorName = cleanCipherText(row.optString("actor_name"))
        val localId = runCatching {
          insertGroupRemovalNotice(
            context, convId, title, actorId, actorName,
            removedId = uid, removedName = null,
            timestamp = parseInstantMillis(row.optString("created_at"))
              .takeIf { it > 0 } ?: System.currentTimeMillis(),
            serverGuid = "cipher-notice-$noticeId"
          )
        }.getOrDefault(-1L)
        if (localId <= 0) continue
        markGroupMemberEvent(context, "removed", convId, actorId, uid, noticeTs)
        prefs.edit().putBoolean("n_$noticeId", true)
          .putBoolean("conv_$convId", true).apply()
        val threadId = withContext(Dispatchers.IO) {
          SignalDatabase.threads.getThreadIdFor(
            Recipient.externalGroupExact(cipherGroupId(convId)).id)
        }
        notifyCipherItem(
          context, (convId.hashCode() and 0x3fffffff),
          title ?: "Cipher",
          context.getString(
            R.string.MessageRecord_s_removed_you_from_the_group,
            actorName ?: "Cipher"),
          threadId,
          Recipient.externalGroupExact(cipherGroupId(convId)).id,
          senderName = title ?: "Cipher", isGroup = true, showMute = false,
          dedupeKey = "group_notice_$noticeId", localMessageId = localId
        )
      }
      runCatching {
        rest(context, "PATCH", "/rest/v1/cipher_group_notices?id=eq.$noticeId",
          JSONObject().put("acknowledged_at",
            java.time.Instant.now().toString()).toString())
      }
    }
  }

  /** True when this group has a removal notice for me: keep its thread
   *  visible (inactive) instead of archiving it as a left group. */
  private fun hasRemovalNotice(context: Context, convId: String): Boolean =
    context.getSharedPreferences("cipher_group_notices_seen", Context.MODE_PRIVATE)
      .getBoolean("conv_$convId", false)

  /**
   * Reply directly: open the 1:1 chat with the group message's author
   * with the original quote preset as the draft (the draft quote lookup
   * is global by timestamp+author, so the group bubble renders in the
   * direct composer). The group origin rides inside the E2E quote JSON
   * at send time (quoteJson), never on the server in plaintext.
   */
  suspend fun openDirectReply(
    context: Context, authorRecipientId: RecipientId,
    quoteId: Long, groupName: String?, groupThreadId: Long = -1L
  ): Boolean {
    val selfId = client(context).session?.userId ?: return false
    val author = withContext(Dispatchers.IO) { Recipient.resolved(authorRecipientId) }
    val peerId = author.aci.orElse(null)?.toString() ?: return false
    if (peerId == selfId || author.isSelf) return false
    if (isCipherOfficialOrLabelRecipient(context, authorRecipientId)) return false
    val convId = directConversation(context, peerId)
    val conv = listConversations(context).firstOrNull { it.id == convId } ?: return false
    mirrorConversations(context, listOf(conv))
    val threadId = withContext(Dispatchers.IO) {
      SignalDatabase.threads.getOrCreateThreadIdFor(author)
    }
    withContext(Dispatchers.IO) {
      // Merge with any existing drafts in the direct thread: replace only
      // the quote draft, keep typed text/attachments drafts intact.
      val existing = SignalDatabase.drafts.getDrafts(threadId)
      val kept = existing.filter {
        it.type != org.thoughtcrime.securesms.database.DraftTable.Draft.QUOTE
      }
      val quoteDraft = org.thoughtcrime.securesms.database.DraftTable.Draft(
        org.thoughtcrime.securesms.database.DraftTable.Draft.QUOTE,
        org.thoughtcrime.securesms.mms.QuoteId(quoteId, authorRecipientId).serialize()
      )
      SignalDatabase.drafts.replaceDrafts(threadId, kept + quoteDraft)
    }
    val quotePrefs = context.getSharedPreferences("cipher_quote_groups", Context.MODE_PRIVATE)
    cleanCipherText(groupName)?.let { name ->
      quotePrefs.edit()
        .putString("pending_${quoteId}_${authorRecipientId.serialize()}", name)
        .apply()
    }
    if (groupThreadId > 0) {
      context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
        .getString("thread_$groupThreadId", null)
        ?.takeIf { it.isNotBlank() }
        ?.let { originConvId ->
          quotePrefs.edit()
            .putString(
              "pending_origin_${quoteId}_${authorRecipientId.serialize()}", originConvId)
            .apply()
        }
    }
    return openMirroredChat(context, threadId)
  }

  /** Group origin of a direct-reply quote, for the quote header. */
  @JvmStatic
  fun quoteGroupNameForMessage(context: Context, messageId: Long): String? =
    context.getSharedPreferences("cipher_quote_groups", Context.MODE_PRIVATE)
      .getString("m_$messageId", null)?.ifBlank { null }

  private fun rememberQuoteGroupName(context: Context, messageId: Long, groupName: String?) {
    cleanCipherText(groupName)?.let { name ->
      context.getSharedPreferences("cipher_quote_groups", Context.MODE_PRIVATE)
        .edit().putString("m_$messageId", name).apply()
    }
  }

  /** Reply-directly origin of a direct-chat bubble, for quote-tap navigation. */
  private fun rememberQuoteOrigin(
    context: Context, messageId: Long,
    originConversationId: String?, originalServerId: String?
  ) {
    if (originConversationId.isNullOrBlank() && originalServerId.isNullOrBlank()) return
    val editor = context.getSharedPreferences("cipher_quote_groups", Context.MODE_PRIVATE)
      .edit()
    if (!originConversationId.isNullOrBlank()) {
      editor.putString("o_$messageId", originConversationId)
    }
    if (!originalServerId.isNullOrBlank()) {
      editor.putString("qsid_$messageId", originalServerId)
    }
    editor.apply()
  }

  const val QUOTE_SAME_THREAD = 0
  const val QUOTE_NAVIGATED_TO_ORIGIN = 1
  const val QUOTE_ORIGIN_UNAVAILABLE = -1

  /**
   * Quote tap for a reply-directly quote shown in the 1:1 chat: navigate
   * to the original group thread and jump to (pulse) the exact original
   * message. Returns QUOTE_SAME_THREAD when the original lives in the
   * current thread (normal upstream jump), QUOTE_NAVIGATED_TO_ORIGIN
   * after opening the group, or QUOTE_ORIGIN_UNAVAILABLE when the
   * original cannot be resolved exactly -- the caller then toasts and
   * never highlights a wrong message in the current thread.
   *
   * Resolution is exact: original server id -> local row when stored,
   * else the quote timestamp+author lookup, verified to sit in a group
   * thread (or the stored origin conversation). Legacy direct replies
   * without origin fields still resolve this way when the group
   * original is synced locally; when it is not, the stored origin
   * conversation is synced once and resolution retried.
   */
  suspend fun openQuoteOrigin(
    context: Context, currentThreadId: Long, messageId: Long,
    quoteId: Long, authorId: RecipientId
  ): Int = withContext(Dispatchers.IO) {
    val quotePrefs = context.getSharedPreferences("cipher_quote_groups", Context.MODE_PRIVATE)
    val originConvId = (if (messageId > 0) quotePrefs.getString("o_$messageId", null) else null)
      ?: quotePrefs.getString("pending_origin_${quoteId}_${authorId.serialize()}", null)
    val originalServerId = if (messageId > 0) {
      quotePrefs.getString("qsid_$messageId", null)
    } else null
    val hasGroupMarker = originConvId != null ||
      (messageId > 0 && quotePrefs.getString("m_$messageId", null) != null) ||
      quotePrefs.getString("pending_${quoteId}_${authorId.serialize()}", null) != null
    val seen = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)

    fun resolveOriginal() = runCatching {
      val byServerId = originalServerId?.takeIf { it.isNotBlank() }?.let { serverId ->
        val localId = seen.getLong("s_$serverId", -1L)
        if (localId > 0) SignalDatabase.messages.getMessageRecordOrNull(localId) else null
      }
      byServerId ?: SignalDatabase.messages.getMessageFor(quoteId, authorId)
    }.getOrNull()

    var original = resolveOriginal()
    if (original != null && original.threadId == currentThreadId) {
      return@withContext QUOTE_SAME_THREAD
    }
    // An exact original in this thread wins over a same timestamp+author
    // row elsewhere (duplicate), and a group-to-group quote with no
    // reply-directly marker keeps the normal in-thread jump.
    val inCurrentThread = runCatching {
      SignalDatabase.messages.getQuotedMessagePosition(currentThreadId, quoteId, authorId)
    }.getOrDefault(-1)
    if (inCurrentThread >= 0) return@withContext QUOTE_SAME_THREAD
    if (!hasGroupMarker && original != null &&
      runCatching {
        SignalDatabase.threads.getRecipientForThreadId(currentThreadId)?.isGroup
      }.getOrNull() == true
    ) {
      return@withContext QUOTE_SAME_THREAD
    }
    if (original == null && !hasGroupMarker) {
      // Ordinary quote whose original is gone: upstream position lookup
      // (now thread-scoped) returns -1 and the caller toasts.
      return@withContext QUOTE_SAME_THREAD
    }
    if (original == null && originConvId != null) {
      // Original not synced here yet: sync its group once, then retry.
      runCatching {
        val conv = listConversations(context).firstOrNull { it.id == originConvId }
          ?: return@runCatching
        mirrorConversations(context, listOf(conv))
        val groupRecipient = Recipient.externalGroupExact(cipherGroupId(conv.id))
        val groupThreadId = SignalDatabase.threads.getOrCreateThreadIdFor(groupRecipient)
        syncConversationMessages(context, conv, groupThreadId, fast = true)
      }
      original = resolveOriginal()
      if (original != null && original.threadId == currentThreadId) {
        return@withContext QUOTE_SAME_THREAD
      }
    }
    val target = original ?: return@withContext QUOTE_ORIGIN_UNAVAILABLE
    val threadRecipient = runCatching {
      SignalDatabase.threads.getRecipientForThreadId(target.threadId)
    }.getOrNull()
    val mappedConvId = context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
      .getString("thread_${target.threadId}", null)
    // Only ever jump cross-thread into the origin group, never into an
    // unrelated thread that merely shares timestamp+author.
    if (threadRecipient?.isGroup != true &&
      (originConvId == null || mappedConvId != originConvId)
    ) {
      return@withContext QUOTE_ORIGIN_UNAVAILABLE
    }
    val recipientId = threadRecipient?.id
      ?: return@withContext QUOTE_ORIGIN_UNAVAILABLE
    val position = runCatching {
      SignalDatabase.messages.getMessagePositionInConversation(
        target.threadId, target.dateReceived, target.fromRecipient.id)
    }.getOrDefault(-1)
    if (position < 0) return@withContext QUOTE_ORIGIN_UNAVAILABLE
    val opened = runCatching {
      val intent = org.thoughtcrime.securesms.conversation.ConversationIntents
        .createBuilderSync(context, recipientId, target.threadId)
        .withStartingPosition(position)
        .build()
      withContext(Dispatchers.Main) { context.startActivity(intent) }
      true
    }.getOrDefault(false)
    if (opened) QUOTE_NAVIGATED_TO_ORIGIN else QUOTE_ORIGIN_UNAVAILABLE
  }

  /** Original member-label editor save, wired to the Cipher server.
   *  Returns false when the group is not a Cipher group. */
  @JvmStatic
  fun saveMemberLabelBlocking(
    context: Context, groupId: GroupId.V2, label: String, emoji: String
  ): Boolean {
    var handled = false
    runBlocking {
      val convId = groupConversationOrNull(context, groupId)?.id
        ?: if (client(context).session != null) {
          throw IllegalStateException("الجروب ده مش موجود على سيرفر Cipher أو انت مش عضو فيه")
        } else return@runBlocking
      val uid = client(context).session?.userId
        ?: throw IllegalStateException("Not signed in")
      rest(context, "PATCH",
        "/rest/v1/cipher_conversation_members?conversation_id=eq.$convId&user_id=eq.$uid",
        JSONObject()
          .put("label_text", label.ifBlank { JSONObject.NULL })
          .put("label_emoji", emoji.ifBlank { JSONObject.NULL })
          .toString(),
        "return=minimal")
      // Re-mirror so the original group UI shows the saved label everywhere.
      val conv = listConversations(context).firstOrNull { it.id == convId }
      if (conv != null) mirrorConversations(context, listOf(conv))
      handled = true
    }
    return handled
  }

  /** Original group Permissions rows, wired to the Cipher server.
   *  kind: membership (add members) / attributes (edit info) /
   *  member_label / announcement (send messages, access true/false).
   *  Returns false when the group is not a Cipher group. */
  @JvmStatic
  fun saveGroupPermissionBlocking(
    context: Context, groupId: GroupId.V2, kind: String, accessName: String
  ): Boolean {
    val access = when (accessName) {
      "ONLY_ADMINS" -> "administrator"
      "NO_ONE" -> "unsatisfiable"
      "true", "false" -> accessName
      else -> "member"
    }
    var handled = false
    runBlocking {
      val convId = groupConversationOrNull(context, groupId)?.id
        ?: if (client(context).session != null) {
          throw IllegalStateException("الجروب ده مش موجود على سيرفر Cipher أو انت مش عضو فيه")
        } else return@runBlocking
      rest(context, "POST", "/rest/v1/rpc/cipher_set_group_permission",
        JSONObject().put("p_conversation_id", convId)
          .put("p_kind", kind).put("p_access", access).toString())
      val conv = listConversations(context).firstOrNull { it.id == convId }
      if (conv != null) mirrorConversations(context, listOf(conv))
      handled = true
    }
    return handled
  }

  /** Original member-label rights change, wired to the Cipher server. */
  @JvmStatic
  fun saveMemberLabelRightsBlocking(
    context: Context, groupId: GroupId.V2, accessName: String
  ): Boolean = saveGroupPermissionBlocking(context, groupId, "member_label", accessName)

  /** Group creator (Owner) identity from the server created_by/created_at,
   *  cached locally so the original group-details UI can render the
   *  Created by line, the Owner label and description formatting without
   *  a network round-trip. Refreshed on every authoritative sync. */
  data class GroupOwnerInfo(
    val creatorId: String?,
    val creatorName: String?,
    val createdAtMillis: Long,
    val descriptionFormatting: String?,
    val description: String? = null
  )

  private fun cacheGroupOwnerInfo(context: Context, conversations: List<Conversation>) {
    val groups = conversations.filter { it.kind == "group" }
    if (groups.isEmpty()) return
    val prefs = context.getSharedPreferences("cipher_group_owner", Context.MODE_PRIVATE)
    val editor = prefs.edit()
    for (conv in groups) {
      val groupKey = runCatching { cipherGroupId(conv.id).toString() }.getOrNull() ?: continue
      for (key in listOf(conv.id, groupKey)) {
        editor.putString("${key}_creator_id", conv.createdBy)
        editor.putString("${key}_creator_name", conv.creatorName)
        editor.putLong("${key}_created_at", conv.createdAtMillis)
        editor.putString("${key}_description_formatting", conv.descriptionFormatting)
        editor.putString("${key}_description", conv.description)
      }
    }
    editor.apply()
  }

  @JvmStatic
  fun groupOwnerInfo(context: Context, groupId: GroupId.V2): GroupOwnerInfo {
    val prefs = context.getSharedPreferences("cipher_group_owner", Context.MODE_PRIVATE)
    val key = groupId.toString()
    return GroupOwnerInfo(
      creatorId = prefs.getString("${key}_creator_id", null),
      creatorName = prefs.getString("${key}_creator_name", null),
      createdAtMillis = prefs.getLong("${key}_created_at", 0L),
      descriptionFormatting = prefs.getString("${key}_description_formatting", null),
      description = prefs.getString("${key}_description", null)
    )
  }

  /** True when [recipient] is the group creator: the member sheet must
   *  not offer demote/remove for the Owner (server enforces it too). */
  @JvmStatic
  fun isGroupCreator(context: Context, groupId: GroupId.V2, recipient: Recipient): Boolean {
    val creatorId = groupOwnerInfo(context, groupId).creatorId ?: return false
    return recipient.aci.orElse(null)?.toString() == creatorId
  }

  /** Original edit-group-info (name/description/avatar), wired to the
   *  Cipher server with attributes permission enforced server-side. */
  /** Upload + persist group name/description/avatar on Cipher server. */
  private suspend fun saveGroupDetailsInternal(
    context: Context, convId: String, name: String, description: String,
    avatar: ByteArray?, avatarChanged: Boolean,
    descriptionFormatting: String? = null
  ) {
    var avatarPath: String? = null
    var clearAvatar = false
    if (avatarChanged) {
      if (avatar == null || avatar.isEmpty()) {
        clearAvatar = true
      } else {
        val uid = client(context).session?.userId
          ?: throw IllegalStateException("Not signed in")
        // Original avatar crop produces PNG bytes; uploading them as
        // .jpg/image/jpeg made some viewers reject the group photo.
        val (extension, mime) = when {
          avatar.size >= 8 && avatar[0] == 0x89.toByte() && avatar[1] == 0x50.toByte() ->
            "png" to "image/png"
          avatar.size >= 12 && String(avatar.copyOfRange(0, 4), Charsets.US_ASCII) == "RIFF" &&
            String(avatar.copyOfRange(8, 12), Charsets.US_ASCII) == "WEBP" ->
            "webp" to "image/webp"
          else -> "jpg" to "image/jpeg"
        }
        avatarPath = "$uid/group-$convId-${System.currentTimeMillis()}.$extension"
        withSessionRetry(context) { token ->
          withContext(Dispatchers.IO) {
            val request = Request.Builder()
              .url("${CipherSupabaseConfig.url}/storage/v1/object/cipher-avatars/$avatarPath")
              .header("apikey", CipherSupabaseConfig.publishableKey)
              .header("Authorization", "Bearer $token")
              .header("x-upsert", "true")
              .header("Content-Type", mime)
              .post(avatar.toRequestBody(mime.toMediaType()))
              .build()
            http.newCall(request).execute().use { response ->
              if (!response.isSuccessful) {
                throw CipherSupabaseException(response.code, response.body?.string().orEmpty())
              }
            }
          }
        }
      }
    }
    // Formatting ranges travel with the description; when the caller did
    // not supply them (name/avatar-only edit), keep the synced ranges.
    val formattingJson = descriptionFormatting
      ?: context.getSharedPreferences("cipher_group_owner", Context.MODE_PRIVATE)
        .getString("${convId}_description_formatting", null)
      ?: "[]"
    rest(context, "POST", "/rest/v1/rpc/cipher_set_group_details_v2",
      JSONObject().put("p_conversation_id", convId)
        .put("p_title", name).put("p_description", description)
        .put("p_description_formatting", runCatching { JSONArray(formattingJson) }.getOrDefault(JSONArray()))
        .put("p_avatar_path", avatarPath ?: JSONObject.NULL)
        .put("p_clear_avatar", clearAvatar).toString())
    val conv = listConversations(context).firstOrNull { it.id == convId }
    if (conv != null) mirrorConversations(context, listOf(conv))
  }

  @JvmStatic
  fun saveGroupDetailsBlocking(
    context: Context, groupId: GroupId.V2, name: String, description: String,
    avatar: ByteArray?, avatarChanged: Boolean
  ): Boolean = saveGroupDetailsBlocking(context, groupId, name, description, avatar, avatarChanged, null)

  @JvmStatic
  fun saveGroupDetailsBlocking(
    context: Context, groupId: GroupId.V2, name: String, description: String,
    avatar: ByteArray?, avatarChanged: Boolean, descriptionFormatting: String?
  ): Boolean {
    var handled = false
    runBlocking {
      // Deterministic server identity, not the thread-map cache: a fresh
      // group / cleared prefs / archived-then-restored group used to
      // return false here and fall through to Signal transport, so
      // photo+description edits simply refused with a network error.
      val convId = groupConversationOrNull(context, groupId)?.id
        ?: if (client(context).session != null) {
          throw IllegalStateException("الجروب ده مش موجود على سيرفر Cipher أو انت مش عضو فيه")
        } else return@runBlocking
      saveGroupDetailsInternal(context, convId, name, description, avatar, avatarChanged, descriptionFormatting)
      handled = true
    }
    return handled
  }

  @JvmStatic
  fun openMirroredChat(context: Context, threadId: Long): Boolean {
    cancelCipherThreadNotification(context, threadId)
    val prefs = context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
    val convId = prefs.getString("thread_$threadId", null) ?: return false
    // Open the original conversation immediately from the local DB. Never
    // block the tap on network mirror/sync (a slow or failed fetch used to
    // swallow the click and the group chat simply would not enter).
    val opened = runCatching {
      val threadRecipient = SignalDatabase.threads.getRecipientForThreadId(threadId)
      // Deterministic identity is authoritative, never the recipient cache:
      // group -> V2 group id derived from the server conversation UUID;
      // direct -> peer ACI. A cache pointing at another group (Official)
      // must not open/send into that group from this chat row.
      val kind = prefs.getString("kind_$convId", null)
      val peerId = prefs.getString("peer_$convId", null)
      val expectedRecipient = when {
        kind == "group" -> Recipient.externalGroupExact(cipherGroupId(convId))
        kind == "direct" && !peerId.isNullOrBlank() ->
          Recipient.externalPush(ServiceId.ACI.parseOrThrow(peerId))
        else -> null
      }
      val (recipientId, correctThreadId) = when {
        expectedRecipient != null -> expectedRecipient.id to
          SignalDatabase.threads.getOrCreateThreadIdFor(expectedRecipient)
        threadRecipient != null -> threadRecipient.id to threadId
        else -> return@runCatching false
      }
      // Repair/quarantine the binding: correct thread maps to this
      // conversation; a mismatched original thread loses this mapping so
      // its true conversation can re-claim it on the next mirror.
      val editor = prefs.edit().putString("thread_$correctThreadId", convId)
      if (expectedRecipient != null) {
        editor.putString("recipient_$convId", expectedRecipient.id.serialize())
      }
      if (correctThreadId != threadId) editor.remove("thread_$threadId")
      editor.apply()
      val intent = org.thoughtcrime.securesms.conversation.ConversationIntents
        .createBuilderSync(context, recipientId, correctThreadId).build()
      context.startActivity(intent)
      true
    }.getOrDefault(false)
    // Background refresh after the cached thread has rendered: light
    // fast sync only, never a 200-message mirror competing with the
    // conversation's first frame (official chat with a photo stalled).
    Thread {
      Thread.sleep(150)
      runCatching {
        runBlocking {
          val appContext = context.applicationContext
          // Cached conversation first: opening a known chat used to
          // pay a full listConversations (~7 round trips) before the
          // fast sync that actually shows new messages.
          val conv = conversationCache[convId]
            ?: listConversations(appContext)
              .firstOrNull { it.id == convId } ?: return@runBlocking
          mirrorConversations(appContext, listOf(conv))
          val expectedRecipient = if (conv.kind == "group") {
            Recipient.externalGroupExact(cipherGroupId(conv.id))
          } else {
            conv.peerId?.let { Recipient.externalPush(ServiceId.ACI.parseOrThrow(it)) }
          } ?: return@runBlocking
          val correctThreadId = withContext(Dispatchers.IO) {
            SignalDatabase.threads.getOrCreateThreadIdFor(expectedRecipient)
          }
          syncConversationMessages(appContext, conv, correctThreadId, fast = true)
        }
      }
    }.start()
    return opened
  }


  // ---- Original-UI wiring (NewConversation / CreateGroup / FindBy) ----

  /** RecipientIds Cipher verified/official (drives original ic_official rendering). */
  @JvmStatic
  private val verifiedCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
  private val officialCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
  @Volatile private var flagCachesLoaded = false

  private fun loadFlagCaches(context: Context) {
    if (flagCachesLoaded) return
    synchronized(verifiedCache) {
      if (flagCachesLoaded) return
      for ((key, value) in context.getSharedPreferences("cipher_verified", Context.MODE_PRIVATE).all) {
        if (value is Boolean) verifiedCache[key] = value
      }
      for ((key, value) in context.getSharedPreferences("cipher_official", Context.MODE_PRIVATE).all) {
        if (value is Boolean) officialCache[key] = value
      }
      flagCachesLoaded = true
    }
  }

  fun isVerifiedRecipient(context: Context, id: RecipientId): Boolean {
    loadFlagCaches(context)
    return verifiedCache[id.serialize()] == true
  }

  /** Blue verification with optional admin-set expiry: expired = hidden. */
  fun isVerifiedProfile(profile: JSONObject): Boolean {
    if (!profile.optBoolean("is_verified")) return false
    val expires = profile.optStringOrNull("verified_expires_at")?.let { parseInstantMillis(it) } ?: 0L
    return expires <= 0L || expires > System.currentTimeMillis()
  }

  fun markVerified(context: Context, id: RecipientId, verified: Boolean) {
    loadFlagCaches(context)
    verifiedCache[id.serialize()] = verified
    context.getSharedPreferences("cipher_verified", Context.MODE_PRIVATE).edit()
      .putBoolean(id.serialize(), verified).apply()
    runCatching { Recipient.resolved(id).live().refresh() }
  }

  /** Official-account flag is separate from blue-badge verification:
   *  is_official_label (server) drives the written official label only,
   *  is_verified (server) drives the blue badge only. */
  @JvmStatic
  fun isOfficialRecipient(context: Context, id: RecipientId): Boolean {
    loadFlagCaches(context)
    return officialCache[id.serialize()] == true
  }

  /** True for the configured Cipher account and official-label accounts.
   *  Neither is ever a message request: they are visible to everyone and
   *  their chat must never show Review requests / accept again. */
  @JvmStatic
  fun isCipherOfficialOrLabelRecipient(context: Context, id: RecipientId): Boolean {
    if (isOfficialRecipient(context, id)) return true
    return runCatching {
      SignalStore.releaseChannel.releaseChannelRecipientId == id ||
        Recipient.resolved(id).username.orElse(null) in setOf("cipher", "cipher.81")
    }.getOrDefault(false)
  }

  /** Refresh one peer's identity (name/avatar/flags) from Cipher after a
   *  message request is accepted, instead of the Signal profile-avatar
   *  job which can never load a Cipher avatar and leaves the header /
   *  profile card stuck on the loading placeholder. */
  suspend fun refreshRecipientIdentity(context: Context, recipientId: RecipientId) {
    val peerId = runCatching {
      Recipient.resolved(recipientId).aci.orElse(null)?.toString()
    }.getOrNull() ?: return
    val rows = runCatching {
      JSONArray(rest(context, "GET",
        "/rest/v1/cipher_profiles_visible?user_id=eq.$peerId&select=user_id,username,discriminator,display_name,about,avatar_path,avatar_visibility,is_official,is_verified,verified_expires_at,is_official_label,is_banned",
        null))
    }.getOrNull() ?: return
    if (rows.length() == 0) return
    withContext(Dispatchers.IO) {
      materializeProfileRecipient(context, rows.getJSONObject(0), asContact = true)
      runCatching { SignalDatabase.recipients.setProfileSharing(recipientId, true) }
      runCatching { Recipient.resolved(recipientId).live().refresh() }
    }
  }

  /** Idempotent accept: an accept system message already in the thread
   *  (with no later block) means Continue/Accept was already done. */
  @JvmStatic
  fun hasMessageRequestAccept(threadId: Long): Boolean = runCatching {
    SignalDatabase.rawDatabase.rawQuery(
      "SELECT " +
        "(SELECT COALESCE(MAX(date_sent),0) FROM message WHERE thread_id = ? " +
        "AND (type & 64424509440) = 25769803776), " +
        "(SELECT COALESCE(MAX(date_sent),0) FROM message WHERE thread_id = ? " +
        "AND (type & 64424509440) = 42949672960)",
      arrayOf(threadId.toString(), threadId.toString())
    ).use { cursor ->
      cursor.moveToFirst() && cursor.getLong(0) > 0 &&
        cursor.getLong(0) >= cursor.getLong(1)
    }
  }.getOrDefault(false)

  /** Remove duplicate "You accepted ... message request" system rows in
   *  an official chat, keeping the earliest one. Local only; the server
   *  never stored these rows. */
  fun dedupeOfficialAcceptMessages(threadId: Long) {
    runCatching {
      SignalDatabase.rawDatabase.execSQL(
        "DELETE FROM message WHERE thread_id = ? " +
          "AND (type & 64424509440) = 25769803776 " +
          "AND _id NOT IN (SELECT MIN(_id) FROM message WHERE thread_id = ? " +
          "AND (type & 64424509440) = 25769803776)",
        arrayOf<Any>(threadId, threadId)
      )
    }
  }

  fun markOfficial(context: Context, id: RecipientId, official: Boolean) {
    loadFlagCaches(context)
    officialCache[id.serialize()] = official
    context.getSharedPreferences("cipher_official", Context.MODE_PRIVATE).edit()
      .putBoolean(id.serialize(), official).apply()
    runCatching { Recipient.resolved(id).live().refresh() }
  }

  fun officialLabel(context: Context): String =
    context.getString(R.string.CipherPreview__official_account)

  /** Materialize a Cipher profile as a local recipient with full username.
   *  [asContact] is the original profile-sharing flag that puts someone in
   *  the NewConversation/CreateGroup contact picker: true only for saved
   *  contacts and the official exception, false for message-request /
   *  shared-group identities, null to leave the current state untouched. */
  private fun materializeProfileRecipient(
    context: Context, profile: JSONObject, asContact: Boolean? = null
  ): Recipient {
    val peerId = profile.getString("user_id")
    val recipient = Recipient.externalPush(ServiceId.ACI.parseOrThrow(peerId))
    // User-chosen display name is authoritative for every ordinary user.
    // "Cipher" is only the official account's name, never a fallback label
    // appended to or substituted for someone else's chosen name.
    val name = profileDisplayName(profile)
    SignalDatabase.recipients.setProfileName(recipient.id, ProfileName.fromParts(name, ""))
    runCatching { SignalDatabase.recipients.setSystemContactName(recipient.id, "") }
    nameCache[peerId] = name
    runCatching { recipient.live().refresh() }
    runCatching { SignalDatabase.recipients.setUsername(recipient.id, fullUsername(profile)) }
    val about = profile.optStringOrNull("about")
    if (!about.isNullOrBlank()) runCatching { SignalDatabase.recipients.setAbout(recipient.id, about, null) }
    val contact = asContact ?: if (profile.optBoolean("is_official") ||
      profile.optBoolean("is_official_label")) true else null
    if (contact != null && !recipient.isSystemContact) {
      runCatching { SignalDatabase.recipients.setProfileSharing(recipient.id, contact) }
    }
    if (profile.optBoolean("is_official")) {
      runCatching { SignalStore.releaseChannel.setReleaseChannelRecipientId(recipient.id) }
    }
    markVerified(context, recipient.id, isVerifiedProfile(profile))
    markOfficial(context, recipient.id, profile.optBoolean("is_official") || profile.optBoolean("is_official_label"))
    if (profile.optBoolean("is_official_label")) {
      runCatching { SignalDatabase.recipients.setAbout(recipient.id, officialLabel(context), null) }
    }
    syncRecipientAvatar(context, recipient.id, profile)
    return recipient
  }

  /** Explicit save/add: exact username search, QR, link, or tapping a
   *  shared-group member. One-way for me; adding back someone with a
   *  pending request to me accepts it server-side (mutual). */
  suspend fun addContactExplicit(context: Context, peerId: String) {
    rest(context, "POST", "/rest/v1/rpc/cipher_add_contact",
      JSONObject().put("p_peer_id", peerId).toString(), idempotent = true)
  }

  /** Sync MY contact relationships into the original contacts picker.
   *  Never the whole directory: a new registration appears for nobody
   *  until they are explicitly added or their message request is
   *  accepted. Official / official-label accounts stay as before.
   *  Also reconciles the original Accept/Block message-request UI
   *  (profile-sharing / blocked flags) to the server, and removes the
   *  old auto-created global contacts locally without touching chats. */
  suspend fun syncCipherContacts(context: Context) {
    runCatching { syncSupporterBadges(context) }
    val uid = client(context).session?.userId ?: return
    nameCache.clear()
    val state = JSONObject(rest(context, "POST",
      "/rest/v1/rpc/cipher_my_contact_state", "{}", idempotent = true))
    fun profiles(key: String): List<JSONObject> {
      val arr = state.optJSONArray(key) ?: return emptyList()
      return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        .filter { it.optString("user_id").isNotBlank() &&
          it.optString("user_id") != uid && !it.optBoolean("is_banned") }
    }
    val contacts = profiles("contacts").toMutableList()
    val incoming = profiles("incoming_requests").toMutableList()
    val outgoing = profiles("outgoing_requests")
    val blockedIds = state.optJSONArray("blocked_ids")?.let { arr ->
      (0 until arr.length()).mapNotNull { arr.optString(it).ifBlank { null } }
        .toMutableSet()
    } ?: mutableSetOf()
    val contactIds = contacts.map { it.getString("user_id") }.toMutableSet()

    // Local original-UI state per known Cipher recipient.
    data class LocalState(val id: RecipientId, val sharing: Boolean,
                          val blocked: Boolean, val systemContact: Boolean)
    val local = withContext(Dispatchers.IO) {
      val map = mutableMapOf<String, LocalState>()
      runCatching {
        SignalDatabase.recipients.getAll().use { iterator ->
          while (iterator.hasNext()) {
            val record = iterator.next()
            val aci = record.aci?.toString() ?: continue
            if (record.groupId != null) continue
            map[aci] = LocalState(record.id, record.profileSharing,
              record.isBlocked, record.systemContactUri != null)
          }
        }
      }
      map
    }

    val prefs = context.getSharedPreferences("cipher_contacts_privacy", Context.MODE_PRIVATE)
    // First run after the fix: every profile-sharing flag was set by the
    // old global sync, so it must not be read as an Accept. Cleanup below
    // runs first; from the next sync on, sharing=true on a pending
    // request can only come from the original Accept action.
    val migrated = prefs.getBoolean("v1_cleanup_done", false)

    // Original Block is always an explicit user action: mirror it even
    // on the first run (pending requester or saved contact alike).
    for (profile in incoming + contacts) {
      val peerId = profile.getString("user_id")
      if (local[peerId]?.blocked == true && peerId !in blockedIds) {
        runCatching {
          rest(context, "POST", "/rest/v1/rpc/cipher_set_blocked",
            JSONObject().put("p_peer_id", peerId).put("p_blocked", true).toString())
        }.onSuccess {
          blockedIds.add(peerId)
          contactIds.remove(peerId)
        }
      }
    }
    incoming.removeAll { it.getString("user_id") in blockedIds }
    incoming.removeAll {
      it.optBoolean("is_official") || it.optBoolean("is_official_label")
    }
    contacts.removeAll { it.getString("user_id") in blockedIds }

    if (migrated) {
      // Original Accept (or unblock-and-accept) on a pending request.
      val accepted = mutableListOf<JSONObject>()
      for (profile in incoming) {
        val peerId = profile.getString("user_id")
        // Official / official-label accounts are never message requests;
        // their profile-sharing exception must not read as a fresh Accept
        // on every sync (that repeated the accepted system message).
        if (profile.optBoolean("is_official") ||
          profile.optBoolean("is_official_label")) continue
        val localState = local[peerId] ?: continue
        if (localState.sharing && !localState.blocked) {
          runCatching {
            rest(context, "POST", "/rest/v1/rpc/cipher_accept_message_request",
              JSONObject().put("p_peer_id", peerId).toString())
          }.onSuccess { accepted.add(profile) }
        }
      }
      incoming.removeAll(accepted)
      contacts.addAll(accepted)
      contactIds.addAll(accepted.map { it.getString("user_id") })
      // Original Unblock without accept / with accept, from chat settings.
      for (peerId in blockedIds.toList()) {
        val localState = local[peerId] ?: continue
        if (localState.blocked) continue
        if (localState.sharing) {
          runCatching {
            rest(context, "POST", "/rest/v1/rpc/cipher_accept_message_request",
              JSONObject().put("p_peer_id", peerId).toString())
          }.onSuccess {
            blockedIds.remove(peerId)
            runCatching {
              JSONArray(rest(context, "GET",
                "/rest/v1/cipher_profiles_visible?user_id=eq.$peerId&select=user_id,username,discriminator,display_name,about,avatar_path,avatar_visibility,is_official,is_verified,verified_expires_at,is_official_label,is_banned",
                null)).optJSONObject(0)
            }.getOrNull()?.let { profile ->
              contacts.add(profile)
              contactIds.add(peerId)
            }
          }
        } else {
          runCatching {
            rest(context, "POST", "/rest/v1/rpc/cipher_set_blocked",
              JSONObject().put("p_peer_id", peerId).put("p_blocked", false).toString())
          }.onSuccess { blockedIds.remove(peerId) }
        }
      }
    }

    withContext(Dispatchers.IO) {
      for (profile in contacts) {
        runCatching { materializeProfileRecipient(context, profile, asContact = true) }
      }
      // Requesters / outgoing peers get a named local identity for the
      // original request UI and chat header, never a contacts-picker row.
      for (profile in incoming + outgoing) {
        if (profile.getString("user_id") in contactIds) continue
        runCatching { materializeProfileRecipient(context, profile, asContact = false) }
      }
      // Cleanup of auto-created global contacts: anyone profile-sharing
      // who is not my saved contact (and not a phone system contact)
      // leaves the picker. Recipient row, thread and history stay.
      runCatching {
        SignalDatabase.recipients.getAll().use { iterator ->
          while (iterator.hasNext()) {
            val record = iterator.next()
            val aci = record.aci?.toString() ?: continue
            if (aci == uid || record.groupId != null) continue
            if (aci in blockedIds && !record.isBlocked) {
              runCatching {
                SignalDatabase.recipients.setBlocked(
                  record.id, true, System.currentTimeMillis())
              }
            }
            if (record.profileSharing && aci !in contactIds &&
              record.systemContactUri == null) {
              runCatching {
                SignalDatabase.recipients.setProfileSharing(record.id, false)
              }
              runCatching { Recipient.resolved(record.id).live().refresh() }
            }
          }
        }
      }
    }
    if (!migrated) {
      prefs.edit().putBoolean("v1_cleanup_done", true).apply()
    }
  }

  /** Refresh contacts from the Cipher server (original refresh UI, no Signal CDS). */
  @JvmStatic
  fun refreshContactsBlocking(context: Context) {
    runBlocking {
      syncCipherContacts(context.applicationContext)
      runCatching {
        mirrorConversations(context.applicationContext, listConversations(context.applicationContext), authoritative = true)
      }
    }
  }

  /** FindBy-username on Cipher Supabase; materializes a local recipient row. */
  suspend fun resolveUsernameRecipient(context: Context, username: String): RecipientId? {
    val profile = findProfileByUsername(context, username) ?: return null
    if (profile.optBoolean("is_banned")) return null
    val peerId = profile.getString("user_id")
    if (peerId == client(context).session?.userId) {
      return withContext(Dispatchers.IO) {
        val self = Recipient.self()
        val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(self)
        SignalDatabase.threads.unarchiveConversation(threadId)
        self.id
      }
    }
    runCatching { addContactExplicit(context, peerId) }
    val recipient = withContext(Dispatchers.IO) {
      materializeProfileRecipient(context, profile, asContact = true)
    }
    return recipient.id
  }

  /** FindBy-phone on Cipher Supabase; materializes a local recipient row.
   *  The number itself is never stored or shown. */
  suspend fun resolvePhoneRecipient(context: Context, e164: String): RecipientId? {
    val profile = CipherPhoneAuth.findByPhone(context, e164) ?: return null
    if (profile.optBoolean("is_banned")) return null
    val peerId = profile.getString("user_id")
    if (peerId == client(context).session?.userId) {
      return withContext(Dispatchers.IO) {
        val self = Recipient.self()
        val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(self)
        SignalDatabase.threads.unarchiveConversation(threadId)
        self.id
      }
    }
    runCatching { addContactExplicit(context, peerId) }
    val recipient = withContext(Dispatchers.IO) {
      materializeProfileRecipient(context, profile, asContact = true)
    }
    return recipient.id
  }

  /** Original NewConversation selection -> Cipher direct conversation. */
  suspend fun openDirectForRecipient(context: Context, recipientId: RecipientId): Boolean {
    val selfId = client(context).session?.userId ?: return false
    val recipient = withContext(Dispatchers.IO) { Recipient.resolved(recipientId) }
    val ownUsername = cachedUsername(context)
    val recipientUsername = recipient.username.orElse(null)?.removePrefix("@")
    // Note to Self: self row, own ACI, or own username all open the
    // original self thread instead of a server direct conversation.
    if (recipient.isSelf || recipient.aci.orElse(null)?.toString() == selfId ||
      (!ownUsername.isNullOrBlank() && recipientUsername.equals(ownUsername, ignoreCase = true))
    ) {
      val threadId = withContext(Dispatchers.IO) {
        val self = Recipient.self()
        SignalDatabase.recipients.setProfileSharing(self.id, true)
        SignalDatabase.threads.getOrCreateThreadIdFor(self).also {
          SignalDatabase.threads.unarchiveConversation(it)
        }
      }
      val intent = org.thoughtcrime.securesms.conversation.ConversationIntents
        .createBuilderSync(context, Recipient.self().id, threadId).build()
      context.startActivity(intent)
      return true
    }
    // Resolve the selected row to a real Cipher profile. A stale local
    // recipient (old account / non-Cipher contact / group pseudo-row) has
    // an ACI the server does not know; sending it as the peer is what
    // raised P0001. Validate by ACI, then fall back to stored username.
    var peerId: String? = null
    var peerRecipient = recipient
    val aci = recipient.aci.orElse(null)?.toString()
    if (aci != null && aci != selfId) {
      val profile = runCatching {
        JSONArray(rest(context, "GET",
          "/rest/v1/cipher_profiles_visible?user_id=eq.$aci&select=user_id,username,discriminator,display_name,about,avatar_path,avatar_visibility,is_official,is_verified,verified_expires_at,is_official_label,is_banned", null))
          .optJSONObject(0)
      }.getOrNull()
      if (profile != null && !profile.optBoolean("is_banned")) {
        peerId = aci
        runCatching { addContactExplicit(context, aci) }
        peerRecipient = withContext(Dispatchers.IO) {
          materializeProfileRecipient(context, profile, asContact = true)
        }
      }
    }
    if (peerId == null && !recipientUsername.isNullOrBlank()) {
      val profile = runCatching { findProfileByUsername(context, recipientUsername) }.getOrNull()
      val foundId = profile?.optString("user_id")?.ifBlank { null }
      if (profile != null && foundId != null && foundId != selfId && !profile.optBoolean("is_banned")) {
        peerId = foundId
        runCatching { addContactExplicit(context, foundId) }
        peerRecipient = withContext(Dispatchers.IO) {
          materializeProfileRecipient(context, profile, asContact = true)
        }
      }
    }
    val resolvedPeerId = peerId ?: return false
    val convId = directConversation(context, resolvedPeerId)
    val conv = listConversations(context).firstOrNull { it.id == convId } ?: return false
    mirrorConversations(context, listOf(conv))
    val threadId = withContext(Dispatchers.IO) {
      SignalDatabase.threads.getOrCreateThreadIdFor(peerRecipient)
    }
    return openMirroredChat(context, threadId)
  }

  data class CreatedGroup(val recipientId: RecipientId, val threadId: Long)

  /** Original AddGroupDetails create -> Cipher Supabase group. */
  suspend fun createCipherGroup(
    context: Context, name: String?, memberRecipientIds: Set<RecipientId>,
    avatar: ByteArray? = null, disappearingMessagesTimer: Int = 0,
    description: String = ""
  ): CreatedGroup {
    // Original CreateGroup picks local recipients; resolve each one to a
    // Cipher Supabase profile (ACI first, then stored username) so contacts
    // without a Cipher account never crash group creation.
    val selfId = client(context).session?.userId
    val candidates = withContext(Dispatchers.IO) {
      memberRecipientIds.map { id ->
        val recipient = Recipient.resolved(id)
        recipient.aci.orElse(null)?.toString() to
          recipient.username.orElse(null)?.removePrefix("@")
      }
    }
    val resolved = linkedSetOf<String>()
    var resolutionFailure: java.io.IOException? = null
    for ((aci, username) in candidates) {
      if (aci != null && aci != selfId) {
        val profile = runCatching {
          JSONArray(rest(context, "GET",
            "/rest/v1/cipher_profiles?user_id=eq.$aci&select=user_id,is_banned", null))
            .optJSONObject(0)
        }.onFailure {
          if (it is java.io.IOException) resolutionFailure = it
        }.getOrNull()
        if (profile != null && !profile.optBoolean("is_banned")) {
          resolved.add(aci)
          continue
        }
      }
      if (!username.isNullOrBlank()) {
        val profile = runCatching { findProfileByUsername(context, username) }
          .onFailure {
            if (it is java.io.IOException) resolutionFailure = it
          }.getOrNull()
        val peerId = profile?.optString("user_id")?.ifBlank { null }
        if (peerId != null && peerId != selfId && profile.optBoolean("is_banned") != true) {
          resolved.add(peerId)
        }
      }
    }
    // A transient lookup failure is not "member has no Cipher account":
    // fail retryable instead of creating the group without them (or
    // blaming the selection when every lookup blipped).
    if (resolutionFailure != null && resolved.size < memberRecipientIds.size) {
      throw resolutionFailure!!
    }
    val memberIds = resolved.toList()
    if (memberIds.isEmpty() && memberRecipientIds.isNotEmpty()) {
      throw IllegalStateException(
        if (context.resources.configuration.locales[0].language == "ar") "اختار عضو واحد على الأقل عنده حساب Cipher"
        else "Select at least one member with a Cipher account"
      )
    }
    val title = name?.trim().orEmpty().ifBlank { "Cipher" }
    // Idempotent create: if the RPC lands but the response/avatar upload
    // fails, retrying the same name+members returns the same server
    // group instead of creating another duplicate "Cipher" group.
    val pendingPrefs = context.getSharedPreferences("cipher_pending_group_create", Context.MODE_PRIVATE)
    val pendingKey = sha256Hex(
      "$selfId|$title|${memberIds.sorted().joinToString(",")}".toByteArray(Charsets.UTF_8)
    )
    val clientCreateId = pendingPrefs.getString(pendingKey, null)
      ?: UUID.randomUUID().toString().also {
        pendingPrefs.edit().putString(pendingKey, it).commit()
      }
    val convId = createGroup(
      context, title, memberIds,
      clientCreateId = clientCreateId,
      description = description.trim(),
      disappearingTimer = disappearingMessagesTimer
    )
    try {
      // Photo picked on the original AddGroupDetails screen must persist
      // at creation (it was previously dropped entirely), and the
      // disappearing timer chosen there must apply to the new group.
      if (avatar != null && avatar.isNotEmpty()) {
        saveGroupDetailsInternal(
          context, convId, title, description.trim(), avatar, avatarChanged = true
        )
      }
      if (disappearingMessagesTimer > 0) {
        rest(context, "POST", "/rest/v1/rpc/cipher_group_set_timer",
          JSONObject().put("p_conversation_id", convId)
            .put("p_seconds", disappearingMessagesTimer).toString())
      }
    } catch (e: Exception) {
      // Keep the pending id so the original retry flow reuses this group
      // and reapplies photo/description/timer instead of duplicating it.
      throw java.io.IOException("الجروب اتعمل بس الصورة/الوصف لسه ما اتحفظوش، حاول تاني", e)
    }
    val conv = try {
      listConversations(context).firstOrNull { it.id == convId }
        ?: throw java.io.IOException("تم إنشاء المجموعة لكنها لم تظهر بعد في المزامنة، حاول مرة أخرى")
    } catch (e: java.io.IOException) {
      throw e
    } catch (e: Exception) {
      throw java.io.IOException("تم إنشاء المجموعة لكنها لم تظهر بعد في المزامنة، حاول مرة أخرى", e)
    }
    try {
      mirrorConversations(context, listOf(conv))
    } catch (e: Exception) {
      throw java.io.IOException("تم إنشاء المجموعة لكنها لم تظهر بعد في المزامنة، حاول مرة أخرى", e)
    }
    pendingPrefs.edit().remove(pendingKey).commit()
    return withContext(Dispatchers.IO) {
      val recipient = ensureGroupRecipient(context, conv)
      val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(recipient)
      SignalDatabase.rawDatabase.execSQL(
        "UPDATE thread SET meaningful_messages = 1, archived = 0 WHERE _id = ? AND (meaningful_messages = 0 OR archived = 1)",
        arrayOf<Any>(threadId)
      )
      CreatedGroup(recipient.id, threadId)
    }
  }


  // ---- Stories (original Stories UI, Cipher Supabase backend) ----

  private fun storyMap(context: Context) =
    context.getSharedPreferences("cipher_story_map", Context.MODE_PRIVATE)

  /** Publish a story (text/photo/video) from the original composer to Cipher. */
  suspend fun postStory(context: Context, localMessageId: Long): Boolean =
    storyPostMutex.withLock { postStoryLocked(context, localMessageId) }

  private suspend fun postStoryLocked(context: Context, localMessageId: Long): Boolean {
    val uid = client(context).session?.userId ?: return false
    // Idempotent: a send-job retry for an already-posted story is a no-op.
    if (!storyMap(context).getString("l_$localMessageId", null).isNullOrBlank()) return true
    val outgoing = withContext(Dispatchers.IO) {
      SignalDatabase.messages.getOutgoingMessageOrNull(localMessageId)
    } ?: return false
    val pendingPrefs = context.getSharedPreferences("cipher_story_pending", Context.MODE_PRIVATE)
    val clientStoryId = pendingPrefs.getString("p_$localMessageId", null)
      ?: UUID.randomUUID().toString().also {
        pendingPrefs.edit().putString("p_$localMessageId", it).commit()
      }
    val row = JSONObject().put("author_id", uid).put("client_story_id", clientStoryId)
    // Audience: a group story is bound to that exact server group (strict
    // deterministic identity); My Story / distribution list has no
    // conversation and is visible to signed-in Cipher users.
    val storyRecipient = outgoing.threadRecipient
    if (storyRecipient.isPushGroup) {
      val record = withContext(Dispatchers.IO) {
        SignalDatabase.messages.getMessageRecordOrNull(localMessageId)
      }
      val conv = record?.let {
        resolveConversationStrict(context, it.threadId, storyRecipient, listConversations(context))
      } ?: return false
      row.put("conversation_id", conv.id)
      // Group stories are never reposts (privacy): drop any pending
      // repost context instead of attaching it to a group story.
      cancelStoryRepost(context)
    } else {
      val pending = context.getSharedPreferences(
        "cipher_story_repost_pending", Context.MODE_PRIVATE)
      val originalId = pending.getString("original", null)
      val pendingAt = pending.getLong("at", 0L)
      if (!originalId.isNullOrBlank() &&
        System.currentTimeMillis() - pendingAt < 30 * 60_000
      ) {
        row.put("repost_of", originalId)
      } else if (!originalId.isNullOrBlank()) {
        cancelStoryRepost(context)
      }
    }
    if (outgoing.storyType.isTextStory || outgoing.attachments.isEmpty()) {
      val storyRanges = rangesJsonFor(context, outgoing)
      val storyBody = if (storyRanges.length() > 0) {
        JSONObject().put("cipher_story_text", true)
          .put("body", outgoing.body).put("ranges", storyRanges).toString()
      } else outgoing.body
      row.put("kind", "text").put("body", storyBody)
    } else {
      val attachment = outgoing.attachments.first()
      val uri = attachment.uri ?: return false
      val bytes = withContext(Dispatchers.IO) {
        runCatching { PartAuthority.getAttachmentStream(context, uri).use { it.readBytes() } }
          .getOrNull() ?: context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
      } ?: return false
      if (bytes.size > 95 * 1024 * 1024) return false
      val mime = attachment.contentType
        ?: runCatching { context.contentResolver.getType(uri) }.getOrNull()
        ?: when (sanitizeFileName(attachment.fileName ?: "").substringAfterLast('.', "").lowercase()) {
          "mp4", "m4v" -> "video/mp4"
          "mov" -> "video/quicktime"
          "webm" -> "video/webm"
          "png" -> "image/png"
          "webp" -> "image/webp"
          "gif" -> "image/gif"
          else -> "image/jpeg"
        }
      val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
      val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
      val encrypted = cipher.doFinal(bytes)
      val objectName = UUID.nameUUIDFromBytes(
        "cipher-story:$clientStoryId".toByteArray(Charsets.UTF_8)
      ).toString()
      // 401/403: refresh once + retry the upload once. A dead
      // session routes to the original login (withSessionRetry)
      // instead of silently returning false forever; a transient
      // failure keeps the session and the send job retries.
      withSessionRetry(context) { token ->
        withContext(Dispatchers.IO) {
          val request = Request.Builder()
            .url("${CipherSupabaseConfig.url}/storage/v1/object/cipher-stories/$uid/$objectName")
            .header("apikey", CipherSupabaseConfig.publishableKey)
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/octet-stream")
            .header("x-upsert", "true")
            .post(encrypted.toRequestBody("application/octet-stream".toMediaType()))
            .build()
          http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
              throw CipherSupabaseException(response.code, response.body?.string().orEmpty())
            }
          }
        }
      }
      val payload = JSONObject()
        .put("cipher_story_media", true)
        .put("name", sanitizeFileName(attachment.fileName ?: "story"))
        .put("mime", mime).put("object", objectName)
        .put("key", b64(key)).put("iv", b64(iv))
        .put("width", attachment.width).put("height", attachment.height)
        .put("caption", expandMentions(context, outgoing))
        .put("mentions", mentionsJson(context, outgoing))
        .put("ranges", rangesJson(
          outgoing.bodyRanges ?: withContext(Dispatchers.IO) {
            SignalDatabase.messages.getMessageRecordOrNull(localMessageId)?.messageRanges
          }, outgoing.mentions, expandedMentionLengths(context, outgoing)))
      row.put("kind", if (mime.startsWith("video/")) "video" else "image")
        .put("body", payload.toString())
        .put("media_path", "$uid/$objectName")
    }
    val inserted = try {
      JSONArray(rest(context, "POST",
        "/rest/v1/cipher_stories?on_conflict=author_id,client_story_id",
        row.toString(), "resolution=merge-duplicates,return=representation"))
    } catch (e: Exception) {
      // Original expired/was deleted while editing: still post the
      // edited story as the user's own, without repost attribution.
      if (!row.has("repost_of")) throw e
      row.remove("repost_of")
      cancelStoryRepost(context)
      JSONArray(rest(context, "POST",
        "/rest/v1/cipher_stories?on_conflict=author_id,client_story_id",
        row.toString(), "resolution=merge-duplicates,return=representation"))
    }
    if (row.has("repost_of")) cancelStoryRepost(context)
    val serverId = inserted.optJSONObject(0)?.optString("id").orEmpty()
    if (serverId.isNotBlank()) {
      storyMap(context).edit()
        .putLong("s_$serverId", localMessageId)
        .putString("l_$localMessageId", serverId)
        .commit()
      pendingPrefs.edit().remove("p_$localMessageId").commit()
      withContext(Dispatchers.IO) {
        runCatching {
          outgoing.attachments.forEach { attachment ->
            SignalDatabase.attachments.markAttachmentUploaded(localMessageId, attachment)
          }
        }
        runCatching { SignalDatabase.messages.markAsSent(localMessageId) }
        runCatching {
          AppDependencies.databaseObserver.notifyMessageUpdateObservers(
            org.thoughtcrime.securesms.database.model.MessageId(localMessageId))
          AppDependencies.databaseObserver.notifyStoryObservers(Recipient.self().id)
        }
      }
    }
    return true
  }

  @JvmStatic
  fun postStoryBlocking(context: Context, localMessageId: Long): Boolean =
    runCatching {
      runBlocking { postStory(context.applicationContext, localMessageId) }
    }.getOrDefault(false)

  @JvmStatic
  fun postStoryAsync(context: Context, localMessageId: Long, onDone: (Boolean) -> Unit) {
    Thread {
      val ok = runCatching {
        runBlocking { postStory(context.applicationContext, localMessageId) }
      }.getOrDefault(false)
      onDone(ok)
    }.start()
  }

  /**
   * Begin an edited repost: remember the original story while the
   * original story editor/composer is open. Nothing is recorded on the
   * server until the user actually posts; cancelling clears this.
   */
  @JvmStatic
  fun beginStoryRepost(context: Context, localStoryMessageId: Long): Boolean {
    val serverId = storyMap(context).getString("l_$localStoryMessageId", null)
      ?: return false
    context.getSharedPreferences("cipher_story_repost_pending", Context.MODE_PRIVATE)
      .edit().putString("original", serverId)
      .putLong("at", System.currentTimeMillis()).commit()
    return true
  }

  @JvmStatic
  fun cancelStoryRepost(context: Context) {
    context.getSharedPreferences("cipher_story_repost_pending", Context.MODE_PRIVATE)
      .edit().clear().apply()
  }

  /** Cached author-only repost count for one of my stories (0 = none). */
  @JvmStatic
  fun storyRepostCount(context: Context, localStoryMessageId: Long): Int {
    val serverId = storyMap(context).getString("l_$localStoryMessageId", null)
      ?: return 0
    return context.getSharedPreferences("cipher_story_repost_info", Context.MODE_PRIVATE)
      .getInt("count_$serverId", 0)
  }

  /** Cached author-only reposter account ids for one of my stories. */
  @JvmStatic
  fun storyReposterIds(context: Context, localStoryMessageId: Long): Set<String> {
    val serverId = storyMap(context).getString("l_$localStoryMessageId", null)
      ?: return emptySet()
    val raw = context.getSharedPreferences("cipher_story_repost_info", Context.MODE_PRIVATE)
      .getString("ids_$serverId", null) ?: return emptySet()
    return runCatching {
      val arr = JSONArray(raw)
      (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.toSet()
    }.getOrDefault(emptySet())
  }

  /** Cached author-only reposter names for one of my stories. */
  @JvmStatic
  fun storyReposterNames(context: Context, localStoryMessageId: Long): List<String> {
    val serverId = storyMap(context).getString("l_$localStoryMessageId", null)
      ?: return emptyList()
    val raw = context.getSharedPreferences("cipher_story_repost_info", Context.MODE_PRIVATE)
      .getString("names_$serverId", null) ?: return emptyList()
    return runCatching {
      val arr = JSONArray(raw)
      (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
    }.getOrDefault(emptyList())
  }

  /**
   * Repost a story to My Story on the Cipher server. Server enforces:
   * story exists and is unexpired, group stories cannot be reposted
   * (privacy), duplicates return the existing repost, fresh 24h expiry,
   * original-author attribution kept. Replies go to the reposter.
   */
  @JvmStatic
  fun repostStoryAsync(context: Context, localStoryMessageId: Long, onDone: (Boolean) -> Unit) {
    Thread {
      val ok = runCatching {
        runBlocking {
          val appContext = context.applicationContext
          val serverId = storyMap(appContext).getString("l_$localStoryMessageId", null)
            ?: return@runBlocking false
          rest(appContext, "POST", "/rest/v1/rpc/cipher_repost_story",
            JSONObject().put("p_story_id", serverId).toString())
          syncStories(appContext, force = true)
          true
        }
      }.getOrDefault(false)
      onDone(ok)
    }.start()
  }

  /** Record an actual story view on the Cipher server (original viewer). */
  @JvmStatic
  fun recordStoryViewAsync(context: Context, localStoryMessageId: Long) {
    Thread {
      runCatching {
        runBlocking {
          val uid = client(context).session?.userId ?: return@runBlocking
          val serverId = storyMap(context).getString("l_$localStoryMessageId", null)
            ?: return@runBlocking
          rest(context, "POST", "/rest/v1/cipher_story_views",
            JSONObject().put("story_id", serverId).put("viewer_id", uid).toString(),
            "resolution=ignore-duplicates,return=minimal")
        }
      }
    }.start()
  }

  @JvmStatic
  fun syncStoriesAsync(context: Context) {
    Thread { runCatching { runBlocking { syncStories(context.applicationContext) } } }.start()
  }

  /**
   * Pull unexpired Cipher stories (text/photo/video, mine and others) into
   * the local DB for the original Stories UI, and sync my story viewers
   * into original group-receipt viewed rows (count + viewers list).
   */
  @Volatile private var lastStorySyncAt = 0L

  suspend fun syncStories(context: Context, force: Boolean = false) {
    if (!force && System.currentTimeMillis() - lastStorySyncAt < 25_000) return
    storySyncMutex.withLock {
      if (!force && System.currentTimeMillis() - lastStorySyncAt < 25_000) return@withLock
      syncStoriesLocked(context)
      lastStorySyncAt = System.currentTimeMillis()
    }
  }

  /** Remove local story duplicates created by earlier racy syncs. Rows that
   *  share a server story id collapse to one; unmapped copies of my own
   *  mapped story (same body) are dropped. Distinct server stories keep
   *  distinct guids and are never touched. */
  private fun cleanupDuplicateStories(context: Context) {
    runCatching {
      val map = storyMap(context)
      val mappedLocalIds = map.all.entries
        .filter { it.key.startsWith("s_") }
        .mapNotNull { (it.value as? Long)?.takeIf { id -> id > 0 } }.toSet()
      data class Row(val id: Long, val guid: String?, val from: Long, val body: String?)
      val rows = mutableListOf<Row>()
      SignalDatabase.rawDatabase.rawQuery(
        "SELECT _id, server_guid, from_recipient_id, body FROM message " +
          "WHERE story_type > 0 AND parent_story_id <= 0 ORDER BY _id ASC", null
      ).use { cursor ->
        while (cursor.moveToNext()) {
          rows.add(Row(cursor.getLong(0),
            if (cursor.isNull(1)) null else cursor.getString(1),
            cursor.getLong(2), if (cursor.isNull(3)) null else cursor.getString(3)))
        }
      }
      val keep = mutableSetOf<Long>()
      val byGuid = rows.filter { !it.guid.isNullOrBlank() }.groupBy { it.guid }
      for ((_, group) in byGuid) {
        keep.add(group.firstOrNull { it.id in mappedLocalIds }?.id ?: group.first().id)
      }
      val selfId = Recipient.self().id.toLong()
      val mappedOwnBodies = rows.filter { it.id in mappedLocalIds && it.from == selfId }
        .mapNotNull { it.body }.toSet()
      val toDelete = rows.filter { row ->
        when {
          row.id in keep -> false
          !row.guid.isNullOrBlank() -> true
          row.from == selfId && row.id !in mappedLocalIds &&
            row.body != null && row.body in mappedOwnBodies -> true
          else -> false
        }
      }
      for (row in toDelete) {
        runCatching { SignalDatabase.messages.deleteMessage(row.id) }
      }
      if (toDelete.isNotEmpty()) {
        runCatching {
          AppDependencies.databaseObserver.notifyStoryObservers(Recipient.self().id)
        }
      }
    }
  }

  private suspend fun syncStoriesLocked(context: Context) {
    val uid = client(context).session?.userId ?: return
    // Retry own stories stuck in Sending/Outbox with no server mapping
    // (the old fire-and-forget thread died with the process and nothing
    // ever retried, leaving "Sending" forever with nothing on the server).
    runCatching {
      val stuckIds = withContext(Dispatchers.IO) {
        val ids = mutableListOf<Long>()
        SignalDatabase.rawDatabase.rawQuery(
          "SELECT _id FROM message WHERE story_type > 0 AND parent_story_id <= 0 " +
            "AND from_recipient_id = ? AND (type & 31) IN (21, 22) " +
            "AND date_sent > ? ORDER BY _id ASC LIMIT 20",
          arrayOf(Recipient.self().id.toLong().toString(),
            (System.currentTimeMillis() - 24 * 60 * 60_000L).toString())
        ).use { cursor -> while (cursor.moveToNext()) ids.add(cursor.getLong(0)) }
        ids
      }
      for (localId in stuckIds) {
        if (!storyMap(context).getString("l_$localId", null).isNullOrBlank()) {
          withContext(Dispatchers.IO) {
            runCatching { SignalDatabase.messages.markAsSent(localId) }
          }
          continue
        }
        val ok = runCatching { postStory(context, localId) }.getOrDefault(false)
        withContext(Dispatchers.IO) {
          runCatching {
            if (ok) SignalDatabase.messages.markAsSent(localId)
            else SignalDatabase.messages.markAsSentFailed(localId)
          }
        }
      }
    }
    withContext(Dispatchers.IO) {
      cleanupDuplicateStories(context)
      // Already-synced official stories become no-reply in the original UI.
      runCatching {
        val officialId = SignalStore.releaseChannel.releaseChannelRecipientId
        if (officialId != null && officialId != Recipient.self().id) {
          SignalDatabase.rawDatabase.execSQL(
            "UPDATE message SET story_type = CASE story_type WHEN 1 THEN 2 WHEN 3 THEN 4 ELSE story_type END " +
              "WHERE story_type IN (1, 3) AND from_recipient_id = ?",
            arrayOf<Any>(officialId.toLong())
          )
        }
      }
    }
    runCatching { refreshTombstones(context) }
    val rows = JSONArray(rest(context, "GET",
      "/rest/v1/cipher_stories?select=id,author_id,kind,body,media_path,created_at,expires_at,conversation_id,repost_of,original_author_id" +
        "&expires_at=gt.now()&order=created_at.desc&limit=200", null))
    val seen = context.getSharedPreferences("cipher_stories_seen", Context.MODE_PRIVATE)
    val editor = seen.edit()
    val map = storyMap(context)
    for (i in 0 until rows.length()) {
      val row = rows.getJSONObject(i)
      val storyId = row.getString("id")
      val authorId = row.getString("author_id")
      val kind = row.optString("kind")
      val body = row.optString("body")
      if (body.isBlank()) continue
      if (isTombstoned(context, "story", storyId)) {
        val localId = map.getLong("s_$storyId", -1L)
        if (localId > 0) withContext(Dispatchers.IO) {
          runCatching { SignalDatabase.messages.deleteMessage(localId) }
        }
        continue
      }
      if (seen.getBoolean(storyId, false) && map.getLong("s_$storyId", -1L) > 0) {
        val mappedId = map.getLong("s_$storyId", -1L)
        val exists = withContext(Dispatchers.IO) {
          SignalDatabase.messages.getMessageRecordOrNull(mappedId) != null
        }
        if (!exists) {
          // Story deleted locally: tombstone, never resurrect.
          addTombstone(context, "story", storyId, row.optStringOrNull("conversation_id"))
          continue
        }
        continue
      }
      val sentAt = parseInstantMillis(row.optString("created_at"))
      val isMine = authorId == uid
      // Media payload -> original attachment file.
      var attachments: List<Attachment> = emptyList()
      var displayBody = body
      if (kind == "image" || kind == "video") {
        val payload = runCatching { JSONObject(body) }.getOrNull() ?: continue
        if (!payload.optBoolean("cipher_story_media")) continue
        displayBody = payload.optString("caption")
        if (!isMine || map.getLong("s_$storyId", -1L) <= 0) {
          attachments = runCatching {
            val encrypted = withSessionRetry(context) { token ->
              withContext(Dispatchers.IO) {
                val request = Request.Builder()
                  .url("${CipherSupabaseConfig.url}/storage/v1/object/cipher-stories/${row.optString("media_path")}")
                  .header("apikey", CipherSupabaseConfig.publishableKey)
                  .header("Authorization", "Bearer $token")
                  .get().build()
                http.newCall(request).execute().use { response ->
                  if (!response.isSuccessful) throw CipherSupabaseException(response.code, "")
                  response.body?.bytes() ?: ByteArray(0)
                }
              }
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,
              SecretKeySpec(unb64(payload.getString("key")), "AES"),
              GCMParameterSpec(128, unb64(payload.getString("iv"))))
            val bytes = cipher.doFinal(encrypted)
            val name = sanitizeFileName(payload.optString("name").ifBlank { "story" })
            val file = withContext(Dispatchers.IO) {
              val dir = File(context.cacheDir, "cipher_stories").apply { mkdirs() }
              File(dir, "${UUID.randomUUID()}-$name").apply { writeBytes(bytes) }
            }
            listOf<Attachment>(UriAttachment(
              dataUri = android.net.Uri.fromFile(file),
              contentType = payload.optString("mime").ifBlank { "image/jpeg" },
              transferState = AttachmentTable.TRANSFER_PROGRESS_DONE,
              size = bytes.size.toLong(),
              width = payload.optInt("width"), height = payload.optInt("height"),
              fileName = name, fastPreflightId = null,
              voiceNote = false, borderless = false, videoGif = false,
              quote = false, quoteTargetContentType = null,
              caption = displayBody.ifBlank { null },
              stickerLocator = null, blurHash = null, audioHash = null,
              transformProperties = null
            ))
          }.getOrNull() ?: continue
        }
      } else {
        val wrapped = runCatching { JSONObject(body) }.getOrNull()
        val protoBody = if (wrapped?.optBoolean("cipher_story_text") == true) {
          wrapped.optString("body")
        } else body
        runCatching { StoryTextPost.ADAPTER.decode(Base64.decode(protoBody, Base64.NO_WRAP)) }
          .getOrNull() ?: continue
        displayBody = protoBody
      }
      val repostOriginalAuthorId = row.optStringOrNull("original_author_id")
      if (repostOriginalAuthorId != null && repostOriginalAuthorId != authorId) {
        val originalName = runCatching { profileName(context, repostOriginalAuthorId) }
          .getOrDefault("")
        if (originalName.isNotBlank() && !displayBody.contains("↻ " + originalName)) {
          val attribution = "↻ " + originalName
          displayBody = if (kind == "text") {
            runCatching {
              val post = StoryTextPost.ADAPTER.decode(Base64.decode(displayBody, Base64.NO_WRAP))
              Base64.encodeToString(
                StoryTextPost.ADAPTER.encode(post.copy(body = post.body + "\n\n" + attribution)),
                Base64.NO_WRAP)
            }.getOrDefault(displayBody)
          } else if (displayBody.isBlank()) attribution
          else displayBody + "\n\n" + attribution
        }
      }
      val authorProfile = if (isMine) null else runCatching {
        JSONArray(rest(context, "GET",
          "/rest/v1/cipher_profiles_visible?user_id=eq.$authorId&select=user_id,username,discriminator,display_name,about,avatar_path,avatar_visibility,is_official,is_verified,verified_expires_at,is_official_label,is_banned", null))
          .optJSONObject(0)
      }.getOrNull()
      val storyConversationId = row.optStringOrNull("conversation_id")
      val mediaPath = row.optString("media_path")
      val originalAuthorId = row.optStringOrNull("original_author_id")
      if ((kind == "image" || kind == "video") &&
        !mediaPath.startsWith("$authorId/") &&
        (originalAuthorId == null || !mediaPath.startsWith("$originalAuthorId/"))
      ) continue
      val localId = withContext(Dispatchers.IO) {
        if (isMine) {
          val existing = map.getLong("s_$storyId", -1L)
          if (existing > 0 && SignalDatabase.messages.getMessageRecordOrNull(existing) != null) {
            existing
          } else {
            val self = Recipient.self()
            val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(self)
            val result = SignalDatabase.messages.insertMessageOutbox(
              OutgoingMessage(
                threadRecipient = self,
                sentTimeMillis = sentAt,
                body = displayBody,
                isSecure = true,
                attachments = attachments,
                bodyRanges = parseRanges(body),
                storyType = if (kind == "text") StoryType.TEXT_STORY_WITH_REPLIES
                  else StoryType.STORY_WITH_REPLIES
              ), threadId, false, null
            )
            SignalDatabase.messages.markAsSent(result.messageId)
            result.messageId
          }
        } else {
          val author = Recipient.externalPush(ServiceId.ACI.parseOrThrow(authorId))
          if (authorProfile != null) {
            val name = profileDisplayName(authorProfile)
            if (name.isNotBlank()) {
              SignalDatabase.recipients.setProfileName(author.id, ProfileName.fromParts(name, ""))
            }
            runCatching { SignalDatabase.recipients.setUsername(author.id, fullUsername(authorProfile)) }
            if (authorProfile.optBoolean("is_official")) {
              runCatching { SignalStore.releaseChannel.setReleaseChannelRecipientId(author.id) }
            }
            markVerified(context, author.id, isVerifiedProfile(authorProfile))
            markOfficial(context, author.id, authorProfile.optBoolean("is_official") || authorProfile.optBoolean("is_official_label"))
            syncRecipientAvatar(context, author.id, authorProfile)
          }
          // Group stories land in that group's original thread; My Story
          // stories land in the author's thread.
          val threadId = if (storyConversationId != null) {
            SignalDatabase.threads.getOrCreateThreadIdFor(
              Recipient.externalGroupExact(cipherGroupId(storyConversationId))
            )
          } else {
            SignalDatabase.threads.getOrCreateThreadIdFor(author)
          }
          val existingByGuid = runCatching {
            SignalDatabase.rawDatabase.rawQuery(
              "SELECT _id FROM message WHERE server_guid = ? AND story_type > 0 LIMIT 1",
              arrayOf(storyId)
            ).use { if (it.moveToFirst()) it.getLong(0) else -1L }
          }.getOrDefault(-1L)
          if (existingByGuid > 0) existingByGuid else
          SignalDatabase.messages.insertMessageInbox(
            IncomingMessage(
              type = MessageType.NORMAL,
              from = author.id,
              sentTimeMillis = sentAt,
              serverTimeMillis = sentAt,
              receivedTimeMillis = System.currentTimeMillis(),
              body = displayBody,
              messageRanges = parseRanges(body),
              // Official account stories take no replies: original
              // WITHOUT_REPLIES type hides the reply UI in the viewer.
              storyType = if (authorProfile?.optBoolean("is_official") == true) {
                if (kind == "text") StoryType.TEXT_STORY_WITHOUT_REPLIES
                else StoryType.STORY_WITHOUT_REPLIES
              } else if (kind == "text") StoryType.TEXT_STORY_WITH_REPLIES
              else StoryType.STORY_WITH_REPLIES,
              serverGuid = storyId,
              attachments = attachments
            ),
            candidateThreadId = threadId
          ).orElse(null)?.messageId ?: -1L
        }
      }
      if (localId > 0) {
        val alreadyKnown = seen.getBoolean(storyId, false)
        editor.putBoolean(storyId, true)
        map.edit().putLong("s_$storyId", localId)
          .putString("l_$localId", storyId).commit()
        if (!isMine && !alreadyKnown &&
          System.currentTimeMillis() - sentAt < 10 * 60_000
        ) {
          val authorName = authorProfile?.let { profileDisplayName(it) }
            ?: runCatching { profileName(context, authorId) }.getOrDefault("Cipher")
          val authorRecipientId = runCatching {
            Recipient.externalPush(ServiceId.ACI.parseOrThrow(authorId)).id
          }.getOrNull()
          val authorMuted = authorRecipientId?.let {
            runCatching { Recipient.resolved(it).isMuted }.getOrDefault(false)
          } ?: false
          if (!authorMuted) {
            notifyCipherItem(
              context, ("story-$storyId").hashCode() and 0x3fffffff,
              authorName, context.getString(R.string.CipherPreview__posted_story),
              recipientId = authorRecipientId,
              senderName = authorName, senderId = authorRecipientId,
              timestamp = sentAt, dedupeKey = "story_$storyId",
              // Tap opens this exact story in the original viewer: the
              // group recipient for a group story, the author otherwise
              // (same recipient the original story notification uses).
              storyRecipientId = if (storyConversationId != null) {
                runCatching {
                  Recipient.externalGroupExact(
                    cipherGroupId(storyConversationId)).id
                }.getOrNull() ?: authorRecipientId
              } else authorRecipientId,
              storyLocalId = localId
            )
          }
        }
      }
    }
    editor.commit()
    syncStoryViewers(context, uid)
    syncStoryRepostInfo(context, uid)
  }

  /**
   * Author-only repost indicator data: for each of my unexpired stories,
   * ask the server who reposted it (RPC returns rows only to the
   * original author) and cache count + names for the original viewer
   * bottom bar and viewers sheet.
   */
  private suspend fun syncStoryRepostInfo(context: Context, uid: String) {
    val map = storyMap(context)
    val myLocalIds = withContext(Dispatchers.IO) {
      map.all.entries.filter { it.key.startsWith("s_") }.mapNotNull { entry ->
        val localId = (entry.value as? Long) ?: return@mapNotNull null
        val record = SignalDatabase.messages.getMessageRecordOrNull(localId)
        if (record is org.thoughtcrime.securesms.database.model.MmsMessageRecord && record.isOutgoing && record.storyType.isStory) {
          entry.key.removePrefix("s_")
        } else null
      }
    }.take(30)
    if (myLocalIds.isEmpty()) return
    val prefs = context.getSharedPreferences("cipher_story_repost_info", Context.MODE_PRIVATE)
    var changed = false
    for (serverId in myLocalIds) {
      val rows = runCatching {
        JSONArray(rest(context, "POST", "/rest/v1/rpc/cipher_story_repost_info",
          JSONObject().put("p_story_id", serverId).toString()))
      }.getOrNull() ?: continue
      val names = (0 until rows.length()).mapNotNull { i ->
        rows.optJSONObject(i)?.optString("display_name")?.takeIf { it.isNotBlank() }
          ?: rows.optJSONObject(i)?.optString("username")?.takeIf { it.isNotBlank() }
      }
      val ids = (0 until rows.length()).mapNotNull { i ->
        rows.optJSONObject(i)?.optString("reposter_id")?.takeIf { it.isNotBlank() }
      }
      if (prefs.getInt("count_$serverId", -1) != names.size) changed = true
      prefs.edit().putInt("count_$serverId", names.size)
        .putString("names_$serverId", JSONArray(names).toString())
        .putString("ids_$serverId", JSONArray(ids).toString()).apply()
    }
    if (changed) {
      withContext(Dispatchers.IO) {
        runCatching {
          AppDependencies.databaseObserver.notifyStoryObservers(Recipient.self().id)
        }
      }
    }
  }

  /** Server story views -> original viewed receipts on my story messages. */
  private suspend fun syncStoryViewers(context: Context, uid: String) {
    val map = storyMap(context)
    val myStoryIds = map.all.entries
      .filter { it.key.startsWith("s_") }
      .map { it.key.removePrefix("s_") }
    if (myStoryIds.isEmpty()) return
    val views = runCatching {
      JSONArray(rest(context, "GET",
        "/rest/v1/cipher_story_views?story_id=in.(${myStoryIds.joinToString(",")})" +
          "&select=story_id,viewer_id,viewed_at&limit=1000", null))
    }.getOrNull() ?: return
    val viewerProfiles = runCatching {
      val viewerIds = (0 until views.length())
        .map { views.getJSONObject(it).optString("viewer_id") }
        .filter { it.isNotBlank() && it != uid }.distinct()
      if (viewerIds.isEmpty()) emptyMap() else {
        val arr = JSONArray(rest(context, "GET",
          "/rest/v1/cipher_profiles_visible?user_id=in.(${viewerIds.joinToString(",")})" +
            "&select=user_id,username,discriminator,display_name,about,avatar_path,avatar_visibility,is_official,is_verified,verified_expires_at,is_official_label,is_banned", null))
        (0 until arr.length()).associate {
          val p = arr.getJSONObject(it); p.optString("user_id") to p
        }
      }
    }.getOrDefault(emptyMap())
    withContext(Dispatchers.IO) {
      for (i in 0 until views.length()) {
        val view = views.getJSONObject(i)
        val viewerId = view.optString("viewer_id")
        if (viewerId == uid || viewerId.isBlank()) continue
        val localId = map.getLong("s_${view.optString("story_id")}", -1L)
        if (localId <= 0) continue
        val viewer = Recipient.externalPush(ServiceId.ACI.parseOrThrow(viewerId))
        viewerProfiles[viewerId]?.let { profile ->
          val name = profileDisplayName(profile)
          if (name.isNotBlank()) {
            SignalDatabase.recipients.setProfileName(viewer.id, ProfileName.fromParts(name, ""))
          }
          runCatching { SignalDatabase.recipients.setUsername(viewer.id, fullUsername(profile)) }
          markVerified(context, viewer.id, isVerifiedProfile(profile))
          markOfficial(context, viewer.id, profile.optBoolean("is_official") || profile.optBoolean("is_official_label"))
          // Masked profile: clears a cached photo the viewer hid
          // (nobody/contacts) instead of leaving it in the viewers list.
          syncRecipientAvatar(context, viewer.id, profile)
        }
        // Keep count and viewers list consistent for every audience type:
        // distribution-list stories filter the list by story_sends rows.
        runCatching {
          val record = SignalDatabase.messages.getMessageRecordOrNull(localId)
          val to = record?.toRecipient
          if (record != null && to != null && to.isDistributionList) {
            val distributionId = SignalDatabase.distributionLists
              .getDistributionId(to.requireDistributionListId())
            if (distributionId != null &&
              viewer.id !in SignalDatabase.storySends
                .getRecipientsForDistributionId(localId, distributionId)
            ) {
              SignalDatabase.storySends.insert(
                localId, listOf(viewer.id), record.dateSent, true, distributionId
              )
            }
          }
        }
        val viewedAt = parseInstantMillis(view.optString("viewed_at"))
        val existing = SignalDatabase.groupReceipts.getGroupReceiptInfo(localId)
        if (existing.none { it.recipientId == viewer.id }) {
          SignalDatabase.groupReceipts.insert(
            listOf(viewer.id), localId,
            org.thoughtcrime.securesms.database.GroupReceiptTable.STATUS_VIEWED, viewedAt
          )
        } else {
          SignalDatabase.groupReceipts.update(
            viewer.id, localId,
            org.thoughtcrime.securesms.database.GroupReceiptTable.STATUS_VIEWED, viewedAt
          )
        }
        runCatching {
          AppDependencies.databaseObserver.notifyMessageUpdateObservers(MessageId(localId))
        }
      }
    }
  }

  private val nameCache = mutableMapOf<String, String>()
  suspend fun profileName(context: Context, userId: String): String {
    nameCache[userId]?.let { return it }
    val arr = runCatching {
      JSONArray(rest(context, "GET",
        "/rest/v1/cipher_profiles?user_id=eq.$userId&select=username,display_name,is_official,is_verified,verified_expires_at,is_official_label", null))
    }.getOrNull()
    val name = if (arr != null && arr.length() > 0) {
      val o = arr.getJSONObject(0)
      profileDisplayName(o)
    } else userId.take(8)
    if (arr != null && arr.length() > 0) nameCache[userId] = name
    return name
  }

  suspend fun directConversation(context: Context, peerId: String): String {
    val text = rest(context, "POST", "/rest/v1/rpc/cipher_direct_conversation",
      JSONObject().put("p_peer_id", peerId).toString(), idempotent = true)
    return text.trim().trim('"')
  }

  suspend fun createGroup(
    context: Context, title: String, memberIds: List<String>,
    clientCreateId: String? = null, description: String = "",
    disappearingTimer: Int = 0
  ): String {
    val body = JSONObject().put("p_kind", "group").put("p_title", title)
      .put("p_member_ids", JSONArray(memberIds))
      .put("p_description", description)
      .put("p_disappearing_timer", disappearingTimer.coerceAtLeast(0))
    if (!clientCreateId.isNullOrBlank()) body.put("p_client_create_id", clientCreateId)
    // Replay-safe only with the client create id: the server returns
    // the same group instead of creating a duplicate.
    val text = rest(context, "POST", "/rest/v1/rpc/cipher_create_conversation",
      body.toString(), idempotent = !clientCreateId.isNullOrBlank())
    return text.trim().trim('"')
  }

  // -------------------------------------------------------------- messaging

  private fun localAddress(context: Context): SignalProtocolAddress {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    return SignalProtocolAddress(uid, myDeviceId(context))
  }

  /** Remote session address for one device of a user. Linked devices have
   *  their own identity key (unlike upstream Signal, which shares one
   *  identity across devices), and the identity store keys trust by
   *  address name only, so a linked device gets a synthetic name
   *  "<user_id>.<device_id>" to keep its identity/session separate from
   *  the primary's instead of flipping the stored identity. */
  private fun remoteAddress(peerId: String, deviceId: Int): SignalProtocolAddress =
    if (deviceId == PRIMARY_DEVICE_ID) SignalProtocolAddress(peerId, deviceId)
    else SignalProtocolAddress("$peerId.$deviceId", deviceId)

  /** Active devices per user (primary + linked), for per-device fan-out.
   *  Falls back to the primary device only if the RPC is unreachable, so
   *  sends never fail because of the device list. */
  private suspend fun activeDevices(
    context: Context, userIds: List<String>
  ): Map<String, List<Int>> {
    val rows = runCatching {
      JSONArray(rest(context, "POST", "/rest/v1/rpc/cipher_list_user_devices",
        JSONObject().put("p_user_ids", JSONArray(userIds.distinct())).toString()))
    }.getOrNull() ?: return userIds.associateWith { listOf(PRIMARY_DEVICE_ID) }
    val byUser = mutableMapOf<String, MutableList<Int>>()
    for (i in 0 until rows.length()) {
      val row = rows.getJSONObject(i)
      byUser.getOrPut(row.getString("user_id")) { mutableListOf() }
        .add(row.getInt("device_id"))
    }
    return userIds.associateWith { byUser[it]?.sorted()?.ifEmpty { listOf(PRIMARY_DEVICE_ID) }
      ?: listOf(PRIMARY_DEVICE_ID) }
  }

  private val sessionCheckedAt = mutableMapOf<String, Long>()

  private suspend fun ensureSession(context: Context, peerId: String, deviceId: Int = PRIMARY_DEVICE_ID) {
    val store = AppDependencies.protocolStore.aci()
    val remote = remoteAddress(peerId, deviceId)
    val sessionKey = "$peerId:$deviceId"
    if (store.containsSession(remote)) {
      // Hot path: verifying the peer device fingerprint was a REST round
      // trip for every recipient of every message. Re-verify at most
      // every 5 minutes per peer; a reinstall inside that window is
      // still recovered by the resend/session-repair path.
      synchronized(sessionCheckedAt) {
        val last = sessionCheckedAt[sessionKey] ?: 0L
        if (System.currentTimeMillis() - last < 5 * 60_000) return
      }
      // Existing session: verify the peer device fingerprint (identity +
      // signed/kyber prekey ids + registration) from the device row without
      // claiming (consuming) a one-time prekey on every send. A republished
      // device (reinstall) changes the fingerprint even when the identity
      // key survives, and the old session then encrypts to prekeys whose
      // private halves the peer no longer has: messages never decrypt.
      val deviceRow = runCatching {
        val rows = JSONArray(rest(context, "POST", "/rest/v1/rpc/cipher_list_user_devices",
          JSONObject().put("p_user_ids", JSONArray().put(peerId)).toString()))
        (0 until rows.length()).map { rows.getJSONObject(it) }
          .firstOrNull { it.optInt("device_id") == deviceId }
      }.getOrNull()
      val serverIdentity = deviceRow?.optStringOrNull("identity_key_public")
      val fingerprint = deviceRow?.let {
        listOf(
          it.optString("identity_key_public"), it.optInt("signed_prekey_id"),
          it.optInt("kyber_prekey_id"), it.optInt("registration_id")
        ).joinToString("|")
      }
      val peerPrefs = context.getSharedPreferences("cipher_peer_device", Context.MODE_PRIVATE)
      val knownFingerprint = peerPrefs.getString(sessionKey, null)
      val knownIdentity = runCatching { store.getIdentity(remote) }.getOrNull()
      val identityChanged = serverIdentity != null && knownIdentity != null &&
        !knownIdentity.publicKey.serialize().contentEquals(unb64(serverIdentity))
      val deviceChanged = fingerprint != null && knownFingerprint != null &&
        fingerprint != knownFingerprint
      if (!identityChanged && !deviceChanged && knownFingerprint != null) {
        synchronized(sessionCheckedAt) { sessionCheckedAt[sessionKey] = System.currentTimeMillis() }
        return
      }
      // A session with no recorded device fingerprint predates fingerprint
      // tracking (or an account switch): it may encrypt to prekeys the
      // peer no longer holds. Re-establish once from a fresh bundle
      // instead of trusting it and stamping the current fingerprint on it.
      // Peer device changed (reinstall/republish): archive and re-establish.
      runCatching { store.archiveSession(remote) }
      if (serverIdentity != null) {
        runCatching { store.saveIdentity(remote, IdentityKey(unb64(serverIdentity))) }
      }
    }
    val bundleJson = client(context).claimPreKeyBundle(peerId, deviceId)
    val device = bundleJson.optJSONObject("device")
      ?: throw IllegalStateException("الطرف التاني لسه ما سجلش جهازه على Cipher")
    val oneTime = bundleJson.optJSONObject("one_time_prekey")
    val kyberPublic = device.optString("kyber_prekey_public")
    if (kyberPublic.isBlank()) throw IllegalStateException("جهاز الطرف التاني محتاج يفتح التطبيق مرة عشان ينشر مفاتيحه")
    val bundle = PreKeyBundle(
      device.getInt("registration_id"), deviceId,
      oneTime?.optInt("prekey_id", PreKeyBundle.NULL_PRE_KEY_ID) ?: PreKeyBundle.NULL_PRE_KEY_ID,
      oneTime?.let { ECPublicKey(unb64(it.getString("public_key"))) },
      device.getInt("signed_prekey_id"),
      ECPublicKey(unb64(device.getString("signed_prekey_public"))),
      unb64(device.getString("signed_prekey_signature")),
      IdentityKey(unb64(device.getString("identity_key_public"))),
      device.getInt("kyber_prekey_id"),
      KEMPublicKey(unb64(kyberPublic), 0, unb64(kyberPublic).size),
      unb64(device.getString("kyber_prekey_signature"))
    )
    SessionBuilder(store, remote, localAddress(context)).process(bundle)
    synchronized(sessionCheckedAt) { sessionCheckedAt[sessionKey] = System.currentTimeMillis() }
    runCatching {
      val fingerprint = listOf(
        device.optString("identity_key_public"), device.optInt("signed_prekey_id"),
        device.optInt("kyber_prekey_id"), device.optInt("registration_id")
      ).joinToString("|")
      context.getSharedPreferences("cipher_peer_device", Context.MODE_PRIVATE)
        .edit().putString(sessionKey, fingerprint).apply()
    }
  }

  private suspend fun encryptFor(
    context: Context, peerId: String, plaintext: String, deviceId: Int = PRIMARY_DEVICE_ID
  ): JSONObject {
    ensureSession(context, peerId, deviceId)
    val store = AppDependencies.protocolStore.aci()
    val cipher = SessionCipher(store, localAddress(context), remoteAddress(peerId, deviceId))
    val message = cipher.encrypt(plaintext.toByteArray(Charsets.UTF_8))
    return JSONObject()
      .put("type", if (message.type == CiphertextMessage.PREKEY_TYPE) "prekey" else "whisper")
      .put("body", b64(message.serialize()))
  }

  /** Encrypts per-recipient (pairwise Signal sessions) and stores ciphertext only. */
  suspend fun sendMessage(
    context: Context, conversation: Conversation, plaintext: String,
    kind: String = "text", expiresInSeconds: Int = 0,
    clientMessageId: String = UUID.randomUUID().toString(),
    stickerPackIds: List<String> = emptyList()
  ): String {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    if (isPendingLink(context)) {
      throw IllegalStateException("اربط الجهاز ده من تليفونك الأساسي الأول • Link this device from your primary phone first")
    }
    runCatching { UUID.fromString(conversation.id) }
      .getOrElse { throw IllegalStateException("محادثة غير صالحة") }
    // Encrypt for the server's current membership, never a stale cached
    // member list: a member added after this conversation object was
    // built must receive an envelope, and a removed/banned member must
    // not. This also covers the official account inside groups.
    // Membership is re-read from the server, but burst sends (several
    // messages in a row) reuse a 20s cache instead of paying a REST
    // round trip before encryption of every single message. Any
    // membership realtime event clears the cache immediately.
    val cachedMembers = synchronized(memberCacheLock) {
      memberCache[conversation.id]?.takeIf {
        System.currentTimeMillis() - it.first < 20_000
      }?.second
    }
    val currentMemberIds = cachedMembers ?: run {
      val memberRows = JSONArray(rest(context, "GET",
        "/rest/v1/cipher_conversation_members?conversation_id=eq.${conversation.id}" +
          "&select=user_id&limit=10000", null))
      val ids = (0 until memberRows.length())
        .map { memberRows.getJSONObject(it).getString("user_id") }.distinct()
      synchronized(memberCacheLock) {
        memberCache[conversation.id] = System.currentTimeMillis() to ids
      }
      ids
    }
    if (uid !in currentMemberIds) {
      throw IllegalStateException("انت مش عضو في المحادثة دي")
    }
    // Cold group send used to pay one serial device-check round trip
    // per member before encryption. Session checks are per-peer
    // independent: run them in parallel, encrypt serially after.
    // Per-device fan-out: one envelope for every active device of every
    // member (primary key "<user_id>" for older clients, linked devices
    // under "<user_id>:<device_id>"), including our own other devices so
    // sent messages sync there. A linked device that cannot be encrypted
    // for is skipped (it can request a resend); a member's primary device
    // failure still repairs + retries and can fail the send as before.
    val devicesByMember = activeDevices(context, currentMemberIds)
    coroutineScope {
      currentMemberIds.flatMap { member ->
        (devicesByMember[member] ?: listOf(PRIMARY_DEVICE_ID)).map { device ->
          async(Dispatchers.IO) { runCatching { ensureSession(context, member, device) } }
        }
      }.forEach { it.await() }
    }
    val envelopes = JSONObject()
    for (member in currentMemberIds.filter { it != uid }) {
      for (device in devicesByMember[member] ?: listOf(PRIMARY_DEVICE_ID)) {
        val key = if (device == PRIMARY_DEVICE_ID) member else "$member:$device"
        if (device == PRIMARY_DEVICE_ID) {
          val envelope = runCatching { encryptFor(context, member, plaintext, device) }
            .getOrElse {
              runCatching { repairSessionAfterDecryptFailure(context, member) }
              encryptFor(context, member, plaintext, device)
            }
          envelopes.put(key, envelope)
        } else {
          runCatching { envelopes.put(key, encryptFor(context, member, plaintext, device)) }
        }
      }
    }
    // Sender copies for every own device (this one included, so own
    // messages decrypt after reinstall; linked devices get sent sync).
    for (device in devicesByMember[uid] ?: listOf(PRIMARY_DEVICE_ID)) {
      val key = if (device == PRIMARY_DEVICE_ID) uid else "$uid:$device"
      runCatching { envelopes.put(key, encryptFor(context, uid, plaintext, device)) }
    }
    val row = JSONObject()
      .put("conversation_id", conversation.id).put("sender_id", uid)
      .put("sender_device_id", myDeviceId(context)).put("client_message_id", clientMessageId)
      .put("ciphertext", b64(envelopes.toString().toByteArray(Charsets.UTF_8)))
      .put("protocol_version", 2).put("kind", kind)
      .put("expires_in_seconds", expiresInSeconds.coerceAtLeast(0))
    // Plain pack-id metadata (body stays E2E) so the server trigger can
    // reject sends from suspended packs even if a client UI is bypassed.
    if (stickerPackIds.isNotEmpty()) {
      row.put("sticker_pack_ids", JSONArray(stickerPackIds.distinct()))
    }
    // Idempotent insert on (sender, device, client_message_id): a send
    // job retry after the server row landed must return that same row,
    // not create a duplicate message the other side sees twice.
    val inserted = JSONArray(rest(context, "POST",
      "/rest/v1/cipher_messages?on_conflict=sender_id,sender_device_id,client_message_id",
      JSONArray().put(row).toString(),
      "resolution=ignore-duplicates,return=representation"))
    val insertedRow = if (inserted.length() > 0) inserted.getJSONObject(0) else {
      JSONArray(rest(context, "GET",
        "/rest/v1/cipher_messages?sender_id=eq.$uid&sender_device_id=eq.${myDeviceId(context)}" +
          "&client_message_id=eq.$clientMessageId&select=id,conversation_id", null))
        .optJSONObject(0)
        ?: throw IllegalStateException("الرسالة ما اتأكدتش على السيرفر، حاول تاني")
    }
    if (insertedRow.optString("conversation_id") != conversation.id) {
      throw IllegalStateException("الرسالة اتسجلت في محادثة غلط على السيرفر")
    }
    val messageId = insertedRow.getString("id")
    cachePlaintext(context, messageId, plaintext)
    return messageId
  }

  data class ChatMessage(
    val id: String, val senderId: String, val text: String, val mine: Boolean,
    val sentAt: String, val senderName: String = "", val conversationId: String = "",
    val expiresInSeconds: Int = 0, val expiresAtMillis: Long = 0L,
    val clientMessageId: String = ""
  )

  suspend fun fetchMessages(context: Context, conversation: Conversation, limit: Int = 200): List<ChatMessage> {
    val uid = client(context).session?.userId ?: return emptyList()
    // Latest 200 (desc + reverse), not the oldest 200.
    val arr = JSONArray(rest(context, "GET",
      "/rest/v1/cipher_messages?conversation_id=eq.${conversation.id}&select=id,conversation_id,sender_id,sender_device_id,ciphertext,sent_at,kind,expires_in_seconds,expires_at,client_message_id&order=sent_at.desc,id.desc&limit=$limit", null))
    val rows = (0 until arr.length()).map { arr.getJSONObject(it) }.reversed()
    val out = mutableListOf<ChatMessage>()
    val seenPrefs = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    for (row in rows) {
      if (row.optString("conversation_id") != conversation.id) continue
      val id = row.getString("id")
      // Fast path: already-materialized plain messages need no decrypt,
      // profile lookup, or reprocessing on every realtime event.
      if (seenPrefs.contains("s_$id") &&
        seenPrefs.getString("c_$id", null) == conversation.id &&
        row.optString("kind") in setOf("text", "attachment", "poll", "welcome", "story_reply") &&
        (row.optString("kind") != "attachment" || seenPrefs.getBoolean("a_$id", false))) continue
      val sender = row.getString("sender_id")
      val cached = if (row.optString("kind") in setOf("welcome", "admin_delete", "group_notice")) {
        runCatching {
          String(Base64.decode(row.getString("ciphertext"), Base64.NO_WRAP), Charsets.UTF_8)
        }.getOrNull()
      } else cachedPlaintext(context, id)
      val text = cached ?: decryptRowCached(context, id, sender, row.getString("ciphertext"), uid,
        row.optInt("sender_device_id", PRIMARY_DEVICE_ID))
      if (text == null) {
        // Undecryptable right now (stale session / orphaned one-time
        // prekey): do not insert a placeholder row and do not mark
        // seen/receipted. Ask the sender to re-encrypt this message for
        // our current device (server resend request), and repair our own
        // session/prekeys so the fresh envelope can decrypt.
        // Also when there is no envelope for this device at all (history
        // from before this device was linked / before we joined the
        // group, including our own account's messages sent from another
        // device): the sender re-encrypts for this device's session and
        // the RPC adds our envelope. That is the history sync path.
        runCatching { requestResend(context, id, uid, row.optString("ciphertext")) }
        if (sender != uid && hasEnvelopeFor(row.optString("ciphertext"), uid)) {
          runCatching { repairSessionAfterDecryptFailure(context, sender) }
        }
        continue
      }
      // No profile lookup here: senderName is not used by the sync
      // loop (notifications resolve it once), and a REST round trip
      // per uncached sender delayed the whole batch behind it.
      out.add(ChatMessage(
        id, sender, text, sender == uid, row.optString("sent_at"), "",
        conversation.id,
        expiresInSeconds = row.optInt("expires_in_seconds")
          .takeIf { it > 0 } ?: conversation.disappearingTimer,
        expiresAtMillis = if (row.isNull("expires_at")) 0L
          else parseInstantMillis(row.optString("expires_at")),
        clientMessageId = row.optString("client_message_id")
      ))
    }
    return out
  }

  /** After a decrypt failure, make sure our own device/prekeys are
   *  published (so the peer can re-establish) and archive the stale
   *  session with the sender so our next outgoing message starts a fresh
   *  prekey session the peer can decrypt. */
  private suspend fun repairSessionAfterDecryptFailure(context: Context, senderId: String) {
    val prefs = context.getSharedPreferences("cipher_decrypt_repair", Context.MODE_PRIVATE)
    val last = prefs.getLong(senderId, 0L)
    if (System.currentTimeMillis() - last < 10 * 60_000) return
    prefs.edit().putLong(senderId, System.currentTimeMillis()).apply()
    // Force a fresh signed/kyber/one-time prekey publication: the usual
    // cause is the server device pointing at keys whose private halves
    // this install no longer has, and a normal provision early-returns.
    // Do NOT archive our session with the sender: that breaks the
    // sender's ratchet, so their next messages fail too. The sender's
    // resend arrives as a fresh prekey message, which establishes a new
    // session on decrypt without destroying the current one first.
    runCatching { provision(context, null, null, forceRepublish = false) }
    runCatching { replenishPrekeysIfLow(context) }
  }


  private fun hasEnvelopeFor(ciphertextB64: String, userId: String): Boolean =
    runCatching {
      JSONObject(String(unb64(ciphertextB64), Charsets.UTF_8)).has(userId)
    }.getOrDefault(false)

  /** Ask the sender to re-encrypt an undecryptable message for our current
   *  device. Throttled per message; the row stays unseen until it decrypts. */
  private suspend fun requestResend(
    context: Context, messageId: String, uid: String, ciphertext: String = ""
  ) {
    val prefs = context.getSharedPreferences("cipher_resend_requested", Context.MODE_PRIVATE)
    // Throttle per envelope version: when the sender replaces our envelope
    // the ciphertext changes, and a still-undecryptable replacement must
    // be re-requested immediately, not after a 10-minute blind throttle.
    // The timestamp is written only after the request actually lands.
    val myDevice = myDeviceId(context)
    val envelopeHash = ciphertext.hashCode().toString() + ":" + myDevice
    val lastHash = prefs.getString("h_$messageId", null)
    if (lastHash == envelopeHash &&
      System.currentTimeMillis() - prefs.getLong(messageId, 0L) < 60_000
    ) return
    rest(context, "POST",
      "/rest/v1/cipher_message_resend_requests?on_conflict=message_id,requester_id,requester_device_id",
      JSONArray().put(
        JSONObject().put("message_id", messageId).put("requester_id", uid)
          .put("requester_device_id", myDevice)
      ).toString(),
      "resolution=ignore-duplicates,return=minimal")
    prefs.edit().putLong(messageId, System.currentTimeMillis())
      .putString("h_$messageId", envelopeHash).commit()
  }

  /**
   * Sender side of resend: for each request naming one of my messages,
   * re-encrypt the cached plaintext for the requester's current device and
   * replace only their envelope on the server (RPC also clears the
   * request). Plain-text fallback: local row body near the server sent_at.
   */
  private suspend fun processResendRequests(context: Context) {
    val uid = client(context).session?.userId ?: return
    val requests = runCatching {
      JSONArray(rest(context, "GET",
        "/rest/v1/cipher_message_resend_requests?select=message_id,requester_id,requester_device_id&limit=50", null))
    }.getOrNull() ?: return
    for (i in 0 until requests.length()) {
      val request = requests.getJSONObject(i)
      val messageId = request.optString("message_id")
      val requesterId = request.optString("requester_id")
      val requesterDevice = request.optInt("requester_device_id", PRIMARY_DEVICE_ID)
      if (messageId.isBlank() || requesterId.isBlank()) continue
      // Our own linked device asking for history is served by this device;
      // a request from this very device is not ours to serve.
      if (requesterId == uid && requesterDevice == myDeviceId(context)) continue
      runCatching {
        val rows = JSONArray(rest(context, "GET",
          "/rest/v1/cipher_messages?id=eq.$messageId&select=id,sender_id,sender_device_id,kind,sent_at,ciphertext", null))
        val row = rows.optJSONObject(0) ?: return@runCatching
        if (row.optString("sender_id") != uid) return@runCatching
        // Recover the exact payload for every kind (text/attachment/poll/
        // reaction/edit/pin) from cache, local bubble, or our sender-copy
        // envelope after reinstall; display-body fallback below is text-only.
        var plaintext = cachedPlaintext(context, messageId)
          ?: decryptRowCached(context, messageId, uid, row.optString("ciphertext"), uid,
            row.optInt("sender_device_id", PRIMARY_DEVICE_ID))
        if (plaintext == null && row.optString("kind") == "text") {
          val sentAt = parseInstantMillis(row.optString("sent_at"))
          val seen = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
          val localId = seen.getLong("s_$messageId", -1L)
          plaintext = withContext(Dispatchers.IO) {
            val record = if (localId > 0) {
              SignalDatabase.messages.getMessageRecordOrNull(localId)
            } else null
            record?.body?.takeIf { it.isNotBlank() }
              ?: SignalDatabase.messages.getMessageFor(sentAt, Recipient.self().id)?.body
                ?.takeIf { it.isNotBlank() }
          }
        }
        if (plaintext.isNullOrBlank()) return@runCatching
        // Fresh session against the requester's current published device.
        runCatching {
          AppDependencies.protocolStore.aci()
            .archiveSession(remoteAddress(requesterId, requesterDevice))
        }
        val envelope = encryptFor(context, requesterId, plaintext, requesterDevice)
        rest(context, "POST", "/rest/v1/rpc/cipher_update_message_envelope",
          JSONObject().put("p_message_id", messageId)
            .put("p_recipient_id", requesterId)
            .put("p_recipient_device_id", requesterDevice)
            .put("p_envelope", envelope).toString())
      }
    }
  }

  private val memberCacheLock = Any()
  private val memberCache = mutableMapOf<String, Pair<Long, List<String>>>()

  private val decryptLock = Any()

  /** Decrypt exactly once per server message: the ratchet/one-time prekey
   *  is consumed by the first decrypt, so concurrent list/fetch/realtime
   *  passes must serialize through the plaintext cache instead of racing
   *  the same envelope (the loser failed and left a placeholder preview
   *  with no bubble). Own messages are never decrypted from the self
   *  envelope; cache/local bubble is authoritative for them. */
  private fun decryptRowCached(
    context: Context, messageId: String, senderId: String,
    ciphertextB64: String, myId: String, senderDeviceId: Int = PRIMARY_DEVICE_ID
  ): String? {
    cachedPlaintext(context, messageId)?.let { return it }
    if (senderId == myId) {
      localBodyForServerMessage(context, messageId)?.let { return it }
      // Reinstall / account switch / cleared cache: decrypt the sender
      // copy envelope instead of dropping our own history. Older rows
      // without a self envelope simply return null here.
      synchronized(decryptLock) {
        cachedPlaintext(context, messageId)?.let { return it }
        val plain = decryptRow(context, senderId, ciphertextB64, myId, senderDeviceId) ?: return null
        cachePlaintext(context, messageId, plain)
        return plain
      }
    }
    synchronized(decryptLock) {
      cachedPlaintext(context, messageId)?.let { return it }
      val plain = decryptRow(context, senderId, ciphertextB64, myId, senderDeviceId) ?: return null
      cachePlaintext(context, messageId, plain)
      return plain
    }
  }

  private fun decryptRow(
    context: Context, senderId: String, ciphertextB64: String, myId: String,
    senderDeviceId: Int = PRIMARY_DEVICE_ID
  ): String? {
    return runCatching {
      val envelopes = JSONObject(String(unb64(ciphertextB64), Charsets.UTF_8))
      val myDevice = myDeviceId(context)
      // Only this device's envelope: a linked device must never try the
      // primary's envelope (different session; a failed prekey decrypt
      // could consume key material). Primary also accepts its
      // "<id>:1" key from newer senders/resends.
      val envelope = envelopes.optJSONObject("$myId:$myDevice")
        ?: if (myDevice == PRIMARY_DEVICE_ID) envelopes.optJSONObject(myId) else null
        ?: return null
      val store = AppDependencies.protocolStore.aci()
      val cipher = SessionCipher(store, localAddress(context),
        remoteAddress(senderId, senderDeviceId))
      val bytes = unb64(envelope.getString("body"))
      val plain = if (envelope.optString("type") == "prekey") {
        cipher.decrypt(PreKeySignalMessage(bytes))
      } else {
        cipher.decrypt(SignalMessage(bytes))
      }
      String(plain, Charsets.UTF_8)
    }.getOrNull()
  }

  private fun cachePlaintext(context: Context, messageId: String, text: String) {
    // commit(), not apply(): losing this cache after a decrypt consumed
    // the one-time prekey makes the message undecryptable on next sync.
    context.getSharedPreferences("cipher_message_cache", Context.MODE_PRIVATE)
      .edit().putString(messageId, text).commit()
  }

  private fun cachedPlaintext(context: Context, messageId: String): String? =
    context.getSharedPreferences("cipher_message_cache", Context.MODE_PRIVATE).getString(messageId, null)

  fun fullUsername(profile: JSONObject): String? {
    val name = profile.optStringOrNull("username") ?: return null
    val disc = profile.optStringOrNull("discriminator")
    return if (disc.isNullOrBlank()) name else "$name.$disc"
  }

  suspend fun setMyUsername(context: Context, nickname: String): String {
    val text = rest(context, "POST", "/rest/v1/rpc/cipher_set_username",
      JSONObject().put("p_username", nickname.trim().lowercase().removePrefix("@")).toString())
    val full = text.trim().trim('"')
    SignalStore.account.username = full
    backendPrefs(context).edit().putString("cipher_username", full).apply()
    runCatching { SignalDatabase.recipients.setUsername(Recipient.self().id, full) }
    return full
  }

  suspend fun deleteMyUsername(context: Context) {
    rest(context, "POST", "/rest/v1/rpc/cipher_delete_username", "{}")
    SignalStore.account.username = null
    backendPrefs(context).edit().remove("cipher_username").apply()
    runCatching { SignalDatabase.recipients.setUsername(Recipient.self().id, null) }
  }



  // ------------------------------------------------------------ attachments

  /** AES-GCM encrypts bytes, uploads to private bucket, returns payload JSON for E2E message. */
  fun sanitizeFileName(name: String): String =
    name.substringAfterLast('/').substringAfterLast('\\')
      .replace(Regex("[^A-Za-z0-9._\\- ]"), "_").trim().ifBlank { "file" }.take(120)

  suspend fun uploadAttachment(
    context: Context, conversationId: String, name: String, mime: String, bytes: ByteArray,
    voiceNote: Boolean = false, borderless: Boolean = false, videoGif: Boolean = false,
    width: Int = 0, height: Int = 0, caption: String? = null,
    objectName: String = UUID.randomUUID().toString()
  ): String {
    val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
    val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    val encrypted = cipher.doFinal(bytes)
    client(context).uploadEncryptedAttachment(conversationId, objectName, encrypted)
    return JSONObject()
      .put("cipher_attachment", true).put("conversation_id", conversationId)
      .put("name", sanitizeFileName(name)).put("mime", mime)
      .put("object", objectName).put("key", b64(key)).put("iv", b64(iv))
      .put("size", bytes.size)
      .put("voice_note", voiceNote).put("borderless", borderless)
      .put("video_gif", videoGif).put("width", width).put("height", height)
      .put("caption", caption ?: "").toString()
  }

  // -------------------------------------------------------------- stickers
  // User packs (WhatsApp-style creation) materialized into the original
  // local sticker tables, so the media keyboard, management screen and
  // pack preview are the original Signal/Cipher surfaces. Server writes
  // go through RPCs (validation, rate limits, ban check); storage is
  // private and read with the signed-in token.

  data class CipherStickerPack(
    val id: String, val slug: String, val title: String, val author: String,
    val description: String?, val coverPath: String?, val published: Boolean,
    val mine: Boolean, val localPackId: String, val shareKey: String,
    val version: Int, val suspended: Boolean,
    /** Server cipher_sticker_packs.is_verified (blue badge next to title). */
    val isVerified: Boolean = false,
    val publishedAt: String? = null
  ) {
    val shareLink: String get() = "cipher://addstickers/#pack_id=$localPackId&pack_key=$shareKey"
  }

  data class CipherStickerItem(
    val id: String, val emoji: String?, val objectPath: String, val sortOrder: Int
  )

  // JSONObject.optString returns the literal text "null" for JSON null,
  // which once stored cover_path='null' and made published packs fail to
  // materialize (cover download of object "null"). Read nulls safely and
  // also heal rows an older build already poisoned with the text "null".
  private fun JSONObject.nullableString(key: String): String? =
    if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() && it != "null" }

  private fun packFromJson(row: JSONObject, uid: String?): CipherStickerPack = CipherStickerPack(
    id = row.optString("id"), slug = row.nullableString("slug") ?: "",
    title = row.optString("title"), author = row.nullableString("author_name") ?: "Cipher",
    description = row.nullableString("description"),
    coverPath = row.nullableString("cover_path"),
    published = row.optBoolean("is_published"),
    mine = uid != null && row.optString("created_by") == uid,
    localPackId = row.optString("local_pack_id"), shareKey = row.optString("share_key"),
    version = row.optInt("version", 1), suspended = !row.isNull("suspended_at"),
    isVerified = row.optBoolean("is_verified"),
    publishedAt = row.nullableString("published_at")
  )

  // is_verified is selected when the column exists; fall back to the
  // pre-verified select so pack sync never breaks on an older schema.
  private suspend fun stickerPackRows(context: Context, path: String): JSONArray =
    runCatching { JSONArray(rest(context, "GET", path, null)) }
      .getOrElse {
        JSONArray(rest(context, "GET", path.replace(",is_verified", ""), null))
      }

  suspend fun listCipherStickerPacks(context: Context): List<CipherStickerPack> {
    val uid = client(context).session?.userId
    val rows = stickerPackRows(context,
      "/rest/v1/cipher_sticker_packs?select=id,slug,title,author_name,description,cover_path,is_published,created_by,local_pack_id,share_key,version,suspended_at,is_verified,published_at,deleted_at&deleted_at=is.null&order=is_published.desc,published_at.desc.nullslast,created_at.desc&limit=500")
    return (0 until rows.length()).map { packFromJson(rows.getJSONObject(it), uid) }
  }

  suspend fun cipherStickerPackByLocalId(context: Context, localPackId: String): CipherStickerPack? {
    val uid = client(context).session?.userId
    val rows = stickerPackRows(context,
      "/rest/v1/cipher_sticker_packs?local_pack_id=eq.$localPackId&deleted_at=is.null&select=id,slug,title,author_name,description,cover_path,is_published,created_by,local_pack_id,share_key,version,suspended_at,is_verified,published_at")
    return if (rows.length() == 0) null else packFromJson(rows.getJSONObject(0), uid)
  }

  suspend fun listCipherStickers(context: Context, packId: String): List<CipherStickerItem> {
    val rows = JSONArray(rest(context, "GET",
      "/rest/v1/cipher_stickers?pack_id=eq.$packId&select=id,emoji,object_path,sort_order&order=sort_order.asc,created_at.asc", null))
    return (0 until rows.length()).map {
      val r = rows.getJSONObject(it)
      CipherStickerItem(r.optString("id"), r.optString("emoji").ifBlank { null },
        r.optString("object_path"), r.optInt("sort_order"))
    }
  }

  suspend fun installedCipherPackIds(context: Context): Set<String> {
    val uid = client(context).session?.userId ?: return emptySet()
    val rows = JSONArray(rest(context, "GET",
      "/rest/v1/cipher_sticker_installs?user_id=eq.$uid&select=pack_id", null))
    return (0 until rows.length()).map { rows.getJSONObject(it).optString("pack_id") }.toSet()
  }

  private suspend fun stickerRpc(context: Context, name: String, body: JSONObject): String =
    rest(context, "POST", "/rest/v1/rpc/$name", body.toString())

  suspend fun createCipherStickerPack(context: Context, title: String, author: String, description: String?): CipherStickerPack {
    val uid = client(context).session?.userId
    val out = stickerRpc(context, "cipher_sticker_create_pack", JSONObject()
      .put("p_title", title.trim()).put("p_author", author.trim())
      .put("p_description", description?.trim().orEmpty()))
    return packFromJson(JSONObject(out), uid)
  }

  suspend fun updateCipherStickerPack(context: Context, pack: CipherStickerPack, title: String, author: String, description: String?, coverPath: String?): CipherStickerPack {
    val uid = client(context).session?.userId
    val out = stickerRpc(context, "cipher_sticker_update_pack", JSONObject()
      .put("p_pack_id", pack.id).put("p_title", title.trim()).put("p_author", author.trim())
      .put("p_description", description?.trim().orEmpty())
      .put("p_cover_path", coverPath ?: JSONObject.NULL))
    return packFromJson(JSONObject(out), uid)
  }

  suspend fun setCipherStickerPackPublished(context: Context, packId: String, published: Boolean) {
    stickerRpc(context, "cipher_sticker_set_published", JSONObject()
      .put("p_pack_id", packId).put("p_published", published))
  }

  suspend fun deleteCipherStickerPack(context: Context, packId: String) {
    stickerRpc(context, "cipher_sticker_delete_pack", JSONObject().put("p_pack_id", packId))
  }

  /** Owner-only: regenerate share_key so previously shared links stop resolving. */
  suspend fun resetCipherStickerPackShareLink(context: Context, packId: String): CipherStickerPack {
    val uid = client(context).session?.userId
    val out = stickerRpc(context, "cipher_sticker_reset_share_link", JSONObject().put("p_pack_id", packId))
    val pack = packFromJson(JSONObject(out), uid)
    cacheCipherStickerPackMeta(context, pack)
    // Force the next sync to rewrite the local pack_key everywhere.
    context.getSharedPreferences("cipher_sticker_sync", Context.MODE_PRIVATE).edit()
      .remove(pack.localPackId).apply()
    runCatching { syncCipherStickerPacks(context) }
    return pack
  }

  suspend fun installCipherStickerPack(context: Context, packId: String) {
    stickerRpc(context, "cipher_sticker_install", JSONObject().put("p_pack_id", packId))
  }

  suspend fun uninstallCipherStickerPack(context: Context, packId: String) {
    stickerRpc(context, "cipher_sticker_uninstall", JSONObject().put("p_pack_id", packId))
  }

  suspend fun reportCipherStickerPack(context: Context, packId: String, reason: String) {
    stickerRpc(context, "cipher_sticker_report", JSONObject()
      .put("p_pack_id", packId).put("p_reason", reason))
  }

  suspend fun removeCipherSticker(context: Context, packId: String, stickerId: String) {
    stickerRpc(context, "cipher_sticker_remove", JSONObject()
      .put("p_pack_id", packId).put("p_sticker_id", stickerId))
  }

  suspend fun reorderCipherStickers(context: Context, packId: String, stickerIds: List<String>) {
    stickerRpc(context, "cipher_sticker_reorder", JSONObject()
      .put("p_pack_id", packId).put("p_sticker_ids", JSONArray(stickerIds)))
  }

  /** Upload processed sticker bytes (static WebP / animated APNG). */
  suspend fun uploadCipherSticker(
    context: Context, packId: String, bytes: ByteArray, emoji: String?, sortOrder: Int
  ): CipherStickerItem {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    if (bytes.size > 1024 * 1024) throw IllegalStateException("Sticker is larger than 1 MB")
    // Animated stickers are APNG (image/png); static stickers are WebP.
    val isPng = bytes.size >= 4 && bytes[0] == 0x89.toByte() &&
      bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
    val mime = if (isPng) "image/png" else "image/webp"
    val objectPath = "$uid/$packId/${java.util.UUID.randomUUID()}.${if (isPng) "png" else "webp"}"
    withSessionRetry(context) { token ->
      withContext(Dispatchers.IO) {
        val request = Request.Builder()
          .url("${CipherSupabaseConfig.url}/storage/v1/object/cipher-stickers/$objectPath")
          .header("apikey", CipherSupabaseConfig.publishableKey)
          .header("Authorization", "Bearer $token")
          .header("Content-Type", mime)
          .post(bytes.toRequestBody(mime.toMediaType()))
          .build()
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) throw CipherSupabaseException(response.code, response.body?.string().orEmpty())
        }
      }
    }
    val out = stickerRpc(context, "cipher_sticker_add", JSONObject()
      .put("p_pack_id", packId).put("p_object_path", objectPath)
      .put("p_emoji", emoji?.trim().orEmpty()).put("p_sort_order", sortOrder))
    val r = JSONObject(out)
    return CipherStickerItem(r.optString("id"), r.optString("emoji").ifBlank { null },
      r.optString("object_path"), r.optInt("sort_order"))
  }

  suspend fun downloadCipherSticker(context: Context, objectPath: String): ByteArray =
    withSessionRetry(context) { token ->
      withContext(Dispatchers.IO) {
        val request = Request.Builder()
          .url("${CipherSupabaseConfig.url}/storage/v1/object/cipher-stickers/$objectPath")
          .header("apikey", CipherSupabaseConfig.publishableKey)
          .header("Authorization", "Bearer $token")
          .build()
        http.newBuilder().callTimeout(25, java.util.concurrent.TimeUnit.SECONDS).build()
          .newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw CipherSupabaseException(response.code, response.body?.string().orEmpty())
            response.body?.bytes() ?: ByteArray(0)
          }
      }
    }

  /**
   * Materialize a Cipher pack into the original local sticker tables.
   * Installed packs appear in the media keyboard; available packs appear
   * in Stickers management with the original install button.
   */
  suspend fun materializeCipherStickerPack(
    context: Context, pack: CipherStickerPack, installed: Boolean,
    coverOnly: Boolean = false
  ) = stickerMaterializeMutex.withLock {
    materializeCipherStickerPackLocked(context, pack, installed, coverOnly)
  }

  private suspend fun materializeCipherStickerPackLocked(
    context: Context, pack: CipherStickerPack, installed: Boolean,
    coverOnly: Boolean = false
  ) {
    cacheCipherStickerPackMeta(context, pack)
    val stickers = listCipherStickers(context, pack.id)
    if (stickers.isEmpty()) return
    // Already healed/materialized for this exact pack version: opening the
    // pack must be instant, never a re-download + re-convert of every
    // sticker (that was the endless preview spinner on Pikachu).
    val doneKey = "materialized_v6_${pack.localPackId}"
    val doneStamp = "${pack.version}:$installed:${pack.shareKey}:${stickers.size}:$coverOnly"
    val prefs = context.getSharedPreferences("cipher_sticker_sync", Context.MODE_PRIVATE)
    if (prefs.getString(doneKey, null) == doneStamp &&
      SignalDatabase.stickers.isPackAvailableAsReference(pack.localPackId) &&
      (coverOnly || SignalDatabase.stickers.getDownloadedStickerIds(pack.localPackId).size >= stickers.size)
    ) return
    val coverPath = pack.coverPath?.takeIf { it.isNotBlank() && it != "null" }
      ?: stickers.first().objectPath
    var coverBytes = runCatching { downloadCipherSticker(context, coverPath) }.getOrNull()
    if ((coverBytes == null || coverBytes.isEmpty()) && coverPath != stickers.first().objectPath) {
      // A broken/missing cover must never hide the whole pack from All:
      // fall back to the first sticker as the cover.
      coverBytes = runCatching { downloadCipherSticker(context, stickers.first().objectPath) }.getOrNull()
    }
    // Heal packs uploaded as animated WebP (blank in the original
    // renderer) by converting to APNG locally; the server pack, link
    // and identity stay exactly as they are.
    fun healed(bytes: ByteArray): Pair<ByteArray, String> {
      val converted = runCatching {
        org.thoughtcrime.securesms.stickers.manage.CipherStickerMedia
          .animatedBytesToApng(bytes)
      }.getOrNull()
      val out = converted
        ?: org.thoughtcrime.securesms.stickers.manage.CipherStickerMedia
          .staticFirstFrameWebP(bytes)
        ?: bytes
      val isPng = out.size >= 4 && out[0] == 0x89.toByte() &&
        out[1] == 0x50.toByte() && out[2] == 0x4E.toByte() && out[3] == 0x47.toByte()
      return out to if (isPng) "image/png" else "image/webp"
    }
    withContext(Dispatchers.IO) {
      if (coverBytes != null && coverBytes.isNotEmpty()) {
        val (healedCover, coverType) = healed(coverBytes)
        SignalDatabase.stickers.insertSticker(
          org.thoughtcrime.securesms.database.model.IncomingSticker(
            packId = pack.localPackId, packKey = pack.shareKey,
            packTitle = pack.title, packAuthor = pack.author,
            stickerId = 0, emoji = stickers.first().emoji,
            contentType = coverType, isCover = true, isInstalled = installed
          ),
          java.io.ByteArrayInputStream(healedCover), notify = false
        )
      }
    }
    if (coverOnly && !installed) return
    var inserted = 0
    stickers.forEachIndexed { index, sticker ->
      val bytes = runCatching { downloadCipherSticker(context, sticker.objectPath) }.getOrNull()
        ?: return@forEachIndexed
      if (bytes.isEmpty()) return@forEachIndexed
      val (healedBytes, healedType) = healed(bytes)
      withContext(Dispatchers.IO) {
        SignalDatabase.stickers.insertSticker(
          org.thoughtcrime.securesms.database.model.IncomingSticker(
            packId = pack.localPackId, packKey = pack.shareKey,
            packTitle = pack.title, packAuthor = pack.author,
            stickerId = index, emoji = sticker.emoji,
            contentType = healedType, isCover = false, isInstalled = installed
          ),
          java.io.ByteArrayInputStream(healedBytes), notify = false
        )
      }
      inserted++
    }
    if (installed) {
      withContext(Dispatchers.IO) {
        runCatching { SignalDatabase.stickers.markPackAsInstalled(pack.localPackId, false) }
      }
    }
    // Only stamp done when every sticker landed; a partial download
    // must retry on the next open/sync instead of sticking forever.
    if (inserted >= stickers.size) prefs.edit().putString(doneKey, doneStamp).apply()
  }

  /**
   * Local materialization of server pack meta (is_verified / owner / server
   * id), so original title surfaces can render the blue verified badge and
   * hide Report for own packs synchronously, without a network call.
   */
  private fun cacheCipherStickerPackMeta(context: Context, pack: CipherStickerPack) {
    if (pack.localPackId.isBlank()) return
    val prefs = context.getSharedPreferences("cipher_sticker_sync", Context.MODE_PRIVATE)
    val catalogIds = prefs.getStringSet("catalog_ids", emptySet())!!.toMutableSet()
    val knownIds = prefs.getStringSet("known_ids", emptySet())!!.toMutableSet()
    knownIds.add(pack.localPackId)
    if (pack.published && !pack.suspended) catalogIds.add(pack.localPackId)
    else catalogIds.remove(pack.localPackId)
    prefs.edit()
      .putBoolean("verified_${pack.localPackId}", pack.isVerified)
      .putBoolean("mine_${pack.localPackId}", pack.mine)
      .putBoolean("catalog_${pack.localPackId}", pack.published && !pack.suspended)
      .putBoolean("suspended_${pack.localPackId}", pack.suspended)
      .putString("published_at_${pack.localPackId}", pack.publishedAt ?: "")
      .putString("server_${pack.localPackId}", pack.id)
      .putStringSet("catalog_ids", catalogIds)
      .putStringSet("known_ids", knownIds)
      .apply()
  }

  /** Blue badge next to a pack title: Cipher packs follow server
   *  cipher_sticker_packs.is_verified as synced; built-in blessed packs
   *  follow the server catalog (cipher_blessed_sticker_packs.is_verified,
   *  admin-toggleable) as synced into prefs, defaulting to verified until
   *  the first catalog sync lands. */
  fun isCipherStickerPackVerified(context: Context, localPackId: String): Boolean {
    val prefs = context.getSharedPreferences("cipher_sticker_sync", Context.MODE_PRIVATE)
    if (org.thoughtcrime.securesms.stickers.BlessedPacks.contains(localPackId) ||
      org.thoughtcrime.securesms.stickers.BlessedPacks.contains(localPackId.lowercase())
    ) {
      return prefs.getBoolean("blessed_verified_${localPackId.lowercase()}", true)
    }
    return prefs.getBoolean("verified_$localPackId", false)
  }

  /** Mirror blessed catalog verification into prefs so badge surfaces can
   *  read it synchronously. Failure (offline/older schema) keeps the last
   *  synced values, or the verified default before any sync. */
  private suspend fun syncBlessedStickerPackVerification(context: Context) {
    val rows = runCatching {
      JSONArray(rest(context, "GET",
        "/rest/v1/cipher_blessed_sticker_packs?select=pack_id,is_verified", null))
    }.getOrNull() ?: return
    val editor = context.getSharedPreferences("cipher_sticker_sync", Context.MODE_PRIVATE).edit()
    for (i in 0 until rows.length()) {
      val row = rows.getJSONObject(i)
      val packId = row.optString("pack_id").lowercase()
      if (packId.isBlank()) continue
      editor.putBoolean("blessed_verified_$packId", row.optBoolean("is_verified", true))
    }
    editor.apply()
  }

  fun isOwnCipherStickerPack(context: Context, localPackId: String): Boolean =
    context.getSharedPreferences("cipher_sticker_sync", Context.MODE_PRIVATE)
      .getBoolean("mine_$localPackId", false)

  fun isCipherStickerPackCatalog(context: Context, localPackId: String): Boolean =
    context.getSharedPreferences("cipher_sticker_sync", Context.MODE_PRIVATE)
      .getBoolean("catalog_$localPackId", false)

  fun cipherStickerPackPublishedAt(context: Context, localPackId: String): String =
    context.getSharedPreferences("cipher_sticker_sync", Context.MODE_PRIVATE)
      .getString("published_at_$localPackId", "") ?: ""

  fun cipherStickerPackServerId(context: Context, localPackId: String): String? =
    context.getSharedPreferences("cipher_sticker_sync", Context.MODE_PRIVATE)
      .getString("server_$localPackId", null)

  /** Cached suspension state for a Cipher sticker pack (sync-refreshed). */
  fun isCipherStickerPackSuspended(context: Context, localPackId: String): Boolean =
    context.getSharedPreferences("cipher_sticker_sync", Context.MODE_PRIVATE)
      .getBoolean("suspended_$localPackId", false)

  /**
   * Fresh suspension check for one pack. RLS hides a suspended pack from
   * non-owners, so a known Cipher pack that suddenly has no readable row
   * (and is not ours) is treated as unavailable; the server trigger on
   * sticker_pack_ids is the final authority either way.
   */
  suspend fun refreshCipherStickerPackSuspended(
    context: Context, localPackId: String
  ): Boolean {
    if (localPackId.isBlank()) return false
    val pack = runCatching { cipherStickerPackByLocalId(context, localPackId) }
      .getOrNull()
    val prefs = context.getSharedPreferences("cipher_sticker_sync", Context.MODE_PRIVATE)
    val suspended = when {
      pack != null -> pack.suspended
      prefs.getBoolean("mine_$localPackId", false) -> false
      prefs.getStringSet("known_ids", emptySet())!!.contains(localPackId) -> true
      else -> isCipherStickerPackSuspended(context, localPackId)
    }
    prefs.edit().putBoolean("suspended_$localPackId", suspended).apply()
    return suspended
  }

  /**
   * Single choke point for every sticker send path (panel, sticker sheet
   * Send, forward/multi-forward, favorites, recents, search, scheduled,
   * offline outbox retry, Note to Self, direct, group, story): a sticker
   * from a suspended pack must not be sent by any method until restored.
   * Already-sent stickers in old chats stay visible; only new sends stop.
   */
  private suspend fun guardSuspendedStickers(
    context: Context, outgoing: OutgoingMessage
  ) {
    val packIds = outgoing.attachments.mapNotNull { it.stickerLocator?.packId }
      .filter { it.isNotBlank() }.distinct()
    for (packId in packIds) {
      if (isCipherStickerPackSuspended(context, packId) ||
        refreshCipherStickerPackSuspended(context, packId)
      ) {
        throw IllegalStateException(
          "حزمة الاستيكرات دي موقوفة ومينفعش تتبعت لحد ما الأدمن يفعّلها")
      }
    }
  }

  /** Sync published + own packs and install state into local tables.
   *  Published, non-suspended user packs form the public catalog in the
   *  original Stickers > All list for everyone (cover materialized;
   *  full stickers on preview/install). Drafts stay owner-only.
   *  Unpublished/suspended/deleted packs are removed locally so they
   *  disappear from All, My Stickers and the chat panel. */
  suspend fun syncCipherStickerPacks(context: Context) {
    if (client(context).session?.userId == null) return
    syncBlessedStickerPackVerification(context)
    val packs = runCatching { listCipherStickerPacks(context) }.getOrNull() ?: return
    val installedIds = runCatching { installedCipherPackIds(context) }.getOrDefault(emptySet())
    val prefs = context.getSharedPreferences("cipher_sticker_sync", Context.MODE_PRIVATE)
    val visibleIds = packs.map { it.localPackId }.toSet()
    // Seed known ids from earlier syncs so packs that vanished from the
    // server list (deleted, or unpublished by someone else) are cleaned.
    val knownIds = prefs.getStringSet("known_ids", emptySet())!!.toMutableSet()
    prefs.all.keys.filter { it.startsWith("server_") }
      .forEach { knownIds.add(it.removePrefix("server_")) }

    for (pack in packs) {
      val catalog = pack.published && !pack.suspended
      val installed = !pack.suspended && (pack.mine || pack.id in installedIds)
      if (!catalog && !pack.mine) {
        // Someone else's draft/suspended pack must never be public.
        removeLocalCipherStickerPack(context, pack.localPackId)
        continue
      }
      if (pack.suspended) {
        // Suspended (even own): out of All/My Stickers/panel until restored.
        cacheCipherStickerPackMeta(context, pack)
        withContext(Dispatchers.IO) {
          runCatching { SignalDatabase.stickers.deletePackById(pack.localPackId) }
        }
        prefs.edit().remove(pack.localPackId).apply()
        continue
      }
      val coverOnly = catalog && !installed
      // v6 stamp: forces one rematerialization after the APNG null-stream
      // crash fix, healing missing/replaced sticker files from 8.38.2
      // materialized and then lost to orphan cleanup.
      val stamp = "v6:${pack.version}:$installed:${pack.published}:${pack.isVerified}:" +
        "${pack.mine}:${pack.shareKey}:${pack.title}:${pack.author}:${pack.coverPath}:$coverOnly"
      cacheCipherStickerPackMeta(context, pack)
      if (prefs.getString(pack.localPackId, null) == stamp &&
        SignalDatabase.stickers.isPackAvailableAsReference(pack.localPackId)
      ) continue
      runCatching { materializeCipherStickerPack(context, pack, installed, coverOnly) }
        .onSuccess { prefs.edit().putString(pack.localPackId, stamp).apply() }
    }

    // Packs no longer visible on the server: deleted, or unpublished /
    // suspended by their owner. Remove every local copy + cached meta.
    for (localId in knownIds - visibleIds) {
      removeLocalCipherStickerPack(context, localId)
    }
    val catalogIds = packs.filter { it.published && !it.suspended }
      .map { it.localPackId }.toSet()
    prefs.edit()
      .putStringSet("catalog_ids", catalogIds)
      .putStringSet("known_ids", visibleIds)
      .apply()
  }

  private suspend fun removeLocalCipherStickerPack(context: Context, localPackId: String) {
    if (localPackId.isBlank()) return
    withContext(Dispatchers.IO) {
      runCatching { SignalDatabase.stickers.deletePackById(localPackId) }
    }
    val prefs = context.getSharedPreferences("cipher_sticker_sync", Context.MODE_PRIVATE)
    val catalogIds = prefs.getStringSet("catalog_ids", emptySet())!!.toMutableSet()
    catalogIds.remove(localPackId)
    prefs.edit()
      .remove(localPackId)
      .remove("verified_$localPackId")
      .remove("mine_$localPackId")
      .remove("catalog_$localPackId")
      .remove("published_at_$localPackId")
      .remove("server_$localPackId")
      .putStringSet("catalog_ids", catalogIds)
      .apply()
  }

  /** Resolve a cipher://addstickers link to a Cipher pack, if it is one.
   *  The pack_key must match the current share_key, so a reset link
   *  invalidates every previously shared copy. Drafts resolve only for
   *  their owner; suspended packs do not resolve. */
  suspend fun resolveCipherStickerLink(
    context: Context, localPackId: String, packKey: String? = null
  ): CipherStickerPack? {
    val pack = runCatching { cipherStickerPackByLocalId(context, localPackId) }.getOrNull() ?: return null
    if (!packKey.isNullOrBlank() && packKey != pack.shareKey) return null
    if (pack.suspended) return null
    if (!pack.published && !pack.mine) return null
    val installedIds = runCatching { installedCipherPackIds(context) }.getOrDefault(emptySet())
    runCatching {
      materializeCipherStickerPack(
        context, pack, installed = pack.mine || pack.id in installedIds
      )
    }
    return pack
  }

  // --------------------------------------------------------------- reports

  suspend fun report(context: Context, targetType: String, targetId: String, reason: String,
                     reportContext: JSONObject = JSONObject()) {
    client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    // Server RPC validates the target, dedupes per reporter, rate-limits,
    // and stores the group/user label + context for Cipher Admin. One
    // retry on a transient failure is safe: the RPC upserts on
    // (reporter, type, target), so a retry can never duplicate a report.
    val payload = JSONObject().put("p_target_type", targetType)
      .put("p_target_id", targetId)
      .put("p_reason", reason.ifBlank { "Other" })
      .put("p_context", reportContext).toString()
    try {
      rest(context, "POST", "/rest/v1/rpc/cipher_report", payload)
    } catch (e: Exception) {
      val transient = e is java.io.IOException ||
        (e as? CipherSupabaseException)?.let { it.statusCode >= 500 || it.statusCode == 429 } == true
      if (!transient) throw e
      kotlinx.coroutines.delay(800)
      rest(context, "POST", "/rest/v1/rpc/cipher_report", payload)
    }
  }

  /**
   * Unified content report. Live server contract (authenticated RPC):
   *   cipher_report(p_target_type text, p_target_id text, p_reason text,
   *                 p_context jsonb) returns jsonb
   *   p_target_type: 'message' | 'sticker' | 'pack' | 'group' | 'user' |
   *                  'story' | 'poll' | 'media'
   *   p_target_id:   server id of the target — message/story/poll/media
   *                  message uuid, cipher_stickers.id, cipher_sticker_packs.id
   *                  or blessed pack id (32 hex) for 'pack',
   *                  "<blessed_pack_id>:<sticker index>" for a blessed
   *                  'sticker', conversation uuid for 'group', user uuid
   *                  for 'user'. Local-only messages use "local:<id>" and
   *                  must carry conversation_id + reported_user_id context.
   *   p_context:     { details, conversation_id, reported_user_id,
   *                    message_id, blessed_pack_id, snapshot } — snapshot
   *                    keys are allowlisted server-side (text, caption,
   *                    sticker_object_path, media_object_path, cover_path,
   *                    pack_title, pack_author, emoji, mime_type, file_name,
   *                    poll_question); anything else is dropped there, so
   *                    legacy local snapshot keys are mapped onto the
   *                    allowlist here (body -> text, title -> pack_title...).
   * E2E: nothing is sent until the reporter confirms; the snapshot carries
   * only that one item's text/metadata (no media bytes, no other messages).
   * Server rejects reporting own content and rate-limits/dedupes.
   */
  data class CipherReportTarget(
    val type: String,
    val targetUserId: String? = null,
    /** cipher_conversations.id the content belongs to (direct or group). */
    val conversationId: String? = null,
    /** Legacy alias for conversationId (group content only). */
    val groupId: String? = null,
    /** Server message uuid; for 'story' the server story uuid. */
    val messageId: String? = null,
    /** cipher_sticker_packs.id when a Cipher pack, else null. */
    val stickerPackId: String? = null,
    /** cipher_stickers.id when resolved, else null. */
    val stickerId: String? = null,
    /** cipher_attachments.id for 'media' when known, else null. */
    val attachmentId: String? = null,
    /** Blessed catalog pack id (32 hex) when a built-in pack, else null. */
    val blessedPackId: String? = null,
    /** Local sticker pack id, resolved to server/blessed id before sending. */
    val localStickerPackId: String? = null,
    /** Local sticker index inside the pack, resolved when possible. */
    val localStickerIndex: Int? = null,
    val snapshot: JSONObject = JSONObject()
  )

  /** Map a local snapshot onto the server allowlist; drop everything else
   *  (local ids, link previews, attachment arrays, poll options...). */
  private fun cipherReportSnapshot(local: JSONObject): JSONObject {
    val attachment = local.optJSONArray("attachments")?.optJSONObject(0)
    val sticker = local.optJSONObject("sticker")
    fun pick(vararg values: String?): String? =
      values.firstOrNull { !it.isNullOrBlank() }?.trim()?.take(2000)
    val mapped = linkedMapOf<String, String?>(
      "text" to pick(local.optString("text"), local.optString("body"),
        local.optString("description")),
      "caption" to pick(local.optString("caption"), attachment?.optString("caption")),
      "sticker_object_path" to pick(local.optString("sticker_object_path")),
      "media_object_path" to pick(local.optString("media_object_path")),
      "cover_path" to pick(local.optString("cover_path")),
      "pack_title" to pick(local.optString("pack_title"), local.optString("title"),
        sticker?.optString("pack_title")),
      "pack_author" to pick(local.optString("pack_author"), local.optString("author"),
        sticker?.optString("pack_author")),
      "emoji" to pick(local.optString("emoji"), sticker?.optString("emoji")),
      "mime_type" to pick(local.optString("mime_type"), local.optString("content_type"),
        attachment?.optString("content_type")),
      "file_name" to pick(local.optString("file_name"), attachment?.optString("file_name")),
      "poll_question" to pick(local.optString("poll_question"),
        local.optJSONObject("poll")?.optString("question"))
    )
    val out = JSONObject()
    for ((key, value) in mapped) if (!value.isNullOrBlank()) out.put(key, value)
    return out
  }

  suspend fun reportContent(
    context: Context, target: CipherReportTarget, reason: String, details: String?
  ) {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    val targetUserId = target.targetUserId?.trim()?.takeIf { it.isNotEmpty() }
    if (targetUserId != null && targetUserId == uid) {
      throw IllegalStateException("You cannot report your own content")
    }
    var type = when (target.type.lowercase()) {
      "sticker_pack" -> "pack"
      else -> target.type.lowercase()
    }
    require(type in setOf("message", "sticker", "pack", "group", "user", "story", "poll", "media")) {
      "Unknown report type: ${target.type}"
    }
    val conversationId = (target.conversationId ?: target.groupId)
      ?.trim()?.takeIf { it.isNotEmpty() }
    val messageId = target.messageId?.trim()?.takeIf { it.isNotEmpty() }

    // Blessed (built-in) packs live in the server catalog under their
    // 32-hex local id; they have no cipher_sticker_packs row to resolve.
    val blessedPackId = target.blessedPackId?.lowercase()
      ?: target.localStickerPackId?.lowercase()?.takeIf {
        org.thoughtcrime.securesms.stickers.BlessedPacks.contains(it)
      }
      ?: target.stickerPackId?.lowercase()?.takeIf {
        org.thoughtcrime.securesms.stickers.BlessedPacks.contains(it)
      }

    var packId = if (blessedPackId != null) null else target.stickerPackId
    var stickerId = target.stickerId
    if (blessedPackId == null && packId == null && target.localStickerPackId != null) {
      packId = cipherStickerPackServerId(context, target.localStickerPackId)
      if (packId == null) {
        val pack = runCatching {
          cipherStickerPackByLocalId(context, target.localStickerPackId)
        }.getOrNull()
        if (pack != null) {
          if (pack.mine) throw IllegalStateException("You cannot report your own content")
          cacheCipherStickerPackMeta(context, pack)
          packId = pack.id
        }
      } else if (isOwnCipherStickerPack(context, target.localStickerPackId)) {
        throw IllegalStateException("You cannot report your own content")
      }
    }
    if (stickerId == null && packId != null && target.localStickerIndex != null) {
      stickerId = runCatching {
        val stickers = listCipherStickers(context, packId)
        // Local sticker ids are the materialization index (sort_order
        // order); match sort_order first, then position as a fallback.
        stickers.firstOrNull { it.sortOrder == target.localStickerIndex }?.id
          ?: stickers.getOrNull(target.localStickerIndex)?.id
      }.getOrNull()
    }

    val localMessageId = target.snapshot.optLong("local_message_id", -1L)
      .takeIf { it > 0 }?.let { "local:$it" }
    val targetId: String = when (type) {
      "user" -> targetUserId
        ?: throw IllegalStateException("Cannot report this user")
      "group" -> conversationId
        ?: throw IllegalStateException("Cannot report this group")
      "pack" -> blessedPackId ?: packId
        ?: throw IllegalStateException("This sticker pack cannot be reported")
      "sticker" -> stickerId
        ?: blessedPackId?.let { "$it:${target.localStickerIndex ?: 0}" }
        ?: run {
          // Sticker from a pack the server does not know (not Cipher, not
          // blessed): report the carrying message instead when we have it,
          // so the report still reaches Admin with its snapshot.
          if (messageId == null && (conversationId == null || targetUserId == null)) {
            throw IllegalStateException("This sticker cannot be reported")
          }
          type = "message"
          messageId ?: localMessageId
            ?: throw IllegalStateException("This sticker cannot be reported")
        }
      "story" -> messageId
        ?: throw IllegalStateException("This story has not synced yet")
      "media" -> target.attachmentId?.trim()?.takeIf { it.isNotEmpty() }
        ?: messageId ?: localMessageId
        ?: throw IllegalStateException("Cannot report this media")
      else -> messageId ?: localMessageId // message / poll
        ?: throw IllegalStateException("Cannot report this message")
    }
    // Message-tied types without a server message row need the shared
    // conversation + reported sender, or the server cannot validate them.
    if (type in setOf("message", "poll", "media") && target.attachmentId == null &&
      messageId == null && (conversationId == null || targetUserId == null)
    ) {
      throw IllegalStateException("Cannot report this message yet")
    }

    val reportContext = JSONObject()
    details?.trim()?.takeIf { it.isNotEmpty() }
      ?.let { reportContext.put("details", it.take(1000)) }
    conversationId?.let { reportContext.put("conversation_id", it) }
    targetUserId?.let { reportContext.put("reported_user_id", it) }
    when (type) {
      // For story the target id already is the story id; pack/group/user
      // targets carry no message. Everything else names its message.
      "message", "poll", "media", "sticker" ->
        (messageId ?: localMessageId)?.let { reportContext.put("message_id", it) }
    }
    blessedPackId?.let { reportContext.put("blessed_pack_id", it) }
    reportContext.put("snapshot", cipherReportSnapshot(target.snapshot))

    report(context, type, targetId, reason.trim().ifBlank { "Other" }, reportContext)
  }

  /**
   * Build a report target for one local message/story record. Returns null
   * for own/system content (not reportable). Snapshot = that item only:
   * body/caption text (capped), poll question, attachment + sticker
   * metadata. No media bytes leave the device.
   */
  fun cipherReportTargetForMessage(
    context: Context,
    record: org.thoughtcrime.securesms.database.model.MessageRecord,
    isGroup: Boolean,
    isStory: Boolean = false,
    isMedia: Boolean = false
  ): CipherReportTarget? {
    if (runCatching { record.isOutgoing || record.fromRecipient.isSelf || record.isUpdate }
        .getOrDefault(true)) return null
    val seen = context.getSharedPreferences("cipher_thread_seen", Context.MODE_PRIVATE)
    // For stories this is the server story id (cipher_stories.id), for
    // messages the server message id; either is the report target id.
    val serverMessageId = seen.getString("l_${record.id}", null)
      ?: context.getSharedPreferences("cipher_story_map", Context.MODE_PRIVATE)
        .getString("l_${record.id}", null)
    // Conversation context is required server-side for local-only
    // messages (direct chats too, not just groups); fall back to the
    // thread map when the message itself has no server row yet.
    val conversationId = serverMessageId?.let { seen.getString("c_$it", null) }
      ?: context.getSharedPreferences("cipher_thread_map", Context.MODE_PRIVATE)
        .getString("thread_${record.threadId}", null)
    val snapshot = JSONObject()
      .put("kind", if (isStory) "story" else "message")
      .put("local_message_id", record.id)
      .put("date_sent", record.dateSent)
      .put("body", runCatching { record.body }.getOrNull().orEmpty().take(4000))
    var localPackId: String? = null
    var localStickerIndex: Int? = null
    val mms = record as? org.thoughtcrime.securesms.database.model.MmsMessageRecord
    if (mms != null) runCatching {
      val attachments = JSONArray()
      for (slide in mms.slideDeck.slides) {
        attachments.put(JSONObject()
          .put("content_type", slide.contentType ?: "")
          .put("file_name", slide.fileName.orElse(""))
          .put("caption", slide.caption.orElse("").take(1000))
          .put("size", slide.asAttachment().size))
      }
      if (attachments.length() > 0) snapshot.put("attachments", attachments)
      val locator = runCatching {
        mms.slideDeck.stickerSlide?.asAttachment()?.stickerLocator
      }.getOrNull()
      if (locator != null) {
        localPackId = locator.packId
        localStickerIndex = locator.stickerId
        snapshot.put("sticker", JSONObject()
          .put("pack_id", locator.packId)
          .put("sticker_id", locator.stickerId)
          .put("emoji", locator.emoji ?: ""))
      }
      runCatching { mms.linkPreviews }.getOrNull()?.firstOrNull()?.let { preview ->
        snapshot.put("link_preview", JSONObject()
          .put("url", runCatching { preview.url }.getOrNull().orEmpty())
          .put("title", runCatching { preview.title }.getOrNull().orEmpty())
          .put("description", runCatching { preview.description }.getOrNull().orEmpty()))
      }
    }
    var hasPoll = false
    runCatching {
      SignalDatabase.polls.getPoll(record.id)?.let { poll ->
        hasPoll = true
        snapshot.put("poll", JSONObject()
          .put("question", poll.question)
          .put("options", JSONArray(poll.pollOptions.map { it.text })))
      }
    }
    return CipherReportTarget(
      type = when {
        isStory -> "story"
        hasPoll -> "poll"
        isMedia -> "media"
        localPackId != null -> "sticker"
        else -> "message"
      },
      targetUserId = runCatching {
        record.fromRecipient.aci.orElse(null)?.toString()
      }.getOrNull(),
      conversationId = conversationId,
      messageId = serverMessageId,
      localStickerPackId = localPackId,
      localStickerIndex = localStickerIndex,
      snapshot = snapshot
    )
  }

  suspend fun downloadAttachment(context: Context, conversationId: String, payload: JSONObject): ByteArray {
    val payloadConv = payload.optString("conversation_id")
    if (payloadConv.isNotBlank() && payloadConv != conversationId) {
      throw IllegalStateException("المرفق ده من محادثة تانية")
    }
    val objectName = payload.getString("object")
    if (payload.optString("bucket") == "cipher-announcements" && payload.optBoolean("public")) {
      if (!objectName.matches(Regex("[A-Za-z0-9._/-]+")) || objectName.contains("..")) {
        throw IllegalStateException("مرفق غير صالح")
      }
      return withContext(Dispatchers.IO) {
        val request = Request.Builder()
          .url("${CipherSupabaseConfig.url}/storage/v1/object/public/cipher-announcements/$objectName")
          .header("apikey", CipherSupabaseConfig.publishableKey)
          .build()
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) throw CipherSupabaseException(response.code, response.body?.string().orEmpty())
          response.body?.bytes() ?: throw IllegalStateException("الصورة فاضية")
        }
      }
    }
    if (objectName.contains('/') || objectName.contains("..")) {
      throw IllegalStateException("مرفق غير صالح")
    }
    val encrypted = client(context).downloadEncryptedAttachment(conversationId, objectName)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(unb64(payload.getString("key")), "AES"),
      GCMParameterSpec(128, unb64(payload.getString("iv"))))
    return cipher.doFinal(encrypted)
  }

  // ---- Cipher backup plans (free / admin-granted paid) + supporter badges ----
  @JvmStatic
  fun backupPlanBlocking(context: Context): String = runCatching {
    runBlocking { rest(context, "POST", "/rest/v1/rpc/cipher_backup_plan", "{}") }
      .trim().trim('"')
  }.getOrDefault("free")

  @JvmStatic
  fun chooseBackupPlanAsync(context: Context, paid: Boolean, onDone: (Boolean, String) -> Unit) {
    Thread {
      val result = runCatching {
        runBlocking {
          val plan = if (paid) {
            rest(context, "POST", "/rest/v1/rpc/cipher_backup_plan", "{}").trim().trim('"')
          } else {
            rest(context, "POST", "/rest/v1/rpc/cipher_choose_free_backup", "{}").trim().trim('"')
          }
          if (paid && plan != "paid_granted") throw IllegalStateException("paid-not-granted")
          backupNow(context, plan)
          plan
        }
      }
      onDone(result.isSuccess, result.getOrDefault(""))
    }.start()
  }

  private fun backupKey(): javax.crypto.SecretKey {
    val entropy = SignalStore.account.accountEntropyPool.toString()
    val digest = java.security.MessageDigest.getInstance("SHA-256")
      .digest(("cipher-backup-v1:" + entropy).toByteArray(Charsets.UTF_8))
    return javax.crypto.spec.SecretKeySpec(digest, "AES")
  }

  /** End-to-end encrypted backup snapshot on the Cipher server: text
   *  messages in full, media metadata for the last 45 days (free) or all
   *  media (admin-granted paid, 100GB cap enforced server-side). Media
   *  bytes stay as encrypted objects on the Cipher server and are
   *  re-downloaded on restore. The snapshot itself is AES-GCM encrypted
   *  on-device with a key derived from the recovery key; the server only
   *  ever sees ciphertext. Losing the recovery key loses the backup. */
  suspend fun backupNow(context: Context, plan: String): JSONObject {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    val paid = plan == "paid_granted"
    val cutoff = if (paid) 0L else System.currentTimeMillis() - 45L*24*3600*1000
    val snapshot = withContext(Dispatchers.IO) {
      val db = SignalDatabase.rawDatabase
      val messages = JSONArray()
      db.rawQuery("SELECT _id, thread_id, body, date_sent, type, from_recipient_id, to_recipient_id FROM message WHERE body IS NOT NULL AND body != '' ORDER BY date_sent", null).use { c ->
        while (c.moveToNext()) messages.put(JSONObject()
          .put("id", c.getLong(0)).put("thread", c.getLong(1)).put("body", c.getString(2))
          .put("date", c.getLong(3)).put("type", c.getLong(4))
          .put("from", c.getLong(5)).put("to", c.getLong(6)))
      }
      val media = JSONArray()
      db.rawQuery("SELECT a._id, a.message_id, a.content_type, a.data_size, a.file_name, m.date_sent FROM attachment a JOIN message m ON m._id = a.message_id WHERE m.date_sent >= ? ORDER BY m.date_sent", arrayOf(cutoff.toString())).use { c ->
        while (c.moveToNext()) media.put(JSONObject()
          .put("id", c.getLong(0)).put("message", c.getLong(1)).put("mime", c.getString(2))
          .put("size", c.getLong(3)).put("name", c.getString(4)).put("date", c.getLong(5)))
      }
      JSONObject().put("version", 1).put("plan", plan)
        .put("created_at", System.currentTimeMillis())
        .put("messages", messages).put("media", media)
    }
    val plain = snapshot.toString().toByteArray(Charsets.UTF_8)
    val iv = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, backupKey(),
      javax.crypto.spec.GCMParameterSpec(128, iv))
    val blob = iv + cipher.doFinal(plain)
    val path = "$uid/backup.bin"
    withSessionRetry(context) { token ->
      withContext(Dispatchers.IO) {
        val request = Request.Builder()
          .url("${CipherSupabaseConfig.url}/storage/v1/object/cipher-backups/$path")
          .header("apikey", CipherSupabaseConfig.publishableKey)
          .header("Authorization", "Bearer $token")
          .header("x-upsert", "true")
          .header("Content-Type", "application/octet-stream")
          .post(blob.toRequestBody("application/octet-stream".toMediaType()))
          .build()
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) throw CipherSupabaseException(response.code, response.body?.string().orEmpty())
        }
      }
    }
    val recorded = rest(context, "POST", "/rest/v1/rpc/cipher_record_backup",
      JSONObject().put("p_storage_path", path).put("p_size_bytes", blob.size)
        .put("p_message_count", snapshot.getJSONArray("messages").length())
        .put("p_media_count", snapshot.getJSONArray("media").length()).toString())
    backendPrefs(context).edit()
      .putLong("backup_last_at", System.currentTimeMillis())
      .putLong("backup_size", blob.size.toLong())
      .putString("backup_plan", plan).apply()
    return JSONObject(recorded)
  }

  /** Download + decrypt the backup snapshot, verify it, then re-sync
   *  chats/messages/media from the Cipher server (original restore). */
  suspend fun restoreBackup(context: Context): JSONObject {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    val blob = withSessionRetry(context) { token ->
      withContext(Dispatchers.IO) {
        val request = Request.Builder()
          .url("${CipherSupabaseConfig.url}/storage/v1/object/cipher-backups/$uid/backup.bin")
          .header("apikey", CipherSupabaseConfig.publishableKey)
          .header("Authorization", "Bearer $token").build()
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) throw CipherSupabaseException(response.code, response.body?.string().orEmpty())
          response.body?.bytes() ?: throw IllegalStateException("Empty backup")
        }
      }
    }
    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(javax.crypto.Cipher.DECRYPT_MODE, backupKey(),
      javax.crypto.spec.GCMParameterSpec(128, blob.copyOfRange(0, 12)))
    val snapshot = JSONObject(String(cipher.doFinal(blob.copyOfRange(12, blob.size)), Charsets.UTF_8))
    runCatching { syncCipherContacts(context) }
    runCatching { syncStories(context, force = true) }
    return snapshot
  }

  suspend fun deleteBackup(context: Context) {
    val uid = client(context).session?.userId ?: return
    runCatching { rest(context, "DELETE", "/rest/v1/cipher_backups?user_id=eq.$uid", null, "return=minimal") }
    runCatching {
      withSessionRetry(context) { token ->
        withContext(Dispatchers.IO) {
          val request = Request.Builder()
            .url("${CipherSupabaseConfig.url}/storage/v1/object/cipher-backups/$uid/backup.bin")
            .header("apikey", CipherSupabaseConfig.publishableKey)
            .header("Authorization", "Bearer $token").delete().build()
          http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
              throw CipherSupabaseException(response.code, response.body?.string().orEmpty())
            }
          }
        }
      }
    }
    backendPrefs(context).edit().remove("backup_last_at").remove("backup_size").apply()
  }

  /** Admin-granted supporter badges (collection: Boost/Star/Planet/Sun
   *  can be owned together, one featured), shown through the original
   *  badge UI. Separate from verified/official/admin flags. */
  suspend fun syncSupporterBadges(context: Context) {
    val rows = runCatching {
      JSONArray(rest(context, "GET",
        "/rest/v1/cipher_supporter_badges?select=user_id,badge,expires_at,featured,display_on_profile",
        null))
    }.getOrNull() ?: return
    withContext(Dispatchers.IO) {
      val byUser = mutableMapOf<String, MutableList<org.signal.core.models.badges.Badge>>()
      val seenUsers = mutableSetOf<String>()
      val myId = client(context).session?.userId
      for (i in 0 until rows.length()) {
        val row = rows.getJSONObject(i)
        val userId = row.optString("user_id"); if (userId.isBlank()) continue
        // Privacy: hidden badges are owner-only (RLS enforces this too);
        // never materialize another user's hidden badges locally.
        if (userId != myId && !row.optBoolean("display_on_profile", true)) continue
        seenUsers += userId
        val expires = row.optStringOrNull("expires_at")?.let { parseInstantMillis(it) }
        if (expires != null && expires <= System.currentTimeMillis()) continue
        val key = row.optString("badge")
        val name = when (key) {
          "boost" -> "Cipher Boost"; "planet" -> "Cipher Planet"
          "sun" -> "Cipher Sun"; else -> "Cipher Star"
        }
        // Exact original Boost/Star/Planet/Sun sprite artwork, cut by the
        // original BadgeSpriteTransformation in BadgeImageView.
        val badge = org.thoughtcrime.securesms.badges.Badges.cipherSupporterBadge(
          key = key,
          name = name,
          description = "{short_name} supports Cipher with a monthly donation. " +
            "Cipher by Flash Team has no advertisers or investors.",
          // Permanent badges must not read as expired (0 disabled the
          // Display toggle and Featured selector in the original UI).
          expirationTimestamp = expires ?: (System.currentTimeMillis() + 100L * 365 * 24 * 3600 * 1000),
          visible = row.optBoolean("display_on_profile", true)
        )
        val list = byUser.getOrPut(userId) { mutableListOf() }
        if (row.optBoolean("featured")) list.add(0, badge) else list.add(badge)
      }
      for (userId in seenUsers) {
        val recipient = Recipient.externalPush(ServiceId.ACI.parseOrThrow(userId))
        val badges = byUser[userId] ?: emptyList()
        runCatching { SignalDatabase.recipients.setBadges(recipient.id, badges) }
        if (recipient.isSelf) {
          runCatching {
            SignalStore.inAppPayments.setDisplayBadgesOnProfile(
              badges.any { it.visible })
          }
        }
        runCatching { recipient.live().refresh() }
      }
      // Clear stale cached badges for anyone no longer returned (display
      // turned off, revoked, or expired) so hiding propagates everywhere.
      runCatching {
        SignalDatabase.recipients.getAll().use { iterator ->
          while (iterator.hasNext()) {
            val record = iterator.next()
            if (record.badges.isEmpty()) continue
            val aci = record.aci?.toString() ?: continue
            if (aci !in seenUsers) {
              runCatching { SignalDatabase.recipients.setBadges(record.id, emptyList()) }
              runCatching { Recipient.resolved(record.id).live().refresh() }
            }
          }
        }
      }
    }
  }

  /** Owner toggles whether their supporter badges show on their profile. */
  suspend fun setBadgeDisplay(context: Context, display: Boolean) {
    rest(context, "POST", "/rest/v1/rpc/cipher_set_badge_display",
      JSONObject().put("p_display", display).toString())
  }

  /** Owner picks which owned badge is featured on their profile. */
  suspend fun setFeaturedBadge(context: Context, badgeKey: String) {
    rest(context, "POST", "/rest/v1/rpc/cipher_set_featured_badge",
      JSONObject().put("p_badge", badgeKey).toString())
  }

  // ------------------------------------------- gaps part 2 (6,7,9,10)
  // Genuine foundations only; nothing here fakes TURN/SFU media, a
  // WebAuthn ceremony, or a payment checkout.

  /** 6 Calls: ICE config from Cipher's server. STUN only until a TURN
   *  server + credentials exist (turn_configured=false in the reply). */
  suspend fun callIceServers(context: Context): JSONObject =
    JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_call_ice_servers", "{}"))

  @JvmStatic
  fun callIceServersBlocking(context: Context): JSONObject =
    runBlocking { callIceServers(context) }

  /** 6 Calls: send one 1:1 WebRTC signaling message (ring/offer/answer/
   *  ice/accept/decline/busy/hangup) through Cipher's Supabase. Server
   *  enforces participants-only visibility, blocks and bans. Media still
   *  needs TURN for NAT relay and an SFU for group calls. */
  suspend fun sendCallSignal(context: Context, toUserId: String, callId: String, kind: String, payload: JSONObject): String =
    rest(context, "POST", "/rest/v1/rpc/cipher_call_signal",
      JSONObject().put("p_to", toUserId).put("p_call_id", callId)
        .put("p_kind", kind).put("p_payload", payload).toString()).trim().trim('"')

  /** 6 Calls: fetch unexpired signaling rows addressed to this account. */
  suspend fun fetchCallSignals(context: Context): JSONArray =
    JSONArray(rest(context, "GET",
      "/rest/v1/cipher_call_signals?select=id,call_id,from_user,kind,payload,created_at&order=created_at.asc", null))

  /** 6 Calls: ack dispatched signaling rows; the server RPC deletes
   *  only rows addressed to this account (migration 202612180009). */
  suspend fun ackCallSignals(context: Context, ids: List<String>) {
    if (ids.isEmpty()) return
    rest(context, "POST", "/rest/v1/rpc/cipher_call_signal_ack",
      JSONObject().put("p_ids", JSONArray(ids)).toString())
  }

  /** 6 Calls: created_at of a signaling row as epoch millis, 0 when
   *  absent so the caller can fall back to now. */
  fun parseCallSignalMillis(value: String?): Long =
    if (value.isNullOrBlank()) 0L else parseInstantMillis(value)

  /** Linked devices: this (new) device creates a 5-minute pairing with
   *  its own identity/signed/kyber/one-time prekey public bundle. Private
   *  keys stay in the local protocol store. The QR to show encodes
   *  cipher://linkdevice?pairing_id=..&code=... and is scanned on the
   *  primary in the original Linked devices screen. */
  suspend fun createLinkPairing(context: Context, deviceName: String): JSONObject {
    val account = SignalStore.account
    account.generateAciIdentityKeyIfNecessary()
    if (account.registrationId == 0) {
      account.registrationId = SecureRandom().nextInt(16380) + 1
    }
    val identity = account.aciIdentityKey
    val store = AppDependencies.protocolStore.aci()
    val prefs = context.getSharedPreferences("cipher_backend", Context.MODE_PRIVATE)
    val signedId = SecureRandom().nextInt(1_000_000) + 1
    val signedPair = ECKeyPair.generate()
    val signedSig = identity.privateKey.calculateSignature(signedPair.publicKey.serialize())
    store.storeSignedPreKey(signedId,
      SignedPreKeyRecord(signedId, System.currentTimeMillis(), signedPair, signedSig))
    val kyberId = SecureRandom().nextInt(1_000_000) + 1
    val kyberPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
    val kyberSig = identity.privateKey.calculateSignature(kyberPair.publicKey.serialize())
    store.storeKyberPreKey(kyberId,
      KyberPreKeyRecord(kyberId, System.currentTimeMillis(), kyberPair, kyberSig))
    val oneTime = JSONArray()
    repeat(50) {
      val id = SecureRandom().nextInt(1_000_000) + 1
      val pair = ECKeyPair.generate()
      store.storePreKey(id, PreKeyRecord(id, pair))
      oneTime.put(JSONObject().put("prekey_id", id)
        .put("public_key", b64(pair.publicKey.serialize())))
    }
    prefs.edit().putInt("signed_prekey_id", signedId)
      .putInt("kyber_prekey_id", kyberId).commit()
    val bundle = JSONObject()
      .put("registration_id", account.registrationId)
      .put("identity_key_public", b64(identity.publicKey.serialize()))
      .put("signed_prekey_id", signedId)
      .put("signed_prekey_public", b64(signedPair.publicKey.serialize()))
      .put("signed_prekey_signature", b64(signedSig))
      .put("kyber_prekey_id", kyberId)
      .put("kyber_prekey_public", b64(kyberPair.publicKey.serialize()))
      .put("kyber_prekey_signature", b64(kyberSig))
      .put("one_time_prekeys", oneTime)
    val result = JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_create_link_pairing",
      JSONObject().put("p_name", deviceName).put("p_bundle", bundle).toString()))
    result.put("qr_uri",
      "cipher://linkdevice?pairing_id=${result.optString("pairing_id")}&code=${result.optString("code")}")
    prefs.edit()
      .putString("link_pairing_id", result.optString("pairing_id"))
      .putString("link_pairing_code", result.optString("code"))
      .putLong("link_pairing_expires_at", System.currentTimeMillis() + 4 * 60_000)
      .commit()
    return result
  }

  /** QR uri for this device while it waits for primary approval, creating
   *  a fresh pairing when the stored one expired. Null when not pending. */
  suspend fun pendingLinkQrUri(context: Context): String? {
    if (!isPendingLink(context)) return null
    val prefs = context.getSharedPreferences("cipher_backend", Context.MODE_PRIVATE)
    val pairingId = prefs.getString("link_pairing_id", null)
    val code = prefs.getString("link_pairing_code", null)
    if (!pairingId.isNullOrBlank() && !code.isNullOrBlank() &&
      System.currentTimeMillis() < prefs.getLong("link_pairing_expires_at", 0L)) {
      return "cipher://linkdevice?pairing_id=$pairingId&code=$code"
    }
    val name = android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "Cipher device"
    return createLinkPairing(context, name).optString("qr_uri").ifBlank { null }
  }

  /** Poll pairing approval. On approval this device adopts its allocated
   *  device_id, publishes/replenishes under it, and history sync starts
   *  through the normal mirror + per-device resend flow. */
  suspend fun pollLinkPairing(context: Context): Boolean {
    val prefs = context.getSharedPreferences("cipher_backend", Context.MODE_PRIVATE)
    val pairingId = prefs.getString("link_pairing_id", null) ?: return false
    val code = prefs.getString("link_pairing_code", null) ?: return false
    val status = JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_link_pairing_status",
      JSONObject().put("p_pairing_id", pairingId).put("p_code", code).toString()))
    if (status.optString("status") != "active") return false
    val deviceId = status.optInt("device_id", 0)
    if (deviceId <= PRIMARY_DEVICE_ID) return false
    setMyDeviceId(context, deviceId)
    prefs.edit().remove("pending_link_for").remove("link_pairing_id")
      .remove("link_pairing_code").remove("link_pairing_expires_at")
      .putString("published_for", client(context).session?.userId).commit()
    runCatching { provision(context, null, null) }
    runCatching { syncProfile(context, force = true) }
    return true
  }

  /** 7 Linked devices: primary approves a scanned pairing QR. */
  suspend fun approveLinkPairing(context: Context, pairingId: String, code: String): JSONObject =
    JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_approve_link_pairing",
      JSONObject().put("p_pairing_id", pairingId).put("p_code", code).toString()))

  suspend fun listLinkedDevices(context: Context): JSONArray =
    JSONArray(rest(context, "POST", "/rest/v1/rpc/cipher_list_linked_devices", "{}"))

  suspend fun revokeLinkedDevice(context: Context, legacyId: Int): Boolean =
    rest(context, "POST", "/rest/v1/rpc/cipher_revoke_linked_device",
      JSONObject().put("p_legacy_id", legacyId).toString()).trim() == "true"

  suspend fun renameLinkedDevice(context: Context, legacyId: Int, name: String): Boolean =
    rest(context, "POST", "/rest/v1/rpc/cipher_rename_linked_device",
      JSONObject().put("p_legacy_id", legacyId).put("p_name", name).toString()).trim() == "true"

  /** 9 Passkeys: scaffolding status only (configured=false until the
   *  assetlinks domain, stable signing and a WebAuthn verifier exist). */
  suspend fun passkeyStatus(context: Context): JSONObject =
    JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_passkey_status", "{}"))

  /** 10 Payments: status only (provider_configured=false; Paid backup
   *  remains admin-granted until a real provider is connected). */
  suspend fun billingStatus(context: Context): JSONObject =
    JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_billing_status", "{}"))

  /** 10 Kashier/PayPal: create a payment order (server-priced, idempotent). */
  suspend fun createPaymentOrder(context: Context, sku: String, provider: String): JSONObject =
    JSONObject(rest(context, "POST", "/rest/v1/rpc/cipher_create_payment_order",
      JSONObject().put("p_sku", sku).put("p_provider", provider)
        .put("p_idempotency_key", java.util.UUID.randomUUID().toString()).toString()))

  /** 10 Kashier/PayPal: ask the cipher-payments Edge Function for a
   *  hosted checkout URL. Throws provider_not_configured until the
   *  owner's Kashier/PayPal secrets are set on the function; activation
   *  only ever happens server-side after verified webhook/capture. */
  suspend fun startPaymentCheckout(context: Context, sku: String, provider: String = "kashier"): String {
    val order = createPaymentOrder(context, sku, provider)
    return withSessionRetry(context) { token ->
      withContext(Dispatchers.IO) {
        val request = Request.Builder()
          .url("${CipherSupabaseConfig.url}/functions/v1/cipher-payments/checkout")
          .header("apikey", CipherSupabaseConfig.publishableKey)
          .header("Authorization", "Bearer $token")
          .header("Content-Type", "application/json")
          .post(JSONObject().put("order_id", order.getString("id")).toString()
            .toRequestBody(jsonType))
          .build()
        http.newCall(request).execute().use { response ->
          val text = response.body?.string().orEmpty()
          if (!response.isSuccessful) throw CipherSupabaseException(response.code, text)
          JSONObject(text).getString("checkout_url")
        }
      }
    }
  }

  /** Original Paid-backup entry point: opens Kashier hosted checkout in
   *  the browser. onDone(false) when Kashier/prices are not configured
   *  yet (nothing is faked, admin grants keep working). */
  @JvmStatic
  fun startPaidBackupCheckoutAsync(context: Context, onDone: (Boolean) -> Unit) {
    Thread {
      val ok = runCatching {
        val url = runBlocking { startPaymentCheckout(context, "paid_backup_30d", "kashier") }
        val intent = android.content.Intent(
          android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
          .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
      }.getOrDefault(false)
      onDone(ok)
    }.start()
  }
}
