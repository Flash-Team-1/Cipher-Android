/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.supabase.business

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.compose.Animations
import org.signal.core.ui.compose.Buttons
import org.signal.core.ui.compose.Dividers
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.TextFields
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.PassphraseRequiredActivity
import org.thoughtcrime.securesms.R
import androidx.compose.ui.platform.LocalClipboardManager
import org.thoughtcrime.securesms.channels.ChannelsActivity
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.supabase.CipherBackend

/**
 * Cipher Business tools (Flash Team), reached from the original
 * Settings home ("Business" row) and from a business chat's profile
 * ("View catalog"). No invented design: original [Scaffolds.Settings],
 * [Rows.TextRow]/[Rows.ToggleRow], [TextFields.TextField] and
 * [Buttons.LargePrimary] throughout, exactly like App updates /
 * Account settings. Sections swap inside the one original scaffold.
 */
class CipherBusinessActivity : PassphraseRequiredActivity() {

  companion object {
    private const val EXTRA_MODE = "mode"
    private const val EXTRA_RECIPIENT_ID = "recipient_id"
    private const val EXTRA_SECTION = "section"
    const val MODE_MANAGE = "manage"
    const val MODE_CUSTOMER = "customer"

    /** Settings > Business (own business tools). */
    @JvmStatic
    fun createIntent(context: Context): Intent =
      Intent(context, CipherBusinessActivity::class.java).putExtra(EXTRA_MODE, MODE_MANAGE)

    /** Chat profile > View catalog (customer view + order from chat). */
    @JvmStatic
    fun createCustomerIntent(context: Context, recipientId: RecipientId): Intent =
      Intent(context, CipherBusinessActivity::class.java)
        .putExtra(EXTRA_MODE, MODE_CUSTOMER)
        .putExtra(EXTRA_RECIPIENT_ID, recipientId.serialize())

    /** Own tools, opening straight on chat labels for one chat. */
    @JvmStatic
    fun createLabelsIntent(context: Context, recipientId: RecipientId): Intent =
      Intent(context, CipherBusinessActivity::class.java)
        .putExtra(EXTRA_MODE, MODE_MANAGE)
        .putExtra(EXTRA_SECTION, "labels")
        .putExtra(EXTRA_RECIPIENT_ID, recipientId.serialize())
  }

  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    super.onCreate(savedInstanceState, ready)
    val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_MANAGE
    val recipientId = intent.getStringExtra(EXTRA_RECIPIENT_ID)
      ?.let { runCatching { RecipientId.from(it) }.getOrNull() }
    val startSection = intent.getStringExtra(EXTRA_SECTION)
    setContent {
      SignalTheme {
        CipherBusinessScreen(
          customerMode = mode == MODE_CUSTOMER,
          recipientId = recipientId,
          startSection = startSection,
          onBack = { supportFinishAfterTransition() }
        )
      }
    }
  }
}

private enum class Section { HUB, PROFILE, CATALOG, PRODUCT, QUICK, GREETING, AWAY, LABELS, STATS, ORDERS, AGENTS, CUSTOMER, CHANNEL }

/** Navigation depth, mirroring the original settings hierarchy. */
private fun Section.depth(): Int = when (this) {
  Section.HUB, Section.CUSTOMER -> 0
  Section.PRODUCT -> 2
  else -> 1
}

