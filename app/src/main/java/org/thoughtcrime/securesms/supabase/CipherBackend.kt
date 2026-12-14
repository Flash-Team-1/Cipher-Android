package org.thoughtcrime.securesms.supabase

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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
import org.thoughtcrime.securesms.profiles.ProfileName
import org.thoughtcrime.securesms.recipients.Recipient
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cipher account + messaging layer on the owner's Supabase project.
 * Signal protocol (libsignal) does end-to-end encryption on device;
 * Supabase only stores ciphertext, public keys and encrypted attachments.
 */
object CipherBackend {
  const val DEVICE_ID = 1
  private val http = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
  private val jsonType = "application/json; charset=utf-8".toMediaType()

  fun client(context: Context) = CipherSupabaseClient(context)

  private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
  private fun unb64(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)

  // ------------------------------------------------------------ provisioning

  /**
   * After Supabase email sign-in: create local Signal identity (if needed),
   * mark the app registered locally so the full Cipher/Signal UI opens, and
   * publish device + signed/kyber/one-time prekeys to Supabase.
   */
  suspend fun provision(context: Context, username: String?, displayName: String?) {
    val client = client(context)
    val session = client.session ?: throw IllegalStateException("Not signed in")
    val account = SignalStore.account
    account.generateAciIdentityKeyIfNecessary()
    account.generatePniIdentityKeyIfNecessary()
    if (account.registrationId == 0) account.registrationId = SecureRandom().nextInt(16380) + 1
    if (account.pniRegistrationId == 0) account.pniRegistrationId = SecureRandom().nextInt(16380) + 1
    account.deviceId = DEVICE_ID
    runCatching { account.setAci(ServiceId.ACI.parseOrThrow(session.userId)) }
    SignalStore.registration.hasPromptedPushRegistration = true
    runCatching { SignalStore.registration.markRegistrationComplete() }
    if (!account.isRegistered) account.setRegistered(true)

    if (!username.isNullOrBlank() || !displayName.isNullOrBlank()) {
      runCatching { client.upsertProfile(username?.trim()?.lowercase(), displayName?.trim(), null) }
    }

    // Provision local self so the real main UI (ConversationList/settings/
    // profile) opens with the Cipher profile instead of an empty Signal one.
    runCatching {
      val profile = myProfile(context)
      val display = displayName?.trim()?.ifBlank { null }
        ?: profile?.optString("display_name")?.ifBlank { null }
        ?: profile?.optString("username")?.ifBlank { null }
        ?: username?.trim()?.ifBlank { null }
      val selfId = Recipient.self().id
      if (!display.isNullOrBlank()) {
        SignalDatabase.recipients.setProfileName(selfId, ProfileName.fromParts(display, ""))
      }
      profile?.optString("about")?.ifBlank { null }?.let {
        runCatching { SignalDatabase.recipients.setAbout(selfId, it, null) }
      }
      context.getSharedPreferences("cipher_backend", Context.MODE_PRIVATE).edit()
        .putBoolean("is_official", profile?.optBoolean("is_official") == true)
        .putBoolean("is_verified", profile?.optBoolean("is_verified") == true)
        .putString("cipher_username", profile?.optString("username"))
        .apply()
    }

    val prefs = context.getSharedPreferences("cipher_backend", Context.MODE_PRIVATE)
    val identity = account.aciIdentityKey
    val store = AppDependencies.protocolStore.aci()
    val signedId = prefs.getInt("signed_prekey_id", 0)
    val kyberId = prefs.getInt("kyber_prekey_id", 0)
    val alreadyPublishedFor = prefs.getString("published_for", null)
    if (alreadyPublishedFor == session.userId && signedId != 0 && kyberId != 0) return

    val newSignedId = SecureRandom().nextInt(1_000_000) + 1
    val signedPair = ECKeyPair.generate()
    val signedSig = identity.privateKey.calculateSignature(signedPair.publicKey.serialize())
    store.storeSignedPreKey(newSignedId, SignedPreKeyRecord(newSignedId, System.currentTimeMillis(), signedPair, signedSig))

    val newKyberId = SecureRandom().nextInt(1_000_000) + 1
    val kyberPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
    val kyberSig = identity.privateKey.calculateSignature(kyberPair.publicKey.serialize())
    store.storeKyberPreKey(newKyberId, KyberPreKeyRecord(newKyberId, System.currentTimeMillis(), kyberPair, kyberSig))

    val deviceRow = JSONObject()
      .put("user_id", session.userId).put("device_id", DEVICE_ID)
      .put("registration_id", account.registrationId)
      .put("identity_key_public", b64(identity.publicKey.serialize()))
      .put("signed_prekey_id", newSignedId)
      .put("signed_prekey_public", b64(signedPair.publicKey.serialize()))
      .put("signed_prekey_signature", b64(signedSig))
      .put("kyber_prekey_id", newKyberId)
      .put("kyber_prekey_public", b64(kyberPair.publicKey.serialize()))
      .put("kyber_prekey_signature", b64(kyberSig))
    val devices = rest(context, "POST", "/rest/v1/cipher_devices?on_conflict=user_id,device_id",
      JSONArray().put(deviceRow).toString(), "resolution=merge-duplicates,return=representation")
    val deviceRef = JSONArray(devices).getJSONObject(0).getString("id")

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
    prefs.edit().putInt("signed_prekey_id", newSignedId).putInt("kyber_prekey_id", newKyberId)
      .putString("published_for", session.userId).apply()
  }

