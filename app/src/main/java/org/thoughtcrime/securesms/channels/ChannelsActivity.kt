/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.channels

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.rotate
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.expandVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.signal.core.ui.compose.QrCode
import org.signal.core.ui.compose.QrCodeData
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.PassphraseRequiredActivity
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.supabase.business.CipherBusinessActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.conversation.CipherMarkdown
import org.thoughtcrime.securesms.conversation.CipherMarkdownPreviewTransformation
import org.thoughtcrime.securesms.conversation.CipherInviteCardsView
import org.thoughtcrime.securesms.conversation.CipherInviteLink
import org.thoughtcrime.securesms.conversation.CipherInvitePreviewCache
import org.thoughtcrime.securesms.conversation.cipherMarkdownRendered
import org.thoughtcrime.securesms.supabase.CipherBackend
import com.google.accompanist.drawablepainter.rememberDrawablePainter
import org.signal.emoji.EmojiProvider
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.util.Date

/**
 * Cipher Channels (Beta-only). Original Cipher design language only:
 * SignalTheme, the original top bar, Rows list rows like Settings /
 * conversation lists, original typography and surfaces. No new visual
 * language is invented here.
 *
 * Gating: entry points are hidden unless
 * [CipherBackend.channelsVisible] (accepted beta + 'channels' flag),
 * this activity re-checks the server status on launch and finishes for
 * non-accepted users, and every server RPC re-checks accepted-beta
 * (migration 202612190003). A non-beta user sees nothing and can call
 * nothing.
 */
class ChannelsActivity : PassphraseRequiredActivity() {
  companion object {
    @JvmStatic
    fun createIntent(context: Context): Intent =
      Intent(context, ChannelsActivity::class.java)

    /** Opens straight into the create-channel dialog (Updates menu). */
    @JvmStatic
    fun createChannelIntent(context: Context): Intent =
      Intent(context, ChannelsActivity::class.java)
        .putExtra(EXTRA_CREATE_CHANNEL, true)

    private const val EXTRA_CREATE_CHANNEL = "cipher_create_channel"

    @JvmStatic
    fun createIntent(context: Context, channelId: String): Intent =
      Intent(context, ChannelsActivity::class.java)
        .setData(Uri.parse(CipherBackend.channelDeepLink(channelId)))
  }

  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    super.onCreate(savedInstanceState, ready)
    // cipher://channel/<id> deep link. Gating is unchanged: the root
    // re-checks accepted-beta from the server and finishes for
    // anyone else, and cipher_get_channel re-checks server-side.
    val deepLinkChannelId = intent?.data
      ?.takeIf { it.scheme == "cipher" && it.host == "channel" }
      ?.lastPathSegment?.takeIf { it.isNotBlank() }
    setContent {
      SignalTheme {
        ChannelsRoot(deepLinkChannelId,
        createChannel = intent?.getBooleanExtra(EXTRA_CREATE_CHANNEL, false) == true,
        onClose = { finish() })
      }
    }
  }
}

/** Signal emoji artwork exactly as group chat renders it
 *  (EmojiProvider sprite), never the plain system emoji font.
 *  Unknown emoji fall back to text like the original keyboard. */
@Composable
private fun ChannelEmoji(emoji: String, size: androidx.compose.ui.unit.Dp,
                         modifier: Modifier = Modifier) {
  val context = LocalContext.current
  val preferSystem = SignalStore.settings.isPreferSystemEmoji
  val drawable = remember(emoji, preferSystem) {
    if (emoji.isEmpty()) null
    else EmojiProvider.getEmojiDrawable(context, emoji, true)
  }
  if (drawable != null) {
    androidx.compose.foundation.Image(
      painter = rememberDrawablePainter(drawable),
      contentDescription = emoji,
      modifier = modifier.size(size))
  } else if (emoji.isNotEmpty()) {
    Text(emoji, fontSize = size.value.sp, maxLines = 1,
      modifier = modifier.size(size))
  }
}

/**
 * Channel text with invite links rendered as the same rich invite
 * card used in chat bubbles: the raw group/channel link is stripped
 * from the text and the card (avatar, name, count, Join/Follow) is
 * shown under it. Formatting still renders for the remaining text.
 */
@Composable
private fun InviteAwareText(
  text: String,
  style: TextStyle,
  color: Color = Color.Unspecified,
  maxLines: Int = Int.MAX_VALUE
) {
  val (cleaned, invites) = remember(text) { CipherInviteLink.strip(text) }
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    if (cleaned.isNotEmpty()) {
      Text(
        cipherMarkdownRendered(cleaned),
        style = style, color = color, maxLines = maxLines
      )
    }
    if (invites.isNotEmpty()) {
      AndroidView(
        factory = { ctx -> CipherInviteCardsView(ctx) },
        update = { view ->
          val key = invites.joinToString("|") { it.url }
          if (view.tag != key) {
            view.tag = key
            view.bind(invites)
          }
        },
        modifier = Modifier.fillMaxWidth()
      )
    }
  }
}


// Channel chat uses the original Cipher conversation design, copied
// from the private/group chat resources: incoming bubble
// surfaceVariant, 18dp corner radius collapsing to 4dp on the
// clustered start side (message_bubble_background_received_*),
// 12dp horizontal / 7dp vertical bubble padding
// (message_bubble_horizontal_padding / _top_padding /
// _bottom_padding), 16sp body, 12sp footer, group avatar 28dp in
// the 52dp group gutter, compose bubble surfaceVariant radius 20dp
// (compose_background) with 12dp margins. No parallel design.

private sealed interface ChannelsScreen {
  data object Home : ChannelsScreen
  data class Detail(
    val channel: CipherBackend.CipherChannel, val searchMode: Boolean = false
  ) : ChannelsScreen
  data class Responses(
    val channel: CipherBackend.CipherChannel,
    val post: CipherBackend.CipherChannelPost
  ) : ChannelsScreen
  data class Info(val channel: CipherBackend.CipherChannel) : ChannelsScreen
  data class Settings(val channel: CipherBackend.CipherChannel) : ChannelsScreen
  data class Alerts(val channel: CipherBackend.CipherChannel) : ChannelsScreen
  data class Link(val channel: CipherBackend.CipherChannel) : ChannelsScreen
  data class Insights(val channel: CipherBackend.CipherChannel) : ChannelsScreen
  data class MediaLinks(val channel: CipherBackend.CipherChannel) : ChannelsScreen
  data class Members(
    val channel: CipherBackend.CipherChannel, val admins: Boolean
  ) : ChannelsScreen
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChannelsRoot(deepLinkChannelId: String?, createChannel: Boolean = false, onClose: () -> Unit) {
  val context = LocalContext.current
  var allowed by remember { mutableStateOf<Boolean?>(null) }
  var screen by remember { mutableStateOf<ChannelsScreen>(ChannelsScreen.Home) }

  // 8.38.31: a beta gate reaching here already survived the forced
  // session refresh + fresh-JWT retry in CipherBackend.rest(), so
  // clear the stale beta cache and close instead of showing a
  // connection error. A dead session keeps cache/data and routes
  // to the original session-ended / re-login path.
  fun handleBetaGateLost() {
    CipherBackend.clearBetaCache(context)
    allowed = false
    onClose()
  }
  fun handleSessionExpired() {
    CipherBackend.onChannelsSessionExpired(context)
  }

  LaunchedEffect(Unit) {
    // Server-authoritative re-check: a stale cache or a direct intent
    // must not let a pending/rejected/removed user in.
    val status = withContext(Dispatchers.IO) {
      runCatching { CipherBackend.refreshBetaStatus(context) }.getOrNull()
    }
    allowed = (status ?: CipherBackend.cachedBetaStatus(context)) == "accepted" &&
      CipherBackend.isFeatureEnabled(context, "channels")
    if (allowed == false) {
      onClose()
    } else if (deepLinkChannelId != null) {
      try {
        val channel = withContext(Dispatchers.IO) {
          CipherBackend.getChannel(context, deepLinkChannelId)
        }
        screen = ChannelsScreen.Detail(channel)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        when {
          CipherBackend.isBetaGateError(e) -> handleBetaGateLost()
          CipherBackend.isSessionExpiredError(e) -> handleSessionExpired()
          else -> Unit
        }
      }
    }
  }

  Scaffold(
    topBar = {
      if (screen !is ChannelsScreen.Detail) TopAppBar(
        title = {
          Text(
            when (val s = screen) {
              is ChannelsScreen.Detail -> s.channel.name
              is ChannelsScreen.Responses ->
                stringResource(R.string.CipherChannel__responses_title)
              is ChannelsScreen.Info ->
                stringResource(R.string.CipherChannel__info_title)
              is ChannelsScreen.Settings ->
                stringResource(R.string.CipherChannel__settings_title)
              is ChannelsScreen.Alerts ->
                stringResource(R.string.CipherChannel__alerts_title)
              is ChannelsScreen.Link ->
                stringResource(R.string.CipherChannel__channel_link)
              is ChannelsScreen.Insights ->
                stringResource(R.string.CipherChannel__insights_title)
              is ChannelsScreen.MediaLinks ->
                stringResource(R.string.CipherChannel__media_links_title)
              is ChannelsScreen.Members -> stringResource(
                if (s.admins) R.string.CipherChannel__admins_title
                else R.string.CipherChannel__followers_title)
              else -> stringResource(R.string.CipherChannel__title)
            },
            fontWeight = FontWeight.SemiBold
          )
        },
        navigationIcon = {
          IconButton(onClick = {
            screen = when (val s = screen) {
              is ChannelsScreen.Responses -> ChannelsScreen.Detail(s.channel)
              is ChannelsScreen.Detail -> ChannelsScreen.Home
              is ChannelsScreen.Info -> ChannelsScreen.Detail(s.channel)
              is ChannelsScreen.Settings -> ChannelsScreen.Info(s.channel)
              is ChannelsScreen.Alerts -> ChannelsScreen.Info(s.channel)
              is ChannelsScreen.Link -> ChannelsScreen.Info(s.channel)
              is ChannelsScreen.Insights -> ChannelsScreen.Info(s.channel)
              is ChannelsScreen.MediaLinks -> ChannelsScreen.Info(s.channel)
              is ChannelsScreen.Members -> ChannelsScreen.Info(s.channel)
              else -> { onClose(); s }
            }
          }) {
            Icon(SignalIcons.ArrowStart.imageVector, contentDescription = null)
          }
        }
      )
    }
  ) { padding ->
    Box(Modifier.fillMaxSize().padding(padding)) {
      when {
        allowed == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          CircularProgressIndicator()
        }
        allowed == false -> Text(
          stringResource(R.string.CipherChannel__beta_only),
          modifier = Modifier.padding(24.dp)
        )
        screen is ChannelsScreen.Responses -> {
          val s = screen as ChannelsScreen.Responses
          QuestionResponsesScreen(s.channel, s.post)
        }
        screen is ChannelsScreen.Detail -> {
          val detail = screen as ChannelsScreen.Detail
          ChannelDetailScreen(
            detail.channel, detail.searchMode,
            onBack = { screen = ChannelsScreen.Home },
            onOpenResponses = { post ->
              screen = ChannelsScreen.Responses(detail.channel, post)
            },
            onOpenInfo = { screen = ChannelsScreen.Info(it) }
          )
        }
        screen is ChannelsScreen.Info -> {
          val info = screen as ChannelsScreen.Info
          ChannelInfoScreen(
            info.channel,
            onChannelChanged = { screen = ChannelsScreen.Info(it) },
            onOpenSettings = { screen = ChannelsScreen.Settings(it) },
            onOpenAlerts = { screen = ChannelsScreen.Alerts(it) },
            onOpenLink = { screen = ChannelsScreen.Link(it) },
            onOpenInsights = { screen = ChannelsScreen.Insights(it) },
            onOpenMediaLinks = { screen = ChannelsScreen.MediaLinks(it) },
            onOpenMembers = { ch, admins ->
              screen = ChannelsScreen.Members(ch, admins)
            },
            onSearchPosts = {
              screen = ChannelsScreen.Detail(it, searchMode = true)
            },
            onLeftChannel = { screen = ChannelsScreen.Home }
          )
        }
        screen is ChannelsScreen.Settings -> {
          val st = screen as ChannelsScreen.Settings
          ChannelSettingsScreen(st.channel,
            onSaved = { screen = ChannelsScreen.Info(it) },
            onLeftChannel = { screen = ChannelsScreen.Home })
        }
        screen is ChannelsScreen.Alerts -> {
          val al = screen as ChannelsScreen.Alerts
          ChannelAlertsScreen(al.channel) { screen = ChannelsScreen.Info(it) }
        }
        screen is ChannelsScreen.Link ->
          ChannelLinkScreen((screen as ChannelsScreen.Link).channel)
        screen is ChannelsScreen.Insights ->
          ChannelInsightsScreen((screen as ChannelsScreen.Insights).channel)
        screen is ChannelsScreen.MediaLinks ->
          ChannelMediaLinksScreen((screen as ChannelsScreen.MediaLinks).channel)
        screen is ChannelsScreen.Members -> {
          val mb = screen as ChannelsScreen.Members
          ChannelMembersScreen(mb.channel, mb.admins)
        }
        else -> ChannelsHomeScreen(createChannel = createChannel,
          onBetaGateLost = { handleBetaGateLost() },
          onSessionExpired = { handleSessionExpired() },
          onOpen = { screen = ChannelsScreen.Detail(it) })
      }
    }
  }
}

/**
 * Business identity on a channel (migration 202612190005): the
 * emerald storefront is the verified-business badge, admin-granted
 * server-side and distinct from the blue badge / official label.
 * Unverified business channels get the written label only.
 */
@Composable
private fun BusinessChannelLabel(channel: CipherBackend.CipherChannel) {
  if (!channel.isBusinessChannel) return
  Row(verticalAlignment = Alignment.CenterVertically) {
    if (channel.isBusinessVerified) {
      Icon(
        painter = painterResource(R.drawable.ic_cipher_business_20),
        contentDescription = stringResource(
          R.string.CipherBusiness__verified_badge),
        tint = Color.Unspecified,
        modifier = Modifier.size(16.dp)
      )
      Spacer(Modifier.size(4.dp))
    }
    Text(
      stringResource(
        if (channel.isBusinessVerified) {
          R.string.CipherBusiness__verified_badge
        } else {
          R.string.CipherBusiness__channel_label
        }
      ) + (channel.businessCategory?.let { " · $it" } ?: ""),
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.primary
    )
  }
}

@Composable
private fun ChannelRow(
  channel: CipherBackend.CipherChannel,
  onFollow: (() -> Unit)? = null,
  onOpen: () -> Unit
) {
  val unread = channel.unreadCount > 0
  Row(
    modifier = Modifier.fillMaxWidth().clickable { onOpen() }
      .padding(horizontal = 16.dp, vertical = 9.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    ChannelAvatarImage(channel, 52)
    Column(Modifier.weight(1f).padding(start = 12.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(channel.name, fontSize = 17.sp,
          color = MaterialTheme.colorScheme.onSurface,
          fontWeight = FontWeight.Medium, maxLines = 1,
          overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (channel.lastPostAtMillis > 0 && onFollow == null) {
          Text(
            channelTimeLabel(channel.lastPostAtMillis),
            style = MaterialTheme.typography.labelMedium,
            color = if (unread) MaterialTheme.colorScheme.primary
              else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal
          )
        }
      }
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
          if (onFollow != null) {
            "@${channel.handle} · " + stringResource(
              R.string.CipherChannel__followers, channel.followerCount.toInt())
          } else {
            channelPreviewText(channel)
          },
          style = MaterialTheme.typography.bodyMedium,
          color = if (unread && onFollow == null)
            MaterialTheme.colorScheme.onSurface
          else MaterialTheme.colorScheme.onSurfaceVariant,
          fontWeight = if (unread && onFollow == null) FontWeight.SemiBold
            else FontWeight.Normal,
          maxLines = 1, overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f)
        )
        if (unread && onFollow == null) {
          Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary) {
            Text(
              if (channel.unreadCount > 99) "99+"
              else channel.unreadCount.toString(),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onPrimary,
              modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
            )
          }
        }
      }
    }
    when {
      onFollow != null -> Surface(
        onClick = onFollow,
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.padding(start = 8.dp)
      ) { Text(stringResource(R.string.CipherChannel__follow),
          style = MaterialTheme.typography.labelLarge,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colorScheme.onPrimaryContainer,
          modifier = Modifier.padding(horizontal = 18.dp, vertical = 7.dp)) }
      channel.isMine || channel.isAdmin -> Text(
        stringResource(
          if (channel.isMine) R.string.CipherChannel__owner
          else R.string.CipherChannel__admin_badge),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 8.dp))
    }
  }
}

@Composable
private fun channelPreviewText(channel: CipherBackend.CipherChannel): String {
  channel.lastPostPreview?.takeIf { it.isNotBlank() }?.let {
    // Never show a raw app link as the row preview (WA shows the last
    // post text); strip every recognised form, label if link-only.
    val (stripped, invites) =
      CipherInviteLink.strip(CipherMarkdown.parse(it).convertedText)
    val cleaned = stripped.replace(Regex("\\s+"), " ").trim()
    if (cleaned.isNotBlank()) return cleaned
    if (invites.isNotEmpty()) {
      return stringResource(when (invites.first().kind) {
        CipherInviteLink.Kind.GROUP -> R.string.CipherInvite__group_invite
        CipherInviteLink.Kind.CHANNEL -> R.string.CipherInvite__channel_invite
        CipherInviteLink.Kind.USER -> R.string.CipherInvite__user_invite
        CipherInviteLink.Kind.STICKER -> R.string.CipherInvite__sticker_invite
      })
    }
  }
  return stringResource(when (channel.lastPostKind) {
    "photo" -> R.string.CipherChannel__photo
    "video" -> R.string.CipherChannel__video
    "poll" -> R.string.CipherChannel__poll
    "quiz" -> R.string.CipherChannel__quiz
    "question" -> R.string.CipherChannel__question
    else -> R.string.CipherChannel__empty_posts
  })
}

private fun channelTimeLabel(millis: Long): String {
  val date = java.util.Calendar.getInstance().apply { timeInMillis = millis }
  val today = java.util.Calendar.getInstance()
  return if (date.get(java.util.Calendar.YEAR) ==
      today.get(java.util.Calendar.YEAR) &&
    date.get(java.util.Calendar.DAY_OF_YEAR) ==
      today.get(java.util.Calendar.DAY_OF_YEAR)) {
    DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(millis))
  } else {
    DateFormat.getDateInstance(DateFormat.SHORT).format(Date(millis))
  }
}

@Composable
private fun ChannelAvatar(name: String) {
  Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer,
    modifier = Modifier.size(48.dp)) {
    Box(contentAlignment = Alignment.Center) {
      Text(name.trim().firstOrNull()?.uppercase() ?: "C",
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onPrimaryContainer)
    }
  }
}

