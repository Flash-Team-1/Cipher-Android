/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.supabase.business

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.sms.MessageSender
import org.thoughtcrime.securesms.supabase.CipherBackend

/**
 * Cipher Business client layer (Flash Team), on Cipher's own Supabase
 * project only, through the existing [CipherBackend.rest] transport
 * (same session/refresh handling as every other Cipher RPC).
 *
 * SERVER CONTRACT: migration 202612190003_cipher_business, applied
 * live on Cipher Supabase eeupzggcyoivbgnzpfwm (server/NOTES.md).
 * Business id = owner account id; customers use the existing direct
 * chat with that account. is_business_verified is the distinct green
 * business badge, admin-granted only, separate from blue verified /
 * official label / supporter badges.
 *
 * RPCs used: cipher_business_my_state, cipher_business_get,
 * cipher_business_upsert_profile, cipher_business_upsert_product,
 * cipher_business_delete_product, cipher_business_create_order,
 * cipher_business_list_orders, cipher_business_set_order_status,
 * cipher_business_upsert_quick_reply,
 * cipher_business_delete_quick_reply,
 * cipher_business_set_message_config, cipher_business_set_chat_label,
 * cipher_business_remove_chat_label, cipher_business_list_chat_labels,
 * cipher_business_stats, cipher_business_invite_agent,
 * cipher_business_update_agent, cipher_business_remove_agent,
 * cipher_business_respond_agent_invite.
 * Welcome/away are client-sent (server cannot make E2E ciphertext):
 * see maybeSendAutomation. Paid is a bookkeeping mark only.
 */
object CipherBusiness {

  data class Profile(
    val businessId: String?,
    val userId: String?,
    val name: String,
    val description: String,
    val category: String,
    val hours: String,
    val address: String,
    val website: String,
    val email: String,
    val isActive: Boolean,
    val isBusinessVerified: Boolean,
    val welcomeEnabled: Boolean,
    val welcomeMessage: String,
    val awayEnabled: Boolean,
    val awayMessage: String
  )

  data class Product(
    val id: String?,
    val name: String,
    val description: String,
    val price: Double,
    val currency: String,
    val imageUrl: String,
    val isAvailable: Boolean
  ) {
    fun priceLabel(): String = formatPrice(price, currency)
  }

  data class QuickReply(val id: String?, val shortcut: String, val message: String)

  data class Label(val id: String?, val name: String, val color: String, val key: String = "custom", val custom: String? = null)

  data class Order(
    val id: String?,
    val status: String,
    val total: Double,
    val currency: String,
    val note: String,
    val itemsSummary: String,
    val createdAt: String,
    val customerName: String
  )

  data class Agent(val userId: String?, val username: String, val displayName: String, val role: String, val status: String = "active")

  data class Membership(val ownerId: String, val businessName: String, val role: String, val status: String)

  data class MyState(
    val profile: Profile?,
    val quickReplies: List<QuickReply>,
    val team: List<Agent>,
    val memberships: List<Membership>
  )

  data class Stats(
    val profileViews: Long,
    val catalogViews: Long,
    val orders: Long,
    val messages: Long,
    val customers: Long,
    val revenue: Double,
    val currency: String
  )

  fun formatPrice(price: Double, currency: String): String {
    val amount = if (price % 1.0 == 0.0) price.toLong().toString() else String.format(java.util.Locale.US, "%.2f", price)
    return if (currency.isBlank()) amount else "$amount $currency"
  }

  private fun String.jsonOrNull(): Any = if (isBlank()) JSONObject.NULL else this

  // ---------------------------------------------------------- transport

  private suspend fun rpc(context: Context, name: String, params: JSONObject = JSONObject()): String =
    CipherBackend.rest(context, "POST", "/rest/v1/rpc/$name", params.toString())