@Composable
private fun CipherBusinessScreen(
  customerMode: Boolean,
  recipientId: RecipientId?,
  startSection: String?,
  onBack: () -> Unit
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var section by remember {
    mutableStateOf(
      when {
        customerMode -> Section.CUSTOMER
        startSection == "labels" -> Section.LABELS
        else -> Section.HUB
      }
    )
  }
  var loading by remember { mutableStateOf(true) }
  var busy by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf(false) }
  var profile by remember { mutableStateOf<CipherBusiness.Profile?>(null) }
  var peerProfile by remember { mutableStateOf<CipherBusiness.Profile?>(null) }
  var products by remember { mutableStateOf<List<CipherBusiness.Product>>(emptyList()) }
  var quickReplies by remember { mutableStateOf<List<CipherBusiness.QuickReply>>(emptyList()) }
  var labels by remember { mutableStateOf<List<CipherBusiness.Label>>(emptyList()) }
  var orders by remember { mutableStateOf<List<CipherBusiness.Order>>(emptyList()) }
  var agents by remember { mutableStateOf<List<CipherBusiness.Agent>>(emptyList()) }
  var memberships by remember { mutableStateOf<List<CipherBusiness.Membership>>(emptyList()) }
  var stats by remember { mutableStateOf<CipherBusiness.Stats?>(null) }
  var editingProduct by remember { mutableStateOf<CipherBusiness.Product?>(null) }
  var channelState by remember { mutableStateOf<CipherBackend.CipherBusinessChannelState?>(null) }
  var ownChannels by remember { mutableStateOf<List<CipherBackend.CipherChannel>>(emptyList()) }
  var peerChannel by remember { mutableStateOf<CipherBackend.CipherChannel?>(null) }
  val cart = remember { mutableStateMapOf<String, Int>() }

  val recipient = remember(recipientId) {
    recipientId?.let { runCatching { Recipient.resolved(it) }.getOrNull() }
  }

  fun toastSaved() = Toast.makeText(context, R.string.CipherBusiness__saved, Toast.LENGTH_SHORT).show()

  fun runWrite(block: suspend () -> Unit, after: suspend () -> Unit = {}) {
    if (busy) return
    busy = true
    error = false
    scope.launch {
      runCatching { block() }
        .onSuccess { runCatching { after() }; toastSaved() }
        .onFailure { error = true }
      busy = false
    }
  }

  LaunchedEffect(Unit) {
    if (customerMode && recipient != null) {
      val (peer, catalog) = CipherBusiness.peerBusiness(context, recipient)
      peerProfile = peer
      products = catalog
      if (CipherBackend.businessChannelsVisible(context)) {
        val ownerId = recipient.aci.orElse(null)?.toString()
        if (ownerId != null) {
          peerChannel = runCatching {
            CipherBackend.businessChannelFor(context, ownerId)
          }.getOrNull()
        }
      }
    } else {
      val state = CipherBusiness.myState(context)
      profile = state.profile
      quickReplies = state.quickReplies
      agents = state.team
      memberships = state.memberships
      products = CipherBusiness.myCatalog(context)
      labels = CipherBusiness.labels(context)
      orders = CipherBusiness.myOrders(context)
      stats = CipherBusiness.stats(context)
      CipherBusiness.refreshChatLabels(context)
      if (CipherBackend.businessChannelsVisible(context)) {
        channelState = runCatching {
          CipherBackend.businessMyChannel(context)
        }.getOrNull()
        ownChannels = runCatching {
          CipherBackend.myChannels(context)
        }.getOrDefault(emptyList())
      }
    }
    loading = false
  }

  val title = stringResource(
    when (section) {
      Section.HUB -> R.string.CipherBusiness__title
      Section.PROFILE -> R.string.CipherBusiness__profile
      Section.CATALOG, Section.CUSTOMER -> R.string.CipherBusiness__catalog
      Section.PRODUCT -> if (editingProduct?.id == null) R.string.CipherBusiness__add_product else R.string.CipherBusiness__edit_product
      Section.QUICK -> R.string.CipherBusiness__quick_replies
      Section.GREETING -> R.string.CipherBusiness__welcome
      Section.AWAY -> R.string.CipherBusiness__away
      Section.LABELS -> R.string.CipherBusiness__labels
      Section.STATS -> R.string.CipherBusiness__stats
      Section.ORDERS -> R.string.CipherBusiness__orders
      Section.AGENTS -> R.string.CipherBusiness__agents
      Section.CHANNEL -> R.string.CipherBusiness__channel_title
    }
  )

  fun navigateBack() {
    if (section == Section.HUB || section == Section.CUSTOMER) onBack()
    else section = if (section == Section.PRODUCT) Section.CATALOG else Section.HUB
  }

  // System back walks the same hierarchy as the toolbar arrow, like
  // every other original settings surface, instead of leaving at once.
  BackHandler(enabled = section != Section.HUB && section != Section.CUSTOMER) {
    navigateBack()
  }

  Scaffolds.Settings(
    title = title,
    onNavigationClick = { navigateBack() },
    navigationIcon = SignalIcons.ArrowStart.imageVector,
    expandableTitle = true
  ) { padding ->
    // Section changes use the app's own navigation transition
    // (Animations.navHost*, 200ms slide) with the matching fade, in
    // the direction of the hierarchy, exactly like original screens.
    AnimatedContent(
      targetState = section,
      transitionSpec = {
        val forward = targetState.depth() >= initialState.depth()
        val enter = Animations.navHostSlideInTransition { if (forward) it else -it } +
          fadeIn(animationSpec = Animations.navHostDefaultAnimationSpec())
        val exit = Animations.navHostSlideOutTransition { if (forward) -it else it } +
          fadeOut(animationSpec = Animations.navHostDefaultAnimationSpec())
        enter togetherWith exit using SizeTransform(clip = false)
      },
      label = "cipher-business-section",
      modifier = Modifier
        .fillMaxSize()
        .padding(padding)
    ) { currentSection ->
    LazyColumn(
      modifier = Modifier.fillMaxSize()
    ) {
      item(key = "loading") {
        AnimatedVisibility(
          visible = loading,
          enter = fadeIn() + expandVertically(),
          exit = fadeOut() + shrinkVertically()
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp)
          ) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp))
            Spacer(modifier = Modifier.width(24.dp))
            Text(
              text = stringResource(R.string.CipherBusiness__loading),
              style = MaterialTheme.typography.bodyLarge
            )
          }
        }
      }
      item(key = "error") {
        AnimatedVisibility(
          visible = error,
          enter = fadeIn() + expandVertically(),
          exit = fadeOut() + shrinkVertically()
        ) {
          Rows.TextRow(
            text = stringResource(R.string.CipherBusiness__error),
            foregroundTint = MaterialTheme.colorScheme.error
          )
        }
      }

      when (currentSection) {
        Section.HUB -> {
          item {
            BusinessHeader(
              name = profile?.name ?: stringResource(R.string.CipherBusiness__create_profile),
              summary = AnnotatedString(
                profile?.let {
                  listOf(localizedCategories(it.category), stringResource(R.string.CipherBusiness__summary))
                    .filter { part -> part.isNotBlank() }.joinToString("\n")
                } ?: stringResource(R.string.CipherBusiness__create_summary)
              ),
              verified = profile?.isBusinessVerified == true
            )
          }
          item { Dividers.Default() }
          // WhatsApp Business "Tools" order, in Cipher's original
          // settings rows and colors: profile, catalog, greeting,
          // away, quick replies, lists; Cipher extras below.
          item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__profile), label = stringResource(R.string.CipherBusiness__profile_summary), icon = SignalIcons.PersonCircle.painter, onClick = { section = Section.PROFILE }) }
          item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__catalog), label = stringResource(R.string.CipherBusiness__catalog_summary), icon = SignalIcons.Album.painter, onClick = { section = Section.CATALOG }) }
          item { Dividers.Default() }
          item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__welcome), label = stringResource(R.string.CipherBusiness__welcome_summary), icon = SignalIcons.Chat.painter, onClick = { section = Section.GREETING }) }
          item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__away), label = stringResource(R.string.CipherBusiness__away_summary), icon = SignalIcons.Bell.painter, onClick = { section = Section.AWAY }) }
          item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__quick_replies), label = stringResource(R.string.CipherBusiness__quick_replies_summary), icon = SignalIcons.Chat.painter, onClick = { section = Section.QUICK }) }
          item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__labels), label = stringResource(R.string.CipherBusiness__labels_summary), icon = SignalIcons.Folder.painter, onClick = { section = Section.LABELS }) }
          item { Dividers.Default() }
          item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__orders), label = stringResource(R.string.CipherBusiness__orders_summary), icon = SignalIcons.Payment.painter, onClick = { section = Section.ORDERS }) }
          item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__stats), label = stringResource(R.string.CipherBusiness__stats_summary), icon = SignalIcons.Trending.painter, onClick = { section = Section.STATS }) }
          item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__agents), label = stringResource(R.string.CipherBusiness__agents_summary), icon = SignalIcons.Group.painter, onClick = { section = Section.AGENTS }) }
          if (CipherBackend.businessChannelsVisible(context)) {
            item {
              Rows.TextRow(
                text = stringResource(R.string.CipherBusiness__channel_title),
                label = channelState?.channel?.let {
                  "@${it.handle} · " + stringResource(
                    R.string.CipherBusiness__channel_followers,
                    it.followerCount.toInt())
                } ?: stringResource(R.string.CipherBusiness__channel_summary),
                icon = SignalIcons.Bell.painter,
                onClick = { section = Section.CHANNEL }
              )
            }
          }
        }

        Section.PROFILE -> item {
          ProfileForm(
            initial = profile,
            busy = busy,
            onSave = { edited ->
              runWrite(
                block = { profile = CipherBusiness.upsertProfile(context, edited) ?: edited },
                after = { section = Section.HUB }
              )
            }
          )
        }

        Section.CATALOG -> {
          item {
            Rows.TextRow(
              text = stringResource(R.string.CipherBusiness__add_product),
              icon = SignalIcons.Plus.painter,
              onClick = {
                editingProduct = CipherBusiness.Product(null, "", "", 0.0, "EGP", "", true)
                section = Section.PRODUCT
              }
            )
          }
          if (!loading && products.isEmpty()) {
            item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__empty)) }
          }
          items(products, key = { it.id ?: it.name }) { product ->
            Rows.TextRow(
              modifier = Modifier.animateItem(),
              text = AnnotatedString(product.name),
              label = CipherBusinessFormatting.joinAnnotated(
                listOf(
                  AnnotatedString(product.priceLabel()),
                  CipherBusinessFormatting.annotated(product.description)
                ),
                " · "
              ),
              icon = SignalIcons.Album.painter,
              onClick = { editingProduct = product; section = Section.PRODUCT }
            )
          }
        }

        Section.PRODUCT -> item {
          ProductForm(
            initial = editingProduct ?: CipherBusiness.Product(null, "", "", 0.0, "EGP", "", true),
            busy = busy,
            onSave = { edited ->
              runWrite(
                block = { CipherBusiness.upsertProduct(context, edited) },
                after = { products = CipherBusiness.myCatalog(context); section = Section.CATALOG }
              )
            },
            onDelete = { product ->
              val id = product.id ?: return@ProductForm
              runWrite(
                block = { CipherBusiness.deleteProduct(context, id) },
                after = { products = CipherBusiness.myCatalog(context); section = Section.CATALOG }
              )
            }
          )
        }

        Section.QUICK -> item {
          QuickRepliesForm(
            replies = quickReplies,
            busy = busy,
            onAdd = { reply ->
              runWrite(
                block = { CipherBusiness.upsertQuickReply(context, reply) },
                after = { quickReplies = CipherBusiness.quickReplies(context) }
              )
            },
            onDelete = { reply ->
              val id = reply.id ?: return@QuickRepliesForm
              runWrite(
                block = { CipherBusiness.deleteQuickReply(context, id) },
                after = { quickReplies = CipherBusiness.quickReplies(context) }
              )
            }
          )
        }

        Section.GREETING -> item {
          AutomationForm(initial = profile, busy = busy, greeting = true,
            onSave = { welcomeOn, welcomeText, awayOn, awayText ->
              runWrite(block = {
                CipherBusiness.setAutomation(context, welcomeOn, welcomeText, awayOn, awayText)
                profile = CipherBusiness.myProfile(context)
              }, after = { section = Section.HUB })
            })
        }
        Section.AWAY -> item {
          AutomationForm(initial = profile, busy = busy, greeting = false,
            onSave = { welcomeOn, welcomeText, awayOn, awayText ->
              runWrite(block = {
                CipherBusiness.setAutomation(context, welcomeOn, welcomeText, awayOn, awayText)
                profile = CipherBusiness.myProfile(context)
              }, after = { section = Section.HUB })
            })
        }

        Section.LABELS -> item {
          LabelsForm(
            labels = labels,
            busy = busy,
            assignRecipient = recipient,
            onAdd = { label ->
              // Custom labels are created by assigning them; with a
              // chat open, assign at once, otherwise keep it in the
              // local list for the next assignment.
              val peer = recipient
              val peerId = peer?.aci?.orElse(null)?.toString()
              if (peer != null && peerId != null) {
                runWrite(
                  block = { CipherBusiness.assignLabel(context, label, peerId, peer.id) },
                  after = { labels = CipherBusiness.labels(context) }
                )
              } else {
                labels = labels + label
              }
            },
            onDelete = { label ->
              val id = label.id ?: return@LabelsForm
              runWrite(
                block = { CipherBusiness.deleteLabel(context, id) },
                after = { labels = CipherBusiness.labels(context) }
              )
            },
            onAssign = { label ->
              val peer = recipient ?: return@LabelsForm
              val peerId = peer.aci.orElse(null)?.toString() ?: return@LabelsForm
              runWrite(block = { CipherBusiness.assignLabel(context, label, peerId, peer.id) })
            }
          )
        }

        Section.STATS -> {
          val s = stats
          if (!loading && s == null) {
            item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__empty)) }
          } else if (s != null) {
            item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__catalog), label = s.profileViews.toString(), icon = SignalIcons.Eyes.painter) }
            item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__available), label = s.catalogViews.toString(), icon = SignalIcons.Album.painter) }
            item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__orders_count), label = s.orders.toString(), icon = SignalIcons.Payment.painter) }
            item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__messages_count), label = s.messages.toString(), icon = SignalIcons.Chat.painter) }
            item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__customers), label = s.customers.toString(), icon = SignalIcons.Group.painter) }
            item {
              Rows.TextRow(
                text = stringResource(R.string.CipherBusiness__revenue),
                label = CipherBusiness.formatPrice(s.revenue, s.currency),
                icon = SignalIcons.Trending.painter
              )
            }
          }
        }

        Section.ORDERS -> {
          if (!loading && orders.isEmpty()) {
            item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__empty)) }
          }
          items(orders, key = { it.id ?: it.createdAt + it.itemsSummary }) { order ->
            Rows.TextRow(
              modifier = Modifier.animateItem(),
              text = listOf(order.customerName, CipherBusiness.formatPrice(order.total, order.currency))
                .filter { it.isNotBlank() }.joinToString(" · "),
              label = listOf(
                orderStatusLabel(order.status),
                order.itemsSummary,
                order.note,
                stringResource(R.string.CipherBusiness__tap_status)
              ).filter { it.isNotBlank() }.joinToString("\n"),
              icon = SignalIcons.Payment.painter,
              onClick = {
                val id = order.id ?: return@TextRow
                // Server machine: new->confirmed->paid->delivered,
                // cancelled from any non-terminal state.
                val next = when (order.status) {
                  "new" -> "confirmed"
                  "confirmed" -> "paid"
                  "paid" -> "delivered"
                  "delivered" -> return@TextRow
                  else -> return@TextRow
                }
                runWrite(
                  block = { CipherBusiness.updateOrderStatus(context, id, next) },
                  after = { orders = CipherBusiness.myOrders(context) }
                )
              }
            )
          }
        }

        Section.AGENTS -> item {
          AgentsForm(
            agents = agents,
            memberships = memberships,
            onRespondInvite = { membership, accept ->
              runWrite(
                block = { CipherBusiness.respondAgentInvite(context, membership.ownerId, accept) },
                after = { memberships = CipherBusiness.myState(context).memberships }
              )
            },
            busy = busy,
            onAdd = { username, role ->
              runWrite(
                block = { CipherBusiness.upsertAgent(context, username, role) },
                after = { agents = CipherBusiness.agents(context) }
              )
            },
            onCycleRole = { agent ->
              val username = agent.username.ifBlank { return@AgentsForm }
              val next = when (agent.role) {
                "viewer" -> "agent"
                "agent" -> "admin"
                else -> "viewer"
              }
              runWrite(
                block = { CipherBusiness.upsertAgent(context, username, next) },
                after = { agents = CipherBusiness.agents(context) }
              )
            },
            onRemove = { agent ->
              val id = agent.userId ?: return@AgentsForm
              runWrite(
                block = { CipherBusiness.removeAgent(context, id) },
                after = { agents = CipherBusiness.agents(context) }
              )
            }
          )
        }

        Section.CHANNEL -> item {
          BusinessChannelSection(
            profile = profile,
            state = channelState,
            ownChannels = ownChannels,
            busy = busy,
            onCreate = { handle, name, description ->
              runWrite(
                block = {
                  CipherBackend.createBusinessChannel(
                    context, handle, name, description)
                  channelState = CipherBackend.businessMyChannel(context)
                  ownChannels = CipherBackend.myChannels(context)
                }
              )
            },
            onLink = { channelId ->
              runWrite(
                block = {
                  CipherBackend.linkBusinessChannel(context, channelId)
                  channelState = CipherBackend.businessMyChannel(context)
                  ownChannels = CipherBackend.myChannels(context)
                }
              )
            },
            onUnlink = {
              runWrite(
                block = {
                  CipherBackend.unlinkBusinessChannel(context)
                  channelState = CipherBackend.businessMyChannel(context)
                  ownChannels = CipherBackend.myChannels(context)
                }
              )
            }
          )
        }

        Section.CUSTOMER -> {
          val peer = peerProfile
          if (!loading && peer == null) {
            item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__not_business)) }
          } else if (peer != null) {
            item {
              BusinessHeader(
                name = peer.name,
                summary = CipherBusinessFormatting.joinAnnotated(
                  listOf(
                    AnnotatedString(localizedCategories(peer.category)),
                    CipherBusinessFormatting.annotated(peer.description)
                  ),
                  "\n"
                ),
                verified = peer.isBusinessVerified
              )
            }
            if (peer.hours.isNotBlank()) {
              item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__hours), label = peer.hours, icon = SignalIcons.Calendar.painter) }
            }
            if (peer.address.isNotBlank()) {
              item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__address), label = peer.address, icon = SignalIcons.Info.painter) }
            }
            if (peer.website.isNotBlank()) {
              item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__website), label = peer.website, icon = SignalIcons.Link.painter) }
            }
            peerChannel?.let { channel ->
              item {
                Rows.TextRow(
                  text = stringResource(R.string.CipherBusiness__channel_view),
                  label = "@${channel.handle} · " + stringResource(
                    R.string.CipherBusiness__channel_followers,
                    channel.followerCount.toInt()),
                  icon = SignalIcons.Bell.painter,
                  onClick = {
                    context.startActivity(
                      ChannelsActivity.createIntent(context, channel.id))
                  }
                )
              }
            }
            item { Dividers.Default() }
            if (products.isEmpty() && !loading) {
              item { Rows.TextRow(text = stringResource(R.string.CipherBusiness__empty)) }
            }
            items(products.filter { it.isAvailable }, key = { it.id ?: it.name }) { product ->
              val key = product.id ?: product.name
              val quantity = cart[key] ?: 0
              Rows.TextRow(
                modifier = Modifier.animateItem(),
                text = AnnotatedString(product.name),
                label = CipherBusinessFormatting.joinAnnotated(
                  listOf(
                    AnnotatedString(product.priceLabel()),
                    CipherBusinessFormatting.annotated(product.description),
                    AnnotatedString(
                      if (quantity > 0) stringResource(R.string.CipherBusiness__quantity, quantity)
                      else stringResource(R.string.CipherBusiness__add_to_order)
                    )
                  ),
                  "\n"
                ),
                icon = SignalIcons.Album.painter,
                onClick = { cart[key] = quantity + 1 },
                onLongClick = { if (quantity > 0) cart[key] = quantity - 1 }
              )
            }
            item {
              OrderFooter(
                products = products,
                cart = cart,
                busy = busy,
                onSend = { note ->
                  val peerRecipient = recipient ?: return@OrderFooter
                  val ownerId = peerRecipient.aci.orElse(null)?.toString() ?: return@OrderFooter
                  val chosen = products.mapNotNull { product ->
                    val qty = cart[product.id ?: product.name] ?: 0
                    if (qty > 0) product to qty else null
                  }
                  if (chosen.isEmpty()) return@OrderFooter
                  val total = chosen.sumOf { it.first.price * it.second }
                  val currency = chosen.first().first.currency
                  val body = buildString {
                    append("*")
                    append(
                      CipherBusinessFormatting.escapeLiteral(
                        context.getString(R.string.CipherBusiness__order_message_title) +
                          " — " + peer.name
                      )
                    )
                    append("*\n")
                    for ((product, qty) in chosen) {
                      append("• *")
                        .append(CipherBusinessFormatting.escapeLiteral(product.name))
                        .append("* × ").append(qty)
                        .append(" — ")
                        .append(CipherBusiness.formatPrice(product.price * qty, product.currency))
                        .append("\n")
                    }
                    append("*")
                    append(
                      CipherBusinessFormatting.escapeLiteral(
                        context.getString(
                          R.string.CipherBusiness__total,
                          CipherBusiness.formatPrice(total, currency)
                        )
                      )
                    )
                    append("*")
                    if (note.isNotBlank()) append("\n").append(note.trim())
                  }
                  runWrite(
                    block = {
                      // Server order first, then the order message in
                      // the original chat. If the server slice is not
                      // live yet the message still reaches the business.
                      runCatching { CipherBusiness.createOrder(context, ownerId, chosen, note) }
                      CipherBusiness.sendOrderMessage(context, peerRecipient, body)
                    },
                    after = {
                      cart.clear()
                      Toast.makeText(context, R.string.CipherBusiness__order_sent, Toast.LENGTH_SHORT).show()
                      onBack()
                    }
                  )
                }
              )
            }
          }
        }
      }
    }
    }
  }
}