@Composable
private fun ChannelsHomeScreen(
  createChannel: Boolean = false,
  onBetaGateLost: () -> Unit = {},
  onSessionExpired: () -> Unit = {},
  onOpen: (CipherBackend.CipherChannel) -> Unit
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var mine by remember { mutableStateOf<List<CipherBackend.CipherChannel>>(emptyList()) }
  var discover by remember { mutableStateOf<List<CipherBackend.CipherChannel>>(emptyList()) }
  var query by remember { mutableStateOf("") }
  // Each list loads and fails independently (8.38.23): one transient
  // failure must not hide the other list, and a failed refresh keeps
  // the already-shown (cached) rows with an error + Retry row instead
  // of replacing the whole screen with a dead-end error.
  var mineLoaded by remember { mutableStateOf(false) }
  var discoverLoaded by remember { mutableStateOf(false) }
  var loadingMine by remember { mutableStateOf(false) }
  var loadingDiscover by remember { mutableStateOf(false) }
  var mineError by remember { mutableStateOf(false) }
  var discoverError by remember { mutableStateOf(false) }
  var followFailed by remember { mutableStateOf<CipherBackend.CipherChannel?>(null) }
  var followBusyId by remember { mutableStateOf<String?>(null) }
  var showCreate by remember { mutableStateOf(createChannel) }
  // Sequence guards: only the newest request for each list may apply
  // its result, so a slow earlier search can never overwrite a newer
  // one (the debounce effect below also cancels the previous search).
  var mineSeq by remember { mutableStateOf(0) }
  var discoverSeq by remember { mutableStateOf(0) }

  suspend fun refreshMine() {
    val seq = ++mineSeq
    loadingMine = true
    try {
      val result = withContext(Dispatchers.IO) { CipherBackend.myChannels(context) }
      if (seq == mineSeq) {
        mine = result; mineLoaded = true; mineError = false
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      if (seq == mineSeq) when {
        // Post-refresh beta gate / dead session: no generic error,
        // rows already shown are preserved (8.38.31).
        CipherBackend.isBetaGateError(e) -> {
          mineError = false; onBetaGateLost()
        }
        CipherBackend.isSessionExpiredError(e) -> {
          mineError = false; onSessionExpired()
        }
        else -> mineError = true
      }
    } finally {
      if (seq == mineSeq) loadingMine = false
    }
  }

  suspend fun refreshDiscover(search: String) {
    val seq = ++discoverSeq
    loadingDiscover = true
    try {
      val result = withContext(Dispatchers.IO) {
        CipherBackend.discoverChannels(context, search.ifBlank { null })
      }
      // Discard if a newer search started, or the text changed while
      // this request was in flight (its debounced reload is pending).
      if (seq == discoverSeq && search == query) {
        discover = result; discoverLoaded = true; discoverError = false
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      if (seq == discoverSeq && search == query) when {
        CipherBackend.isBetaGateError(e) -> {
          discoverError = false; onBetaGateLost()
        }
        CipherBackend.isSessionExpiredError(e) -> {
          discoverError = false; onSessionExpired()
        }
        else -> discoverError = true
      }
    } finally {
      if (seq == discoverSeq) loadingDiscover = false
    }
  }

  fun load() {
    scope.launch { refreshMine() }
    scope.launch { refreshDiscover(query) }
  }

  fun follow(channel: CipherBackend.CipherChannel) {
    if (followBusyId != null) return
    scope.launch {
      followBusyId = channel.id
      try {
        val followed = withContext(Dispatchers.IO) {
          CipherBackend.followChannel(context, channel.id)
        }
        followFailed = null
        // Apply the server result locally first, so a failed refresh
        // afterwards cannot resurrect the Follow button for a channel
        // that is already followed.
        discover = discover.map { if (it.id == followed.id) followed else it }
        if (mine.none { it.id == followed.id }) mine = listOf(followed) + mine
        mineLoaded = true
        load()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        followFailed = channel
      } finally {
        followBusyId = null
      }
    }
  }

  LaunchedEffect(Unit) { load() }
  var searchStarted by remember { mutableStateOf(false) }
  LaunchedEffect(query) {
    if (!searchStarted) {
      searchStarted = true
      return@LaunchedEffect
    }
    // Debounced search; clearing the text reloads the full list too
    // (previously clearing left the filtered results on screen).
    // Changing the text cancels this effect, aborting the stale load.
    delay(350)
    refreshDiscover(query)
  }

  Column(Modifier.fillMaxSize()) {
    Surface(
      color = MaterialTheme.colorScheme.surfaceVariant,
      shape = RoundedCornerShape(50),
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
      Row(
        Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        Icon(SignalIcons.Search.imageVector, contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(20.dp))
        Box(Modifier.weight(1f).padding(start = 12.dp)) {
          if (query.isEmpty()) {
            Text(stringResource(R.string.CipherChannel__search_hint),
              style = MaterialTheme.typography.bodyLarge,
              color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
          BasicTextField(
            value = query, onValueChange = { query = it }, singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(
              color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier.fillMaxWidth()
          )
        }
        if (query.isNotEmpty()) {
          IconButton(onClick = { query = "" }, modifier = Modifier.size(24.dp)) {
            Icon(SignalIcons.X.imageVector, contentDescription =
              stringResource(R.string.CipherChannel__cancel),
              modifier = Modifier.size(18.dp))
          }
        }
      }
    }
    if ((loadingMine || loadingDiscover) && !mineLoaded && !discoverLoaded &&
      !mineError && !discoverError) {
      // Initial load only: refreshes keep the lists on screen, and a
      // finished-but-failed load always lands on error + Retry below,
      // never on an endless spinner.
      Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
      }
    } else {
      LazyColumn(Modifier.fillMaxSize()) {
        if ((loadingMine || loadingDiscover) &&
          (mineLoaded || discoverLoaded || mineError || discoverError)) {
          item {
            Box(Modifier.fillMaxWidth().padding(vertical = 8.dp),
              contentAlignment = Alignment.Center) {
              CircularProgressIndicator(Modifier.size(20.dp))
            }
          }
        }
        followFailed?.let { failed ->
          item {
            Row(
              Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              Text(stringResource(R.string.CipherChannel__error),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f))
              TextButton(enabled = followBusyId == null,
                onClick = { follow(failed) }) {
                Text(stringResource(R.string.CipherChannel__retry))
              }
              TextButton(onClick = { followFailed = null }) {
                Text(stringResource(R.string.CipherChannel__cancel))
              }
            }
          }
        }
        item {
          Text(stringResource(R.string.CipherChannel__updates_section),
            fontSize = 22.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
          if (mineError) {
            Row(
              Modifier.fillMaxWidth().padding(horizontal = 16.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              Text(stringResource(R.string.CipherChannel__error),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f))
              TextButton(enabled = !loadingMine,
                onClick = { scope.launch { refreshMine() } }) {
                Text(stringResource(R.string.CipherChannel__retry))
              }
            }
          } else if (mineLoaded && mine.isEmpty()) {
            Text(stringResource(R.string.CipherChannel__empty_my),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 16.dp))
          }
        }
        items(mine, key = { "my-${it.id}" }) { channel ->
          ChannelRow(channel) { onOpen(channel) }
        }
        item {
          Text(stringResource(R.string.CipherChannel__find_channels),
            fontSize = 15.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
          if (discoverError) {
            Row(
              Modifier.fillMaxWidth().padding(horizontal = 16.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              Text(stringResource(R.string.CipherChannel__error),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f))
              TextButton(enabled = !loadingDiscover,
                onClick = { scope.launch { refreshDiscover(query) } }) {
                Text(stringResource(R.string.CipherChannel__retry))
              }
            }
          } else if (discoverLoaded && discover.isEmpty()) {
            Text(stringResource(R.string.CipherChannel__empty_discover),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 16.dp))
          }
        }
        items(discover, key = { "discover-${it.id}" }) { channel ->
          ChannelRow(
            channel,
            onFollow = if (!channel.following && !channel.isMine) {
              { follow(channel) }
            } else null
          ) { onOpen(channel) }
        }
      }
    }
  }

  if (showCreate) {
    CreateChannelDialog(
      onDismiss = { showCreate = false },
      onCreated = { channel -> showCreate = false; load(); onOpen(channel) }
    )
  }
}

@Composable
private fun CreateChannelDialog(
  onDismiss: () -> Unit,
  onCreated: (CipherBackend.CipherChannel) -> Unit
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var name by remember { mutableStateOf("") }
  var handle by remember { mutableStateOf("") }
  var description by remember { mutableStateOf("") }
  var busy by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf(false) }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.CipherChannel__create_title)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(name, { name = it }, singleLine = true,
          label = { Text(stringResource(R.string.CipherChannel__name_hint)) })
        OutlinedTextField(handle, { handle = it.lowercase() }, singleLine = true,
          label = { Text(stringResource(R.string.CipherChannel__handle_hint)) })
        OutlinedTextField(description, { description = it },
          label = { Text(stringResource(R.string.CipherChannel__description_hint)) })
        if (error) {
          Text(stringResource(R.string.CipherChannel__handle_taken),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium)
        }
      }
    },
    confirmButton = {
      TextButton(enabled = !busy && name.isNotBlank() && handle.isNotBlank(), onClick = {
        busy = true; error = false
        scope.launch {
          runCatching {
            withContext(Dispatchers.IO) {
              CipherBackend.createChannel(context, handle, name, description)
            }
          }.onSuccess(onCreated).onFailure { error = true }
          busy = false
        }
      }) { Text(stringResource(R.string.CipherChannel__create)) }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) {
        Text(stringResource(R.string.CipherChannel__cancel))
      }
    }
  )
}

/** One rendered row of the channel chat list. */
private sealed interface ChannelChatRow {
  data class Day(val key: String, val millis: Long) : ChannelChatRow
  data class Unread(val count: Int) : ChannelChatRow
  data class Post(
    val post: CipherBackend.CipherChannelPost,
    val clusteredWithPrev: Boolean,
    val clusteredWithNext: Boolean
  ) : ChannelChatRow
}

/**
 * Builds chat rows from posts in ascending (oldest first) order, the
 * same order a private/group conversation renders: date pills above
 * each day, the unread divider above the first unread post, newest
 * post last at the bottom.
 */
private fun buildChannelChatRows(
  posts: List<CipherBackend.CipherChannelPost>,
  unreadDividerPostId: String?,
  unreadCount: Int
): List<ChannelChatRow> {
  val rows = mutableListOf<ChannelChatRow>()
  var lastDay: String? = null
  posts.forEachIndexed { index, post ->
    val day = DateFormat.getDateInstance(DateFormat.MEDIUM)
      .format(Date(post.createdAtMillis))
    if (day != lastDay) {
      lastDay = day
      rows += ChannelChatRow.Day("day-$day-${post.id}", post.createdAtMillis)
    }
    if (post.id == unreadDividerPostId && unreadCount > 0) {
      rows += ChannelChatRow.Unread(unreadCount)
    }
    // Group-chat clustering: consecutive posts from the channel on
    // the same day within an hour collapse like consecutive group
    // messages from one sender.
    fun clusteredWith(other: CipherBackend.CipherChannelPost?) =
      other != null &&
        DateFormat.getDateInstance(DateFormat.MEDIUM)
          .format(Date(other.createdAtMillis)) == day &&
        kotlin.math.abs(post.createdAtMillis -
          other.createdAtMillis) <= 60L * 60L * 1000L
    rows += ChannelChatRow.Post(
      post = post,
      clusteredWithPrev = clusteredWith(posts.getOrNull(index - 1)),
      clusteredWithNext = clusteredWith(posts.getOrNull(index + 1))
    )
  }
  return rows
}

/**
 * Channel chat with the same behaviour as a Cipher private/group
 * conversation: posts ascend oldest-to-newest with the newest at
 * the bottom, the chat opens at the bottom (or at the first unread
 * post), older history loads as you scroll up, new posts arrive at
 * the bottom with the list placement animation (auto-scroll when
 * already at the bottom, a scroll-to-bottom button with a count
 * when reading history), long-press opens the reaction pill + chat
 * action menu as an overlay over a dimmed chat, and tapping the
 * reaction counts pill opens the reaction detail sheet.
 */