  // ------------------------------------------------------------------- REST

  suspend fun rest(context: Context, method: String, path: String, body: String?, prefer: String? = null): String {
    val client = client(context)
    val token = try { client.refreshSession().accessToken } catch (e: Exception) {
      client.session?.accessToken ?: throw IllegalStateException("Not signed in")
    }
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
    val text = rest(context, "GET",
      "/rest/v1/cipher_profiles?username=eq.$clean&select=user_id,username,display_name,about,avatar_path,is_official,is_verified,is_banned", null)
    val arr = JSONArray(text)
    return if (arr.length() > 0) arr.getJSONObject(0) else null
  }

  suspend fun myProfile(context: Context): JSONObject? {
    val uid = client(context).session?.userId ?: return null
    val arr = JSONArray(rest(context, "GET",
      "/rest/v1/cipher_profiles?user_id=eq.$uid&select=user_id,username,display_name,about,avatar_path,is_official,is_verified,is_banned", null))
    return if (arr.length() > 0) arr.getJSONObject(0) else null
  }

  /** Update own Cipher profile (display name + about). Username/badges are server-controlled. */
  suspend fun updateMyProfile(context: Context, displayName: String, about: String) {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    val body = JSONObject().put("display_name", displayName.trim()).put("about", about.trim())
    rest(context, "PATCH", "/rest/v1/cipher_profiles?user_id=eq.$uid", body.toString(), "return=minimal")
    nameCache.remove(uid)
  }

  data class Conversation(val id: String, val kind: String, val title: String, val memberIds: List<String>, val readOnly: Boolean = false)

  suspend fun listConversations(context: Context): List<Conversation> {
    val uid = client(context).session?.userId ?: return emptyList()
    val mine = JSONArray(rest(context, "GET",
      "/rest/v1/cipher_conversation_members?user_id=eq.$uid&select=conversation_id", null))
    val result = mutableListOf<Conversation>()
    for (i in 0 until mine.length()) {
      val cid = mine.getJSONObject(i).getString("conversation_id")
      val conv = JSONArray(rest(context, "GET",
        "/rest/v1/cipher_conversations?id=eq.$cid&select=id,kind,title", null))
      if (conv.length() == 0) continue
      val members = JSONArray(rest(context, "GET",
        "/rest/v1/cipher_conversation_members?conversation_id=eq.$cid&select=user_id", null))
      val ids = (0 until members.length()).map { members.getJSONObject(it).getString("user_id") }
      val kind = conv.getJSONObject(0).optString("kind", "direct")
      var title = conv.getJSONObject(0).optString("title", "")
      if (title.isBlank()) {
        val others = ids.filter { it != uid }
        title = others.map { profileName(context, it) }.joinToString(", ").ifBlank { "Cipher" }
      }
      val officialIds = runCatching {
        val arr = JSONArray(rest(context, "GET",
          "/rest/v1/cipher_profiles?is_official=eq.true&select=user_id", null))
        (0 until arr.length()).map { arr.getJSONObject(it).getString("user_id") }.toSet()
      }.getOrDefault(emptySet())
      val readOnly = ids.any { it in officialIds && it != uid }
      if (readOnly && !title.contains("رسمي")) title = "$title ✓ رسمي"
      result.add(Conversation(cid, kind, title, ids, readOnly))
    }
    return result
  }