/**
 * Business channel (Beta-only): create/link/open/share/unlink the one
 * channel linked to this business. Posting, followers, reactions,
 * views and mute live in the ordinary Channels surface; this section
 * only manages the link, in original Settings rows.
 */
@Composable
private fun BusinessChannelSection(
  profile: CipherBusiness.Profile?,
  state: CipherBackend.CipherBusinessChannelState?,
  ownChannels: List<CipherBackend.CipherChannel>,
  busy: Boolean,
  onCreate: (handle: String, name: String?, description: String?) -> Unit,
  onLink: (channelId: String) -> Unit,
  onUnlink: () -> Unit
) {
  val context = LocalContext.current
  val clipboard = LocalClipboardManager.current
  val channel = state?.channel
  Column {
    Rows.TextRow(
      text = stringResource(R.string.CipherBusiness__channel_summary),
      label = stringResource(R.string.CipherBusiness__channel_note),
      icon = SignalIcons.Bell.painter
    )
    if (profile == null || state?.hasBusiness != true) {
      Rows.TextRow(
        text = stringResource(R.string.CipherBusiness__channel_no_business),
        icon = SignalIcons.Info.painter
      )
      return@Column
    }
    if (channel != null) {
      BusinessHeader(
        name = channel.name,
        summary = AnnotatedString(
          "@${channel.handle} · " + stringResource(
            R.string.CipherBusiness__channel_followers,
            channel.followerCount.toInt())),
        verified = channel.isBusinessVerified
      )
      Rows.TextRow(
        text = stringResource(R.string.CipherBusiness__channel_open),
        label = stringResource(R.string.CipherBusiness__channel_open_summary),
        icon = SignalIcons.Chat.painter,
        onClick = {
          context.startActivity(ChannelsActivity.createIntent(context, channel.id))
        }
      )
      Rows.TextRow(
        text = stringResource(R.string.CipherBusiness__channel_share),
        label = CipherBackend.channelDeepLink(channel.id),
        icon = SignalIcons.Share.painter,
        onClick = {
          val link = CipherBackend.channelDeepLink(channel.id)
          val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, channel.name)
            putExtra(Intent.EXTRA_TEXT, "${channel.name}\n$link")
          }
          context.startActivity(Intent.createChooser(intent, channel.name))
        },
        onLongClick = {
          clipboard.setText(AnnotatedString(
            CipherBackend.channelDeepLink(channel.id)))
          Toast.makeText(context,
            R.string.CipherBusiness__channel_link_copied,
            Toast.LENGTH_SHORT).show()
        }
      )
      var confirmUnlink by remember(channel.id) { mutableStateOf(false) }
      Rows.TextRow(
        text = stringResource(
          if (confirmUnlink) R.string.CipherBusiness__channel_unlink_confirm
          else R.string.CipherBusiness__channel_unlink),
        label = stringResource(R.string.CipherBusiness__channel_unlink_summary),
        icon = SignalIcons.XCircle.painter,
        foregroundTint = MaterialTheme.colorScheme.error,
        onClick = {
          if (confirmUnlink && !busy) {
            confirmUnlink = false
            onUnlink()
          } else {
            confirmUnlink = true
          }
        }
      )
    } else {
      var handle by remember { mutableStateOf("") }
      var name by remember(profile) { mutableStateOf(profile.name) }
      var description by remember(profile) {
        mutableStateOf(profile.description)
      }
      Field(R.string.CipherBusiness__channel_handle, handle, { handle = it })
      Field(R.string.CipherBusiness__channel_name, name, { name = it })
      Field(R.string.CipherBusiness__description, description,
        { description = it }, singleLine = false)
      SaveButton(
        busy = busy || handle.isBlank(),
        labelRes = R.string.CipherBusiness__channel_create
      ) {
        onCreate(handle, name.ifBlank { null }, description.ifBlank { null })
      }
      val linkable = ownChannels.filter {
        it.isMine && !it.isBusinessChannel && it.status != "removed"
      }
      if (linkable.isNotEmpty()) {
        Dividers.Default()
        Rows.TextRow(
          text = stringResource(R.string.CipherBusiness__channel_link_existing),
          icon = SignalIcons.Link.painter
        )
        linkable.forEach { existing ->
          Rows.TextRow(
            text = existing.name,
            label = "@${existing.handle} · " + stringResource(
              R.string.CipherBusiness__channel_followers,
              existing.followerCount.toInt()),
            icon = SignalIcons.Chat.painter,
            onClick = { if (!busy) onLink(existing.id) }
          )
        }
      }
    }
  }
}