@Composable
private fun ChannelDetailScreen(
  initial: CipherBackend.CipherChannel,
  searchMode: Boolean = false,
  onBack: () -> Unit,
  onOpenResponses: (CipherBackend.CipherChannelPost) -> Unit,
  onOpenInfo: (CipherBackend.CipherChannel) -> Unit
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var channel by remember { mutableStateOf(initial) }
  // Always ascending: oldest first, newest last (bottom), like chat.
  // The server returns newest-first pages; every fetch is reversed.
  var posts by remember { mutableStateOf<List<CipherBackend.CipherChannelPost>>(emptyList()) }
  var loading by remember { mutableStateOf(true) }
  var loadingOlder by remember { mutableStateOf(false) }
  var hasMore by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf(false) }
  var notice by remember { mutableStateOf<String?>(null) }
  var showReport by remember { mutableStateOf<String?>(null) } // postId or "" = channel
  var postQuery by remember { mutableStateOf("") }
  var searching by remember { mutableStateOf(searchMode) }
  var replyQuote by remember { mutableStateOf<String?>(null) }
  var replyNonce by remember { mutableStateOf(0) }
  var unreadDividerPostId by remember { mutableStateOf<String?>(null) }
  var unreadDividerCount by remember { mutableStateOf(0) }
  var initialScrolled by remember { mutableStateOf(false) }
  var newBelowCount by remember { mutableStateOf(0) }
  var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
  var menuPostId by remember { mutableStateOf<String?>(null) }
  var menuBounds by remember { mutableStateOf<android.graphics.Rect?>(null) }
  var reactionsPostId by remember { mutableStateOf<String?>(null) }
  var reactionPickerPostId by remember { mutableStateOf<String?>(null) }
  var infoPostId by remember { mutableStateOf<String?>(null) }
  var respondPostId by remember { mutableStateOf<String?>(null) }
  val listState = rememberLazyListState()
  val clipboard = LocalClipboardManager.current
  val reported = stringResource(R.string.CipherChannel__report_sent)
  val linkCopied = stringResource(R.string.CipherChannel__link_copied)
  val savedLabel = stringResource(R.string.CipherChannel__saved_to_gallery)

  val rows = remember(posts, unreadDividerPostId, unreadDividerCount) {
    buildChannelChatRows(posts, unreadDividerPostId, unreadDividerCount)
  }
  val atBottom by remember {
    derivedStateOf {
      val info = listState.layoutInfo
      info.totalItemsCount == 0 ||
        (info.visibleItemsInfo.lastOrNull()?.index ?: 0) >=
          info.totalItemsCount - 2
    }
  }

  fun act(block: suspend () -> Unit) {
    scope.launch {
      runCatching { withContext(Dispatchers.IO) { block() } }
        .onFailure { error = true }
    }
  }
  fun replacePost(updated: CipherBackend.CipherChannelPost) {
    posts = posts.map { if (it.id == updated.id) updated else it }
  }

  fun scrollToBottom(animated: Boolean) {
    if (rows.isEmpty()) return
    scope.launch {
      if (animated) listState.animateScrollToItem(rows.lastIndex)
      else listState.scrollToItem(rows.lastIndex)
      newBelowCount = 0
    }
  }

  /** First load / search load. Opens at the first unread post when
   *  there is one, otherwise at the bottom, like a conversation. */
  fun load() {
    scope.launch {
      loading = true; error = false
      runCatching {
        withContext(Dispatchers.IO) {
          // Views are marked only for posts actually visible on
          // screen (see the visible-items effect below), never for
          // every fetched post.
          val page = CipherBackend.channelPosts(context, channel.id,
            query = postQuery.ifBlank { null })
          val fresh = runCatching {
            CipherBackend.getChannel(context, channel.id)
          }.getOrNull()
          page to fresh
        }
      }.onSuccess { (page, fresh) ->
        if (fresh != null) channel = fresh
        posts = page.reversed()
        hasMore = postQuery.isBlank() && page.size >= 50
        if (!searching && unreadDividerPostId == null &&
          channel.unreadCount > 0 && posts.isNotEmpty()) {
          val unread = channel.unreadCount.toInt()
            .coerceAtMost(posts.size)
          unreadDividerCount = unread
          unreadDividerPostId = posts[posts.size - unread].id
        }
        initialScrolled = false
      }.onFailure { error = true }
      loading = false
    }
  }

  /** Silent refresh while the chat is open: merges the newest page
   *  (new posts, reactions, views, deletions) without replacing the
   *  list or losing the scroll position. */
  fun silentRefresh(forceScrollBottom: Boolean = false) {
    if (searching) return
    scope.launch {
      runCatching {
        withContext(Dispatchers.IO) {
          val page = CipherBackend.channelPosts(context, channel.id)
          // Reaction mode (any/default/none) is owner-controlled
          // server state; refresh it with the posts so a change
          // reaches followers already inside the channel.
          val fresh = runCatching {
            CipherBackend.getChannel(context, channel.id)
          }.getOrNull()
          page to fresh
        }
      }.onSuccess { (page, fresh) ->
        if (fresh != null) channel = fresh
        val fetched = page.reversed()
        val fetchedIds = fetched.map { it.id }.toSet()
        val cutoff = fetched.firstOrNull()?.createdAtMillis ?: Long.MAX_VALUE
        val knownIds = posts.map { it.id }.toSet()
        val newPosts = fetched.filter { it.id !in knownIds }
        // Keep loaded history older than the fetched page; inside the
        // page range the server copy wins (reactions/views/deletes).
        val merged = (posts.filter {
          it.createdAtMillis < cutoff && it.id !in fetchedIds
        } + fetched).sortedBy { it.createdAtMillis }
        val wasAtBottom = atBottom
        posts = merged
        if (newPosts.isNotEmpty()) {
          if (forceScrollBottom || wasAtBottom) {
            newBelowCount = 0
            scope.launch {
              // Let the new row compose, then glide to it like chat.
              delay(60)
              val target = buildChannelChatRows(
                merged, unreadDividerPostId, unreadDividerCount).lastIndex
              if (target >= 0) listState.animateScrollToItem(target)
            }
          } else {
            newBelowCount += newPosts.size
          }
        } else if (forceScrollBottom) {
          scope.launch {
            delay(60)
            val target = buildChannelChatRows(
              merged, unreadDividerPostId, unreadDividerCount).lastIndex
            if (target >= 0) listState.animateScrollToItem(target)
          }
        }
      }
    }
  }

  /** Older history, loaded as the user scrolls up; the scroll
   *  position is preserved by shifting the first visible index by
   *  the number of rows prepended. */
  fun loadOlder() {
    if (loadingOlder || !hasMore || searching || posts.isEmpty()) return
    val oldest = posts.first()
    val firstIndex = listState.firstVisibleItemIndex
    val firstOffset = listState.firstVisibleItemScrollOffset
    val rowsBefore = rows.size
    loadingOlder = true
    scope.launch {
      runCatching {
        withContext(Dispatchers.IO) {
          CipherBackend.channelPosts(context, channel.id,
            beforeMillis = oldest.createdAtMillis)
        }
      }.onSuccess { page ->
        val older = page.reversed()
          .filter { known -> posts.none { it.id == known.id } }
        hasMore = page.size >= 50
        if (older.isNotEmpty()) {
          val merged = older + posts
          posts = merged
          val addedRows = buildChannelChatRows(
            merged, unreadDividerPostId, unreadDividerCount).size - rowsBefore
          if (addedRows > 0) {
            scope.launch {
              listState.scrollToItem(firstIndex + addedRows, firstOffset)
            }
          }
        }
      }
      loadingOlder = false
    }
  }

  // Long-lived effects below must call the latest closures, not the
  // ones captured on first composition (stale posts/atBottom).
  val currentLoadOlder by rememberUpdatedState { loadOlder() }
  val currentSilentRefresh by rememberUpdatedState { silentRefresh() }

  LaunchedEffect(channel.id) { load() }
  LaunchedEffect(postQuery) {
    if (postQuery.isNotEmpty()) { delay(350); load() }
  }
  // Open at the unread divider or the bottom once posts render.
  LaunchedEffect(rows.size, loading) {
    if (!loading && !initialScrolled && rows.isNotEmpty()) {
      val unreadIndex = rows.indexOfFirst { it is ChannelChatRow.Unread }
      listState.scrollToItem(
        if (unreadIndex >= 0) unreadIndex else rows.lastIndex)
      initialScrolled = true
    }
  }
  // History loads upward near the top, like a conversation.
  LaunchedEffect(listState, hasMore, searching) {
    snapshotFlow { listState.firstVisibleItemIndex }.collect { index ->
      if (index <= 1) currentLoadOlder()
    }
  }
  // New posts / reactions arrive while the chat is open. The channel
  // tables are not on the realtime socket yet, so this polls the
  // newest page silently; the merge above keeps scroll + animation.
  LaunchedEffect(channel.id, searching) {
    while (true) {
      delay(5_000)
      if (!loading) currentSilentRefresh()
    }
  }
  // Unique views: a post counts once per account, only when it is
  // actually visible on screen. The server enforces uniqueness and
  // ignores owner/admin views; markedViewIds just avoids repeat
  // calls in this session. Gated on initialScrolled so the first
  // frame (before jumping to the unread divider / bottom) does not
  // count posts the user never saw.
  val markedViewIds = remember { mutableSetOf<String>() }
  LaunchedEffect(listState, channel.id, initialScrolled) {
    if (!initialScrolled) return@LaunchedEffect
    snapshotFlow {
      listState.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String }
    }.collect { visibleKeys ->
      if (channel.isAdmin) return@collect
      val postIds = posts.map { it.id }.toSet()
      val fresh = visibleKeys.filter { it in postIds && it !in markedViewIds }
      if (fresh.isEmpty()) return@collect
      markedViewIds += fresh
      runCatching {
        withContext(Dispatchers.IO) {
          CipherBackend.markChannelPostsViewed(context, fresh)
        }
      }.onFailure { markedViewIds -= fresh.toSet() }
    }
  }
  LaunchedEffect(atBottom) {
    if (atBottom) newBelowCount = 0
  }

  fun savePostPhoto(post: CipherBackend.CipherChannelPost) {
    val path = post.mediaPath ?: return
    act {
      val bytes = CipherBackend.downloadChannelMedia(context, path)
      val name = "cipher-channel-${post.id.take(8)}.jpg"
      val values = android.content.ContentValues().apply {
        put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
        put(android.provider.MediaStore.Images.Media.MIME_TYPE,
          post.mediaMime ?: "image/jpeg")
        if (android.os.Build.VERSION.SDK_INT >= 29) {
          put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,
            android.os.Environment.DIRECTORY_PICTURES + "/Cipher")
        }
      }
      val uri = context.contentResolver.insert(
        android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
      if (uri != null) {
        context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
        notice = savedLabel
      }
    }
  }

  Column(Modifier.fillMaxSize()
    .background(MaterialTheme.colorScheme.background)) {
    if (selectedIds.isNotEmpty()) {
      // Selection bar in the header's place, like chat multi-select.
      Row(
        Modifier.fillMaxWidth()
          .background(MaterialTheme.colorScheme.background)
          .padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        IconButton(onClick = { selectedIds = emptySet() }) {
          Icon(SignalIcons.X.imageVector, contentDescription =
            stringResource(R.string.CipherChannel__cancel))
        }
        Text(
          stringResource(R.string.CipherChannel__selected_count,
            selectedIds.size),
          style = MaterialTheme.typography.titleMedium,
          modifier = Modifier.weight(1f))
        IconButton(onClick = {
          val text = posts.filter { it.id in selectedIds }
            .mapNotNull { it.body }.joinToString("\n\n")
          if (text.isNotBlank()) clipboard.setText(AnnotatedString(text))
          selectedIds = emptySet()
        }) {
          Icon(SignalIcons.Copy.imageVector, contentDescription =
            stringResource(R.string.CipherChannel__copy))
        }
        IconButton(onClick = {
          shareChannelLink(context, channel)
          selectedIds = emptySet()
        }) {
          Icon(SignalIcons.Forward.imageVector, contentDescription =
            stringResource(R.string.CipherChannel__forward))
        }
        if (channel.isAdmin) {
          IconButton(onClick = {
            val ids = selectedIds
            selectedIds = emptySet()
            posts = posts.filter { it.id !in ids }
            act { ids.forEach { CipherBackend.deleteChannelPost(context, it) } }
          }) {
            Icon(SignalIcons.Trash.imageVector, contentDescription =
              stringResource(R.string.CipherChannel__delete_post),
              tint = MaterialTheme.colorScheme.error)
          }
        }
      }
    } else {
      ChannelChatHeader(
        channel = channel,
        onBack = onBack,
        onOpenInfo = { onOpenInfo(channel) },
        onToggleNotify = {
          val value = !channel.notify
          act {
            CipherBackend.setChannelNotify(context, channel.id, value)
            channel = channel.copy(notify = value)
          }
        },
        onCopyLink = {
          clipboard.setText(AnnotatedString(
            CipherBackend.channelDeepLink(channel.id)))
          notice = linkCopied
        },
        onShare = { shareChannelLink(context, channel) },
        onSearch = { searching = true },
        onReport = if (channel.isAdmin) null else ({ showReport = "" })
      )
    }

    if (channel.status == "suspended") {
      Text(stringResource(R.string.CipherChannel__suspended),
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(horizontal = 16.dp))
    }

    if (searching) {
      Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(50),
        modifier = Modifier.fillMaxWidth()
          .padding(horizontal = 16.dp, vertical = 8.dp)
      ) {
        Row(
          Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Icon(SignalIcons.Search.imageVector, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp))
          Box(Modifier.weight(1f).padding(start = 12.dp)) {
            if (postQuery.isEmpty()) {
              Text(stringResource(R.string.CipherChannel__search_posts_hint),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            BasicTextField(
              value = postQuery, onValueChange = { postQuery = it },
              singleLine = true,
              textStyle = MaterialTheme.typography.bodyLarge.copy(
                color = MaterialTheme.colorScheme.onSurface),
              cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
              modifier = Modifier.fillMaxWidth()
            )
          }
          IconButton(
            onClick = {
              searching = false
              if (postQuery.isNotEmpty()) { postQuery = ""; load() }
            },
            modifier = Modifier.size(24.dp)
          ) {
            Icon(SignalIcons.X.imageVector, contentDescription =
              stringResource(R.string.CipherChannel__cancel),
              modifier = Modifier.size(18.dp))
          }
        }
      }
    }
    notice?.let {
      Text(it, style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
    }
    if (error) {
      Row(verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(stringResource(R.string.CipherChannel__error),
          color = MaterialTheme.colorScheme.error,
          modifier = Modifier.weight(1f))
        TextButton(onClick = { load() }) {
          Text(stringResource(R.string.CipherChannel__retry))
        }
      }
    }

    if (loading && posts.isEmpty()) {
      Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
      }
    } else if (posts.isEmpty()) {
      // Empty channel like a new Cipher conversation: date header,
      // centred identity, centred update note, one share action.
      // No card and no duplicate share row.
      Column(Modifier.fillMaxWidth().weight(1f)
        .padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        DateDivider(channel.createdAtMillis)
        ChannelAvatarImage(channel, 72)
        Text(channel.name,
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold)
        Text(
          stringResource(R.string.CipherChannel__followers,
            channel.followerCount.toInt()),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.CipherChannel__public_channel_note),
          fontSize = 13.sp,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        Button(onClick = { shareChannelLink(context, channel) }) {
          Text(stringResource(R.string.CipherChannel__share))
        }
        Spacer(Modifier.weight(1f))
      }
    } else {
      Box(Modifier.fillMaxWidth().weight(1f)) {
        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxSize(),
          verticalArrangement = Arrangement.Bottom,
          contentPadding = androidx.compose.foundation.layout.PaddingValues(
            top = 8.dp, bottom = 12.dp)
        ) {
          rows.forEach { row ->
            when (row) {
              is ChannelChatRow.Day -> item(key = row.key) {
                DateDivider(row.millis)
              }
              is ChannelChatRow.Unread -> item(key = "unread-divider") {
                Box(Modifier.fillMaxWidth().padding(vertical = 12.dp),
                  contentAlignment = Alignment.Center) {
                  Surface(shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer) {
                    Text(
                      stringResource(R.string.CipherChannel__unread_posts,
                        row.count),
                      fontSize = 13.sp,
                      color = MaterialTheme.colorScheme.onPrimaryContainer,
                      modifier = Modifier.padding(
                        horizontal = 12.dp, vertical = 6.dp))
                  }
                }
              }
              is ChannelChatRow.Post -> {
                val post = row.post
                item(key = post.id) {
                  ChannelPostItem(
                    channel = channel, post = post,
                    clusteredWithPrev = row.clusteredWithPrev,
                    clusteredWithNext = row.clusteredWithNext,
                    selected = post.id in selectedIds,
                    selecting = selectedIds.isNotEmpty(),
                    respondOpen = respondPostId == post.id,
                    onRespondOpenChange = { open ->
                      respondPostId = if (open) post.id else null
                    },
                    onToggleSelect = {
                      selectedIds = if (post.id in selectedIds) {
                        selectedIds - post.id
                      } else selectedIds + post.id
                    },
                    onLongPress = { bounds ->
                      if (selectedIds.isNotEmpty()) {
                        selectedIds = if (post.id in selectedIds) {
                          selectedIds - post.id
                        } else selectedIds + post.id
                      } else {
                        menuBounds = bounds
                        menuPostId = post.id
                      }
                    },
                    onReactionPill = { reactionsPostId = post.id },
                    onSwipeReply = when {
                      channel.isAdmin -> ({
                        replyQuote = (post.body ?: "").lineSequence()
                          .take(3).joinToString("\n") { "> $it" } + "\n"
                        replyNonce++
                      })
                      post.kind == "question" && channel.following ->
                        ({ respondPostId = post.id })
                      else -> null
                    },
                    onVote = { optionId ->
                      act { replacePost(CipherBackend.voteChannelPoll(context, post.id, optionId)) }
                    },
                    onAnswer = { body ->
                      act { replacePost(CipherBackend.answerChannelQuestion(context, post.id, body)) }
                    },
                    onDeleteAnswer = {
                      act { replacePost(CipherBackend.deleteChannelQuestionResponse(context, post.id)) }
                    },
                    onOpenResponses = { onOpenResponses(post) },
                    modifier = Modifier.animateItem()
                  )
                }
              }
            }
          }
        }
        if (loadingOlder) {
          CircularProgressIndicator(
            modifier = Modifier.align(Alignment.TopCenter)
              .padding(top = 12.dp).size(24.dp))
        }
        // Scroll-to-bottom affordance, like a conversation: appears
        // while reading history, badged with posts that arrived
        // below in the meantime.
        Column(
          modifier = Modifier.align(Alignment.BottomEnd)
            .padding(end = 16.dp, bottom = 16.dp)
        ) {
        AnimatedVisibility(
          visible = !atBottom,
          enter = fadeIn(tween(150)) + scaleIn(tween(200), initialScale = 0.7f),
          exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.7f)
        ) {
          Box {
            Surface(
              onClick = { scrollToBottom(animated = true) },
              shape = CircleShape,
              color = MaterialTheme.colorScheme.surface,
              shadowElevation = 6.dp,
              modifier = Modifier.size(48.dp)
            ) {
              Box(contentAlignment = Alignment.Center) {
                Icon(SignalIcons.ChevronRight.imageVector,
                  contentDescription = stringResource(
                    R.string.CipherChannel__scroll_to_bottom),
                  tint = MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.size(26.dp).rotate(90f))
              }
            }
            if (newBelowCount > 0) {
              Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.align(Alignment.TopEnd)
                  .offset(x = 4.dp, y = (-4).dp)
              ) {
                Text(newBelowCount.toString(),
                  style = MaterialTheme.typography.labelMedium,
                  color = MaterialTheme.colorScheme.onPrimary,
                  modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
              }
            }
          }
        }
        }
      }
    }

    // Same bottom area as a Cipher conversation: the owner/admin
    // writes from the normal composer; followers, who cannot
    // reply, get the follow bar in the composer's place.
    if (channel.isAdmin) {
      androidx.compose.runtime.key(replyNonce) {
        ChannelComposer(channel.id, initialText = replyQuote ?: "") {
          replyQuote = null
          silentRefresh(forceScrollBottom = true)
        }
      }
    } else {
      ChannelFollowBar(
        channel = channel,
        onFollow = {
          act { channel = CipherBackend.followChannel(context, channel.id) }
        },
        onUnfollow = {
          act {
            CipherBackend.unfollowChannel(context, channel.id)
            channel = channel.copy(following = false, notify = false,
              isAdmin = false,
              followerCount = (channel.followerCount - 1).coerceAtLeast(0))
          }
        },
        onToggleNotify = {
          val value = !channel.notify
          act {
            CipherBackend.setChannelNotify(context, channel.id, value)
            channel = channel.copy(notify = value)
          }
        }
      )
    }
  }

  // Long-press overlay: reaction pill + chat action menu over the
  // dimmed chat, anchored to the pressed bubble (see
  // ChannelPostActionOverlay). Pin/Star are not offered: the server
  // has no pinned/starred channel post yet, and a dead row would be
  // a fake feature.
  val menuPost = posts.firstOrNull { it.id == menuPostId }
  if (menuPost != null) {
    ChannelPostActionOverlay(
      channel = channel,
      post = menuPost,
      bounds = menuBounds,
      onDismiss = { menuPostId = null },
      onReact = { emoji ->
        menuPostId = null
        act { replacePost(CipherBackend.reactChannelPost(context, menuPost.id, emoji)) }
      },
      onMoreReactions = if (channel.reactionsMode == "any") {
        { menuPostId = null; reactionPickerPostId = menuPost.id }
      } else null,
      onReply = when {
        channel.isAdmin -> ({
          menuPostId = null
          replyQuote = (menuPost.body ?: "").lineSequence().take(3)
            .joinToString("\n") { "> $it" } + "\n"
          replyNonce++
        })
        menuPost.kind == "question" && channel.following -> ({
          menuPostId = null
          respondPostId = menuPost.id
        })
        else -> null
      },
      replyLabelRes = if (channel.isAdmin) {
        R.string.CipherChannel__reply_response
      } else R.string.CipherChannel__respond,
      onViewResponses = if (channel.isAdmin && menuPost.kind == "question") {
        { menuPostId = null; onOpenResponses(menuPost) }
      } else null,
      onForward = {
        menuPostId = null
        shareChannelLink(context, channel)
        act { replacePost(CipherBackend.forwardChannelPost(context, menuPost.id)) }
      },
      onCopy = if (!menuPost.body.isNullOrBlank()) {
        {
          menuPostId = null
          clipboard.setText(AnnotatedString(menuPost.body))
        }
      } else null,
      onSave = if (menuPost.kind == "photo" && menuPost.mediaPath != null) {
        { menuPostId = null; savePostPhoto(menuPost) }
      } else null,
      onSelect = {
        menuPostId = null
        selectedIds = setOf(menuPost.id)
      },
      onInfo = {
        menuPostId = null
        infoPostId = menuPost.id
      },
      onDelete = if (channel.isAdmin) {
        {
          menuPostId = null
          posts = posts.filter { it.id != menuPost.id }
          act { CipherBackend.deleteChannelPost(context, menuPost.id) }
        }
      } else null,
      onReport = if (!channel.isAdmin) {
        { menuPostId = null; showReport = menuPost.id }
      } else null
    )
  }

  posts.firstOrNull { it.id == reactionsPostId }?.let { post ->
    ChannelReactionDetailSheet(
      channel = channel,
      post = post,
      onDismiss = { reactionsPostId = null },
      onRemoveMine = {
        reactionsPostId = null
        act { replacePost(CipherBackend.reactChannelPost(context, post.id, null)) }
      }
    )
  }

  posts.firstOrNull { it.id == reactionPickerPostId }?.let { post ->
    ChannelReactionEmojiPickerSheet(
      onDismiss = { reactionPickerPostId = null },
      onPick = { emoji ->
        reactionPickerPostId = null
        act { replacePost(CipherBackend.reactChannelPost(context, post.id, emoji)) }
      }
    )
  }

  posts.firstOrNull { it.id == infoPostId }?.let { post ->
    ChannelPostInfoSheet(
      channel = channel,
      post = post,
      onDismiss = { infoPostId = null }
    )
  }

  showReport?.let { postId ->
    ReportDialog(
      onDismiss = { showReport = null },
      onSend = { reason ->
        showReport = null
        act {
          CipherBackend.reportChannel(context, channel.id,
            postId.ifBlank { null }, reason)
          notice = reported
        }
      }
    )
  }
}

/**
 * Channel header exactly like a normal Cipher conversation header:
 * back, avatar, name with follower count under it, bell and overflow.
 * Tapping the identity opens Channel info, like tapping a chat header
 * opens the profile. No header card.
 */