  private val nameCache = mutableMapOf<String, String>()
  suspend fun profileName(context: Context, userId: String): String {
    nameCache[userId]?.let { return it }
    val arr = runCatching {
      JSONArray(rest(context, "GET",
        "/rest/v1/cipher_profiles?user_id=eq.$userId&select=username,display_name,is_official,is_verified", null))
    }.getOrNull()
    val name = if (arr != null && arr.length() > 0) {
      val o = arr.getJSONObject(0)
      val base = o.optString("display_name").ifBlank { o.optString("username").ifBlank { userId.take(8) } }
      when { o.optBoolean("is_official") -> "$base ✓ رسمي"; o.optBoolean("is_verified") -> "$base ✓ موثق"; else -> base }
    } else userId.take(8)
    nameCache[userId] = name
    return name
  }

  suspend fun directConversation(context: Context, peerId: String): String {
    val text = rest(context, "POST", "/rest/v1/rpc/cipher_direct_conversation",
      JSONObject().put("p_peer_id", peerId).toString())
    return text.trim().trim('"')
  }

  suspend fun createGroup(context: Context, title: String, memberIds: List<String>): String {
    val text = rest(context, "POST", "/rest/v1/rpc/cipher_create_conversation",
      JSONObject().put("p_kind", "group").put("p_title", title)
        .put("p_member_ids", JSONArray(memberIds)).toString())
    return text.trim().trim('"')
  }

  // -------------------------------------------------------------- messaging

  private fun localAddress(context: Context): SignalProtocolAddress {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    return SignalProtocolAddress(uid, DEVICE_ID)
  }

