package org.thoughtcrime.securesms.supabase

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.signal.core.models.ServiceId
import org.signal.core.util.logging.Log
import org.signal.core.util.orNull
import org.signal.ringrtc.CallId
import org.thoughtcrime.securesms.database.model.IdentityRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.RecipientIds
import org.thoughtcrime.securesms.ringrtc.RemotePeer
import org.thoughtcrime.securesms.service.webrtc.WebRtcData
import org.whispersystems.signalservice.api.messages.calls.HangupMessage
import org.whispersystems.signalservice.api.messages.calls.OfferMessage
import org.whispersystems.signalservice.api.messages.calls.SignalServiceCallMessage
import java.util.UUID
import java.util.concurrent.Executors

/**
 * 1:1 call media wiring for Cipher accounts (8.38.6).
 *
 * The original RingRTC call UI / state machine is untouched. Only the
 * transport changes: where Signal would send a SignalServiceCallMessage
 * through its own servers, Cipher serializes the same offer / answer /
 * ICE / hangup / busy / opaque payloads into cipher_call_signals on
 * Cipher's Supabase, and incoming rows are dispatched into the exact
 * same SignalCallManager entry points CallMessageProcessor uses for
 * Signal envelopes. Audio/video media itself is peer-to-peer WebRTC
 * (RingRTC) using the ICE servers from cipher_call_ice_servers: STUN
 * today, TURN relay automatically once credentials are configured
 * server-side (no app update needed).
 *
 * Latency: incoming signals ride the existing Supabase Realtime
 * websocket (postgres_changes on cipher_call_signals, participants-only
 * RLS) and are fetched+dispatched immediately on the event; a short
 * poll burst only covers the seconds while a call is being set up in
 * case the socket is reconnecting, and the 10s notification loop is a
 * last-resort catch-up. All network + dispatch work runs on a single
 * background thread, in created_at order, never on the UI thread.
 * Every signal is crash-guarded: one malformed row is acked and
 * dropped, it can never take the call (or the app) down.
 */
object CipherCallSignaling {

  private val TAG = Log.tag(CipherCallSignaling::class.java)