@Composable
private fun ChannelChatHeader(
  channel: CipherBackend.CipherChannel,
  onBack: () -> Unit,
  onOpenInfo: () -> Unit,
  onToggleNotify: () -> Unit,
  onCopyLink: () -> Unit,
  onShare: () -> Unit,
  onSearch: () -> Unit,
  onReport: (() -> Unit)?
) {
  var menuOpen by remember { mutableStateOf(false) }
  Row(
    Modifier.fillMaxWidth()
      .background(MaterialTheme.colorScheme.background)
      .padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    IconButton(onClick = onBack) {
      Icon(SignalIcons.ArrowStart.imageVector, contentDescription = null)
    }
    Row(
      // Clip before clickable so the press ripple stays inside
      // the rounded identity area instead of a square block.
      Modifier.weight(1f).clip(RoundedCornerShape(50))
        .clickable { onOpenInfo() }
        .padding(vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      ChannelAvatarImage(channel, 40)
      Column(Modifier.weight(1f).padding(start = 12.dp)) {
        Text(channel.name, fontSize = 17.sp,
          color = MaterialTheme.colorScheme.onSurface,
          fontWeight = FontWeight.Medium, maxLines = 1,
          overflow = TextOverflow.Ellipsis)
        Text(
          (if (channel.followerCount == 1L)
            stringResource(R.string.CipherChannel__follower_one)
          else stringResource(R.string.CipherChannel__followers,
            channel.followerCount.toInt())) +
            if (channel.isAdmin) " · " + stringResource(
              if (channel.isMine) R.string.CipherChannel__owner
              else R.string.CipherChannel__admin_badge) else "",
          fontSize = 13.sp,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        BusinessChannelLabel(channel)
      }
    }
    if (channel.following && !channel.isAdmin) {
      IconButton(onClick = onToggleNotify) {
        Icon(
          if (channel.notify) SignalIcons.Bell.imageVector
          else SignalIcons.BellSlash.imageVector,
          contentDescription = stringResource(R.string.CipherChannel__notify),
          tint = if (channel.notify) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
      }
    }
    if (channel.isAdmin) IconButton(onClick = onCopyLink) {
      Icon(SignalIcons.Link.imageVector,
        contentDescription = stringResource(R.string.CipherChannel__copy_link),
        tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Box {
      IconButton(onClick = { menuOpen = true }) {
        Icon(SignalIcons.MoreVertical.imageVector, contentDescription = null)
      }
      DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
        DropdownMenuItem(
          text = { Text(stringResource(R.string.CipherChannel__info_title)) },
          onClick = { menuOpen = false; onOpenInfo() })
        DropdownMenuItem(
          text = { Text(stringResource(R.string.CipherChannel__search_action)) },
          onClick = { menuOpen = false; onSearch() })
        DropdownMenuItem(
          text = { Text(stringResource(R.string.CipherChannel__copy_link)) },
          onClick = { menuOpen = false; onCopyLink() })
        DropdownMenuItem(
          text = { Text(stringResource(R.string.CipherChannel__share)) },
          onClick = { menuOpen = false; onShare() })
        if (onReport != null) {
          DropdownMenuItem(
            text = { Text(stringResource(R.string.CipherChannel__report)) },
            onClick = { menuOpen = false; onReport() })
        }
      }
    }
  }
}

/** Follower bottom bar, where the composer sits for the owner. */
@Composable
private fun ChannelFollowBar(
  channel: CipherBackend.CipherChannel,
  onFollow: () -> Unit,
  onUnfollow: () -> Unit,
  onToggleNotify: () -> Unit
) {
  Row(
    Modifier.fillMaxWidth()
      .background(MaterialTheme.colorScheme.background)
      .navigationBarsPadding()
      .padding(horizontal = 16.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    if (channel.following) {
      OutlinedButton(onClick = onUnfollow, modifier = Modifier.weight(1f)) {
        Text(stringResource(R.string.CipherChannel__unfollow))
      }
      IconButton(onClick = onToggleNotify) {
        Icon(
          if (channel.notify) SignalIcons.Bell.imageVector
          else SignalIcons.BellSlash.imageVector,
          contentDescription = stringResource(R.string.CipherChannel__notify),
          tint = if (channel.notify) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
      }
    } else {
      // Original Cipher button; its ripple is bounded by the
      // button shape.
      Button(onClick = onFollow,
        modifier = Modifier.weight(1f).height(46.dp)) {
        Text(stringResource(R.string.CipherChannel__follow),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold)
      }
    }
  }
}

@Composable
private fun DateDivider(millis: Long) {
  val today = java.util.Calendar.getInstance()
  val date = java.util.Calendar.getInstance().apply { timeInMillis = millis }
  val yesterday = java.util.Calendar.getInstance()
    .apply { add(java.util.Calendar.DAY_OF_YEAR, -1) }
  fun sameDay(a: java.util.Calendar, b: java.util.Calendar) =
    a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR) &&
      a.get(java.util.Calendar.DAY_OF_YEAR) == b.get(java.util.Calendar.DAY_OF_YEAR)
  val label = when {
    sameDay(date, today) -> stringResource(R.string.CipherChannel__today)
    sameDay(date, yesterday) -> stringResource(R.string.CipherChannel__yesterday)
    else -> DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(millis))
  }
  // Original conversation date/update header: centred pill,
  // 13sp onSurfaceVariant on the surface1 tone, 12dp margins.
  Box(Modifier.fillMaxWidth().padding(vertical = 12.dp),
    contentAlignment = Alignment.Center) {
    Surface(shape = RoundedCornerShape(50),
      color = MaterialTheme.colorScheme.surfaceContainerLow) {
      Text(label, fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
    }
  }
}

@Composable
private fun ReportDialog(onDismiss: () -> Unit, onSend: (String) -> Unit) {
  var reason by remember { mutableStateOf("") }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.CipherChannel__report)) },
    text = {
      OutlinedTextField(reason, { reason = it },
        label = { Text(stringResource(R.string.CipherChannel__report_reason_hint)) })
    },
    confirmButton = {
      TextButton(enabled = reason.isNotBlank(), onClick = { onSend(reason) }) {
        Text(stringResource(R.string.CipherChannel__send))
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) {
        Text(stringResource(R.string.CipherChannel__cancel))
      }
    }
  )
}

/**
 * A channel post renders exactly like an incoming group message
 * from the channel, for owner/admin and follower alike (the post's
 * author is the channel, so it is never an outgoing bubble):
 * surfaceVariant bubble, wrap-content width, 18dp radius collapsing
 * to 4dp on the clustered start side, sender name on the first
 * bubble of a cluster, 28dp avatar beside the last, 12sp footer
 * with the time (plus admin-only views / forwards). Long-press is
 * handled by the chat-level overlay (reaction pill + action menu
 * over a dimmed chat, like normal Cipher chat); tapping the
 * reaction counts pill opens the reaction detail sheet; swiping
 * the bubble replies (owner/admin quote, or Respond on a question
 * post for followers). Followers cannot reply otherwise.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChannelPostItem(
  channel: CipherBackend.CipherChannel,
  post: CipherBackend.CipherChannelPost,
  clusteredWithPrev: Boolean = false,
  clusteredWithNext: Boolean = false,
  selected: Boolean = false,
  selecting: Boolean = false,
  respondOpen: Boolean = false,
  onRespondOpenChange: (Boolean) -> Unit = {},
  onToggleSelect: () -> Unit = {},
  onLongPress: (android.graphics.Rect?) -> Unit = {},
  onReactionPill: () -> Unit = {},
  onSwipeReply: (() -> Unit)? = null,
  onVote: (String) -> Unit,
  onAnswer: (String) -> Unit,
  onDeleteAnswer: () -> Unit,
  onOpenResponses: () -> Unit,
  modifier: Modifier = Modifier
) {
  val haptics = LocalHapticFeedback.current
  val density = LocalDensity.current
  val totalReactions = post.reactions.sumOf { it.count }
  var bubbleBounds by remember(post.id) {
    mutableStateOf<android.graphics.Rect?>(null)
  }
  var pillRailWidthPx by remember(post.id) { mutableStateOf(0) }
  // Width only (not bubbleBounds, whose y changes on every scroll
  // frame and would recompose the item while scrolling).
  var bubbleWidthPx by remember(post.id) { mutableStateOf(0) }
  var dragOffsetPx by remember(post.id) { mutableStateOf(0f) }
  val swipeThresholdPx = with(density) { 72.dp.toPx() }
  val swipeMaxPx = with(density) { 96.dp.toPx() }

  // Original received-bubble corners: 18dp, collapsing to 4dp on
  // the start side where this bubble joins its cluster.
  val bubbleShape = RoundedCornerShape(
    topStart = if (clusteredWithPrev) 4.dp else 18.dp,
    topEnd = 18.dp,
    bottomEnd = 18.dp,
    bottomStart = if (clusteredWithNext) 4.dp else 18.dp
  )
  val wideKind = post.kind == "poll" || post.kind == "quiz" ||
    post.kind == "question" || post.kind == "photo" || post.kind == "video"
  Column(
    modifier.fillMaxWidth()
      .padding(top = if (clusteredWithPrev) 1.dp else 4.dp)
  ) {
    Row(
      Modifier.fillMaxWidth().padding(start = 12.dp, end = 16.dp),
      verticalAlignment = Alignment.Bottom
    ) {
      // Channel posts are from the channel itself (header already
      // shows it): no repeated name/avatar gutter like WhatsApp
      // channels, bubbles start at the chat margin.
      Box {
        // Swipe-to-reply affordance behind the bubble.
        if (onSwipeReply != null && dragOffsetPx > 0f) {
          Icon(
            SignalIcons.Reply.imageVector, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.CenterStart)
              .size(24.dp)
              .graphicsLayer {
                alpha = (dragOffsetPx / swipeThresholdPx).coerceIn(0f, 1f)
              }
          )
        }
        Surface(
          color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
          } else MaterialTheme.colorScheme.surfaceVariant,
          shape = bubbleShape,
          modifier = Modifier
            .widthIn(min = if (wideKind) 240.dp else 0.dp, max = 340.dp)
            .graphicsLayer { translationX = dragOffsetPx }
            .onGloballyPositioned { coords ->
              if (bubbleWidthPx != coords.size.width) {
                bubbleWidthPx = coords.size.width
              }
              val pos = coords.positionInRoot()
              bubbleBounds = android.graphics.Rect(
                pos.x.toInt(), pos.y.toInt(),
                (pos.x + coords.size.width).toInt(),
                (pos.y + coords.size.height).toInt())
            }
            // Clip before combinedClickable so the press ripple is
            // bounded by the bubble shape, corners included.
            .clip(bubbleShape)
            .then(
              if (onSwipeReply != null && !selecting) {
                Modifier.pointerInput(post.id) {
                  detectHorizontalDragGestures(
                    onDragEnd = {
                      if (dragOffsetPx >= swipeThresholdPx) {
                        haptics.performHapticFeedback(
                          HapticFeedbackType.LongPress)
                        onSwipeReply()
                      }
                      dragOffsetPx = 0f
                    },
                    onDragCancel = { dragOffsetPx = 0f },
                    onHorizontalDrag = { change, dragAmount ->
                      dragOffsetPx = (dragOffsetPx + dragAmount)
                        .coerceIn(0f, swipeMaxPx)
                      change.consume()
                    }
                  )
                }
              } else Modifier
            )
            .combinedClickable(
              onClick = { if (selecting) onToggleSelect() },
              onLongClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onLongPress(bubbleBounds)
              }
            )
        ) {
          Column(
            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
          ) {
            if (post.kind == "question" || post.kind == "quiz") {
              Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                  if (post.kind == "question") SignalIcons.Chat.imageVector
                  else SignalIcons.CheckCircle.imageVector,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.primary,
                  modifier = Modifier.size(18.dp)
                )
                Text(
                  stringResource(
                    if (post.kind == "question") R.string.CipherChannel__question
                    else R.string.CipherChannel__quiz),
                  style = MaterialTheme.typography.labelLarge,
                  color = MaterialTheme.colorScheme.primary,
                  modifier = Modifier.padding(start = 6.dp)
                )
              }
            }
            post.body?.let {
              InviteAwareText(it, style = MaterialTheme.typography.bodyLarge)
            }
            if (post.kind == "photo" && post.mediaPath != null) {
              ChannelPhoto(post.mediaPath)
            }
            if (post.kind == "video" && post.mediaPath != null) {
              ChannelVideo(post.id, post.mediaPath)
            }
            if (post.kind == "poll") {
              // Literal original group-chat PollComponent.
              val pollRecord = remember(post) {
                var voterSeq = 1L
                org.thoughtcrime.securesms.polls.PollRecord(
                  id = 0L, question = "",
                  pollOptions = post.pollOptions.mapIndexed { index, option ->
                    val voters = (0 until option.votes.coerceAtMost(1000L).toInt()).map {
                      org.thoughtcrime.securesms.polls.Voter(voterSeq++, 1)
                    }
                    org.thoughtcrime.securesms.polls.PollOption(
                      id = index.toLong(), text = option.text, voters = voters,
                      voteState = if (post.myVote == option.id)
                        org.thoughtcrime.securesms.polls.VoteState.ADDED
                      else org.thoughtcrime.securesms.polls.VoteState.NONE)
                  },
                  allowMultipleVotes = false, hasEnded = false,
                  authorId = 0L, messageId = 0L)
              }
              AndroidView(
                factory = { ctx -> androidx.compose.ui.platform.ComposeView(ctx) },
                update = { composeView ->
                  org.thoughtcrime.securesms.conversation.setContent(
                    composeView, pollRecord, false, -1,
                    onViewVotes = { onReactionPill() },
                    onToggleVote = { option, _ ->
                      post.pollOptions.getOrNull(option.id.toInt())?.let {
                        onVote(it.id)
                      }
                    })
                },
                modifier = Modifier.fillMaxWidth()
              )
            }
            if (post.kind == "quiz") {
              val total = post.pollOptions.sumOf { it.votes }.coerceAtLeast(1)
              post.pollOptions.forEachIndexed { index, option ->
                val pct = (option.votes * 100 / total).toInt()
                val isCorrect = post.kind == "quiz" &&
                  post.quizCorrectPosition == index
                val answered = post.myVote != null
                val showPct = answered || channel.isAdmin
                val fill by animateFloatAsState(
                  targetValue = if (showPct) pct / 100f else 0f,
                  animationSpec = tween(450), label = "pollFill$index"
                )
                Surface(
                  onClick = { onVote(option.id) },
                  enabled = post.kind == "poll" || !answered,
                  color = when {
                    isCorrect && (channel.isAdmin || answered) ->
                      MaterialTheme.colorScheme.primaryContainer
                    post.myVote == option.id ->
                      MaterialTheme.colorScheme.secondaryContainer
                    else -> MaterialTheme.colorScheme.surface
                  },
                  shape = RoundedCornerShape(12.dp),
                  modifier = Modifier.fillMaxWidth()
                ) {
                  Box {
                    if (fill > 0f) {
                      Box(
                        Modifier.matchParentSize()
                          .fillMaxWidth(fill)
                          .clip(RoundedCornerShape(12.dp))
                      ) {
                        Surface(
                          color = MaterialTheme.colorScheme.primary
                            .copy(alpha = 0.18f),
                          modifier = Modifier.fillMaxSize()
                        ) {}
                      }
                    }
                    Row(
                      Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                      verticalAlignment = Alignment.CenterVertically
                    ) {
                      Text(option.text, modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge)
                      if (isCorrect && (channel.isAdmin || answered)) {
                        Icon(SignalIcons.Check.imageVector, contentDescription =
                          stringResource(R.string.CipherChannel__quiz_correct),
                          tint = MaterialTheme.colorScheme.primary,
                          modifier = Modifier.size(20.dp).padding(end = 4.dp))
                      } else if (post.kind == "quiz" && answered &&
                        post.myVote == option.id) {
                        Icon(SignalIcons.X.imageVector, contentDescription =
                          stringResource(R.string.CipherChannel__quiz_wrong),
                          tint = MaterialTheme.colorScheme.error,
                          modifier = Modifier.size(20.dp).padding(end = 4.dp))
                      }
                      if (showPct) {
                        Text("$pct%", style = MaterialTheme.typography.bodyMedium,
                          color = MaterialTheme.colorScheme.onSurfaceVariant)
                      }
                    }
                  }
                }
              }
              if (post.kind == "quiz" && post.myVote != null &&
                post.quizCorrectPosition != null) {
                val correctId = post.pollOptions
                  .getOrNull(post.quizCorrectPosition)?.id
                Text(
                  stringResource(
                    if (post.myVote == correctId) R.string.CipherChannel__quiz_correct
                    else R.string.CipherChannel__quiz_wrong),
                  style = MaterialTheme.typography.bodyMedium,
                  color = if (post.myVote == correctId)
                    MaterialTheme.colorScheme.primary
                  else MaterialTheme.colorScheme.error
                )
              }
            }
            if (post.kind == "question") {
              if (channel.isAdmin) {
                Surface(
                  onClick = onOpenResponses,
                  color = MaterialTheme.colorScheme.surface,
                  shape = RoundedCornerShape(12.dp),
                  modifier = Modifier.fillMaxWidth()
                ) {
                  Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                  ) {
                    Text(stringResource(R.string.CipherChannel__view_responses),
                      style = MaterialTheme.typography.bodyLarge,
                      fontWeight = FontWeight.SemiBold,
                      modifier = Modifier.weight(1f))
                    Surface(shape = CircleShape,
                      color = MaterialTheme.colorScheme.primaryContainer) {
                      Text((post.responseCount ?: 0).toString(),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp))
                    }
                    Icon(SignalIcons.ChevronRight.imageVector,
                      contentDescription = null,
                      tint = MaterialTheme.colorScheme.onSurfaceVariant)
                  }
                }
              } else if (channel.following) {
                QuestionAnswerBox(
                  post = post,
                  onRespond = { onRespondOpenChange(true) },
                  onDeleteAnswer = onDeleteAnswer
                )
              } else {
                Text(stringResource(R.string.CipherChannel__follow_to_answer),
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant)
              }
            }
            // Bubble footer like the original: intrinsic width at
            // the bubble's bottom end, 12sp meta, time last. Views
            // are owner/admin only.
            Row(Modifier.align(Alignment.End),
              verticalAlignment = Alignment.CenterVertically) {
              if (channel.isAdmin) {
                Icon(SignalIcons.Visible.imageVector, contentDescription = null,
                  tint = MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.size(16.dp))
                Text(post.viewCount.toInt().toString(),
                  fontSize = 12.sp,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.padding(start = 4.dp))
              }
              Icon(SignalIcons.Forward.imageVector, contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp).padding(start = 2.dp))
              Text(post.forwardCount.toInt().toString(),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp))
              Spacer(Modifier.width(16.dp))
              Text(DateFormat.getTimeInstance(DateFormat.SHORT)
                .format(Date(post.createdAtMillis)),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
          }
        }
        // Original group-chat reaction pill (ReactionsConversationView
        // + reactions_pill.xml), anchored to THIS bubble exactly like
        // an incoming group message: start-aligned to the bubble,
        // overlapping its bottom edge by 4dp (pill is 26dp tall, so
        // 22dp protrudes into the reserved spacer below), and pushed
        // to the bubble's bottom-end corner with the same arithmetic
        // ReactionsConversationView.setBubbleWidth applies for
        // incoming messages (start margin = bubble - rail - 5dp, or
        // 5dp when the rail is wider than the bubble, overflowing
        // past the end corner like group chat). The margin is a
        // Compose offset because AndroidView placement does not
        // honour MarginLayoutParams margins. Never screen-aligned.
        if (totalReactions > 0) {
          val reactionRecords = remember(post.reactions, post.myReaction, post.id) {
            val out = mutableListOf<org.thoughtcrime.securesms.database.model.ReactionRecord>()
            var seq = 0L
            post.reactions.filter { it.count > 0 }.forEach { reaction ->
              val n = reaction.count.coerceAtMost(1000L).toInt()
              for (i in 0 until n) {
                val author = if (i == 0 && reaction.emoji == post.myReaction) {
                  org.thoughtcrime.securesms.recipients.Recipient.self().id
                } else org.signal.core.models.recipients.RecipientId.UNKNOWN
                out += org.thoughtcrime.securesms.database.model.ReactionRecord(
                  reaction.emoji, author,
                  post.createdAtMillis - seq, post.createdAtMillis - seq)
                seq++
              }
            }
            out
          }
          val outerMarginPx = with(density) { 5.dp.roundToPx() }
          val pillOffsetXPx = if (pillRailWidthPx in 1 until bubbleWidthPx - outerMarginPx) {
            bubbleWidthPx - pillRailWidthPx - outerMarginPx
          } else outerMarginPx
          AndroidView(
            factory = { ctx ->
              org.thoughtcrime.securesms.reactions.ReactionsConversationView(ctx).apply {
                layoutParams = android.view.ViewGroup.MarginLayoutParams(
                  android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                  android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                setOnClickListener { onReactionPill() }
              }
            },
            update = { view -> view.setReactions(reactionRecords) },
            modifier = Modifier.align(Alignment.BottomStart)
              .offset(x = with(density) { pillOffsetXPx.toDp() }, y = 22.dp)
              .onSizeChanged { pillRailWidthPx = it.width }
              .graphicsLayer {
                translationX = dragOffsetPx
                // Like group chat (pills INVISIBLE until the bubble
                // width is known): no one-frame jump from the corner.
                alpha = if (bubbleWidthPx > 0 && pillRailWidthPx > 0) 1f else 0f
              }
          )
        }
        if (selecting) {
          Surface(
            shape = CircleShape,
            color = if (selected) MaterialTheme.colorScheme.primary
              else MaterialTheme.colorScheme.surface,
            shadowElevation = 3.dp,
            modifier = Modifier.align(Alignment.TopEnd)
              .offset(x = 8.dp, y = (-8).dp).size(24.dp)
          ) {
            if (selected) {
              Icon(SignalIcons.Check.imageVector, contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.padding(4.dp))
            }
          }
        }
      }
    }
    // Reserved space for the reaction pill protruding 22dp below
    // the bubble (26dp pill overlapping the bottom edge by 4dp,
    // like group chat) plus the same 4dp breathing gap as before,
    // so it never overlaps the next post or the views footer.
    if (totalReactions > 0) {
      Spacer(Modifier.height(26.dp))
    }
  }

  if (respondOpen) {
    RespondSheet(
      post = post,
      onDismiss = { onRespondOpenChange(false) },
      onSend = { body ->
        onRespondOpenChange(false)
        onAnswer(body)
      },
      onDeleteAnswer = if (post.myResponse != null) {
        { onRespondOpenChange(false); onDeleteAnswer() }
      } else null
    )
  }
}

/**
 * Long-press overlay exactly like normal Cipher chat: the chat dims,
 * the emoji reaction pill pops above the pressed bubble with the
 * staggered emoji scale-in, and the chat action menu (Reply /
 * Forward / Copy / Save / Select / Info / Delete or Report, gated
 * by role and post kind) sits under it. Nothing is inserted into
 * the list, so the chat never reflows under the finger.
 */
@Composable
private fun ChannelPostActionOverlay(
  channel: CipherBackend.CipherChannel,
  post: CipherBackend.CipherChannelPost,
  bounds: android.graphics.Rect?,
  onDismiss: () -> Unit,
  onReact: (String?) -> Unit,
  onMoreReactions: (() -> Unit)? = null,
  onReply: (() -> Unit)?,
  replyLabelRes: Int,
  onViewResponses: (() -> Unit)?,
  onForward: () -> Unit,
  onCopy: (() -> Unit)?,
  onSave: (() -> Unit)?,
  onSelect: () -> Unit,
  onInfo: () -> Unit,
  onDelete: (() -> Unit)?,
  onReport: (() -> Unit)?
) {
  // None mode: no reaction bar at all, like WhatsApp. Default
  // mode: exactly the six default emojis, no +. Any mode: the
  // six plus a + opening the full original emoji picker.
  val canReact = channel.reactionsMode != "none" &&
    channel.reactionsEnabled
  var shown by remember(post.id) { mutableStateOf(false) }
  LaunchedEffect(post.id) { shown = true }
  val progress by animateFloatAsState(
    targetValue = if (shown) 1f else 0f,
    animationSpec = tween(200), label = "postOverlay")

  val menuRows = buildList<Triple<SignalIcons, Int, Boolean>> {
    if (onReply != null) add(Triple(SignalIcons.Reply, replyLabelRes, false))
    if (onViewResponses != null) {
      add(Triple(SignalIcons.Chat, R.string.CipherChannel__view_responses, false))
    }
    add(Triple(SignalIcons.Forward, R.string.CipherChannel__forward, false))
    if (onCopy != null) add(Triple(SignalIcons.Copy, R.string.CipherChannel__copy, false))
    if (onSave != null) add(Triple(SignalIcons.Save, R.string.CipherChannel__save, false))
    add(Triple(SignalIcons.CheckCircle, R.string.CipherChannel__select, false))
    add(Triple(SignalIcons.Info, R.string.CipherChannel__info, false))
    if (onDelete != null) {
      add(Triple(SignalIcons.Trash, R.string.CipherChannel__delete_post, true))
    }
    if (onReport != null) {
      add(Triple(SignalIcons.ErrorCircleOutline, R.string.CipherChannel__report, true))
    }
  }
  val menuActions = buildList<() -> Unit> {
    if (onReply != null) add(onReply)
    if (onViewResponses != null) add(onViewResponses)
    add(onForward)
    if (onCopy != null) add(onCopy)
    if (onSave != null) add(onSave)
    add(onSelect)
    add(onInfo)
    if (onDelete != null) add(onDelete)
    if (onReport != null) add(onReport)
  }

  var overlayOrigin by remember(post.id) {
    mutableStateOf(androidx.compose.ui.geometry.Offset.Zero)
  }
  BoxWithConstraints(
    Modifier.fillMaxSize()
      .onGloballyPositioned { overlayOrigin = it.positionInRoot() }
      .background(Color.Black.copy(alpha = 0.35f * progress))
      .clickable(
        interactionSource = remember {
          androidx.compose.foundation.interaction.MutableInteractionSource()
        },
        indication = null
      ) { onDismiss() }
  ) {
    val density = LocalDensity.current
    val screenW = with(density) { maxWidth.toPx() }
    val screenH = with(density) { maxHeight.toPx() }
    val margin = with(density) { 8.dp.toPx() }
    val pillH = with(density) { 54.dp.toPx() }
    val menuW = with(density) { 260.dp.toPx() }
    val menuH = with(density) { (menuRows.size * 48 + 12).dp.toPx() }
    val anchorLeft = (bounds?.left ?: margin.toInt()).toFloat() - overlayOrigin.x
    val anchorTop = (bounds?.top ?: (screenH / 3).toInt()).toFloat() - overlayOrigin.y
    val anchorBottom = (bounds?.bottom ?: (screenH / 2).toInt()).toFloat() - overlayOrigin.y
    val pillW = with(density) {
      ((channel.allowedReactions.size +
        if (onMoreReactions != null) 1 else 0) * 46 + 20).dp.toPx()
    }
    val x = anchorLeft.coerceIn(margin,
      (screenW - maxOf(menuW, pillW) - margin).coerceAtLeast(margin))
    val pillY = if (anchorTop - pillH - margin >= margin) {
      anchorTop - pillH - margin
    } else anchorBottom + margin
    val menuY = if (pillY + pillH + margin + menuH <= screenH - margin) {
      pillY + pillH + margin
    } else (anchorTop - menuH - margin).coerceAtLeast(margin)

    if (canReact) {
      Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(50),
        shadowElevation = 6.dp,
        modifier = Modifier.offset {
          androidx.compose.ui.unit.IntOffset(x.toInt(), pillY.toInt())
        }.graphicsLayer {
          alpha = progress
          val s = 0.8f + 0.2f * progress
          scaleX = s; scaleY = s
          transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 1f)
        }
      ) {
        Row(
          Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
          horizontalArrangement = Arrangement.spacedBy(4.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          channel.allowedReactions.forEachIndexed { index, emoji ->
            val applied = post.myReaction == emoji
            val scale by animateFloatAsState(
              targetValue = if (shown) 1f else 0.6f,
              animationSpec = tween(220, delayMillis = index * 35),
              label = "reactionEmoji$index"
            )
            Surface(
              onClick = { onReact(if (applied) null else emoji) },
              shape = CircleShape,
              color = if (applied) MaterialTheme.colorScheme.primaryContainer
                else Color.Transparent,
              modifier = Modifier.size(42.dp)
                .graphicsLayer { scaleX = scale; scaleY = scale }
            ) {
              Box(contentAlignment = Alignment.Center) {
                ChannelEmoji(emoji, 28.dp)
              }
            }
          }
          if (onMoreReactions != null) {
            Surface(
              onClick = onMoreReactions,
              shape = CircleShape,
              color = MaterialTheme.colorScheme.surfaceVariant,
              modifier = Modifier.size(42.dp)
            ) {
              Box(contentAlignment = Alignment.Center) {
                Icon(
                  SignalIcons.Plus.imageVector,
                  contentDescription = stringResource(
                    R.string.CipherChannel__reactions_more),
                  tint = MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.size(22.dp)
                )
              }
            }
          }
        }
      }
    }

    Surface(
      color = MaterialTheme.colorScheme.surface,
      shape = RoundedCornerShape(16.dp),
      shadowElevation = 6.dp,
      modifier = Modifier.width(260.dp)
        .offset {
          androidx.compose.ui.unit.IntOffset(x.toInt(), menuY.toInt())
        }
        .graphicsLayer {
          alpha = progress
          val s = 0.92f + 0.08f * progress
          scaleX = s; scaleY = s
          transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
        }
    ) {
      Column(Modifier.clip(RoundedCornerShape(16.dp))
        .padding(vertical = 6.dp)) {
        menuRows.forEachIndexed { index, (icon, labelRes, danger) ->
          PostMenuRow(icon, labelRes, danger = danger) {
            menuActions[index]()
          }
        }
      }
    }
  }
}