/** WhatsApp Business fixed categories (canonical value to label). */
private val BUSINESS_CATEGORIES: List<Pair<String, Int>> = listOf(
  "Shopping and Retail" to R.string.CipherBusiness__cat_retail,
  "Clothing and Apparel" to R.string.CipherBusiness__cat_apparel,
  "Restaurant" to R.string.CipherBusiness__cat_restaurant,
  "Food and Grocery" to R.string.CipherBusiness__cat_grocery,
  "Beauty, Spa and Salon" to R.string.CipherBusiness__cat_beauty,
  "Medical and Health" to R.string.CipherBusiness__cat_health,
  "Education" to R.string.CipherBusiness__cat_education,
  "Professional Services" to R.string.CipherBusiness__cat_professional,
  "Automotive" to R.string.CipherBusiness__cat_automotive,
  "Travel and Transportation" to R.string.CipherBusiness__cat_travel,
  "Hotel and Lodging" to R.string.CipherBusiness__cat_hotel,
  "Entertainment" to R.string.CipherBusiness__cat_entertainment,
  "Finance and Banking" to R.string.CipherBusiness__cat_finance,
  "Event Planning and Service" to R.string.CipherBusiness__cat_events,
  "Electronics" to R.string.CipherBusiness__cat_electronics,
  "Home Improvement" to R.string.CipherBusiness__cat_home,
  "Legal" to R.string.CipherBusiness__cat_legal,
  "Insurance" to R.string.CipherBusiness__cat_insurance,
  "Real Estate" to R.string.CipherBusiness__cat_realestate,
  "Public Service" to R.string.CipherBusiness__cat_public,
  "Non-profit" to R.string.CipherBusiness__cat_nonprofit,
  "Other Business" to R.string.CipherBusiness__cat_other
)