  /** RPCs may return an object, a one-row array, or null; normalize. */
  private fun asObject(raw: String): JSONObject? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed == "null") return null
    return runCatching {
      if (trimmed.startsWith("[")) {
        val arr = JSONArray(trimmed)
        if (arr.length() == 0) null else arr.optJSONObject(0)
      } else {
        JSONObject(trimmed)
      }
    }.getOrNull()
  }

  private fun asArray(raw: String): JSONArray {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed == "null") return JSONArray()
    return runCatching {
      if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONArray().put(JSONObject(trimmed))
    }.getOrDefault(JSONArray())
  }

  private fun JSONObject.str(vararg keys: String): String {
    for (key in keys) {
      val value = opt(key)
      if (value != null && value != JSONObject.NULL) {
        val text = value.toString().trim()
        if (text.isNotEmpty() && text != "null") return text
      }
    }
    return ""
  }

  private fun JSONObject.bool(vararg keys: String): Boolean {
    for (key in keys) if (has(key) && !isNull(key)) return optBoolean(key)
    return false
  }

  private fun parseProfile(obj: JSONObject?): Profile? {
    if (obj == null) return null
    val name = obj.str("name", "business_name", "display_name")
    // A row with no name and no id is "no business yet", not a profile.
    if (name.isBlank() && obj.str("business_id", "id").isBlank()) return null
    return Profile(
      businessId = obj.str("business_id", "id", "owner_id").takeIf { it.isNotBlank() },
      userId = obj.str("owner_id", "user_id").takeIf { it.isNotBlank() },
      name = name,
      description = obj.str("description", "about"),
      category = obj.str("category"),
      hours = parseHours(obj),
      address = obj.str("address"),
      website = obj.str("website", "website_url"),
      email = obj.str("email", "business_email"),
      isActive = !obj.has("is_active") || obj.bool("is_active"),
      isBusinessVerified = obj.bool("is_business_verified", "business_verified", "is_verified_business"),
      welcomeEnabled = obj.bool("welcome_enabled"),
      welcomeMessage = obj.str("welcome_message"),
      awayEnabled = obj.bool("away_enabled"),
      awayMessage = obj.str("away_message")
    )
  }

  /** hours is jsonb, client-defined shape: {"text": "..."} from this
   *  client; tolerate day maps from other clients by flattening. */
  private fun parseHours(obj: JSONObject): String {
    val raw = obj.opt("hours") ?: return obj.str("opening_hours", "business_hours")
    if (raw is String) return raw
    if (raw is JSONObject) {
      raw.optString("text").takeIf { it.isNotBlank() }?.let { return it }
      val days = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")
      return days.mapNotNull { day ->
        val d = raw.optJSONObject(day) ?: return@mapNotNull null
        val open = d.optString("open"); val close = d.optString("close")
        if (open.isBlank()) null else "$day $open-$close"
      }.joinToString(", ")
    }
    return ""
  }

  private fun parseProduct(obj: JSONObject): Product = Product(
    id = obj.str("id", "product_id").takeIf { it.isNotBlank() },
    name = obj.str("name", "title"),
    description = obj.str("description"),
    price = obj.optDouble("price", 0.0),
    currency = obj.str("currency").ifBlank { "EGP" },
    imageUrl = obj.str("photo_path", "image_url", "image_path"),
    isAvailable = !obj.has("is_available") || obj.bool("is_available")
  )

  // ------------------------------------------------------------- profile

  private fun myUserId(context: Context): String? =
    CipherBackend.client(context).session?.userId

  /** One call for the whole manage hub: profile + message config +
   *  quick replies + team + memberships (cipher_business_my_state). */
  suspend fun myState(context: Context): MyState {
    val root = runCatching { asObject(rpc(context, "cipher_business_my_state")) }.getOrNull()
      ?: return MyState(null, cachedQuickReplies(context), emptyList(), emptyList())
    var profile = parseProfile(root.optJSONObject("my_business"))
    val config = root.optJSONObject("message_config")
    if (profile != null && config != null) {
      profile = profile.copy(
        welcomeEnabled = config.bool("welcome_enabled"),
        welcomeMessage = config.str("welcome_message"),
        awayEnabled = config.bool("away_enabled"),
        awayMessage = config.str("away_message")
      )
      cacheAutomation(context, profile)
    }
    cacheMyBusiness(context, profile)
    val replies = parseQuickReplies(root.optJSONArray("quick_replies"))
    if (replies.isNotEmpty()) cacheQuickReplies(context, replies)
    val team = parseAgents(root.optJSONArray("my_team"))
    val memberships = root.optJSONArray("memberships")?.let { arr ->
      (0 until arr.length()).mapNotNull { i ->
        val obj = arr.optJSONObject(i) ?: return@mapNotNull null
        val ownerId = obj.str("business_owner_id", "owner_id")
        if (ownerId.isBlank()) null else Membership(
          ownerId = ownerId,
          businessName = obj.str("business_name", "name"),
          role = obj.str("role").ifBlank { "agent" },
          status = obj.str("status").ifBlank { "invited" }
        )
      }
    } ?: emptyList()
    return MyState(profile, replies.ifEmpty { cachedQuickReplies(context) }, team, memberships)
  }

  suspend fun myProfile(context: Context): Profile? = myState(context).profile

  suspend fun upsertProfile(context: Context, profile: Profile): Profile? {
    val params = JSONObject()
      .put("p_name", profile.name.trim())
      .put("p_description", profile.description.trim().jsonOrNull())
      .put("p_category", profile.category.trim().jsonOrNull())
      .put("p_address", profile.address.trim().jsonOrNull())
      .put("p_website", profile.website.trim().jsonOrNull())
      .put("p_hours", JSONObject().put("text", profile.hours.trim()))
      .put("p_is_active", profile.isActive)
    val saved = parseProfile(asObject(rpc(context, "cipher_business_upsert_profile", params)))
    cacheMyBusiness(context, saved ?: profile)
    return saved
  }

  suspend fun setAutomation(
    context: Context,
    welcomeEnabled: Boolean,
    welcomeMessage: String,
    awayEnabled: Boolean,
    awayMessage: String
  ) {
    val uid = myUserId(context) ?: throw IllegalStateException("Not signed in")
    rpc(
      context, "cipher_business_set_message_config",
      JSONObject()
        .put("p_business_owner_id", uid)
        .put("p_welcome_enabled", welcomeEnabled)
        .put("p_welcome_message", welcomeMessage.trim().jsonOrNull())
        .put("p_away_enabled", awayEnabled)
        .put("p_away_message", awayMessage.trim().jsonOrNull())
    )
    prefs(context).edit()
      .putBoolean("welcome_enabled", welcomeEnabled)
      .putString("welcome_message", welcomeMessage.trim())
      .putBoolean("away_enabled", awayEnabled)
      .putString("away_message", awayMessage.trim())
      .apply()
  }

  private fun cacheAutomation(context: Context, profile: Profile) {
    prefs(context).edit()
      .putBoolean("welcome_enabled", profile.welcomeEnabled)
      .putString("welcome_message", profile.welcomeMessage)
      .putBoolean("away_enabled", profile.awayEnabled)
      .putString("away_message", profile.awayMessage)
      .apply()
  }

  /** Customer view in one call: public profile + available products.
   *  Also fills the badge/row cache. Null when no active business. */
  suspend fun peerBusiness(
    context: Context,
    recipient: Recipient
  ): Pair<Profile?, List<Product>> {
    val peerId = recipient.aci.orElse(null)?.toString() ?: return null to emptyList()
    val root = runCatching {
      asObject(rpc(context, "cipher_business_get", JSONObject().put("p_business_owner_id", peerId)))
    }.getOrNull()
    val profile = parseProfile(root?.optJSONObject("profile"))
    cachePeerBusiness(context, recipient.id, profile)
    val products = root?.optJSONArray("products")?.let { arr ->
      (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseProduct) }
        .filter { it.name.isNotBlank() }
    } ?: emptyList()
    return profile to products
  }

  suspend fun peerProfile(context: Context, recipient: Recipient): Profile? =
    peerBusiness(context, recipient).first

  // ------------------------------------------------------------- catalog

  suspend fun catalog(context: Context, ownerUserId: String): List<Product> {
    val root = runCatching {
      asObject(rpc(context, "cipher_business_get", JSONObject().put("p_business_owner_id", ownerUserId)))
    }.getOrNull() ?: return emptyList()
    val arr = root.optJSONArray("products") ?: return emptyList()
    return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseProduct) }
      .filter { it.name.isNotBlank() }
  }

  suspend fun myCatalog(context: Context): List<Product> {
    val uid = myUserId(context) ?: return emptyList()
    return catalog(context, uid)
  }

  suspend fun upsertProduct(context: Context, product: Product) {
    val uid = myUserId(context) ?: throw IllegalStateException("Not signed in")
    // photo_path must be "<owner_id>/<file>" in cipher-business-media;
    // accept a pasted public URL and strip it back to the path.
    val photoPath = product.imageUrl.trim()
      .substringAfter("cipher-business-media/", product.imageUrl.trim())
      .takeIf { it.isNotBlank() }
    rpc(
      context, "cipher_business_upsert_product",
      JSONObject()
        .put("p_business_owner_id", uid)
        .put("p_name", product.name.trim())
        .put("p_description", product.description.trim().jsonOrNull())
        .put("p_price", product.price)
        .put("p_currency", product.currency.trim().ifBlank { "EGP" })
        .put("p_photo_path", photoPath ?: JSONObject.NULL)
        .put("p_is_available", product.isAvailable)
        .put("p_product_id", product.id ?: JSONObject.NULL)
    )
  }

  suspend fun deleteProduct(context: Context, productId: String) {
    rpc(context, "cipher_business_delete_product", JSONObject().put("p_product_id", productId))
  }

  // -------------------------------------------------------------- orders

  /** One server order row per product (price snapshotted server-side). */
  suspend fun createOrder(
    context: Context,
    businessUserId: String,
    items: List<Pair<Product, Int>>,
    note: String
  ): Order? {
    var last: Order? = null
    for ((product, quantity) in items) {
      val productId = product.id ?: continue
      val raw = rpc(
        context, "cipher_business_create_order",
        JSONObject()
          .put("p_business_owner_id", businessUserId)
          .put("p_product_id", productId)
          .put("p_quantity", quantity)
          .put("p_customer_note", note.trim().jsonOrNull())
      )
      last = asObject(raw)?.let(::parseOrder) ?: last
    }
    return last
  }

  private fun parseOrder(obj: JSONObject): Order = Order(
    id = obj.str("id", "order_id").takeIf { it.isNotBlank() },
    status = obj.str("status").ifBlank { "new" },
    total = obj.optDouble("total_price", obj.optDouble("total", 0.0)),
    currency = obj.str("currency").ifBlank { "EGP" },
    note = obj.str("customer_note", "note"),
    itemsSummary = listOf(obj.str("product_name", "items_summary"))
      .filter { it.isNotBlank() }
      .joinToString("") + if (obj.optInt("quantity", 1) > 1) " × ${obj.optInt("quantity", 1)}" else "",
    createdAt = obj.str("created_at"),
    customerName = obj.str("customer_display_name", "customer_username", "customer_name")
  )

  suspend fun myOrders(context: Context): List<Order> {
    val uid = myUserId(context) ?: return emptyList()
    return runCatching {
      val arr = asArray(
        rpc(context, "cipher_business_list_orders", JSONObject().put("p_business_owner_id", uid))
      )
      (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseOrder) }
    }.getOrDefault(emptyList())
  }

  suspend fun updateOrderStatus(context: Context, orderId: String, status: String) {
    rpc(
      context, "cipher_business_set_order_status",
      JSONObject().put("p_order_id", orderId).put("p_status", status)
    )
  }

  /**
   * Send the order as an ordinary Cipher text message in the existing
   * 1:1 chat (original bubble, ticks, notifications and calls are
   * untouched). Goes through the original MessageSender, so the Cipher
   * send job encrypts/mirrors it exactly like a typed message.
   */
  suspend fun sendOrderMessage(context: Context, recipient: Recipient, body: String) {
    withContext(Dispatchers.IO) {
      val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(recipient)
      // Cipher Beta formatting for order/welcome/away messages: only
      // when the business owner is an accepted beta subscriber. Quick
      // replies go through the chat composer and convert there instead.
      val formatted = if (org.thoughtcrime.securesms.supabase.CipherBackend.formattingVisible(context)) {
        org.thoughtcrime.securesms.conversation.CipherMarkdown.convertForSend(body, emptyList(), null)
      } else {
        null
      }
      val message = OutgoingMessage(
        threadRecipient = recipient,
        body = formatted?.body ?: body,
        bodyRanges = formatted?.bodyRanges,
        sentTimeMillis = System.currentTimeMillis(),
        isSecure = true
      )
      MessageSender.send(context, message, threadId, MessageSender.SendType.SIGNAL, null, null)
    }
  }

  // -------------------------------------------------------- quick replies

  private fun parseQuickReplies(arr: JSONArray?): List<QuickReply> {
    if (arr == null) return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
      val obj = arr.optJSONObject(i) ?: return@mapNotNull null
      QuickReply(
        id = obj.str("id").takeIf { it.isNotBlank() },
        shortcut = obj.str("shortcut", "title"),
        message = obj.str("body", "message", "text")
      ).takeIf { it.message.isNotBlank() }
    }
  }

  suspend fun quickReplies(context: Context): List<QuickReply> = myState(context).quickReplies

  suspend fun upsertQuickReply(context: Context, reply: QuickReply) {
    val uid = myUserId(context) ?: throw IllegalStateException("Not signed in")
    rpc(
      context, "cipher_business_upsert_quick_reply",
      JSONObject()
        .put("p_business_owner_id", uid)
        .put("p_shortcut", reply.shortcut.trim().removePrefix("/").ifBlank { "reply" })
        .put("p_body", reply.message.trim())
        .put("p_title", reply.shortcut.trim().removePrefix("/").jsonOrNull())
        .put("p_quick_reply_id", reply.id ?: JSONObject.NULL)
    )
  }

  suspend fun deleteQuickReply(context: Context, id: String) {
    rpc(context, "cipher_business_delete_quick_reply", JSONObject().put("p_quick_reply_id", id))
  }

  // --------------------------------------------------------------- labels

  /** Preset label keys from the server schema + this business's
   *  custom labels already in use. */
  val presetLabels: List<Label> = listOf(
    Label("new_customer", "New customer", "", key = "new_customer"),
    Label("order", "Order", "", key = "order"),
    Label("paid", "Paid", "", key = "paid"),
    Label("follow_up", "Follow up", "", key = "follow_up")
  )

  suspend fun labels(context: Context): List<Label> {
    val uid = myUserId(context) ?: return presetLabels
    val customs = runCatching {
      val arr = asArray(
        rpc(context, "cipher_business_list_chat_labels", JSONObject().put("p_business_owner_id", uid))
      )
      (0 until arr.length()).mapNotNull { i ->
        val obj = arr.optJSONObject(i) ?: return@mapNotNull null
        val custom = obj.str("custom_label")
        if (obj.str("label_key") == "custom" && custom.isNotBlank()) {
          Label("custom:$custom", custom, "", key = "custom", custom = custom)
        } else null
      }.distinctBy { it.id }
    }.getOrDefault(emptyList())
    return presetLabels + customs
  }

  /** Custom labels exist by being assigned; creating one here just
   *  returns it for immediate assignment in the labels section. */
  suspend fun upsertLabel(context: Context, label: Label) {
    // No server label-definition table: a custom label is created by
    // assigning it to a chat (cipher_business_set_chat_label).
  }

  suspend fun deleteLabel(context: Context, id: String) {
    // Removing a label from a chat is removeChatLabel below; there is
    // no global label definition to delete server-side.
  }

  private suspend fun directConversationId(context: Context, peerUserId: String): String? =
    runCatching {
      CipherBackend.listConversations(context).firstOrNull { conv ->
        conv.kind == "direct" && (conv.peerId == peerUserId || peerUserId in conv.memberIds)
      }?.id
    }.getOrNull()

  suspend fun assignLabel(context: Context, label: Label?, peerUserId: String, recipientId: RecipientId?) {
    val uid = myUserId(context) ?: throw IllegalStateException("Not signed in")
    val conversationId = directConversationId(context, peerUserId)
      ?: throw IllegalStateException("No direct conversation with this customer yet")
    if (label == null) {
      // Clear: remove every label currently on this chat.
      val arr = asArray(
        rpc(
          context, "cipher_business_list_chat_labels",
          JSONObject().put("p_business_owner_id", uid).put("p_conversation_id", conversationId)
        )
      )
      for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        rpc(
          context, "cipher_business_remove_chat_label",
          JSONObject()
            .put("p_business_owner_id", uid)
            .put("p_conversation_id", conversationId)
            .put("p_label_key", obj.str("label_key"))
            .put("p_custom_label", obj.str("custom_label").jsonOrNull())
        )
      }
    } else {
      rpc(
        context, "cipher_business_set_chat_label",
        JSONObject()
          .put("p_business_owner_id", uid)
          .put("p_conversation_id", conversationId)
          .put("p_label_key", label.key)
          .put("p_custom_label", label.custom ?: JSONObject.NULL)
          .put("p_customer_id", peerUserId)
      )
    }
    if (recipientId != null) cacheChatLabel(context, recipientId, label?.name)
  }

  /** Refresh the chat-list/header label cache from the server. */
  suspend fun refreshChatLabels(context: Context) {
    val uid = myUserId(context) ?: return
    runCatching {
      val arr = asArray(
        rpc(context, "cipher_business_list_chat_labels", JSONObject().put("p_business_owner_id", uid))
      )
      val edit = prefs(context).edit()
      for (key in prefs(context).all.keys) {
        if (key.startsWith("label_")) edit.remove(key)
      }
      for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val customerId = obj.str("customer_id")
        val name = obj.str("custom_label").ifBlank {
          presetLabels.firstOrNull { it.key == obj.str("label_key") }?.name ?: obj.str("label_key")
        }
        if (customerId.isBlank() || name.isBlank()) continue
        val recipient = runCatching {
          Recipient.externalPush(org.signal.core.models.ServiceId.ACI.parseOrThrow(customerId))
        }.getOrNull() ?: continue
        edit.putString("label_${recipient.id.serialize()}", name)
      }
      edit.apply()
    }
  }

  // ---------------------------------------------------------------- stats

  suspend fun stats(context: Context): Stats? {
    val uid = myUserId(context) ?: return null
    return runCatching {
      val obj = asObject(
        rpc(context, "cipher_business_stats", JSONObject().put("p_business_owner_id", uid))
      ) ?: return null
      val paid = obj.optJSONObject("paid_value_by_currency")
      val currency = paid?.keys()?.asSequence()?.firstOrNull() ?: "EGP"
      Stats(
        profileViews = obj.optLong("products_total", 0),
        catalogViews = obj.optLong("products_available", 0),
        orders = obj.optLong("orders_all_time", obj.optLong("orders_total", 0)),
        messages = obj.optLong("messages_received", 0),
        customers = obj.optLong("distinct_customers_messaged", 0),
        revenue = paid?.optDouble(currency, 0.0) ?: 0.0,
        currency = currency
      )
    }.getOrNull()
  }

  // --------------------------------------------------------------- agents

  private fun parseAgents(arr: JSONArray?): List<Agent> {
    if (arr == null) return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
      val obj = arr.optJSONObject(i) ?: return@mapNotNull null
      Agent(
        userId = obj.str("agent_id", "user_id", "id").takeIf { it.isNotBlank() },
        username = obj.str("agent_username", "username"),
        displayName = obj.str("agent_display_name", "display_name", "name"),
        role = obj.str("role").ifBlank { "agent" },
        status = obj.str("status").ifBlank { "active" }
      )
    }
  }

  suspend fun agents(context: Context): List<Agent> = myState(context).team

  /** Invite by Cipher username; the server invites by account id and
   *  the agent must accept before any access applies. Agents govern
   *  business data only — never the owner's chats (see NOTES.md). */
  suspend fun upsertAgent(context: Context, username: String, role: String) {
    val uid = myUserId(context) ?: throw IllegalStateException("Not signed in")
    val profile = CipherBackend.findProfileByUsername(context, username)
      ?: throw IllegalStateException("Cipher user not found")
    val agentId = profile.optString("user_id").ifBlank { throw IllegalStateException("Cipher user not found") }
    // Already on the team: role change; otherwise invite.
    val existing = myState(context).team.firstOrNull { it.userId == agentId }
    if (existing != null && existing.status == "active") {
      rpc(
        context, "cipher_business_update_agent",
        JSONObject()
          .put("p_business_owner_id", uid)
          .put("p_agent_id", agentId)
          .put("p_role", role)
      )
    } else {
      rpc(
        context, "cipher_business_invite_agent",
        JSONObject()
          .put("p_business_owner_id", uid)
          .put("p_agent_id", agentId)
          .put("p_role", role)
      )
    }
  }

  suspend fun removeAgent(context: Context, agentUserId: String) {
    val uid = myUserId(context) ?: throw IllegalStateException("Not signed in")
    rpc(
      context, "cipher_business_remove_agent",
      JSONObject().put("p_business_owner_id", uid).put("p_agent_id", agentUserId)
    )
  }

  suspend fun respondAgentInvite(context: Context, ownerId: String, accept: Boolean) {
    rpc(
      context, "cipher_business_respond_agent_invite",
      JSONObject().put("p_business_owner_id", ownerId).put("p_accept", accept)
    )
  }

  /**
   * Client-sent welcome/away (the server cannot produce E2E
   * ciphertext). Called when the owner opens a customer chat:
   * welcome once per customer ever; away at most once per day per
   * customer, only when the chat has an incoming message. Sends are
   * ordinary Cipher messages from the owner account. If no owner
   * device opens the chat, nothing is sent — never over-claimed.
   */
  suspend fun maybeSendAutomation(context: Context, recipient: Recipient, threadId: Long) {
    if (!cachedMyIsBusiness(context) || recipient.isSelf || recipient.isGroup) return
    val prefs = prefs(context)
    val peerKey = recipient.id.serialize()
    val hasIncoming = withContext(Dispatchers.IO) {
      runCatching {
        SignalDatabase.rawDatabase.rawQuery(
          "SELECT COUNT(*) FROM message WHERE thread_id = ? AND (type & 31) = 20",
          arrayOf(threadId.toString())
        ).use { it.moveToFirst() && it.getLong(0) > 0 }
      }.getOrDefault(false)
    }
    if (!hasIncoming) return
    val welcome = prefs.getString("welcome_message", "") ?: ""
    if (prefs.getBoolean("welcome_enabled", false) && welcome.isNotBlank() &&
      !prefs.getBoolean("welcomed_$peerKey", false)
    ) {
      sendOrderMessage(context, recipient, welcome)
      prefs.edit().putBoolean("welcomed_$peerKey", true).apply()
      return
    }
    val away = prefs.getString("away_message", "") ?: ""
    val today = java.time.LocalDate.now().toString()
    if (prefs.getBoolean("away_enabled", false) && away.isNotBlank() &&
      prefs.getString("away_sent_$peerKey", null) != today
    ) {
      sendOrderMessage(context, recipient, away)
      prefs.edit().putString("away_sent_$peerKey", today).apply()
    }
  }

  // ---------------------------------------------------------------- cache
  // Synchronous caches so original surfaces (settings home, chat list,
  // conversation header, attachment keyboard) can render without a
  // network call in bind/layout. Filled whenever a profile/catalog/
  // labels fetch succeeds; cleared with local Cipher state on sign-out
  // is the parent's existing clearLocalCipherState concern — keys here
  // are namespaced in their own prefs file, noted in NOTES.md.

  private fun prefs(context: Context) =
    context.getSharedPreferences("cipher_business", Context.MODE_PRIVATE)

  private fun cacheMyBusiness(context: Context, profile: Profile?) {
    prefs(context).edit()
      .putString("cache_owner_uid", myUserId(context) ?: "")
      .putBoolean("my_is_business", profile != null)
      .putBoolean("my_business_verified", profile?.isBusinessVerified == true)
      .putString("my_business_name", profile?.name ?: "")
      .apply()
  }

  private fun cachePeerBusiness(context: Context, recipientId: RecipientId, profile: Profile?) {
    prefs(context).edit()
      .putString("cache_owner_uid", myUserId(context) ?: "")
      .putBoolean("peer_business_${recipientId.serialize()}", profile != null)
      .putBoolean("peer_business_verified_${recipientId.serialize()}", profile?.isBusinessVerified == true)
      .apply()
  }

  private fun cacheChatLabel(context: Context, recipientId: RecipientId, labelName: String?) {
    val edit = prefs(context).edit()
    if (labelName.isNullOrBlank()) edit.remove("label_${recipientId.serialize()}")
    else edit.putString("label_${recipientId.serialize()}", labelName)
    edit.apply()
  }

  private fun cacheQuickReplies(context: Context, replies: List<QuickReply>) {
    val arr = JSONArray()
    for (reply in replies) {
      arr.put(JSONObject().put("shortcut", reply.shortcut).put("message", reply.message))
    }
    prefs(context).edit().putString("quick_replies_cache", arr.toString()).apply()
  }

  /** Cache is per-account: after an account switch the previous
   *  account's business flags/labels/quick replies must never show. */
  private fun cacheIsCurrent(context: Context): Boolean {
    val uid = myUserId(context) ?: return false
    return prefs(context).getString("cache_owner_uid", null) == uid
  }

  @JvmStatic
  fun cachedMyIsBusiness(context: Context): Boolean =
    cacheIsCurrent(context) && prefs(context).getBoolean("my_is_business", false)

  @JvmStatic
  fun cachedMyBusinessVerified(context: Context): Boolean =
    cacheIsCurrent(context) && prefs(context).getBoolean("my_business_verified", false)

  @JvmStatic
  fun cachedPeerIsBusiness(context: Context, recipientId: RecipientId): Boolean =
    cacheIsCurrent(context) &&
      prefs(context).getBoolean("peer_business_${recipientId.serialize()}", false)

  /** Distinct green business badge. Never the blue verified badge. */
  @JvmStatic
  fun cachedPeerBusinessVerified(context: Context, recipientId: RecipientId): Boolean =
    cacheIsCurrent(context) &&
      prefs(context).getBoolean("peer_business_verified_${recipientId.serialize()}", false)

  @JvmStatic
  fun cachedChatLabel(context: Context, recipientId: RecipientId): String? =
    if (!cacheIsCurrent(context)) null
    else prefs(context).getString("label_${recipientId.serialize()}", null)?.takeIf { it.isNotBlank() }

  @JvmStatic
  fun cachedQuickReplies(context: Context): List<QuickReply> {
    if (!cacheIsCurrent(context)) return emptyList()
    val raw = prefs(context).getString("quick_replies_cache", null) ?: return emptyList()
    return runCatching {
      val arr = JSONArray(raw)
      (0 until arr.length()).mapNotNull { i ->
        val obj = arr.optJSONObject(i) ?: return@mapNotNull null
        QuickReply(null, obj.optString("shortcut"), obj.optString("message"))
          .takeIf { it.message.isNotBlank() }
      }
    }.getOrDefault(emptyList())
  }
}