/**
 * Full original emoji picker for any-emoji channels, opened from
 * the + at the end of the reaction bar. Same original
 * EmojiKeyboardView the composer uses; tapping an emoji reacts
 * with it (tapping your current reaction removes it, server-side).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChannelReactionEmojiPickerSheet(
  onDismiss: () -> Unit,
  onPick: (String) -> Unit
) {
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  ) {
    val panelHeightPx = with(LocalDensity.current) { 300.dp.roundToPx() }
    AndroidView(
      factory = { ctx ->
        org.thoughtcrime.securesms.components.emoji.EmojiKeyboardView(ctx)
          .apply {
            emojiEventListener = object : org.signal.emoji.EmojiEventListener {
              override fun onEmojiSelected(emoji: String?) {
                if (!emoji.isNullOrEmpty()) onPick(emoji)
              }
              override fun onKeyEvent(keyEvent: android.view.KeyEvent?) {}
            }
            show(panelHeightPx, false)
          }
      },
      modifier = Modifier.fillMaxWidth().height(300.dp)
        .navigationBarsPadding()
    )
  }
}

/**
 * Reaction detail sheet like chat: All + per-emoji count chips, then
 * who reacted. The server returns counts and your own reaction only
 * (followers are private to one another), so other reactors are an
 * aggregate count row, never names/numbers/usernames.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChannelReactionDetailSheet(
  channel: CipherBackend.CipherChannel,
  post: CipherBackend.CipherChannelPost,
  onDismiss: () -> Unit,
  onRemoveMine: () -> Unit
) {
  var filter by remember(post.id) { mutableStateOf<String?>(null) }
  val total = post.reactions.sumOf { it.count }
  val shownTotal = if (filter == null) total else {
    post.reactions.firstOrNull { it.emoji == filter }?.count ?: 0
  }
  val mineShown = post.myReaction != null &&
    (filter == null || filter == post.myReaction)
  val others = (shownTotal - if (mineShown) 1 else 0).coerceAtLeast(0)
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  ) {
    Column(
      Modifier.fillMaxWidth().navigationBarsPadding()
        .padding(horizontal = 20.dp, vertical = 8.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        Surface(
          onClick = { filter = null },
          shape = RoundedCornerShape(50),
          color = if (filter == null) {
            MaterialTheme.colorScheme.primaryContainer
          } else MaterialTheme.colorScheme.surfaceVariant
        ) {
          Text(
            stringResource(R.string.CipherChannel__filter_all) + " · $total",
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
        }
        post.reactions.filter { it.count > 0 }.forEach { reaction ->
          Surface(
            onClick = { filter = reaction.emoji },
            shape = RoundedCornerShape(50),
            color = if (filter == reaction.emoji) {
              MaterialTheme.colorScheme.primaryContainer
            } else MaterialTheme.colorScheme.surfaceVariant
          ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              ChannelEmoji(reaction.emoji, 18.dp)
              Spacer(Modifier.width(6.dp))
              Text("${reaction.count}",
              style = MaterialTheme.typography.labelLarge,
              modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
            }
          }
        }
      }
      if (mineShown) {
        Row(
          Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .clickable { onRemoveMine() }
            .padding(vertical = 8.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Icon(SignalIcons.PersonCircle.imageVector, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(40.dp))
          Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(stringResource(R.string.CipherChannel__you_label),
              style = MaterialTheme.typography.bodyLarge,
              fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.CipherChannel__tap_to_remove),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
          ChannelEmoji(post.myReaction.orEmpty(), 22.dp)
        }
      }
      if (others > 0) {
        Row(
          Modifier.fillMaxWidth().padding(vertical = 8.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Icon(SignalIcons.PersonCircle.imageVector, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(40.dp))
          Text(
            stringResource(R.string.CipherChannel__other_reactors, others.toInt()),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f).padding(start = 12.dp))
          Text(filter ?: post.reactions.firstOrNull { it.count > 0 }
            ?.emoji.orEmpty(), fontSize = 22.sp)
        }
      }
      Spacer(Modifier.height(12.dp))
    }
  }
}

/** Post info sheet (the chat Info action): kind, date/time, and the
 *  channel counters. Views stay owner/admin only. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChannelPostInfoSheet(
  channel: CipherBackend.CipherChannel,
  post: CipherBackend.CipherChannelPost,
  onDismiss: () -> Unit
) {
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  ) {
    Column(
      Modifier.fillMaxWidth().navigationBarsPadding()
        .padding(horizontal = 20.dp, vertical = 8.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      Text(stringResource(R.string.CipherChannel__post_info),
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold)
      val kindLabel = stringResource(when (post.kind) {
        "photo" -> R.string.CipherChannel__photo
        "video" -> R.string.CipherChannel__video
        "poll" -> R.string.CipherChannel__poll
        "quiz" -> R.string.CipherChannel__quiz
        "question" -> R.string.CipherChannel__question
        else -> R.string.CipherChannel__text_post
      })
      InfoRow(SignalIcons.Info, kindLabel,
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
          .format(Date(post.createdAtMillis)))
      if (channel.isAdmin) {
        InfoRow(SignalIcons.Visible,
          stringResource(R.string.CipherChannel__stats_views),
          post.viewCount.toString())
      }
      InfoRow(SignalIcons.Forward,
        stringResource(R.string.CipherChannel__forward),
        post.forwardCount.toString())
      InfoRow(SignalIcons.Favorite,
        stringResource(R.string.CipherChannel__stats_reactions),
        post.reactions.sumOf { it.count }.toString())
      Spacer(Modifier.height(12.dp))
    }
  }
}

@Composable
private fun PostMenuRow(
  icon: SignalIcons, labelRes: Int, danger: Boolean = false,
  onClick: () -> Unit
) {
  Row(
    Modifier.fillMaxWidth().clickable { onClick() }
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Icon(icon.imageVector, contentDescription = null,
      tint = if (danger) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.size(22.dp))
    Text(stringResource(labelRes),
      style = MaterialTheme.typography.bodyLarge,
      color = if (danger) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurface,
      modifier = Modifier.padding(start = 14.dp))
  }
}

/** Follower's answer state inside the bubble; answering itself opens
 *  the Respond bottom sheet. Only their own answer + owner reply. */
@Composable
private fun QuestionAnswerBox(
  post: CipherBackend.CipherChannelPost,
  onRespond: () -> Unit,
  onDeleteAnswer: () -> Unit
) {
  if (post.myResponse != null) {
    Surface(color = MaterialTheme.colorScheme.surface,
      shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
      Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.CipherChannel__your_response),
          style = MaterialTheme.typography.labelLarge,
          color = MaterialTheme.colorScheme.primary)
        InviteAwareText(post.myResponse.orEmpty(), style = MaterialTheme.typography.bodyLarge)
        post.myResponseOwnerReply?.let { reply ->
          Text(stringResource(R.string.CipherChannel__owner_reply_label),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary)
          InviteAwareText(reply, style = MaterialTheme.typography.bodyLarge)
        }
        Row {
          TextButton(onClick = onRespond) {
            Text(stringResource(R.string.CipherChannel__edit_response))
          }
          TextButton(onClick = onDeleteAnswer) {
            Text(stringResource(R.string.CipherChannel__delete_response),
              color = MaterialTheme.colorScheme.error)
          }
        }
      }
    }
  } else {
    Button(onClick = onRespond, modifier = Modifier.fillMaxWidth()) {
      Text(stringResource(R.string.CipherChannel__respond))
    }
  }
}

/** Respond bottom sheet for a question post: the question, a
 *  compose bubble like the conversation composer, send. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RespondSheet(
  post: CipherBackend.CipherChannelPost,
  onDismiss: () -> Unit,
  onSend: (String) -> Unit,
  onDeleteAnswer: (() -> Unit)?
) {
  val context = LocalContext.current
  var draft by remember(post.id) { mutableStateOf(post.myResponse ?: "") }
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  ) {
    Column(
      Modifier.fillMaxWidth().navigationBarsPadding()
        .padding(horizontal = 20.dp, vertical = 8.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      Text(stringResource(R.string.CipherChannel__respond),
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold)
      post.body?.let {
        Surface(color = MaterialTheme.colorScheme.surfaceVariant,
          shape = RoundedCornerShape(16.dp),
          modifier = Modifier.fillMaxWidth()) {
          Box(Modifier.padding(12.dp)) {
            InviteAwareText(it, style = MaterialTheme.typography.bodyLarge)
          }
        }
      }
      Surface(color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
          if (draft.isEmpty()) {
            Text(stringResource(R.string.CipherChannel__answer_hint),
              style = MaterialTheme.typography.bodyLarge,
              color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
          BasicTextField(
            value = draft,
            onValueChange = { if (it.length <= 1000) draft = it },
            visualTransformation =
              if (CipherBackend.formattingVisible(context)) {
                CipherMarkdownPreviewTransformation
              } else {
                androidx.compose.ui.text.input.VisualTransformation.None
              },
            maxLines = 5,
            textStyle = MaterialTheme.typography.bodyLarge.copy(
              color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier.fillMaxWidth()
          )
        }
      }
      Row(verticalAlignment = Alignment.CenterVertically) {
        if (onDeleteAnswer != null) {
          TextButton(onClick = onDeleteAnswer) {
            Text(stringResource(R.string.CipherChannel__delete_response),
              color = MaterialTheme.colorScheme.error)
          }
        }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onDismiss) {
          Text(stringResource(R.string.CipherChannel__cancel))
        }
        Button(enabled = draft.isNotBlank(),
          onClick = { onSend(draft.trim()) }) {
          Text(stringResource(R.string.CipherChannel__send))
        }
      }
      Spacer(Modifier.height(12.dp))
    }
  }
}

/**
 * Channel photo like a chat photo: fills the bubble width, tap opens
 * it full-screen. (The original media viewer is bound to message
 * attachments, so this is the same tap-to-open behaviour over the
 * downloaded channel media.)
 */
@Composable
private fun ChannelPhoto(mediaPath: String) {
  val context = LocalContext.current
  var bitmap by remember(mediaPath) {
    mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
  }
  var open by remember(mediaPath) { mutableStateOf(false) }
  LaunchedEffect(mediaPath) {
    bitmap = withContext(Dispatchers.IO) {
      runCatching {
        val bytes = CipherBackend.downloadChannelMedia(context, mediaPath)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
      }.getOrNull()
    }
  }
  bitmap?.let { image ->
    Image(image, contentDescription = null, contentScale = ContentScale.FillWidth,
      modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .clickable { open = true })
    if (open) {
      androidx.compose.ui.window.Dialog(onDismissRequest = { open = false }) {
        Box(Modifier.fillMaxSize().clickable { open = false },
          contentAlignment = Alignment.Center) {
          Image(image, contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxWidth())
        }
      }
    }
  }
}

/**
 * Channel video like a chat video: thumbnail frame with the play
 * button over it, tap plays in place full-screen. The bytes are
 * cached to a private file once (the private bucket needs the auth
 * token, so there is no streamable URL).
 */
@Composable
private fun ChannelVideo(postId: String, mediaPath: String) {
  val context = LocalContext.current
  var thumbnail by remember(mediaPath) {
    mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
  }
  var videoFile by remember(mediaPath) { mutableStateOf<java.io.File?>(null) }
  var open by remember(mediaPath) { mutableStateOf(false) }
  LaunchedEffect(mediaPath) {
    val file = withContext(Dispatchers.IO) {
      runCatching {
        val dir = java.io.File(context.cacheDir, "cipher-channel-media")
        dir.mkdirs()
        val target = java.io.File(dir, postId)
        if (!target.exists() || target.length() == 0L) {
          target.writeBytes(
            CipherBackend.downloadChannelMedia(context, mediaPath))
        }
        target
      }.getOrNull()
    }
    videoFile = file
    if (file != null) {
      thumbnail = withContext(Dispatchers.IO) {
        runCatching {
          val retriever = android.media.MediaMetadataRetriever()
          try {
            retriever.setDataSource(file.absolutePath)
            retriever.getFrameAtTime(0)?.asImageBitmap()
          } finally {
            retriever.release()
          }
        }.getOrNull()
      }
    }
  }
  Box(
    Modifier.fillMaxWidth().height(200.dp)
      .clip(RoundedCornerShape(12.dp))
      .background(MaterialTheme.colorScheme.surface)
      .clickable(enabled = videoFile != null) { open = true },
    contentAlignment = Alignment.Center
  ) {
    thumbnail?.let { image ->
      Image(image, contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize())
    }
    Surface(shape = CircleShape,
      color = Color.Black.copy(alpha = 0.45f),
      modifier = Modifier.size(56.dp)) {
      Box(contentAlignment = Alignment.Center) {
        Icon(SignalIcons.Play.imageVector,
          contentDescription = stringResource(R.string.CipherChannel__video),
          tint = Color.White, modifier = Modifier.size(30.dp))
      }
    }
  }
  if (open && videoFile != null) {
    androidx.compose.ui.window.Dialog(onDismissRequest = { open = false }) {
      Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AndroidView(
          factory = { ctx ->
            android.widget.VideoView(ctx).apply {
              setVideoPath(videoFile!!.absolutePath)
              val controller = android.widget.MediaController(ctx)
              controller.setAnchorView(this)
              setMediaController(controller)
              setOnPreparedListener { it.start() }
            }
          },
          modifier = Modifier.fillMaxWidth().height(320.dp)
        )
      }
    }
  }
}

private enum class ComposerMode { Poll, Quiz, Question }