@Composable
private fun localizedCategories(stored: String): String {
  val parts = mutableListOf<String>()
  for (value in stored.split(",").map { it.trim() }.filter { it.isNotBlank() }) {
    val match = BUSINESS_CATEGORIES.firstOrNull { it.first == value }
    parts += if (match != null) stringResource(match.second) else value
  }
  return parts.joinToString(", ")
}

@Composable
private fun BusinessHeader(name: String, summary: AnnotatedString, verified: Boolean) {
  Column(modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp)) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      AnimatedContent(
        targetState = name,
        transitionSpec = {
          fadeIn(animationSpec = tween(200)) togetherWith
            fadeOut(animationSpec = tween(200)) using SizeTransform(clip = false)
        },
        label = "cipher-business-header-name"
      ) { currentName ->
        Text(text = currentName, style = MaterialTheme.typography.titleLarge)
      }
      AnimatedVisibility(
        visible = verified,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically()
      ) {
        Icon(
          painter = painterResource(R.drawable.ic_cipher_business_20),
          contentDescription = stringResource(R.string.CipherBusiness__verified_badge),
          tint = Color.Unspecified,
          modifier = Modifier.size(20.dp)
        )
      }
    }
    AnimatedVisibility(
      visible = verified,
      enter = fadeIn() + expandVertically(),
      exit = fadeOut() + shrinkVertically()
    ) {
      Text(
        text = stringResource(R.string.CipherBusiness__verified_badge),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp)
      )
    }
    AnimatedVisibility(
      visible = summary.isNotEmpty(),
      enter = fadeIn() + expandVertically(),
      exit = fadeOut() + shrinkVertically()
    ) {
      Text(
        text = summary,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 6.dp)
      )
    }
  }
}