  /** Serial lane: offer must dispatch before its ICE candidates. */
  private val executor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "cipher-call-signaling").apply { isDaemon = true }
  }

  @Volatile private var fetchQueued = false
  @Volatile private var pollBurstUntilMs = 0L
  @Volatile private var pollBurstRunning = false

  private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
  private fun unb64(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)

  /** Deterministic grouping id per sender+ring call; the payload's
   *  ring_id (the RingRTC CallId) is authoritative on receipt. */
  private fun callUuid(myUserId: String, ringId: Long): String =
    UUID.nameUUIDFromBytes("cipher-call:$myUserId:$ringId".toByteArray(Charsets.UTF_8)).toString()

  // ---------------------------------------------------------- outgoing

  /**
   * Send one original call message through Cipher signaling.
   * Runs entirely on the signaling thread; callbacks fire there too.
   */
  @JvmStatic
  fun sendCallMessageAsync(
    context: Context,
    toUserId: String,
    callMessage: SignalServiceCallMessage,
    onSuccess: Runnable,
    onFailure: Runnable
  ) {
    val appContext = context.applicationContext
    executor.execute {
      val ok = runCatching {
        val myUserId = SignalStore.account.aci?.rawUuid?.toString()
          ?: error("no Cipher account")
        val (kind, ringId, payload) = encode(callMessage)
        runBlocking {
          CipherBackend.sendCallSignal(appContext, toUserId, callUuid(myUserId, ringId), kind, payload)
        }
        // Answer/ICE for our own outgoing call must not wait on a
        // reconnecting socket: burst-poll while setup is in flight.
        if (kind == "offer" || kind == "answer") startPollBurst(appContext)
        true
      }.getOrElse {
        Log.w(TAG, "Cipher call signal send failed", it)
        false
      }
      runCatching { if (ok) onSuccess.run() else onFailure.run() }
    }
  }

  /** Opaque RingRTC message to one peer (group-call control plane). */
  @JvmStatic
  fun sendOpaqueAsync(context: Context, toUserId: String, message: ByteArray, handleImmediately: Boolean) {
    val appContext = context.applicationContext
    executor.execute {
      runCatching {
        val myUserId = SignalStore.account.aci?.rawUuid?.toString() ?: error("no Cipher account")
        val payload = JSONObject()
          .put("v", 1)
          .put("opaque_b64", b64(message))
          .put("urgency", if (handleImmediately) "handle_immediately" else "droppable")
          .put("source_device", SignalStore.account.deviceId)
        runBlocking {
          CipherBackend.sendCallSignal(
            appContext, toUserId,
            UUID.nameUUIDFromBytes("cipher-opaque:$myUserId:${System.nanoTime()}".toByteArray(Charsets.UTF_8)).toString(),
            "opaque", payload
          )
        }
      }.onFailure { Log.w(TAG, "Cipher opaque call signal failed", it) }
    }
  }

  private fun encode(callMessage: SignalServiceCallMessage): Triple<String, Long, JSONObject> {
    val payload = JSONObject().put("v", 1)
      .put("source_device", SignalStore.account.deviceId)
    callMessage.destinationDeviceId.ifPresent { payload.put("dest_device", it) }
    return when {
      callMessage.offerMessage.isPresent -> {
        val offer = callMessage.offerMessage.get()
        payload.put("ring_id", offer.id.toString())
          .put("offer_type", offer.type.code)
          .put("opaque_b64", b64(offer.opaque))
        Triple("offer", offer.id, payload)
      }
      callMessage.answerMessage.isPresent -> {
        val answer = callMessage.answerMessage.get()
        payload.put("ring_id", answer.id.toString())
          .put("opaque_b64", b64(answer.opaque))
        Triple("answer", answer.id, payload)
      }
      callMessage.iceUpdateMessages.isPresent -> {
        val updates = callMessage.iceUpdateMessages.get()
        val ringId = updates.firstOrNull()?.id ?: -1L
        val candidates = JSONArray()
        updates.forEach { candidates.put(b64(it.opaque)) }
        payload.put("ring_id", ringId.toString()).put("ice_b64", candidates)
        Triple("ice", ringId, payload)
      }
      callMessage.hangupMessage.isPresent -> {
        val hangup = callMessage.hangupMessage.get()
        payload.put("ring_id", hangup.id.toString())
          .put("hangup_type", hangup.type.code)
          .put("device_id", hangup.deviceId)
        // Decline is a hangup type in RingRTC; the server kind stays
        // hangup so the peer's original state machine ends the ring.
        Triple("hangup", hangup.id, payload)
      }
      callMessage.busyMessage.isPresent -> {
        val busy = callMessage.busyMessage.get()
        payload.put("ring_id", busy.id.toString())
        Triple("busy", busy.id, payload)
      }
      callMessage.opaqueMessage.isPresent -> {
        val opaque = callMessage.opaqueMessage.get()
        payload.put("opaque_b64", b64(opaque.opaque))
          .put("urgency", opaque.urgency.name.lowercase())
        Triple("opaque", -1L, payload)
      }
      else -> error("empty call message")
    }
  }

  // ---------------------------------------------------------- incoming

  /** Realtime event / catch-up entry point. Coalesced, background only. */
  @JvmStatic
  fun fetchAndDispatchAsync(context: Context) {
    val appContext = context.applicationContext
    synchronized(this) {
      if (fetchQueued) return
      fetchQueued = true
    }
    executor.execute {
      synchronized(this) { fetchQueued = false }
      runCatching { runBlocking { fetchAndDispatch(appContext) } }
        .onFailure { Log.w(TAG, "Cipher call signal fetch failed", it) }
    }
  }

  /**
   * Short 1.2s poll burst for call setup only (offer sent/received).
   * Realtime is the primary path; this covers a socket reconnect so
   * answer/ICE never wait for the 10s loop. Stops on its own.
   */
  @JvmStatic
  fun startPollBurst(context: Context) {
    val appContext = context.applicationContext
    pollBurstUntilMs = System.currentTimeMillis() + 90_000
    synchronized(this) {
      if (pollBurstRunning) return
      pollBurstRunning = true
    }
    Thread {
      try {
        while (System.currentTimeMillis() < pollBurstUntilMs) {
          fetchAndDispatchAsync(appContext)
          Thread.sleep(1_200)
        }
      } catch (_: InterruptedException) {
        // burst over
      } finally {
        synchronized(this) { pollBurstRunning = false }
      }
    }.apply { isDaemon = true; name = "cipher-call-poll-burst" }.start()
  }

  private suspend fun fetchAndDispatch(context: Context) {
    if (!CipherMode.isCipherAccount()) return
    val rows = CipherBackend.fetchCallSignals(context)
    if (rows.length() == 0) return
    val prefs = context.getSharedPreferences("cipher_call_signals", Context.MODE_PRIVATE)
    val seen = (prefs.getStringSet("seen", emptySet()) ?: emptySet()).toMutableSet()
    val ackIds = mutableListOf<String>()
    var sawOffer = false
    for (i in 0 until rows.length()) {
      val row = rows.optJSONObject(i) ?: continue
      val id = row.optString("id")
      if (id.isBlank()) continue
      ackIds.add(id)
      if (!seen.add(id)) continue // duplicate realtime+poll delivery
      // One bad row must never crash or block the rest of the call.
      runCatching {
        if (dispatch(context, row)) sawOffer = true
      }.onFailure { Log.w(TAG, "Dropping malformed call signal $id", it) }
    }
    // Bound the dedupe set; acked rows are deleted server-side anyway.
    val bounded = if (seen.size > 400) seen.toList().takeLast(200).toSet() else seen
    prefs.edit().putStringSet("seen", bounded).apply()
    if (ackIds.isNotEmpty()) {
      runCatching { CipherBackend.ackCallSignals(context, ackIds) }
        .onFailure { Log.w(TAG, "Call signal ack failed (rows expire server-side)", it) }
    }
    if (sawOffer) startPollBurst(context)
  }

  /** Returns true when an offer was dispatched (ringing starts). */
  private fun dispatch(context: Context, row: JSONObject): Boolean {
    val fromUser = row.optString("from_user")
    val kind = row.optString("kind")
    val payload = row.optJSONObject("payload") ?: JSONObject()
    if (fromUser.isBlank()) return false
    val senderAci = ServiceId.ACI.parseOrThrow(fromUser)
    val senderRecipientId = RecipientIds.from(senderAci)
    val sourceDevice = payload.optInt("source_device", SignalStore.account.deviceId)
    val ringId = payload.optString("ring_id").toLongOrNull() ?: -1L
    val manager = AppDependencies.signalCallManager
    val identityKey = runCatching {
      AppDependencies.protocolStore.aci().identities()
        .getIdentityRecord(senderRecipientId)
        .map { (_, key): IdentityRecord -> key.serialize() }.orNull()
    }.getOrNull()

    when (kind) {
      "offer", "ring" -> {
        val opaque = payload.optString("opaque_b64").takeIf { it.isNotBlank() } ?: return false
        if (ringId == -1L) return false
        val offerType = runCatching {
          OfferMessage.Type.fromCode(payload.optString("offer_type", "audio_call"))
        }.getOrDefault(OfferMessage.Type.AUDIO_CALL)
        val myAci = SignalStore.account.aci ?: return false
        val createdMs = CipherBackend.parseCallSignalMillis(row.optString("created_at"))
        manager.receivedOffer(
          WebRtcData.CallMetadata(RemotePeer(senderRecipientId, CallId(ringId)), sourceDevice),
          WebRtcData.OfferMetadata(unb64(opaque), offerType),
          WebRtcData.ReceivedOfferMetadata(
            myAci, identityKey,
            if (createdMs > 0) createdMs else System.currentTimeMillis(),
            System.currentTimeMillis()
          )
        )
        return true
      }
      "answer", "accept" -> {
        val opaque = payload.optString("opaque_b64").takeIf { it.isNotBlank() } ?: return false
        if (ringId == -1L) return false
        manager.receivedAnswer(
          WebRtcData.CallMetadata(RemotePeer(senderRecipientId, CallId(ringId)), sourceDevice),
          WebRtcData.AnswerMetadata(unb64(opaque)),
          // RingRTC verifies against the stored identity; a missing
          // record fails closed in the original state machine.
          WebRtcData.ReceivedAnswerMetadata(identityKey ?: ByteArray(0))
        )
      }
      "ice" -> {
        if (ringId == -1L) return false
        val arr = payload.optJSONArray("ice_b64") ?: return false
        val candidates = mutableListOf<ByteArray>()
        for (i in 0 until arr.length()) {
          arr.optString(i).takeIf { it.isNotBlank() }?.let { candidates.add(unb64(it)) }
        }
        if (candidates.isEmpty()) return false
        manager.receivedIceCandidates(
          WebRtcData.CallMetadata(RemotePeer(senderRecipientId, CallId(ringId)), sourceDevice),
          candidates
        )
      }
      "hangup", "decline" -> {
        if (ringId == -1L) return false
        val type = if (kind == "decline") HangupMessage.Type.DECLINED else runCatching {
          HangupMessage.Type.fromCode(payload.optString("hangup_type", "normal"))
        }.getOrDefault(HangupMessage.Type.NORMAL)
        manager.receivedCallHangup(
          WebRtcData.CallMetadata(RemotePeer(senderRecipientId, CallId(ringId)), sourceDevice),
          WebRtcData.HangupMetadata(type, payload.optInt("device_id", sourceDevice))
        )
      }
      "busy" -> {
        if (ringId == -1L) return false
        manager.receivedCallBusy(
          WebRtcData.CallMetadata(RemotePeer(senderRecipientId, CallId(ringId)), sourceDevice)
        )
      }
      "opaque" -> {
        val opaque = payload.optString("opaque_b64").takeIf { it.isNotBlank() } ?: return false
        manager.receivedOpaqueMessage(
          WebRtcData.OpaqueMessageMetadata(senderAci.rawUuid, unb64(opaque), sourceDevice, 0)
        )
      }
      else -> Log.w(TAG, "Ignoring unknown call signal kind: $kind")
    }
    return false
  }
}