/**
 * Owner/admin composer exactly like the Cipher conversation input
 * panel: surfaceVariant compose bubble (radius 20dp, 12dp margins)
 * with the emoji toggle and camera inside, and the separate
 * circular blue button beside it that is Attach (+) while the field
 * is empty and morphs to Send once there is text, like chat. The
 * emoji toggle opens the original EmojiKeyboardView panel in place
 * under the composer (not a modal sheet), with the same expand
 * animation; Attach opens the attachment grid sheet (Gallery /
 * Camera / Poll / Quiz / Question — the post kinds the server
 * accepts; File/voice/sticker/GIF posts need a server kind first).
 * The quoted post shows as a quote strip on top of the compose
 * bubble like the original quote view. Media uploads to the private
 * cipher-channels bucket first; the post RPC validates the path
 * belongs to this owner + channel before anything is visible. A
 * failed post keeps its text and shows the error with the field
 * still editable, so sending again is the retry.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChannelComposer(
  channelId: String,
  initialText: String = "",
  onPosted: () -> Unit
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val keyboard = LocalSoftwareKeyboardController.current
  // Reply/quote arrives as leading "> " lines (see onReplyQuote);
  // show it as the original quote strip, not raw text in the field,
  // and prepend it again when the post is sent.
  var quote by remember {
    mutableStateOf(
      initialText.lineSequence()
        .takeWhile { it.startsWith("> ") }
        .joinToString("\n") { it.removePrefix("> ") })
  }
  val textState = rememberSaveable {
    mutableStateOf(
      initialText.lineSequence()
        .dropWhile { it.startsWith("> ") }
        .joinToString("\n").trimStart('\n'))
  }
  var text by textState
  fun fullText() =
    if (quote.isBlank()) text
    else quote.lineSequence().joinToString("\n") { "> $it" } +
      "\n" + text
  var busy by remember { mutableStateOf(false) }
  var failed by remember { mutableStateOf(false) }
  var showAttachSheet by remember { mutableStateOf(false) }
  var showEmojiPanel by remember { mutableStateOf(false) }
  var createMode by remember { mutableStateOf<ComposerMode?>(null) }

  fun postMediaBytes(bytes: ByteArray, mime: String, kind: String) {
    busy = true; failed = false
    scope.launch {
      runCatching {
        withContext(Dispatchers.IO) {
          val path = CipherBackend.uploadChannelMedia(context, channelId, bytes, mime)
          CipherBackend.createChannelPost(
            context, channelId, kind, fullText().ifBlank { null },
            mediaPath = path, mediaMime = mime, mediaSize = bytes.size.toLong())
        }
      }.onSuccess { text = ""; quote = ""; onPosted() }
        .onFailure { failed = true }
      busy = false
    }
  }
  fun postMedia(uri: Uri) {
    val mime = context.contentResolver.getType(uri) ?: return
    val kind = when {
      mime.startsWith("image/") -> "photo"
      mime.startsWith("video/") -> "video"
      else -> return
    }
    busy = true; failed = false
    scope.launch {
      val bytes = withContext(Dispatchers.IO) {
        runCatching {
          context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull()
      }
      busy = false
      if (bytes != null) postMediaBytes(bytes, mime, kind) else failed = true
    }
  }
  // Full-resolution camera capture into the external cache (the
  // FileProvider paths the app already declares), not a thumbnail.
  var cameraFile by remember { mutableStateOf<java.io.File?>(null) }
  val cameraLauncher = rememberLauncherForActivityResult(
    ActivityResultContracts.TakePicture()) { success ->
    val file = cameraFile
    if (success && file != null && file.length() > 0) {
      busy = true
      scope.launch {
        val bytes = withContext(Dispatchers.IO) {
          runCatching { file.readBytes() }.getOrNull()
        }
        busy = false
        if (bytes != null) postMediaBytes(bytes, "image/jpeg", "photo")
        else failed = true
      }
    }
  }
  fun launchCamera() {
    val dir = context.externalCacheDir ?: context.cacheDir
    val file = java.io.File(dir, "cipher-channel-${System.currentTimeMillis()}.jpg")
    cameraFile = file
    val uri = androidx.core.content.FileProvider.getUriForFile(
      context, context.packageName + ".fileprovider", file)
    cameraLauncher.launch(uri)
  }
  val galleryPicker = rememberLauncherForActivityResult(
    ActivityResultContracts.PickVisualMedia()) { uri ->
    if (uri != null) postMedia(uri)
  }
  fun launchGallery() {
    galleryPicker.launch(
      androidx.activity.result.PickVisualMediaRequest(
        ActivityResultContracts.PickVisualMedia.ImageAndVideo))
  }

  val canPost = !busy && text.isNotBlank()
  fun send() {
    if (!canPost) return
    busy = true; failed = false
    scope.launch {
      runCatching {
        withContext(Dispatchers.IO) {
          CipherBackend.createChannelPost(context, channelId, "text", fullText())
        }
      }.onSuccess { text = ""; quote = ""; onPosted() }
        .onFailure { failed = true }
      busy = false
    }
  }

  Column(
    Modifier.fillMaxWidth()
      .background(MaterialTheme.colorScheme.background)
      .navigationBarsPadding()
      .imePadding()
  ) {
  if (failed) {
    Text(stringResource(R.string.CipherChannel__error),
      color = MaterialTheme.colorScheme.error,
      style = MaterialTheme.typography.bodyMedium,
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
  }
  if (quote.isNotBlank()) {
    // Original quote view above the compose bubble.
    Surface(
      color = MaterialTheme.colorScheme.surfaceVariant,
      shape = RoundedCornerShape(12.dp),
      modifier = Modifier.fillMaxWidth()
        .padding(start = 12.dp, end = 12.dp, top = 8.dp)
    ) {
      Row(
        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        Box(
          Modifier.width(3.dp).height(32.dp)
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.primary)
        )
        Text(quote, style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 3, overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f).padding(start = 10.dp))
        IconButton(onClick = { quote = "" },
          modifier = Modifier.size(32.dp)) {
          Icon(SignalIcons.X.imageVector,
            contentDescription =
              stringResource(R.string.CipherChannel__cancel),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp))
        }
      }
    }
  }
  // Literal original group/private chat input: InputPanel inflated
  // from conversation_input_panel.xml (compose pill, ComposeText
  // with Signal emoji + formatting, emoji toggle, quick camera,
  // AnimatingToggle attach + -> SendButton morph). Only channel
  // wiring differs: attach opens Poll/Quiz/Question sheet, send
  // posts to the channel, no voice kind on the server so the mic
  // toggle is hidden instead of a dead button.
  val sendRef = rememberUpdatedState { send() }
  val attachRef = rememberUpdatedState {
    showEmojiPanel = false; showAttachSheet = true
  }
  val cameraRef = rememberUpdatedState { launchCamera() }
  val emojiToggleRef = rememberUpdatedState {
    showEmojiPanel = !showEmojiPanel
    if (showEmojiPanel) keyboard?.hide()
  }
  AndroidView(
    factory = { ctx ->
      val panel = android.view.LayoutInflater.from(ctx).inflate(
        R.layout.conversation_input_panel, null, false)
        as org.thoughtcrime.securesms.components.InputPanel
      val composeText = panel.findViewById<org.thoughtcrime.securesms.components.ComposeText>(
        R.id.embedded_text_editor)
      composeText.hint = ctx.getString(R.string.CipherChannel__post_hint)
      if (textState.value.isNotEmpty()) composeText.setDraftText(textState.value)
      composeText.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: android.text.Editable?) {
          val value = s?.toString().orEmpty()
          if (textState.value != value) textState.value = value
        }
      })
      composeText.setOnFocusChangeListener { _, hasFocus ->
        if (hasFocus) showEmojiPanel = false
      }
      // The AnimatingToggle background is circle_tintable, a plain
      // white oval with no tint in XML: in group/private chat
      // ConversationFragment.presentChatColors() multiplies it by
      // the chat color, and without that step the +/send icon
      // (white conversation_send_button_tint) sits on a white
      // circle. Channels have no recipient chat color, so apply
      // the default group color exactly as presentChatColors does.
      panel.findViewById<org.thoughtcrime.securesms.components.AnimatingToggle>(
        R.id.button_toggle)?.let { buttonToggle ->
        buttonToggle.background = buttonToggle.background.mutate().apply {
          colorFilter = android.graphics.PorterDuffColorFilter(
            androidx.core.content.ContextCompat.getColor(
              ctx, R.color.conversation_group),
            android.graphics.PorterDuff.Mode.MULTIPLY)
          invalidateSelf()
        }
      }
      // No voice kind on the channel server: hide the whole
      // recorder container, not just quick_audio_toggle inside it.
      // recorder_view is a fixed 24dp + 12dp end margin in the
      // panel layout, so hiding only its child left a phantom
      // mic slot pushing the camera 36dp from the pill end.
      panel.findViewById<android.view.View>(R.id.recorder_view)
        ?.visibility = android.view.View.GONE
      panel.findViewById<android.view.View>(R.id.quick_audio_toggle)
        ?.visibility = android.view.View.GONE
      // With the mic gone the camera takes the end position the
      // mic/inline-attach has in group chat: 12dp from pill end
      // (its 16dp margin was the gap to the mic).
      panel.findViewById<android.view.View>(R.id.quick_camera_toggle)
        ?.let { camera ->
          (camera.layoutParams as? android.view.ViewGroup.MarginLayoutParams)
            ?.let { params ->
              params.marginEnd = android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_DIP, 12f,
                ctx.resources.displayMetrics).toInt()
              camera.layoutParams = params
            }
        }
      panel.findViewById<android.view.View>(R.id.attach_button)
        .setOnClickListener { attachRef.value() }
      panel.findViewById<android.view.View>(R.id.send_button)
        .setOnClickListener { sendRef.value() }
      panel.setListener(object :
        org.thoughtcrime.securesms.components.InputPanel.Listener {
        override fun onRecorderStarted() {}
        override fun onRecorderLocked() {}
        override fun onRecorderSaveDraft() {}
        override fun onRecorderFinished() {}
        override fun onRecorderCanceled(byUser: Boolean) {}
        override fun onRecorderPermissionRequired() {}
        override fun onRecorderAlreadyInUse() {}
        override fun onEmojiToggle() { emojiToggleRef.value() }
        override fun onLinkPreviewCanceled() {}
        override fun onStickerSuggestionSelected(
          sticker: org.signal.core.models.database.StickerRecord) {}
        override fun onQuoteChanged(id: Long,
          author: org.signal.core.models.recipients.RecipientId) {}
        override fun onQuoteCleared() {}
        override fun onQuoteClicked(quoteId: Long,
          authorId: org.signal.core.models.recipients.RecipientId) {}
        override fun onEnterEditMode() {}
        override fun onExitEditMode() {}
        override fun onQuickCameraToggleClicked() { cameraRef.value() }
        override fun onVoiceNoteDraftPlay(audioUri: android.net.Uri, progress: Double) {}
        override fun onVoiceNoteDraftPause(audioUri: android.net.Uri) {}
        override fun onVoiceNoteDraftSeekTo(audioUri: android.net.Uri, progress: Double) {}
        override fun onVoiceNoteDraftDelete(audioUri: android.net.Uri) {}
      })
      panel.tag = composeText
      panel
    },
    update = { panel ->
      val composeText = panel.tag as
        org.thoughtcrime.securesms.components.ComposeText
      if (composeText.text?.toString().orEmpty() != textState.value) {
        composeText.setDraftText(textState.value)
      }
      val toggle = panel.findViewById<org.thoughtcrime.securesms.components.AnimatingToggle>(
        R.id.button_toggle)
      // Same state machine as ConversationFragment
      // .updateToggleButtonState(): blank -> attach + quick
      // camera bar shown; text/busy -> send, quick bar hidden
      // as a whole (HidingLinearLayout) so the text editor
      // reclaims its width instead of leaving an empty slot
      // inside the pill. No inline + here: attach already
      // lives in the blue circle.
      val showSend = textState.value.isNotBlank() || busy
      val target = panel.findViewById<android.view.View>(
        if (showSend) R.id.send_button else R.id.attach_button)
      toggle.display(target)
      panel.findViewById<android.view.View>(R.id.send_button).isEnabled = !busy
      panel.findViewById<org.thoughtcrime.securesms.components.HidingLinearLayout>(
        R.id.quick_attachment_toggle)?.let { quick ->
        if (showSend) quick.hide(true) else quick.show()
      }
    },
    modifier = Modifier.fillMaxWidth()
  )
  // Original emoji panel in place under the composer.
  AnimatedVisibility(
    visible = showEmojiPanel,
    enter = expandVertically(tween(250)) + fadeIn(tween(200)),
    exit = shrinkVertically(tween(200)) + fadeOut(tween(150))
  ) {
    val panelHeightPx = with(LocalDensity.current) { 300.dp.roundToPx() }
    AndroidView(
      factory = { ctx ->
        org.thoughtcrime.securesms.components.emoji.EmojiKeyboardView(ctx)
          .apply {
            emojiEventListener = object : org.signal.emoji.EmojiEventListener {
              override fun onEmojiSelected(emoji: String?) {
                if (!emoji.isNullOrEmpty()) textState.value += emoji
              }
              override fun onKeyEvent(keyEvent: android.view.KeyEvent?) {
                val current = textState.value
                if (keyEvent?.action == android.view.KeyEvent.ACTION_DOWN &&
                  current.isNotEmpty()) {
                  val cut = Character.offsetByCodePoints(
                    current, current.length, -1)
                  textState.value = current.substring(0, cut)
                }
              }
            }
            show(panelHeightPx, false)
          }
      },
      modifier = Modifier.fillMaxWidth().height(300.dp)
    )
  }
  }

  if (showAttachSheet) {
    ModalBottomSheet(
      onDismissRequest = { showAttachSheet = false },
      sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
      // Attachment grid like the original attachment drawer:
      // circular icon, label under it.
      Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceEvenly) {
          AttachmentGridItem(SignalIcons.Photo, R.string.CipherChannel__gallery) {
            showAttachSheet = false; launchGallery()
          }
          AttachmentGridItem(SignalIcons.Camera, R.string.CipherChannel__camera) {
            showAttachSheet = false; launchCamera()
          }
          AttachmentGridItem(SignalIcons.TextSquare, R.string.CipherChannel__poll) {
            showAttachSheet = false; createMode = ComposerMode.Poll
          }
        }
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceEvenly) {
          AttachmentGridItem(SignalIcons.CheckCircle, R.string.CipherChannel__quiz) {
            showAttachSheet = false; createMode = ComposerMode.Quiz
          }
          AttachmentGridItem(SignalIcons.Chat, R.string.CipherChannel__question) {
            showAttachSheet = false; createMode = ComposerMode.Question
          }
          Spacer(Modifier.width(84.dp).height(96.dp))
        }
        Spacer(Modifier.height(24.dp))
      }
    }
  }

  createMode?.let { mode ->
    CreateChannelPostSheet(
      mode = mode,
      channelId = channelId,
      onDismiss = { createMode = null },
      onPosted = { createMode = null; onPosted() }
    )
  }
}

@Composable
private fun AttachmentGridItem(
  icon: SignalIcons, labelRes: Int, onClick: () -> Unit
) {
  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    // Clip before clickable: press ripple stays in the rounded
    // item bounds instead of a square over icon and label.
    modifier = Modifier.width(84.dp).heightIn(min = 96.dp)
      .clip(RoundedCornerShape(16.dp)).clickable { onClick() }
      .padding(vertical = 4.dp)
  ) {
    Surface(shape = CircleShape,
      color = MaterialTheme.colorScheme.primaryContainer,
      modifier = Modifier.size(56.dp)) {
      Box(contentAlignment = Alignment.Center) {
        Icon(icon.imageVector, contentDescription = null,
          tint = MaterialTheme.colorScheme.onPrimaryContainer,
          modifier = Modifier.size(28.dp))
      }
    }
    Text(stringResource(labelRes),
      style = MaterialTheme.typography.labelLarge,
      textAlign = androidx.compose.ui.text.style.TextAlign.Center,
      maxLines = 2,
      modifier = Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp))
  }
}

/** Create poll / Create quiz / Create question sheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CreateChannelPostSheet(
  mode: ComposerMode,
  channelId: String,
  onDismiss: () -> Unit,
  onPosted: () -> Unit
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var text by remember { mutableStateOf("") }
  var busy by remember { mutableStateOf(false) }
  var correctIndex by remember { mutableStateOf(0) }
  val pollOptions = remember { mutableStateListOf("", "") }
  val filledOptions = pollOptions.map { it.trim() }.filter { it.isNotEmpty() }
  val canPost = !busy && text.isNotBlank() && when (mode) {
    ComposerMode.Question -> text.length <= 500
    ComposerMode.Poll -> filledOptions.size >= 2
    ComposerMode.Quiz -> filledOptions.size >= 2 &&
      correctIndex in pollOptions.indices &&
      pollOptions[correctIndex].isNotBlank()
  }

  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  ) {
    Column(
      Modifier.fillMaxWidth().navigationBarsPadding()
        .padding(horizontal = 20.dp, vertical = 8.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      Text(
        stringResource(when (mode) {
          ComposerMode.Poll -> R.string.CipherChannel__create_poll
          ComposerMode.Quiz -> R.string.CipherChannel__create_quiz
          ComposerMode.Question -> R.string.CipherChannel__create_question
        }),
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold
      )
      Surface(color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
          if (text.isEmpty()) {
            Text(stringResource(when (mode) {
              ComposerMode.Poll -> R.string.CipherChannel__poll_question_hint
              ComposerMode.Quiz -> R.string.CipherChannel__quiz_question_hint
              ComposerMode.Question -> R.string.CipherChannel__question_hint
            }),
              style = MaterialTheme.typography.bodyLarge,
              color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
          BasicTextField(
            value = text,
            onValueChange = {
              if (mode != ComposerMode.Question || it.length <= 500) text = it
            },
            visualTransformation = if (CipherBackend.formattingVisible(context)) {
              CipherMarkdownPreviewTransformation
            } else {
              androidx.compose.ui.text.input.VisualTransformation.None
            },
            maxLines = 4,
            textStyle = MaterialTheme.typography.bodyLarge.copy(
              color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier.fillMaxWidth()
          )
        }
      }
      if (mode == ComposerMode.Quiz) {
        Text(stringResource(R.string.CipherChannel__quiz_pick_correct),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
      if (mode == ComposerMode.Poll || mode == ComposerMode.Quiz) {
        pollOptions.forEachIndexed { index, value ->
          Row(verticalAlignment = Alignment.CenterVertically) {
            if (mode == ComposerMode.Quiz) {
              IconButton(onClick = { correctIndex = index }) {
                Icon(
                  if (correctIndex == index) SignalIcons.CheckCircle.imageVector
                  else SignalIcons.PersonCircle.imageVector,
                  contentDescription =
                    stringResource(R.string.CipherChannel__quiz_correct),
                  tint = if (correctIndex == index)
                    MaterialTheme.colorScheme.primary
                  else MaterialTheme.colorScheme.onSurfaceVariant
                )
              }
            }
            Surface(color = MaterialTheme.colorScheme.surfaceVariant,
              shape = RoundedCornerShape(20.dp),
              modifier = Modifier.weight(1f)) {
              Box(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                if (value.isEmpty()) {
                  Text(stringResource(
                    R.string.CipherChannel__poll_option_hint, index + 1),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                BasicTextField(
                  value = value, onValueChange = { pollOptions[index] = it },
                  singleLine = true,
                  textStyle = MaterialTheme.typography.bodyLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface),
                  cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                  modifier = Modifier.fillMaxWidth()
                )
              }
            }
          }
        }
        if (pollOptions.size < 10) {
          TextButton(onClick = { pollOptions.add("") }) {
            Text(stringResource(R.string.CipherChannel__add_option))
          }
        }
      }
      Row(verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onDismiss) {
          Text(stringResource(R.string.CipherChannel__cancel))
        }
        Button(enabled = canPost, onClick = {
          busy = true
          scope.launch {
            runCatching {
              withContext(Dispatchers.IO) {
                when (mode) {
                  ComposerMode.Poll -> CipherBackend.createChannelPost(
                    context, channelId, "poll", text, pollOptions = filledOptions)
                  ComposerMode.Quiz -> CipherBackend.createChannelPost(
                    context, channelId, "quiz", text, pollOptions = filledOptions,
                    quizCorrectPosition = filledOptions.indexOf(
                      pollOptions[correctIndex].trim()))
                  ComposerMode.Question -> CipherBackend.createChannelPost(
                    context, channelId, "question", text)
                }
              }
            }.onSuccess { onPosted() }
            busy = false
          }
        }) {
          Text(stringResource(R.string.CipherChannel__post))
        }
      }
      Spacer(Modifier.height(12.dp))
    }
  }
}

/**
 * Owner-only responses screen for a question post: search + filters
 * All / Contacts / Replied / Starred, star, reply, read-more expand.
 * PRIVACY: rows render display name + avatar ONLY. The server returns
 * no username/phone/email/contact field and this screen has no code
 * path that could show one, cached or otherwise.
 */
@Composable
private fun QuestionResponsesScreen(
  channel: CipherBackend.CipherChannel,
  post: CipherBackend.CipherChannelPost
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var filter by remember { mutableStateOf("all") }
  var query by remember { mutableStateOf("") }
  var result by remember {
    mutableStateOf<CipherBackend.CipherQuestionResponses?>(null)
  }
  var loading by remember { mutableStateOf(true) }
  var error by remember { mutableStateOf(false) }
  var replyTo by remember {
    mutableStateOf<CipherBackend.CipherQuestionResponse?>(null)
  }

  fun load() {
    scope.launch {
      loading = true; error = false
      runCatching {
        withContext(Dispatchers.IO) {
          CipherBackend.listChannelQuestionResponses(
            context, post.id, filter, query.ifBlank { null })
        }
      }.onSuccess { result = it }.onFailure { error = true }
      loading = false
    }
  }
  LaunchedEffect(filter) { load() }
  LaunchedEffect(query) {
    if (query.isNotEmpty()) { delay(350); load() }
  }

  fun act(block: suspend () -> Unit) {
    scope.launch {
      runCatching { withContext(Dispatchers.IO) { block() } }
        .onSuccess { load() }.onFailure { error = true }
    }
  }

  Column(Modifier.fillMaxSize()) {
    post.body?.let {
      Surface(color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
          .padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(12.dp)) {
          Text(channel.name, style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold)
          InviteAwareText(it, style = MaterialTheme.typography.bodyLarge)
        }
      }
    }
    OutlinedTextField(
      value = query, onValueChange = { query = it },
      label = { Text(stringResource(R.string.CipherChannel__search_responses_hint)) },
      singleLine = true,
      leadingIcon = {
        Icon(SignalIcons.Search.imageVector, contentDescription = null)
      },
      modifier = Modifier.fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 8.dp)
    )
    Row(
      Modifier.horizontalScroll(rememberScrollState())
        .padding(horizontal = 16.dp, vertical = 4.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      val counts = result
      listOf(
        "all" to (R.string.CipherChannel__filter_all to counts?.allCount),
        "contacts" to (R.string.CipherChannel__filter_contacts to counts?.contactsCount),
        "replied" to (R.string.CipherChannel__filter_replied to counts?.repliedCount),
        "starred" to (R.string.CipherChannel__filter_starred to counts?.starredCount)
      ).forEach { (key, labelAndCount) ->
        val (labelRes, count) = labelAndCount
        val selected = filter == key
        Surface(
          onClick = { filter = key },
          shape = RoundedCornerShape(50),
          color = if (selected) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceVariant
        ) {
          Text(
            stringResource(labelRes) + (count?.let { " · $it" } ?: ""),
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
              else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
          )
        }
      }
    }
    when {
      loading && result == null ->
        Box(Modifier.fillMaxWidth().padding(24.dp),
          contentAlignment = Alignment.Center) { CircularProgressIndicator() }
      error -> Text(stringResource(R.string.CipherChannel__error),
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(24.dp))
      result == null || result!!.responses.isEmpty() ->
        Text(stringResource(R.string.CipherChannel__empty_responses),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(24.dp))
      else -> LazyColumn(Modifier.fillMaxSize()) {
        items(result!!.responses, key = { it.id }) { response ->
          QuestionResponseRow(
            response = response,
            onStar = {
              act {
                CipherBackend.starChannelQuestionResponse(
                  context, response.id, !response.starred)
              }
            },
            onReply = { replyTo = response }
          )
        }
      }
    }
  }

  replyTo?.let { response ->
    ReplyToResponseDialog(
      response = response,
      onDismiss = { replyTo = null },
      onSend = { body ->
        replyTo = null
        act { CipherBackend.replyChannelQuestionResponse(context, response.id, body) }
      }
    )
  }
}