@Composable
private fun Field(
  labelRes: Int,
  value: String,
  onValueChange: (String) -> Unit,
  singleLine: Boolean = true,
  keyboardType: KeyboardType = KeyboardType.Text
) {
  TextFields.TextField(
    value = value,
    onValueChange = onValueChange,
    label = { Text(stringResource(labelRes)) },
    singleLine = singleLine,
    keyboardOptions = KeyboardOptions(
      keyboardType = keyboardType,
      capitalization = if (keyboardType == KeyboardType.Text) {
        KeyboardCapitalization.Sentences
      } else {
        KeyboardCapitalization.None
      },
      imeAction = if (singleLine) ImeAction.Next else ImeAction.Default
    ),
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 24.dp, vertical = 8.dp)
  )
}

@Composable
private fun SaveButton(busy: Boolean, labelRes: Int = R.string.CipherBusiness__save, onClick: () -> Unit) {
  Buttons.LargePrimary(
    onClick = onClick,
    enabled = !busy,
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 24.dp, vertical = 16.dp)
  ) {
    AnimatedContent(
      targetState = busy,
      transitionSpec = {
        fadeIn(animationSpec = tween(200)) togetherWith
          fadeOut(animationSpec = tween(200)) using SizeTransform(clip = false)
      },
      label = "cipher-business-save-button"
    ) { isBusy ->
      if (isBusy) {
        CircularProgressIndicator(
          modifier = Modifier.size(20.dp),
          color = MaterialTheme.colorScheme.onPrimary,
          strokeWidth = 2.dp
        )
      } else {
        Text(stringResource(labelRes))
      }
    }
  }
}