  private suspend fun ensureSession(context: Context, peerId: String) {
    val store = AppDependencies.protocolStore.aci()
    val remote = SignalProtocolAddress(peerId, DEVICE_ID)
    if (store.containsSession(remote)) return
    val bundleJson = client(context).claimPreKeyBundle(peerId, DEVICE_ID)
    val device = bundleJson.optJSONObject("device")
      ?: throw IllegalStateException("الطرف التاني لسه ما سجلش جهازه على Cipher")
    val oneTime = bundleJson.optJSONObject("one_time_prekey")
    val kyberPublic = device.optString("kyber_prekey_public")
    if (kyberPublic.isBlank()) throw IllegalStateException("جهاز الطرف التاني محتاج يفتح التطبيق مرة عشان ينشر مفاتيحه")
    val bundle = PreKeyBundle(
      device.getInt("registration_id"), DEVICE_ID,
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
  }

  private suspend fun encryptFor(context: Context, peerId: String, plaintext: String): JSONObject {
    ensureSession(context, peerId)
    val store = AppDependencies.protocolStore.aci()
    val cipher = SessionCipher(store, localAddress(context), SignalProtocolAddress(peerId, DEVICE_ID))
    val message = cipher.encrypt(plaintext.toByteArray(Charsets.UTF_8))
    return JSONObject()
      .put("type", if (message.type == CiphertextMessage.PREKEY_TYPE) "prekey" else "whisper")
      .put("body", b64(message.serialize()))
  }

  /** Encrypts per-recipient (pairwise Signal sessions) and stores ciphertext only. */
  suspend fun sendMessage(context: Context, conversation: Conversation, plaintext: String, kind: String = "text") {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    val envelopes = JSONObject()
    for (member in conversation.memberIds.filter { it != uid }) {
      envelopes.put(member, encryptFor(context, member, plaintext))
    }
    val clientMessageId = UUID.randomUUID().toString()
    val row = JSONObject()
      .put("conversation_id", conversation.id).put("sender_id", uid)
      .put("sender_device_id", DEVICE_ID).put("client_message_id", clientMessageId)
      .put("ciphertext", b64(envelopes.toString().toByteArray(Charsets.UTF_8)))
      .put("protocol_version", 2).put("kind", kind)
    val inserted = JSONArray(rest(context, "POST", "/rest/v1/cipher_messages",
      JSONArray().put(row).toString(), "return=representation"))
    val messageId = inserted.getJSONObject(0).getString("id")
    cachePlaintext(context, messageId, plaintext)
  }

  data class ChatMessage(val id: String, val senderId: String, val text: String, val mine: Boolean, val sentAt: String)

  suspend fun fetchMessages(context: Context, conversation: Conversation): List<ChatMessage> {
    val uid = client(context).session?.userId ?: return emptyList()
    val arr = JSONArray(rest(context, "GET",
      "/rest/v1/cipher_messages?conversation_id=eq.${conversation.id}&select=id,sender_id,ciphertext,sent_at,kind&order=sent_at.asc&limit=200", null))
    val out = mutableListOf<ChatMessage>()
    for (i in 0 until arr.length()) {
      val row = arr.getJSONObject(i)
      val id = row.getString("id")
      val sender = row.getString("sender_id")
      val cached = if (row.optString("kind") == "welcome") {
        runCatching {
          JSONObject(String(Base64.decode(row.getString("ciphertext"), Base64.NO_WRAP), Charsets.UTF_8))
            .optString("text")
        }.getOrNull()
      } else cachedPlaintext(context, id)
      val text = cached ?: decryptRow(context, sender, row.getString("ciphertext"), uid)
        ?.also { cachePlaintext(context, id, it) }
        ?: "🔒 رسالة مشفرة (مش قادر أفكها على الجهاز ده)"
      out.add(ChatMessage(id, sender, text, sender == uid, row.optString("sent_at")))
      if (sender != uid) {
        runCatching { client(context).markReceipt(id, delivered = true, read = true) }
      }
    }
    return out
  }

  private fun decryptRow(context: Context, senderId: String, ciphertextB64: String, myId: String): String? {
    return runCatching {
      val envelopes = JSONObject(String(unb64(ciphertextB64), Charsets.UTF_8))
      val envelope = envelopes.optJSONObject(myId) ?: return null
      val store = AppDependencies.protocolStore.aci()
      val cipher = SessionCipher(store, localAddress(context), SignalProtocolAddress(senderId, DEVICE_ID))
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
    context.getSharedPreferences("cipher_message_cache", Context.MODE_PRIVATE)
      .edit().putString(messageId, text).apply()
  }

  private fun cachedPlaintext(context: Context, messageId: String): String? =
    context.getSharedPreferences("cipher_message_cache", Context.MODE_PRIVATE).getString(messageId, null)

  suspend fun announce(context: Context, text: String): String =
    rest(context, "POST", "/rest/v1/rpc/cipher_official_announce",
      JSONObject().put("p_text", text).toString())

  // ------------------------------------------------------------ attachments

  /** AES-GCM encrypts bytes, uploads to private bucket, returns payload JSON for E2E message. */
  suspend fun uploadAttachment(context: Context, conversationId: String, name: String, mime: String, bytes: ByteArray): String {
    val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
    val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    val encrypted = cipher.doFinal(bytes)
    val objectName = UUID.randomUUID().toString()
    client(context).uploadEncryptedAttachment(conversationId, objectName, encrypted)
    return JSONObject()
      .put("cipher_attachment", true).put("name", name).put("mime", mime)
      .put("object", objectName).put("key", b64(key)).put("iv", b64(iv))
      .put("size", bytes.size).toString()
  }

  // -------------------------------------------------------------- stickers

  suspend fun listStickerPacks(context: Context): JSONArray =
    JSONArray(rest(context, "GET",
      "/rest/v1/cipher_sticker_packs?select=id,slug,title,description,is_published&order=created_at.asc", null))

  suspend fun listStickers(context: Context, packId: String): JSONArray =
    JSONArray(rest(context, "GET",
      "/rest/v1/cipher_stickers?pack_id=eq.$packId&select=id,emoji,object_path&order=sort_order.asc", null))

  fun stickerPublicUrl(objectPath: String): String =
    "${CipherSupabaseConfig.url}/storage/v1/object/public/cipher-stickers/$objectPath"

  /** Official account only (RLS): create/update a pack. */
  suspend fun upsertStickerPack(context: Context, slug: String, title: String, published: Boolean): JSONObject {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    val row = JSONObject().put("slug", slug.trim().lowercase()).put("title", title.trim())
      .put("is_published", published).put("created_by", uid)
    val arr = JSONArray(rest(context, "POST",
      "/rest/v1/cipher_sticker_packs?on_conflict=slug",
      JSONArray().put(row).toString(), "resolution=merge-duplicates,return=representation"))
    return arr.getJSONObject(0)
  }

  /** Official account only (RLS): upload sticker image + register row. */
  suspend fun uploadSticker(context: Context, packId: String, packSlug: String, name: String, mime: String, bytes: ByteArray) {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    val objectPath = "$uid/$packSlug/${java.util.UUID.randomUUID()}-$name"
    val token = client(context).session?.accessToken ?: throw IllegalStateException("Not signed in")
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
    val row = JSONObject().put("pack_id", packId).put("object_path", objectPath)
    rest(context, "POST", "/rest/v1/cipher_stickers?on_conflict=pack_id,object_path",
      JSONArray().put(row).toString(), "resolution=ignore-duplicates,return=minimal")
  }

  suspend fun installStickerPack(context: Context, packId: String) {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    rest(context, "POST", "/rest/v1/cipher_sticker_installs?on_conflict=user_id,pack_id",
      JSONArray().put(JSONObject().put("user_id", uid).put("pack_id", packId)).toString(),
      "resolution=ignore-duplicates,return=minimal")
  }

  suspend fun reportStickerPack(context: Context, packId: String, reason: String) {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    rest(context, "POST", "/rest/v1/cipher_sticker_reports?on_conflict=pack_id,reporter_id",
      JSONArray().put(JSONObject().put("pack_id", packId).put("reporter_id", uid).put("reason", reason)).toString(),
      "resolution=ignore-duplicates,return=minimal")
  }

  // --------------------------------------------------------------- reports

  suspend fun report(context: Context, targetType: String, targetId: String, reason: String) {
    val uid = client(context).session?.userId ?: throw IllegalStateException("Not signed in")
    rest(context, "POST", "/rest/v1/cipher_reports?on_conflict=reporter_id,target_type,target_id",
      JSONArray().put(JSONObject().put("reporter_id", uid).put("target_type", targetType)
        .put("target_id", targetId).put("reason", reason)).toString(),
      "resolution=ignore-duplicates,return=minimal")
  }

  /** Official account only (RLS): admin reports inbox. */
  suspend fun listReports(context: Context): JSONArray =
    JSONArray(rest(context, "GET",
      "/rest/v1/cipher_reports?select=id,reporter_id,target_type,target_id,reason,status,created_at&order=created_at.desc&limit=100", null))

  suspend fun adminSetReportStatus(context: Context, reportId: String, status: String) {
    rest(context, "POST", "/rest/v1/rpc/cipher_admin_set_report_status",
      JSONObject().put("p_report_id", reportId).put("p_status", status).toString())
  }

  suspend fun adminSetBanned(context: Context, userId: String, banned: Boolean) {
    rest(context, "POST", "/rest/v1/rpc/cipher_admin_set_banned",
      JSONObject().put("p_user_id", userId).put("p_banned", banned).toString())
  }

  suspend fun adminSetVerified(context: Context, userId: String, verified: Boolean) {
    rest(context, "POST", "/rest/v1/rpc/cipher_admin_set_verified",
      JSONObject().put("p_user_id", userId).put("p_verified", verified).toString())
  }

  suspend fun adminRemoveStickerPack(context: Context, packId: String) {
    rest(context, "DELETE", "/rest/v1/cipher_sticker_packs?id=eq.$packId", null)
  }

  suspend fun downloadAttachment(context: Context, conversationId: String, payload: JSONObject): ByteArray {
    val encrypted = client(context).downloadEncryptedAttachment(conversationId, payload.getString("object"))
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(unb64(payload.getString("key")), "AES"),
      GCMParameterSpec(128, unb64(payload.getString("iv"))))
    return cipher.doFinal(encrypted)
  }
}