@Composable
private fun QuestionResponseRow(
  response: CipherBackend.CipherQuestionResponse,
  onStar: () -> Unit,
  onReply: () -> Unit
) {
  var expanded by remember(response.id) { mutableStateOf(false) }
  val longBody = response.body.length > 180
  Row(
    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
  ) {
    ResponseAvatar(response.displayName, response.avatarPath)
    Column(Modifier.weight(1f).padding(start = 12.dp),
      verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        // Display name only — never username/phone/email (server
        // does not send them; see CipherQuestionResponse).
        Text(
          response.displayName
            ?: stringResource(R.string.CipherChannel__response_anonymous_name),
          style = MaterialTheme.typography.bodyLarge,
          fontWeight = FontWeight.SemiBold,
          modifier = Modifier.weight(1f)
        )
        Text(
          DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            .format(Date(response.createdAtMillis)),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        IconButton(onClick = onStar) {
          Icon(
            if (response.starred) SignalIcons.Favorite.imageVector
            else SignalIcons.FavoriteOff.imageVector,
            contentDescription = stringResource(
              if (response.starred) R.string.CipherChannel__unstar_response
              else R.string.CipherChannel__star_response),
            tint = if (response.starred) MaterialTheme.colorScheme.primary
              else MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }
      if (response.isContact) {
        Text(stringResource(R.string.CipherChannel__filter_contacts),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.primary)
      }
      InviteAwareText(response.body, style = MaterialTheme.typography.bodyLarge,
        maxLines = if (expanded || !longBody) Int.MAX_VALUE else 3)
      if (longBody) {
        TextButton(onClick = { expanded = !expanded }) {
          Text(stringResource(
            if (expanded) R.string.CipherChannel__read_less
            else R.string.CipherChannel__read_more))
        }
      }
      response.ownerReply?.let { reply ->
        Surface(color = MaterialTheme.colorScheme.primaryContainer,
          shape = RoundedCornerShape(12.dp),
          modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
          Column(Modifier.padding(10.dp)) {
            Text(stringResource(R.string.CipherChannel__your_reply_label),
              style = MaterialTheme.typography.labelLarge,
              color = MaterialTheme.colorScheme.onPrimaryContainer)
            InviteAwareText(reply, style = MaterialTheme.typography.bodyLarge,
              color = MaterialTheme.colorScheme.onPrimaryContainer)
          }
        }
      }
      Row {
        TextButton(onClick = onReply) {
          Icon(SignalIcons.Reply.imageVector, contentDescription = null,
            modifier = Modifier.size(18.dp))
          Text(
            stringResource(
              if (response.ownerReply == null)
                R.string.CipherChannel__reply_response
              else R.string.CipherChannel__edit_reply),
            modifier = Modifier.padding(start = 6.dp))
        }
      }
    }
  }
}

@Composable
private fun ResponseAvatar(displayName: String?, avatarPath: String?) {
  var bitmap by remember(avatarPath) {
    mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
  }
  LaunchedEffect(avatarPath) {
    bitmap = if (avatarPath == null) null else withContext(Dispatchers.IO) {
      runCatching {
        CipherBackend.downloadAvatarBytes(avatarPath)?.let { bytes ->
          BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }
      }.getOrNull()
    }
  }
  val loaded = bitmap
  if (loaded != null) {
    Image(loaded, contentDescription = null, contentScale = ContentScale.Crop,
      modifier = Modifier.size(48.dp).clip(CircleShape))
  } else {
    ChannelAvatar(displayName ?: "?")
  }
}

@Composable
private fun ReplyToResponseDialog(
  response: CipherBackend.CipherQuestionResponse,
  onDismiss: () -> Unit,
  onSend: (String?) -> Unit
) {
  var draft by remember(response.id) {
    mutableStateOf(response.ownerReply ?: "")
  }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = {
      Text(stringResource(R.string.CipherChannel__reply_response_title,
        response.displayName ?: ""))
    },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        InviteAwareText(response.body, style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4)
        OutlinedTextField(
          value = draft,
          onValueChange = { if (it.length <= 1000) draft = it },
          visualTransformation = if (CipherBackend.formattingVisible(LocalContext.current)) {
            CipherMarkdownPreviewTransformation
          } else {
            androidx.compose.ui.text.input.VisualTransformation.None
          },
          label = { Text(stringResource(R.string.CipherChannel__reply_hint)) },
          modifier = Modifier.fillMaxWidth()
        )
      }
    },
    confirmButton = {
      TextButton(enabled = draft.isNotBlank(),
        onClick = { onSend(draft.trim()) }) {
        Text(stringResource(R.string.CipherChannel__send))
      }
    },
    dismissButton = {
      Row {
        if (response.ownerReply != null) {
          TextButton(onClick = { onSend(null) }) {
            Text(stringResource(R.string.CipherChannel__delete_reply),
              color = MaterialTheme.colorScheme.error)
          }
        }
        TextButton(onClick = onDismiss) {
          Text(stringResource(R.string.CipherChannel__cancel))
        }
      }
    }
  )
}

// ---- Channel info / settings / alerts / insights / media-links /
// members. Cipher original design language only. PRIVACY: member rows
// render display name + avatar ONLY (server-masked; no username,
// phone, email, or user id exists in the payload or these types).
// The caller's own row is excluded from followers server-side and
// labelled with its Owner/Admin badge in the admins list.

private fun shareChannelLink(context: Context, channel: CipherBackend.CipherChannel) {
  val link = CipherBackend.channelDeepLink(channel.id)
  val intent = Intent(Intent.ACTION_SEND).apply {
    type = "text/plain"
    putExtra(Intent.EXTRA_SUBJECT, channel.name)
    putExtra(Intent.EXTRA_TEXT, "${channel.name}\n$link")
  }
  context.startActivity(Intent.createChooser(intent, channel.name))
}

@Composable
private fun ChannelAvatarImage(
  channel: CipherBackend.CipherChannel, sizeDp: Int
) {
  var bitmap by remember(channel.avatarPath) {
    mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
  }
  val context = LocalContext.current
  LaunchedEffect(channel.avatarPath) {
    bitmap = channel.avatarPath?.let { path ->
      withContext(Dispatchers.IO) {
        runCatching {
          val bytes = CipherBackend.downloadChannelMedia(context, path)
          BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }.getOrNull()
      }
    }
  }
  val loaded = bitmap
  if (loaded != null) {
    Image(loaded, contentDescription = null, contentScale = ContentScale.Crop,
      modifier = Modifier.size(sizeDp.dp).clip(CircleShape))
  } else {
    Surface(shape = CircleShape,
      color = MaterialTheme.colorScheme.primaryContainer,
      modifier = Modifier.size(sizeDp.dp)) {
      Box(contentAlignment = Alignment.Center) {
        Text(channel.name.trim().firstOrNull()?.uppercase() ?: "C",
          style = MaterialTheme.typography.titleLarge,
          color = MaterialTheme.colorScheme.onPrimaryContainer)
      }
    }
  }
}