@Composable
private fun ProfileForm(
  initial: CipherBusiness.Profile?,
  busy: Boolean,
  onSave: (CipherBusiness.Profile) -> Unit
) {
  var name by remember(initial) { mutableStateOf(initial?.name ?: "") }
  var description by remember(initial) { mutableStateOf(initial?.description ?: "") }
  var categories by remember(initial) {
    mutableStateOf(
      (initial?.category ?: "").split(",").map { it.trim() }
        .filter { it in BUSINESS_CATEGORIES.map { c -> c.first } }
        .take(3)
    )
  }
  var email by remember(initial) { mutableStateOf(initial?.email ?: "") }
  var hours by remember(initial) { mutableStateOf(initial?.hours ?: "") }
  var address by remember(initial) { mutableStateOf(initial?.address ?: "") }
  var website by remember(initial) { mutableStateOf(initial?.website ?: "") }
  var active by remember(initial) { mutableStateOf(initial?.isActive ?: true) }

  Column {
    if (initial?.isBusinessVerified == true) {
      Rows.TextRow(
        text = stringResource(R.string.CipherBusiness__verified_badge),
        icon = painterResource(R.drawable.ic_cipher_business_24)
      )
    }
    Field(R.string.CipherBusiness__business_name, name, { name = it })
    // WhatsApp Business category picker: choose up to three from
    // the fixed list, no free text, original multi-select dialog.
    Rows.MultiSelectRow(
      text = stringResource(R.string.CipherBusiness__categories),
      labels = BUSINESS_CATEGORIES.map { stringResource(it.second) }.toTypedArray(),
      values = BUSINESS_CATEGORIES.map { it.first }.toTypedArray(),
      selection = categories.toTypedArray(),
      noSelectionLabel = stringResource(R.string.CipherBusiness__categories_none),
      onSelectionChanged = { categories = it.toList().take(3) }
    )
    Rows.TextRow(
      text = stringResource(R.string.CipherBusiness__categories_hint),
      label = stringResource(R.string.CipherBusiness__categories_max)
    )
    Field(R.string.CipherBusiness__description, description, { description = it }, singleLine = false)
    Field(R.string.CipherBusiness__hours, hours, { hours = it })
    Field(R.string.CipherBusiness__address, address, { address = it })
    Field(R.string.CipherBusiness__email, email, { email = it }, keyboardType = KeyboardType.Email)
    Field(R.string.CipherBusiness__website, website, { website = it }, keyboardType = KeyboardType.Uri)
    Rows.ToggleRow(
      checked = active,
      text = stringResource(R.string.CipherBusiness__active),
      label = stringResource(R.string.CipherBusiness__active_summary),
      onCheckChanged = { active = it }
    )
    SaveButton(busy = busy || name.isBlank()) {
      onSave(
        CipherBusiness.Profile(
          businessId = initial?.businessId,
          userId = initial?.userId,
          name = name,
          description = description,
          category = categories.joinToString(", "),
          hours = hours,
          address = address,
          website = website,
          email = email,
          isActive = active,
          isBusinessVerified = initial?.isBusinessVerified == true,
          welcomeEnabled = initial?.welcomeEnabled == true,
          welcomeMessage = initial?.welcomeMessage ?: "",
          awayEnabled = initial?.awayEnabled == true,
          awayMessage = initial?.awayMessage ?: ""
        )
      )
    }
  }
}

@Composable
private fun ProductForm(
  initial: CipherBusiness.Product,
  busy: Boolean,
  onSave: (CipherBusiness.Product) -> Unit,
  onDelete: (CipherBusiness.Product) -> Unit
) {
  var name by remember(initial) { mutableStateOf(initial.name) }
  var description by remember(initial) { mutableStateOf(initial.description) }
  var price by remember(initial) {
    mutableStateOf(if (initial.price == 0.0) "" else initial.price.toString())
  }
  var currency by remember(initial) { mutableStateOf(initial.currency) }
  var imageUrl by remember(initial) { mutableStateOf(initial.imageUrl) }
  var available by remember(initial) { mutableStateOf(initial.isAvailable) }

  Column {
    Field(R.string.CipherBusiness__product_name, name, { name = it })
    Field(R.string.CipherBusiness__description, description, { description = it }, singleLine = false)
    Field(R.string.CipherBusiness__price, price, { price = it }, keyboardType = KeyboardType.Decimal)
    Field(R.string.CipherBusiness__currency, currency, { currency = it })
    Field(R.string.CipherBusiness__image_url, imageUrl, { imageUrl = it }, keyboardType = KeyboardType.Uri)
    Rows.ToggleRow(
      checked = available,
      text = stringResource(R.string.CipherBusiness__available),
      onCheckChanged = { available = it }
    )
    SaveButton(busy = busy || name.isBlank()) {
      onSave(
        initial.copy(
          name = name,
          description = description,
          price = price.toDoubleOrNull() ?: 0.0,
          currency = currency.ifBlank { "EGP" },
          imageUrl = imageUrl,
          isAvailable = available
        )
      )
    }
    if (initial.id != null) {
      Rows.TextRow(
        text = stringResource(R.string.CipherBusiness__delete),
        icon = SignalIcons.Trash.painter,
        foregroundTint = MaterialTheme.colorScheme.error,
        onClick = { onDelete(initial) }
      )
    }
  }
}

@Composable
private fun QuickRepliesForm(
  replies: List<CipherBusiness.QuickReply>,
  busy: Boolean,
  onAdd: (CipherBusiness.QuickReply) -> Unit,
  onDelete: (CipherBusiness.QuickReply) -> Unit
) {
  var shortcut by remember { mutableStateOf("") }
  var message by remember { mutableStateOf("") }
  Column {
    if (replies.isEmpty()) {
      Rows.TextRow(text = stringResource(R.string.CipherBusiness__empty))
    }
    for (reply in replies) {
      Rows.TextRow(
        text = AnnotatedString("/" + reply.shortcut),
        label = CipherBusinessFormatting.annotated(reply.message),
        icon = SignalIcons.Chat.painter,
        onLongClick = { onDelete(reply) }
      )
    }
    Dividers.Default()
    Field(R.string.CipherBusiness__shortcut, shortcut, { shortcut = it })
    Field(R.string.CipherBusiness__message, message, { message = it }, singleLine = false)
    SaveButton(busy = busy || message.isBlank(), labelRes = R.string.CipherBusiness__add_quick_reply) {
      onAdd(CipherBusiness.QuickReply(null, shortcut, message))
      shortcut = ""
      message = ""
    }
  }
}

@Composable
private fun AutomationForm(
  initial: CipherBusiness.Profile?,
  busy: Boolean,
  greeting: Boolean,
  onSave: (Boolean, String, Boolean, String) -> Unit
) {
  var welcomeOn by remember(initial) { mutableStateOf(initial?.welcomeEnabled == true) }
  var welcomeText by remember(initial) { mutableStateOf(initial?.welcomeMessage ?: "") }
  var awayOn by remember(initial) { mutableStateOf(initial?.awayEnabled == true) }
  var awayText by remember(initial) { mutableStateOf(initial?.awayMessage ?: "") }
  Column {
    if (greeting) {
      Rows.ToggleRow(
        checked = welcomeOn,
        text = stringResource(R.string.CipherBusiness__welcome),
        label = stringResource(R.string.CipherBusiness__welcome_summary),
        onCheckChanged = { welcomeOn = it }
      )
      AnimatedVisibility(
        visible = welcomeOn,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically()
      ) {
        Field(R.string.CipherBusiness__message, welcomeText, { welcomeText = it }, singleLine = false)
      }
    } else {
      Rows.ToggleRow(
        checked = awayOn,
        text = stringResource(R.string.CipherBusiness__away),
        label = stringResource(R.string.CipherBusiness__away_summary),
        onCheckChanged = { awayOn = it }
      )
      AnimatedVisibility(
        visible = awayOn,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically()
      ) {
        Field(R.string.CipherBusiness__message, awayText, { awayText = it }, singleLine = false)
      }
    }
    SaveButton(busy = busy) { onSave(welcomeOn, welcomeText, awayOn, awayText) }
  }
}