@Composable
private fun InfoRow(
  icon: SignalIcons, title: String, subtitle: String? = null,
  onClick: (() -> Unit)? = null
) {
  Row(
    Modifier.fillMaxWidth()
      .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
      .padding(horizontal = 20.dp, vertical = 14.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Icon(icon.imageVector, contentDescription = null,
      tint = MaterialTheme.colorScheme.onSurfaceVariant)
    Column(Modifier.weight(1f).padding(start = 16.dp)) {
      Text(title, style = MaterialTheme.typography.bodyLarge)
      subtitle?.let {
        Text(it, style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
    if (onClick != null) {
      Icon(SignalIcons.ChevronRight.imageVector, contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
  }
}

@Composable
private fun MemberRow(
  member: CipherBackend.CipherChannelMember,
  trailing: @Composable (() -> Unit)? = null
) {
  Row(
    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    ResponseAvatar(member.displayName, member.avatarPath)
    Column(Modifier.weight(1f).padding(start = 12.dp)) {
      // Display name only — never username/phone/email.
      Text(
        member.displayName
          ?: stringResource(R.string.CipherChannel__response_anonymous_name),
        style = MaterialTheme.typography.bodyLarge,
        fontWeight = FontWeight.SemiBold
      )
      val labels = listOfNotNull(
        when (member.badge) {
          "owner" -> stringResource(R.string.CipherChannel__owner)
          "admin" -> stringResource(R.string.CipherChannel__admin_badge)
          else -> null
        },
        if (member.isYou) stringResource(R.string.CipherChannel__you_label) else null,
        if (member.isContact) {
          stringResource(R.string.CipherChannel__filter_contacts)
        } else null
      )
      if (labels.isNotEmpty()) {
        Text(labels.joinToString(" · "),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.primary)
      }
    }
    trailing?.invoke()
  }
}

@Composable
private fun ChannelInfoScreen(
  initial: CipherBackend.CipherChannel,
  onChannelChanged: (CipherBackend.CipherChannel) -> Unit,
  onOpenSettings: (CipherBackend.CipherChannel) -> Unit,
  onOpenAlerts: (CipherBackend.CipherChannel) -> Unit,
  onOpenLink: (CipherBackend.CipherChannel) -> Unit,
  onOpenInsights: (CipherBackend.CipherChannel) -> Unit,
  onOpenMediaLinks: (CipherBackend.CipherChannel) -> Unit,
  onOpenMembers: (CipherBackend.CipherChannel, Boolean) -> Unit,
  onSearchPosts: (CipherBackend.CipherChannel) -> Unit,
  onLeftChannel: () -> Unit
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val clipboard = LocalClipboardManager.current
  var info by remember { mutableStateOf<CipherBackend.CipherChannelInfo?>(null) }
  var admins by remember { mutableStateOf<List<CipherBackend.CipherChannelMember>>(emptyList()) }
  var channel by remember { mutableStateOf(initial) }
  var error by remember { mutableStateOf(false) }
  var notice by remember { mutableStateOf<String?>(null) }
  var expandedDesc by remember { mutableStateOf(false) }
  var showReport by remember { mutableStateOf(false) }
  var confirmDismiss by remember { mutableStateOf(false) }
  val linkCopied = stringResource(R.string.CipherChannel__link_copied)
  val reported = stringResource(R.string.CipherChannel__report_sent)

  fun load() {
    scope.launch {
      runCatching {
        withContext(Dispatchers.IO) {
          info = CipherBackend.channelInfo(context, channel.id)
          channel = info!!.channel
          admins = CipherBackend.channelAdmins(context, channel.id)
        }
      }.onFailure { error = true }
    }
  }
  LaunchedEffect(channel.id) { load() }
  fun act(block: suspend () -> Unit) {
    scope.launch {
      runCatching { withContext(Dispatchers.IO) { block() } }
        .onFailure { error = true }
    }
  }

  LazyColumn(Modifier.fillMaxSize()) {
    item {
      Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        ChannelAvatarImage(channel, 120)
        Text(channel.name, fontSize = 24.sp,
          color = MaterialTheme.colorScheme.onSurface,
          fontWeight = FontWeight.Medium)
        Text(
          stringResource(R.string.CipherChannel__channel_subtitle,
            channel.followerCount.toInt()),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (channel.isAdmin) {
          Text(stringResource(
            if (channel.isMine) R.string.CipherChannel__owner
            else R.string.CipherChannel__admin_badge),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary)
        }
        Row(
          Modifier.padding(top = 10.dp),
          horizontalArrangement = Arrangement.spacedBy(28.dp)
        ) {
          InfoAction(SignalIcons.Forward, R.string.CipherChannel__forward) {
            shareChannelLink(context, channel)
          }
          InfoAction(SignalIcons.Share, R.string.CipherChannel__share) {
            shareChannelLink(context, channel)
          }
          InfoAction(SignalIcons.Search, R.string.CipherChannel__search_action) {
            onSearchPosts(channel)
          }
        }
        if (!channel.isAdmin) {
          if (channel.following) {
            OutlinedButton(onClick = {
              act {
                CipherBackend.unfollowChannel(context, channel.id)
                CipherInvitePreviewCache.invalidateAll()
                channel = channel.copy(following = false, notify = false,
                  followerCount = (channel.followerCount - 1).coerceAtLeast(0))
                onChannelChanged(channel)
              }
            }) { Text(stringResource(R.string.CipherChannel__unfollow)) }
          } else {
            Button(onClick = {
              act {
                channel = CipherBackend.followChannel(context, channel.id)
                CipherInvitePreviewCache.invalidateAll()
                onChannelChanged(channel)
              }
            }) { Text(stringResource(R.string.CipherChannel__follow)) }
          }
        }
        notice?.let {
          Text(it, color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.bodyMedium)
        }
        if (error) {
          Text(stringResource(R.string.CipherChannel__error),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium)
        }
      }
    }
    item {
      Column(Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) {
        BusinessChannelLabel(channel)
      }
    }
    if (channel.isBusinessChannel) {
      item {
        InfoRow(SignalIcons.Payment,
          channel.businessName
            ?: stringResource(R.string.CipherBusiness__channel_label),
          stringResource(
            if (channel.isBusinessVerified) {
              R.string.CipherBusiness__verified_badge
            } else {
              R.string.CipherBusiness__business_account
            }
          ) + (channel.businessCategory?.let { " · $it" } ?: "") +
            if (channel.isMine) "" else " · " +
              stringResource(R.string.CipherBusiness__view_catalog)
        ) {
          if (!channel.isMine) {
            runCatching {
              val recipient = Recipient.externalPush(
                org.signal.core.models.ServiceId.ACI.parseOrThrow(
                  channel.businessOwnerId ?: channel.ownerId))
              context.startActivity(
                CipherBusinessActivity.createCustomerIntent(context, recipient.id))
            }
          }
        }
      }
    }
    item {
      // The channel's own link as a preview card (photo, name,
      // followers, Follow/Open), never a raw link.
      AndroidView(
        factory = { ctx -> CipherInviteCardsView(ctx) },
        update = { view ->
          val key = "info-" + channel.id
          if (view.tag != key) {
            view.tag = key
            view.bind(listOf(CipherInviteLink.Match(
              kind = CipherInviteLink.Kind.CHANNEL, start = 0, end = 0,
              url = CipherBackend.channelDeepLink(channel.id),
              channelRef = channel.id)))
          }
        },
        modifier = Modifier.fillMaxWidth()
          .padding(horizontal = 20.dp, vertical = 4.dp)
      )
    }
    channel.description?.let { desc ->
      item {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
          Text(desc, style = MaterialTheme.typography.bodyLarge,
            maxLines = if (expandedDesc) Int.MAX_VALUE else 3)
          if (desc.length > 140) {
            TextButton(onClick = { expandedDesc = !expandedDesc }) {
              Text(stringResource(
                if (expandedDesc) R.string.CipherChannel__read_less
                else R.string.CipherChannel__read_more))
            }
          }
        }
      }
    }
    item {
      InfoRow(SignalIcons.Calendar,
        stringResource(R.string.CipherChannel__created_label),
        DateFormat.getDateInstance(DateFormat.LONG)
          .format(Date(channel.createdAtMillis)))
    }
    if (channel.isAdmin) {
      item {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.CipherChannel__insights_title),
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = { onOpenInsights(channel) }) {
              Text(stringResource(R.string.CipherChannel__see_all))
            }
          }
          Text(stringResource(R.string.CipherChannel__insights_period),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
          Row(Modifier.padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            InsightCard(
              (info?.accountsReached30d ?: 0).toString(),
              stringResource(R.string.CipherChannel__accounts_reached),
              Modifier.weight(1f))
            InsightCard(
              (info?.netFollows30d ?: 0).let {
                if (it > 0) "+$it" else it.toString()
              },
              stringResource(R.string.CipherChannel__net_follows),
              Modifier.weight(1f))
          }
        }
      }
    }
    item {
      InfoRow(SignalIcons.Photo,
        stringResource(R.string.CipherChannel__media_links_title),
        stringResource(R.string.CipherChannel__media_links_count,
          (info?.mediaCount ?: 0).toInt(), (info?.linksCount ?: 0).toInt())
      ) { onOpenMediaLinks(channel) }
    }
    item {
      Rows.ToggleRow(
        checked = channel.notify,
        text = stringResource(R.string.CipherChannel__notify),
        label = stringResource(R.string.CipherChannel__notify_summary),
        onCheckChanged = { value ->
          if (channel.following || channel.isAdmin) {
            act {
              CipherBackend.setChannelNotify(context, channel.id, value)
              channel = channel.copy(notify = value)
              onChannelChanged(channel)
            }
          }
        }
      )
    }
    item {
      InfoRow(SignalIcons.Lock,
        stringResource(R.string.CipherChannel__public_channel),
        stringResource(R.string.CipherChannel__public_channel_note))
    }
    if (channel.isAdmin) {
      item {
        InfoRow(SignalIcons.Settings,
          stringResource(R.string.CipherChannel__settings_title),
          stringResource(R.string.CipherChannel__settings_summary)
        ) { onOpenSettings(channel) }
      }
    }
    if (channel.isAdmin) {
      item {
        InfoRow(SignalIcons.Emoji,
          stringResource(R.string.CipherChannel__reactions_title),
          stringResource(when (channel.reactionsMode) {
            "any" -> R.string.CipherChannel__reactions_any_emoji
            "none" -> R.string.CipherChannel__reactions_none
            else -> R.string.CipherChannel__reactions_default_only
          })
        ) { onOpenSettings(channel) }
      }
    }
    item {
      InfoRow(SignalIcons.Link,
        stringResource(R.string.CipherChannel__channel_link),
        "@" + channel.handle + " · " + stringResource(
          R.string.CipherChannel__followers, channel.followerCount.toInt())
      ) { onOpenLink(channel) }
    }
    item {
      InfoRow(SignalIcons.Bell,
        stringResource(R.string.CipherChannel__alerts_title),
        stringResource(R.string.CipherChannel__alerts_summary)
      ) { onOpenAlerts(channel) }
    }
    item {
      Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
        Text(stringResource(R.string.CipherChannel__admins_title) +
          " · ${channel.adminCount}",
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold)
      }
    }
    items(admins.take(3), key = { "admin-${it.refId}-${it.displayName}" }) {
      MemberRow(it)
    }
    item {
      TextButton(onClick = { onOpenMembers(channel, true) },
        modifier = Modifier.padding(horizontal = 12.dp)) {
        Text(stringResource(R.string.CipherChannel__view_all_admins))
      }
    }
    item {
      Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
        Text(stringResource(R.string.CipherChannel__followers_title) +
          " · ${channel.followerCount}",
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold)
        Text(stringResource(R.string.CipherChannel__followers_visibility_note),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
      InfoRow(SignalIcons.Search,
        stringResource(R.string.CipherChannel__search_followers)
      ) { onOpenMembers(channel, false) }
      InfoRow(SignalIcons.Person,
        stringResource(R.string.CipherChannel__invite_followers),
        stringResource(R.string.CipherChannel__invite_followers_summary)
      ) { shareChannelLink(context, channel) }
    }
    if (channel.isAdmin && !channel.isMine) {
      item {
        InfoRow(SignalIcons.XCircle,
          stringResource(R.string.CipherChannel__dismiss_admin),
          stringResource(R.string.CipherChannel__dismiss_admin_summary)
        ) { confirmDismiss = true }
      }
    }
    if (!channel.isAdmin) {
      item {
        InfoRow(SignalIcons.ErrorCircleOutline,
          stringResource(R.string.CipherChannel__report_channel)
        ) { showReport = true }
      }
    }
    item { Spacer(Modifier.height(28.dp)) }
  }

  if (showReport) {
    ReportDialog(
      onDismiss = { showReport = false },
      onSend = { reason ->
        showReport = false
        act {
          CipherBackend.reportChannel(context, channel.id, null, reason)
          notice = reported
        }
      }
    )
  }
  if (confirmDismiss) {
    AlertDialog(
      onDismissRequest = { confirmDismiss = false },
      title = { Text(stringResource(R.string.CipherChannel__dismiss_admin)) },
      text = { Text(stringResource(R.string.CipherChannel__dismiss_admin_confirm)) },
      confirmButton = {
        TextButton(onClick = {
          confirmDismiss = false
          act {
            CipherBackend.dismissChannelAdmin(context, channel.id)
            onLeftChannel()
          }
        }) {
          Text(stringResource(R.string.CipherChannel__dismiss_admin),
            color = MaterialTheme.colorScheme.error)
        }
      },
      dismissButton = {
        TextButton(onClick = { confirmDismiss = false }) {
          Text(stringResource(R.string.CipherChannel__cancel))
        }
      }
    )
  }
}

@Composable
private fun InfoAction(icon: SignalIcons, labelRes: Int, onClick: () -> Unit) {
  Column(horizontalAlignment = Alignment.CenterHorizontally) {
    Surface(onClick = onClick, shape = RoundedCornerShape(16.dp),
      color = MaterialTheme.colorScheme.primaryContainer,
      modifier = Modifier.size(52.dp)) {
      Box(contentAlignment = Alignment.Center) {
        Icon(icon.imageVector, contentDescription = stringResource(labelRes),
          tint = MaterialTheme.colorScheme.onPrimaryContainer)
      }
    }
    Text(stringResource(labelRes),
      style = MaterialTheme.typography.labelLarge,
      modifier = Modifier.padding(top = 6.dp))
  }
}

@Composable
private fun InsightCard(value: String, label: String, modifier: Modifier) {
  Surface(color = MaterialTheme.colorScheme.surfaceVariant,
    shape = RoundedCornerShape(16.dp), modifier = modifier) {
    Column(Modifier.padding(14.dp)) {
      Text(value, style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.SemiBold)
      Text(label, style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
  }
}

/** Channel link screen: QR code, link, copy / share / invite options. */
@Composable
private fun ChannelLinkScreen(channel: CipherBackend.CipherChannel) {
  val context = LocalContext.current
  val clipboard = LocalClipboardManager.current
  var notice by remember { mutableStateOf<String?>(null) }
  val linkCopied = stringResource(R.string.CipherChannel__link_copied)
  val link = CipherBackend.channelDeepLink(channel.id)
  LazyColumn(Modifier.fillMaxSize()) {
    item {
      Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        Text(stringResource(R.string.CipherChannel__link_people),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(contentAlignment = Alignment.Center) {
          Surface(shape = RoundedCornerShape(20.dp),
            color = Color.White, shadowElevation = 2.dp) {
            Box(Modifier.padding(16.dp)) {
              QrCode(
                data = QrCodeData.forData(link),
                modifier = Modifier.size(220.dp),
                foregroundColor = Color.Black,
                backgroundColor = Color.White
              )
            }
          }
          // Channel avatar over the QR centre (covers the centre mark).
          Surface(shape = CircleShape, color = Color.White,
            modifier = Modifier.size(64.dp)) {
            Box(contentAlignment = Alignment.Center) {
              ChannelAvatarImage(channel, 56)
            }
          }
        }
        Text(channel.name, style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.SemiBold)
        Text(
          stringResource(R.string.CipherChannel__followers,
            channel.followerCount.toInt()),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        AndroidView(
          factory = { ctx -> CipherInviteCardsView(ctx) },
          update = { view ->
            val key = "link-" + channel.id
            if (view.tag != key) {
              view.tag = key
              view.bind(listOf(CipherInviteLink.Match(
                kind = CipherInviteLink.Kind.CHANNEL, start = 0, end = 0,
                url = link, channelRef = channel.id)))
            }
          },
          modifier = Modifier.fillMaxWidth()
        )
        notice?.let {
          Text(it, color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.bodyMedium)
        }
      }
    }
    item {
      InfoRow(SignalIcons.Forward,
        stringResource(R.string.CipherChannel__send_link_via_cipher)) {
        shareChannelLink(context, channel)
      }
    }
    item {
      InfoRow(SignalIcons.PersonCircle,
        stringResource(R.string.CipherChannel__share_to_my_status)) {
        shareChannelLink(context, channel)
      }
    }
    item {
      InfoRow(SignalIcons.Copy,
        stringResource(R.string.CipherChannel__copy_link)) {
        clipboard.setText(AnnotatedString(link))
        notice = linkCopied
      }
    }
    item {
      InfoRow(SignalIcons.Share,
        stringResource(R.string.CipherChannel__share_link)) {
        shareChannelLink(context, channel)
      }
    }
    item {
      InfoRow(SignalIcons.Person,
        stringResource(R.string.CipherChannel__invite_followers),
        stringResource(R.string.CipherChannel__invite_followers_summary)) {
        shareChannelLink(context, channel)
      }
    }
    item { Spacer(Modifier.height(28.dp)) }
  }
}

@Composable
private fun ChannelSettingsScreen(
  initial: CipherBackend.CipherChannel,
  onSaved: (CipherBackend.CipherChannel) -> Unit,
  onLeftChannel: () -> Unit
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var channel by remember { mutableStateOf(initial) }
  var name by remember { mutableStateOf(initial.name) }
  var description by remember { mutableStateOf(initial.description ?: "") }
  var busy by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf(false) }
  var confirmDelete by remember { mutableStateOf(false) }
  var confirmDismiss by remember { mutableStateOf(false) }
  var reactionMode by remember { mutableStateOf(initial.reactionsMode) }

  val avatarPicker = rememberLauncherForActivityResult(
    ActivityResultContracts.GetContent()) { uri ->
    if (uri != null) {
      busy = true
      scope.launch {
        runCatching {
          withContext(Dispatchers.IO) {
            val mime = context.contentResolver.getType(uri) ?: "image/jpeg"
            val bytes = context.contentResolver.openInputStream(uri)
              ?.use { it.readBytes() } ?: throw IllegalStateException("Empty")
            val path = CipherBackend.uploadChannelMedia(
              context, channel.id, bytes, mime)
            channel = CipherBackend.updateChannel(
              context, channel.id, name, description, avatarPath = path)
          }
        }.onFailure { error = true }
        busy = false
      }
    }
  }

  Column(
    Modifier.fillMaxSize()
      .verticalScroll(rememberScrollState())
      .padding(horizontal = 20.dp, vertical = 16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp)
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      ChannelAvatarImage(channel, 72)
      TextButton(onClick = { avatarPicker.launch("image/*") }, enabled = !busy,
        modifier = Modifier.padding(start = 12.dp)) {
        Text(stringResource(R.string.CipherChannel__change_avatar))
      }
    }
    Text(stringResource(R.string.CipherChannel__edit_channel),
      style = MaterialTheme.typography.titleMedium,
      fontWeight = FontWeight.SemiBold)
    OutlinedTextField(name, { name = it }, singleLine = true,
      label = { Text(stringResource(R.string.CipherChannel__name_hint)) },
      modifier = Modifier.fillMaxWidth())
    OutlinedTextField(description, { description = it },
      label = { Text(stringResource(R.string.CipherChannel__description_label)) },
      modifier = Modifier.fillMaxWidth())
    Text("@${channel.handle}",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (error) {
      Text(stringResource(R.string.CipherChannel__error),
        color = MaterialTheme.colorScheme.error)
    }
    Button(enabled = !busy && name.isNotBlank(), onClick = {
      busy = true; error = false
      scope.launch {
        runCatching {
          withContext(Dispatchers.IO) {
            CipherBackend.updateChannel(context, channel.id, name, description)
          }
        }.onSuccess { onSaved(it) }.onFailure { error = true }
        busy = false
      }
    }) { Text(stringResource(R.string.CipherChannel__save)) }
    Spacer(Modifier.height(16.dp))
    // Reaction settings (owner/admin), exactly like WhatsApp
    // channel settings: which reactions can followers send —
    // any emoji, the default six only, or none. Selecting an
    // option saves it on the server immediately; followers see
    // the new reaction bar on their next refresh and the server
    // rejects anything outside the mode.
    Text(stringResource(R.string.CipherChannel__reactions_which),
      style = MaterialTheme.typography.titleSmall,
      fontWeight = FontWeight.SemiBold,
      color = MaterialTheme.colorScheme.onSurfaceVariant)
    Column {
      listOf(
        "any" to R.string.CipherChannel__reactions_any_emoji,
        "default" to R.string.CipherChannel__reactions_default_only,
        "none" to R.string.CipherChannel__reactions_none
      ).forEach { (mode, labelRes) ->
        Row(
          Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = !busy) {
              if (mode != reactionMode) {
                val previous = reactionMode
                reactionMode = mode
                busy = true; error = false
                scope.launch {
                  runCatching {
                    withContext(Dispatchers.IO) {
                      CipherBackend.setChannelReactionMode(
                        context, channel.id, mode)
                    }
                  }.onSuccess {
                    channel = it
                    reactionMode = it.reactionsMode
                  }.onFailure {
                    reactionMode = previous
                    error = true
                  }
                  busy = false
                }
              }
            }
            .padding(vertical = 6.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          RadioButton(
            selected = reactionMode == mode,
            onClick = null,
            enabled = !busy
          )
          Text(stringResource(labelRes),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(start = 8.dp))
        }
      }
    }
    Spacer(Modifier.height(16.dp))
    if (channel.isAdmin && !channel.isMine) {
      OutlinedButton(onClick = { confirmDismiss = true }) {
        Text(stringResource(R.string.CipherChannel__dismiss_admin),
          color = MaterialTheme.colorScheme.error)
      }
    }
    if (channel.isMine) {
      OutlinedButton(onClick = { confirmDelete = true }) {
        Text(stringResource(R.string.CipherChannel__delete_channel),
          color = MaterialTheme.colorScheme.error)
      }
    }
  }

  if (confirmDelete) {
    AlertDialog(
      onDismissRequest = { confirmDelete = false },
      title = { Text(stringResource(R.string.CipherChannel__delete_channel)) },
      text = { Text(stringResource(R.string.CipherChannel__delete_channel_confirm)) },
      confirmButton = {
        TextButton(onClick = {
          confirmDelete = false
          scope.launch {
            runCatching {
              withContext(Dispatchers.IO) {
                CipherBackend.deleteChannel(context, channel.id)
              }
            }.onSuccess { onLeftChannel() }.onFailure { error = true }
          }
        }) {
          Text(stringResource(R.string.CipherChannel__delete_channel),
            color = MaterialTheme.colorScheme.error)
        }
      },
      dismissButton = {
        TextButton(onClick = { confirmDelete = false }) {
          Text(stringResource(R.string.CipherChannel__cancel))
        }
      }
    )
  }
  if (confirmDismiss) {
    AlertDialog(
      onDismissRequest = { confirmDismiss = false },
      title = { Text(stringResource(R.string.CipherChannel__dismiss_admin)) },
      text = { Text(stringResource(R.string.CipherChannel__dismiss_admin_confirm)) },
      confirmButton = {
        TextButton(onClick = {
          confirmDismiss = false
          scope.launch {
            runCatching {
              withContext(Dispatchers.IO) {
                CipherBackend.dismissChannelAdmin(context, channel.id)
              }
            }.onSuccess { onLeftChannel() }.onFailure { error = true }
          }
        }) {
          Text(stringResource(R.string.CipherChannel__dismiss_admin),
            color = MaterialTheme.colorScheme.error)
        }
      },
      dismissButton = {
        TextButton(onClick = { confirmDismiss = false }) {
          Text(stringResource(R.string.CipherChannel__cancel))
        }
      }
    )
  }
}

@Composable
private fun ChannelAlertsScreen(
  initial: CipherBackend.CipherChannel,
  onChanged: (CipherBackend.CipherChannel) -> Unit
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var channel by remember { mutableStateOf(initial) }
  Column(Modifier.fillMaxSize().padding(vertical = 8.dp)) {
    Rows.ToggleRow(
      checked = channel.notify,
      text = stringResource(R.string.CipherChannel__notify),
      label = stringResource(R.string.CipherChannel__alerts_summary),
      onCheckChanged = { value ->
        scope.launch {
          runCatching {
            withContext(Dispatchers.IO) {
              if (!channel.following && !channel.isAdmin) {
                channel = CipherBackend.followChannel(context, channel.id)
              }
              CipherBackend.setChannelNotify(context, channel.id, value)
            }
          }.onSuccess {
            channel = channel.copy(notify = value, following = true)
            onChanged(channel)
          }
        }
      }
    )
    Text(stringResource(R.string.CipherChannel__alerts_note),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
  }
}

@Composable
private fun ChannelInsightsScreen(channel: CipherBackend.CipherChannel) {
  val context = LocalContext.current
  var stats by remember { mutableStateOf<JSONObject?>(null) }
  var error by remember { mutableStateOf(false) }
  LaunchedEffect(channel.id) {
    runCatching {
      withContext(Dispatchers.IO) {
        CipherBackend.channelOwnerStats(context, channel.id)
      }
    }.onSuccess { stats = it }.onFailure { error = true }
  }
  val s = stats
  when {
    error -> Text(stringResource(R.string.CipherChannel__error),
      color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(24.dp))
    s == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
      CircularProgressIndicator()
    }
    else -> LazyColumn(Modifier.fillMaxSize()) {
      item {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
          Text(stringResource(R.string.CipherChannel__insights_period),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
          Row(Modifier.padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            InsightCard(s.optLong("accounts_reached_30d").toString(),
              stringResource(R.string.CipherChannel__accounts_reached),
              Modifier.weight(1f))
            InsightCard(s.optLong("net_follows_30d").let {
                if (it > 0) "+$it" else it.toString()
              },
              stringResource(R.string.CipherChannel__net_follows),
              Modifier.weight(1f))
          }
        }
      }
      val rows = listOf(
        R.string.CipherChannel__stats_followers to s.optLong("followers"),
        R.string.CipherChannel__stats_notify to s.optLong("notify_followers"),
        R.string.CipherChannel__stats_posts to s.optLong("posts"),
        R.string.CipherChannel__stats_views to s.optLong("views"),
        R.string.CipherChannel__stats_reactions to s.optLong("reactions"),
        R.string.CipherChannel__stats_question_responses to
          s.optLong("question_responses")
      )
      items(rows, key = { it.first }) { (labelRes, value) ->
        Row(Modifier.fillMaxWidth()
          .padding(horizontal = 20.dp, vertical = 12.dp)) {
          Text(stringResource(labelRes),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f))
          Text(value.toString(), style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold)
        }
      }
    }
  }
}

@Composable
private fun ChannelMediaLinksScreen(channel: CipherBackend.CipherChannel) {
  val context = LocalContext.current
  var posts by remember {
    mutableStateOf<List<CipherBackend.CipherChannelPost>>(emptyList())
  }
  var loading by remember { mutableStateOf(true) }
  LaunchedEffect(channel.id) {
    posts = withContext(Dispatchers.IO) {
      runCatching {
        CipherBackend.channelPosts(context, channel.id, limit = 100)
      }.getOrDefault(emptyList())
    }
    loading = false
  }
  val linkRegex = remember { Regex("https?://\\S+") }
  val media = posts.filter { it.kind == "photo" || it.kind == "video" }
  val links = posts.flatMap { post ->
    // Invite links render as cards on the post itself, never as raw
    // rows in the links list.
    linkRegex.findAll(post.body ?: "")
      .filter { !CipherInviteLink.containsInvite(it.value) }
      .map { it.value to post }.toList()
  }
  if (loading) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
      CircularProgressIndicator()
    }
    return
  }
  LazyColumn(Modifier.fillMaxSize()) {
    item {
      Text(stringResource(R.string.CipherChannel__media_title) +
        " · ${media.size}",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
      if (media.isEmpty()) {
        Text(stringResource(R.string.CipherChannel__empty_media),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(horizontal = 20.dp))
      }
    }
    items(media, key = { "media-${it.id}" }) { post ->
      Column(Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
        if (post.kind == "photo" && post.mediaPath != null) {
          ChannelPhoto(post.mediaPath)
        } else {
          Text("▶ " + stringResource(R.string.CipherChannel__video_post),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.primary)
        }
        post.body?.let {
          InviteAwareText(it, style = MaterialTheme.typography.bodyMedium)
        }
      }
    }
    item {
      Text(stringResource(R.string.CipherChannel__links_title) +
        " · ${links.size}",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
      if (links.isEmpty()) {
        Text(stringResource(R.string.CipherChannel__empty_links),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(horizontal = 20.dp))
      }
    }
    items(links, key = { "link-${it.second.id}-${it.first}" }) { (url, _) ->
      InfoRow(SignalIcons.Link, url) {
        runCatching {
          context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
      }
    }
    item { Spacer(Modifier.height(28.dp)) }
  }
}

@Composable
private fun ChannelMembersScreen(
  channel: CipherBackend.CipherChannel, adminsMode: Boolean
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var query by remember { mutableStateOf("") }
  var members by remember {
    mutableStateOf<List<CipherBackend.CipherChannelMember>>(emptyList())
  }
  var total by remember { mutableStateOf(channel.followerCount) }
  var loading by remember { mutableStateOf(true) }
  var error by remember { mutableStateOf(false) }

  fun load() {
    scope.launch {
      loading = true; error = false
      runCatching {
        withContext(Dispatchers.IO) {
          if (adminsMode) {
            members = CipherBackend.channelAdmins(
              context, channel.id, query.ifBlank { null })
          } else {
            val (count, list) = CipherBackend.channelFollowers(
              context, channel.id, query.ifBlank { null })
            total = count; members = list
          }
        }
      }.onFailure { error = true }
      loading = false
    }
  }
  LaunchedEffect(Unit) { load() }
  LaunchedEffect(query) {
    if (query.isNotEmpty()) { delay(350); load() }
  }
  fun act(block: suspend () -> Unit) {
    scope.launch {
      runCatching { withContext(Dispatchers.IO) { block() } }
        .onSuccess { load() }.onFailure { error = true }
    }
  }

  Column(Modifier.fillMaxSize()) {
    OutlinedTextField(
      value = query, onValueChange = { query = it },
      label = {
        Text(stringResource(
          if (adminsMode) R.string.CipherChannel__search_admins_hint
          else R.string.CipherChannel__search_followers))
      },
      singleLine = true,
      leadingIcon = { Icon(SignalIcons.Search.imageVector, contentDescription = null) },
      modifier = Modifier.fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 8.dp)
    )
    if (!adminsMode) {
      Text(
        stringResource(R.string.CipherChannel__followers, total.toInt()) +
          " · " + stringResource(R.string.CipherChannel__followers_visibility_note),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
      )
    }
    when {
      loading && members.isEmpty() ->
        Box(Modifier.fillMaxWidth().padding(24.dp),
          contentAlignment = Alignment.Center) { CircularProgressIndicator() }
      error -> Text(stringResource(R.string.CipherChannel__error),
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(24.dp))
      members.isEmpty() -> Text(
        stringResource(R.string.CipherChannel__empty_members),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(24.dp))
      else -> LazyColumn(Modifier.fillMaxSize()) {
        items(members, key = { "${it.refId}-${it.displayName}-${it.badge}" }) { member ->
          MemberRow(member) {
            when {
              // Owner promotes a visible follower (opaque ref only).
              !adminsMode && channel.isMine && member.badge == null &&
                member.refId != null -> TextButton(onClick = {
                  act {
                    CipherBackend.addChannelAdmin(
                      context, channel.id, member.refId)
                  }
                }) {
                  Text(stringResource(R.string.CipherChannel__make_admin))
                }
              // Owner removes an appointed admin.
              adminsMode && channel.isMine && member.badge == "admin" &&
                member.refId != null -> TextButton(onClick = {
                  act {
                    CipherBackend.removeChannelAdmin(
                      context, channel.id, member.refId)
                  }
                }) {
                  Text(stringResource(R.string.CipherChannel__remove_admin),
                    color = MaterialTheme.colorScheme.error)
                }
            }
          }
        }
      }
    }
  }
}