@Composable
private fun LabelsForm(
  labels: List<CipherBusiness.Label>,
  busy: Boolean,
  assignRecipient: Recipient?,
  onAdd: (CipherBusiness.Label) -> Unit,
  onDelete: (CipherBusiness.Label) -> Unit,
  onAssign: (CipherBusiness.Label?) -> Unit
) {
  var name by remember { mutableStateOf("") }
  Column {
    if (assignRecipient != null) {
      Rows.TextRow(
        text = stringResource(R.string.CipherBusiness__assign_label),
        label = assignRecipient.getDisplayName(LocalContext.current),
        icon = SignalIcons.Folder.painter
      )
      Rows.TextRow(
        text = stringResource(R.string.CipherBusiness__no_label),
        icon = SignalIcons.XCircle.painter,
        onClick = { onAssign(null) }
      )
    }
    if (labels.isEmpty()) {
      Rows.TextRow(text = stringResource(R.string.CipherBusiness__empty))
    }
    for (label in labels) {
      Rows.TextRow(
        text = label.name,
        icon = SignalIcons.Folder.painter,
        onClick = if (assignRecipient != null) ({ onAssign(label) }) else null,
        onLongClick = { onDelete(label) }
      )
    }
    Dividers.Default()
    Field(R.string.CipherBusiness__label_name, name, { name = it })
    SaveButton(busy = busy || name.isBlank(), labelRes = R.string.CipherBusiness__add_label) {
      onAdd(CipherBusiness.Label("custom:$name", name, "", key = "custom", custom = name))
      name = ""
    }
  }
}

@Composable
private fun AgentsForm(
  agents: List<CipherBusiness.Agent>,
  memberships: List<CipherBusiness.Membership> = emptyList(),
  onRespondInvite: (CipherBusiness.Membership, Boolean) -> Unit = { _, _ -> },
  busy: Boolean,
  onAdd: (String, String) -> Unit,
  onCycleRole: (CipherBusiness.Agent) -> Unit,
  onRemove: (CipherBusiness.Agent) -> Unit
) {
  var username by remember { mutableStateOf("") }
  Column {
    for (membership in memberships.filter { it.status == "invited" }) {
      Rows.TextRow(
        text = membership.businessName.ifBlank { stringResource(R.string.CipherBusiness__agents) },
        label = roleLabel(membership.role) + " · " + stringResource(R.string.CipherBusiness__tap_status),
        icon = SignalIcons.Invite.painter,
        onClick = { onRespondInvite(membership, true) },
        onLongClick = { onRespondInvite(membership, false) }
      )
    }
    if (agents.isEmpty() && memberships.none { it.status == "invited" }) {
      Rows.TextRow(text = stringResource(R.string.CipherBusiness__empty))
    }
    for (agent in agents) {
      Rows.TextRow(
        text = agent.displayName.ifBlank { agent.username },
        label = listOf(
          "@" + agent.username,
          roleLabel(agent.role),
          stringResource(R.string.CipherBusiness__tap_role)
        ).joinToString(" · "),
        icon = SignalIcons.PersonCircle.painter,
        onClick = { onCycleRole(agent) },
        onLongClick = { onRemove(agent) }
      )
    }
    Dividers.Default()
    Field(R.string.CipherBusiness__agent_username, username, { username = it })
    SaveButton(busy = busy || username.isBlank(), labelRes = R.string.CipherBusiness__add_agent) {
      onAdd(username, "agent")
      username = ""
    }
  }
}

@Composable
private fun OrderFooter(
  products: List<CipherBusiness.Product>,
  cart: Map<String, Int>,
  busy: Boolean,
  onSend: (String) -> Unit
) {
  var note by remember { mutableStateOf("") }
  val chosen = products.mapNotNull { product ->
    val qty = cart[product.id ?: product.name] ?: 0
    if (qty > 0) product to qty else null
  }
  Column {
    Dividers.Default()
    AnimatedContent(
      targetState = chosen.isEmpty(),
      transitionSpec = {
        fadeIn(animationSpec = tween(200)) togetherWith
          fadeOut(animationSpec = tween(200)) using SizeTransform(clip = false)
      },
      label = "cipher-business-cart"
    ) { isEmpty ->
    Column {
    if (isEmpty) {
      Rows.TextRow(text = stringResource(R.string.CipherBusiness__cart_empty))
    } else {
      val total = chosen.sumOf { it.first.price * it.second }
      Rows.TextRow(
        text = stringResource(
          R.string.CipherBusiness__total,
          CipherBusiness.formatPrice(total, chosen.first().first.currency)
        ),
        icon = SignalIcons.Payment.painter
      )
      Field(R.string.CipherBusiness__order_note, note, { note = it }, singleLine = false)
      SaveButton(busy = busy, labelRes = R.string.CipherBusiness__send_order) { onSend(note) }
    }
    }
    }
  }
}

@Composable
private fun orderStatusLabel(status: String): String = stringResource(
  when (status) {
    "confirmed", "paid" -> R.string.CipherBusiness__status_confirmed
    "delivered" -> R.string.CipherBusiness__status_completed
    "cancelled" -> R.string.CipherBusiness__status_cancelled
    else -> R.string.CipherBusiness__status_pending
  }
)

@Composable
private fun roleLabel(role: String): String = stringResource(
  when (role) {
    "admin" -> R.string.CipherBusiness__role_admin
    "viewer" -> R.string.CipherBusiness__role_viewer
    else -> R.string.CipherBusiness__role_agent
  }
)
