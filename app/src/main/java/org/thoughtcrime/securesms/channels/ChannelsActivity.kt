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
      runCatching {
        withContext(Dispatchers.IO) {
          CipherBackend.getChannel(context, deepLinkChannelId)
        }
      }.onSuccess { screen = ChannelsScreen.Detail(it) }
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
private fun ChannelsHomeScreen(createChannel: Boolean = false, onOpen: (CipherBackend.CipherChannel) -> Unit) {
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
      if (seq == mineSeq) mineError = true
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
      if (seq == discoverSeq && search == query) discoverError = true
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
  var posts by remember { mutableStateOf<List<CipherBackend.CipherChannelPost>>(emptyList()) }
  var loading by remember { mutableStateOf(true) }
  var error by remember { mutableStateOf(false) }
  var notice by remember { mutableStateOf<String?>(null) }
  var showReport by remember { mutableStateOf<String?>(null) } // postId or "" = channel
  var postQuery by remember { mutableStateOf("") }
  var searching by remember { mutableStateOf(searchMode) }
  var replyQuote by remember { mutableStateOf<String?>(null) }
  var replyNonce by remember { mutableStateOf(0) }
  val clipboard = LocalClipboardManager.current
  val reported = stringResource(R.string.CipherChannel__report_sent)
  val linkCopied = stringResource(R.string.CipherChannel__link_copied)

  fun load() {
    scope.launch {
      loading = true; error = false
      runCatching {
        withContext(Dispatchers.IO) {
          posts = CipherBackend.channelPosts(context, channel.id,
            query = postQuery.ifBlank { null })
          // Unique view counts (server ignores owner + repeats).
          CipherBackend.markChannelPostsViewed(context, posts.map { it.id })
        }
      }.onFailure { error = true }
      loading = false
    }
  }
  LaunchedEffect(channel.id) { load() }
  LaunchedEffect(postQuery) {
    if (postQuery.isNotEmpty()) { delay(350); load() }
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

  Column(Modifier.fillMaxSize()
    .background(MaterialTheme.colorScheme.background)) {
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
            onClick = { searching = false; postQuery = "" },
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
      Text(stringResource(R.string.CipherChannel__error),
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
    }

    if (loading) {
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
      LazyColumn(
        Modifier.fillMaxWidth().weight(1f),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
          top = 8.dp, bottom = 12.dp)
      ) {
        var lastDay: String? = null
        posts.forEachIndexed { index, post ->
          val day = DateFormat.getDateInstance(DateFormat.MEDIUM)
            .format(Date(post.createdAtMillis))
          if (day != lastDay) {
            lastDay = day
            item(key = "day-$day-${post.id}") {
              DateDivider(post.createdAtMillis)
            }
          }
          // Group-chat clustering: consecutive posts from the
          // channel on the same day within an hour collapse like
          // consecutive group messages from one sender.
          fun clusteredWith(other: CipherBackend.CipherChannelPost?) =
            other != null &&
              DateFormat.getDateInstance(DateFormat.MEDIUM)
                .format(Date(other.createdAtMillis)) == day &&
              kotlin.math.abs(post.createdAtMillis -
                other.createdAtMillis) <= 60L * 60L * 1000L
          item(key = post.id) {
            ChannelPostItem(
              channel = channel, post = post,
              clusteredWithPrev = clusteredWith(posts.getOrNull(index - 1)),
              clusteredWithNext = clusteredWith(posts.getOrNull(index + 1)),
              onReact = { emoji ->
                act { replacePost(CipherBackend.reactChannelPost(context, post.id, emoji)) }
              },
              onVote = { optionId ->
                act { replacePost(CipherBackend.voteChannelPoll(context, post.id, optionId)) }
              },
              onDelete = if (channel.isAdmin) {
                { act { CipherBackend.deleteChannelPost(context, post.id); load() } }
              } else null,
              onReport = { showReport = post.id },
              onAnswer = { body ->
                act { replacePost(CipherBackend.answerChannelQuestion(context, post.id, body)) }
              },
              onDeleteAnswer = {
                act { replacePost(CipherBackend.deleteChannelQuestionResponse(context, post.id)) }
              },
              onOpenResponses = { onOpenResponses(post) },
              onForward = {
                shareChannelLink(context, channel)
                act { replacePost(CipherBackend.forwardChannelPost(context, post.id)) }
              },
              onReplyQuote = { body ->
                replyQuote = body.lineSequence().take(3)
                  .joinToString("\n") { "> $it" } + "\n"
                replyNonce++
              }
            )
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
          load()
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
          stringResource(R.string.CipherChannel__followers,
            channel.followerCount.toInt()) +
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
      .navigationBarsPadding().imePadding()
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
 * with the time (plus admin-only views / forwards). Reactions are
 * NOT always visible: long-press opens the same emoji reaction
 * container as normal Cipher chat plus the chat action menu under
 * the bubble (reply/quote, forward, copy, view responses,
 * delete/report as the role allows). Only the reaction counts pill
 * stays on the bubble. Followers cannot reply; Respond exists only
 * on question posts, as before.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun ChannelPostItem(
  channel: CipherBackend.CipherChannel,
  post: CipherBackend.CipherChannelPost,
  clusteredWithPrev: Boolean = false,
  clusteredWithNext: Boolean = false,
  onReact: (String?) -> Unit,
  onVote: (String) -> Unit,
  onDelete: (() -> Unit)?,
  onReport: () -> Unit,
  onAnswer: (String) -> Unit,
  onDeleteAnswer: () -> Unit,
  onOpenResponses: () -> Unit,
  onForward: () -> Unit,
  onReplyQuote: (String) -> Unit
) {
  var menuOpen by remember(post.id) { mutableStateOf(false) }
  var respondOpen by remember(post.id) { mutableStateOf(false) }
  val haptics = LocalHapticFeedback.current
  val clipboard = LocalClipboardManager.current
  val totalReactions = post.reactions.sumOf { it.count }
  val canReact = channel.reactionsEnabled && channel.allowedReactions.isNotEmpty()

  // Original received-bubble corners: 18dp, collapsing to 4dp on
  // the start side where this bubble joins its cluster.
  val bubbleShape = RoundedCornerShape(
    topStart = if (clusteredWithPrev) 4.dp else 18.dp,
    topEnd = 18.dp,
    bottomEnd = 18.dp,
    bottomStart = if (clusteredWithNext) 4.dp else 18.dp
  )
  val wideKind = post.kind == "poll" || post.kind == "quiz" ||
    post.kind == "question" || post.kind == "photo"
  Column(
    Modifier.fillMaxWidth()
      .padding(top = if (clusteredWithPrev) 1.dp else 4.dp)
  ) {
    // Long-press reaction container, same style as normal Cipher chat.
    AnimatedVisibility(
      visible = menuOpen && canReact,
      enter = fadeIn(tween(160)) + scaleIn(tween(200), initialScale = 0.8f),
      exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.85f)
    ) {
      Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(50),
        shadowElevation = 6.dp,
        modifier = Modifier.padding(start = 44.dp, bottom = 6.dp)
      ) {
        Row(
          Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
          horizontalArrangement = Arrangement.spacedBy(4.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          channel.allowedReactions.forEachIndexed { index, emoji ->
            val applied = post.myReaction == emoji
            val scale by animateFloatAsState(
              targetValue = if (menuOpen) 1f else 0.6f,
              animationSpec = tween(220, delayMillis = index * 35),
              label = "reactionEmoji$index"
            )
            Surface(
              onClick = {
                onReact(if (applied) null else emoji)
                menuOpen = false
              },
              shape = CircleShape,
              color = if (applied) MaterialTheme.colorScheme.primaryContainer
                else Color.Transparent,
              modifier = Modifier.size(42.dp)
                .graphicsLayer { scaleX = scale; scaleY = scale }
            ) {
              Box(contentAlignment = Alignment.Center) {
                Text(emoji, fontSize = 24.sp)
              }
            }
          }
        }
      }
    }

    Row(
      Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp),
      verticalAlignment = Alignment.Bottom
    ) {
      // Group gutter: 28dp avatar beside the last bubble of a
      // cluster, empty slot beside the rest.
      Box(Modifier.size(28.dp)) {
        if (!clusteredWithNext) ChannelAvatarImage(channel, 28)
      }
      Spacer(Modifier.width(8.dp))
      Box {
      Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = bubbleShape,
        modifier = Modifier
          .widthIn(min = if (wideKind) 260.dp else 0.dp, max = 340.dp)
          // Clip before combinedClickable so the press ripple is
          // bounded by the bubble shape, corners included.
          .clip(bubbleShape)
          .combinedClickable(
            onClick = { if (menuOpen) menuOpen = false },
            onLongClick = {
              haptics.performHapticFeedback(HapticFeedbackType.LongPress)
              menuOpen = true
            }
          )
      ) {
        Column(
          Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
          verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
          if (!clusteredWithPrev) {
            // Group sender name, first bubble of the cluster only.
            Text(channel.name, fontSize = 13.sp,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colorScheme.primary,
              maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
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
          if (post.kind == "video") {
            Text("▶ " + stringResource(R.string.CipherChannel__video_post),
              style = MaterialTheme.typography.bodyLarge,
              color = MaterialTheme.colorScheme.primary)
          }
          if (post.kind == "poll" || post.kind == "quiz") {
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
                onRespond = { respondOpen = true },
                onDeleteAnswer = onDeleteAnswer
              )
            } else {
              Text(stringResource(R.string.CipherChannel__follow_to_answer),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
          }
          // Bubble footer like the original: intrinsic width at
          // the bubble's bottom end, 12sp meta, time last.
          Row(Modifier.align(Alignment.End),
            verticalAlignment = Alignment.CenterVertically) {
            if (channel.isAdmin) {
              Icon(SignalIcons.Visible.imageVector, contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp))
              Text(stringResource(R.string.CipherChannel__views, post.viewCount.toInt()),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp))
            }
            Icon(SignalIcons.Forward.imageVector, contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(16.dp).padding(start = 8.dp))
            Text(stringResource(R.string.CipherChannel__forwards_count,
              post.forwardCount.toInt()),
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
      // Reaction counts pill overlapping the bubble corner (counts
      // only — reacting itself is long-press, like normal chat).
      if (totalReactions > 0) {
        Surface(
          onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            menuOpen = true
          },
          color = MaterialTheme.colorScheme.surface,
          shape = RoundedCornerShape(50),
          shadowElevation = 3.dp,
          modifier = Modifier.align(Alignment.BottomStart)
            .padding(start = 10.dp)
            .graphicsLayer { translationY = 10.dp.toPx() }
        ) {
          Text(
            post.reactions.filter { it.count > 0 }
              .joinToString(" ") { it.emoji } + " $totalReactions",
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
          )
        }
      }
      }
    }
    if (totalReactions > 0) Spacer(Modifier.height(12.dp))

    // Chat action menu under the bubble, role-gated like normal chat.
    AnimatedVisibility(
      visible = menuOpen,
      enter = fadeIn(tween(160)) + scaleIn(tween(200), initialScale = 0.92f),
      exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.95f)
    ) {
      Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        shadowElevation = 6.dp,
        modifier = Modifier.widthIn(min = 220.dp, max = 300.dp)
          .padding(start = 44.dp, top = 6.dp)
      ) {
        // Clip so first/last row ripples stay inside the menu's
        // rounded corners.
        Column(Modifier.clip(RoundedCornerShape(16.dp))
          .padding(vertical = 6.dp)) {
          if (!channel.reactionsEnabled) {
            Text(
              stringResource(R.string.CipherChannel__reactions_off_note),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )
          }
          if (channel.isAdmin) {
            PostMenuRow(SignalIcons.Reply, R.string.CipherChannel__reply_response) {
              menuOpen = false
              onReplyQuote(post.body ?: "")
            }
          } else if (post.kind == "question" && channel.following) {
            PostMenuRow(SignalIcons.Reply, R.string.CipherChannel__respond) {
              menuOpen = false
              respondOpen = true
            }
          }
          if (channel.isAdmin && post.kind == "question") {
            PostMenuRow(SignalIcons.Chat, R.string.CipherChannel__view_responses) {
              menuOpen = false
              onOpenResponses()
            }
          }
          PostMenuRow(SignalIcons.Forward, R.string.CipherChannel__forward) {
            menuOpen = false
            onForward()
          }
          if (!post.body.isNullOrBlank()) {
            PostMenuRow(SignalIcons.Copy, R.string.CipherChannel__copy_link) {
              menuOpen = false
              clipboard.setText(AnnotatedString(post.body))
            }
          }
          if (onDelete != null) {
            PostMenuRow(SignalIcons.Trash, R.string.CipherChannel__delete_post,
              danger = true) {
              menuOpen = false
              onDelete()
            }
          } else {
            PostMenuRow(SignalIcons.ErrorCircleOutline,
              R.string.CipherChannel__report, danger = true) {
              menuOpen = false
              onReport()
            }
          }
        }
      }
    }
  }

  if (respondOpen) {
    RespondSheet(
      post = post,
      onDismiss = { respondOpen = false },
      onSend = { body ->
        respondOpen = false
        onAnswer(body)
      },
      onDeleteAnswer = if (post.myResponse != null) {
        { respondOpen = false; onDeleteAnswer() }
      } else null
    )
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
      Modifier.fillMaxWidth().navigationBarsPadding().imePadding()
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

@Composable
private fun ChannelPhoto(mediaPath: String) {
  val context = LocalContext.current
  var bitmap by remember(mediaPath) {
    mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
  }
  LaunchedEffect(mediaPath) {
    bitmap = withContext(Dispatchers.IO) {
      runCatching {
        val bytes = CipherBackend.downloadChannelMedia(context, mediaPath)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
      }.getOrNull()
    }
  }
  bitmap?.let {
    Image(it, contentDescription = null, contentScale = ContentScale.FillWidth,
      modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)))
  }
}

private enum class ComposerMode { Poll, Quiz, Question }

/**
 * Owner/admin composer exactly like the Cipher conversation input
 * panel: surfaceVariant compose bubble (radius 20dp, 12dp margins)
 * with emoji / attach / camera inside, circular send beside it,
 * and the quoted post shown as a quote strip on top of the compose
 * bubble like the original quote view. Attach opens the attachment
 * grid sheet (Camera / Gallery / Poll / Quiz / Question); Poll,
 * Quiz and Question each open their own Create sheet. Media
 * uploads to the private cipher-channels bucket first; the post
 * RPC validates the path belongs to this owner + channel before
 * anything is visible.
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
  // Reply/quote arrives as leading "> " lines (see onReplyQuote);
  // show it as the original quote strip, not raw text in the field,
  // and prepend it again when the post is sent.
  var quote by remember {
    mutableStateOf(
      initialText.lineSequence()
        .takeWhile { it.startsWith("> ") }
        .joinToString("\n") { it.removePrefix("> ") })
  }
  var text by remember {
    mutableStateOf(
      initialText.lineSequence()
        .dropWhile { it.startsWith("> ") }
        .joinToString("\n").trimStart('\n'))
  }
  fun fullText() =
    if (quote.isBlank()) text
    else quote.lineSequence().joinToString("\n") { "> $it" } +
      "\n" + text
  var busy by remember { mutableStateOf(false) }
  var showAttachSheet by remember { mutableStateOf(false) }
  var showEmojiSheet by remember { mutableStateOf(false) }
  var createMode by remember { mutableStateOf<ComposerMode?>(null) }

  fun postMediaBytes(bytes: ByteArray, mime: String, kind: String) {
    busy = true
    scope.launch {
      runCatching {
        withContext(Dispatchers.IO) {
          val path = CipherBackend.uploadChannelMedia(context, channelId, bytes, mime)
          CipherBackend.createChannelPost(
            context, channelId, kind, fullText().ifBlank { null },
            mediaPath = path, mediaMime = mime, mediaSize = bytes.size.toLong())
        }
      }.onSuccess { text = ""; quote = ""; onPosted() }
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
    busy = true
    scope.launch {
      val bytes = withContext(Dispatchers.IO) {
        runCatching {
          context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull()
      }
      busy = false
      if (bytes != null) postMediaBytes(bytes, mime, kind)
    }
  }
  val cameraLauncher = rememberLauncherForActivityResult(
    ActivityResultContracts.TakePicturePreview()) { bitmap ->
    if (bitmap != null) {
      val out = ByteArrayOutputStream()
      bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
      postMediaBytes(out.toByteArray(), "image/jpeg", "photo")
    }
  }
  val galleryPicker = rememberLauncherForActivityResult(
    ActivityResultContracts.GetContent()) { uri -> if (uri != null) postMedia(uri) }

  val canPost = !busy && text.isNotBlank()
  fun send() {
    if (!canPost) return
    busy = true
    scope.launch {
      runCatching {
        withContext(Dispatchers.IO) {
          CipherBackend.createChannelPost(context, channelId, "text", fullText())
        }
      }.onSuccess { text = ""; quote = ""; onPosted() }
      busy = false
    }
  }

  Column(
    Modifier.fillMaxWidth()
      .background(MaterialTheme.colorScheme.background)
      .navigationBarsPadding().imePadding()
  ) {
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
  Row(
    Modifier.fillMaxWidth()
      .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
    verticalAlignment = Alignment.Bottom
  ) {
    Surface(
      color = MaterialTheme.colorScheme.surfaceVariant,
      shape = RoundedCornerShape(20.dp),
      modifier = Modifier.weight(1f)
    ) {
      Row(verticalAlignment = Alignment.Bottom) {
        IconButton(onClick = { showEmojiSheet = true }) {
          Icon(SignalIcons.Emoji.imageVector,
            contentDescription = stringResource(R.string.CipherChannel__emoji),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.weight(1f).padding(vertical = 12.dp)) {
          if (text.isEmpty()) {
            Text(stringResource(R.string.CipherChannel__post_hint),
              style = MaterialTheme.typography.bodyLarge,
              color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
          BasicTextField(
            value = text,
            visualTransformation = if (CipherBackend.formattingVisible(context)) {
              CipherMarkdownPreviewTransformation
            } else {
              androidx.compose.ui.text.input.VisualTransformation.None
            },
            onValueChange = { text = it },
            maxLines = 6,
            textStyle = MaterialTheme.typography.bodyLarge.copy(
              color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier.fillMaxWidth()
          )
        }
        IconButton(onClick = { showAttachSheet = true }) {
          Icon(SignalIcons.Plus.imageVector,
            contentDescription = stringResource(R.string.CipherChannel__attach),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (text.isEmpty()) {
          IconButton(onClick = { cameraLauncher.launch(null) }) {
            Icon(SignalIcons.Camera.imageVector,
              contentDescription = stringResource(R.string.CipherChannel__camera),
              tint = MaterialTheme.colorScheme.onSurfaceVariant)
          }
        }
      }
    }
    AnimatedVisibility(
      visible = canPost || busy,
      enter = fadeIn(tween(150)) + scaleIn(tween(200), initialScale = 0.7f),
      exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.7f)
    ) {
      Row {
        Spacer(Modifier.width(8.dp))
        Surface(
          shape = CircleShape,
          color = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(44.dp)
        ) {
          // IconButton fills the circle so its bounded ripple is
          // exactly the send circle, never a square.
          IconButton(enabled = !busy, onClick = { send() },
            modifier = Modifier.size(44.dp)) {
            if (busy) {
              CircularProgressIndicator(
                color = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(20.dp))
            } else {
              Icon(SignalIcons.Send.imageVector,
                contentDescription = stringResource(R.string.CipherChannel__post),
                tint = MaterialTheme.colorScheme.onPrimary)
            }
          }
        }
      }
    }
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
          AttachmentGridItem(SignalIcons.Camera, R.string.CipherChannel__camera) {
            showAttachSheet = false; cameraLauncher.launch(null)
          }
          AttachmentGridItem(SignalIcons.Photo, R.string.CipherChannel__gallery) {
            showAttachSheet = false; galleryPicker.launch("*/*")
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
          Spacer(Modifier.size(76.dp))
        }
        Spacer(Modifier.height(24.dp))
      }
    }
  }

  if (showEmojiSheet) {
    ModalBottomSheet(
      onDismissRequest = { showEmojiSheet = false },
      sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
      Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(R.string.CipherChannel__emoji),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold)
        val emojis = listOf(
          "😀", "😂", "😍", "🤔", "😮", "😢", "😡", "👍",
          "👎", "👏", "🙏", "🔥", "❤️", "🎉", "💯", "👀",
          "🚀", "⭐", "✅", "❌", "⚡", "🌙", "☀️", "💡"
        )
        emojis.chunked(8).forEach { rowEmojis ->
          Row(Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly) {
            rowEmojis.forEach { emoji ->
              Surface(onClick = { text += emoji },
                shape = CircleShape, color = Color.Transparent,
                modifier = Modifier.size(44.dp)) {
                Box(contentAlignment = Alignment.Center) {
                  Text(emoji, fontSize = 26.sp)
                }
              }
            }
          }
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
    modifier = Modifier.size(76.dp)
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
      modifier = Modifier.padding(top = 6.dp))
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
      Modifier.fillMaxWidth().navigationBarsPadding().imePadding()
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
          stringResource(R.string.CipherChannel__reactions_summary)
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
  var reactionsEnabled by remember { mutableStateOf(initial.reactionsEnabled) }
  var allowedReactions by remember {
    mutableStateOf(initial.allowedReactions.toSet())
  }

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
    // Reaction settings (owner/admin): allow toggle + which emoji
    // followers may use. Enforced server-side in the react RPC.
    Text(stringResource(R.string.CipherChannel__reactions_title),
      style = MaterialTheme.typography.titleMedium,
      fontWeight = FontWeight.SemiBold)
    Text(stringResource(R.string.CipherChannel__reactions_summary),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant)
    Rows.ToggleRow(
      checked = reactionsEnabled,
      text = stringResource(R.string.CipherChannel__allow_reactions),
      label = null,
      onCheckChanged = { reactionsEnabled = it }
    )
    Text(stringResource(R.string.CipherChannel__allowed_reactions),
      style = MaterialTheme.typography.labelLarge,
      color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      listOf("❤️", "👍", "🔥", "😂", "😮", "😢").forEach { emoji ->
        val selected = emoji in allowedReactions
        Surface(
          onClick = {
            allowedReactions = if (selected) {
              if (allowedReactions.size > 1) allowedReactions - emoji
              else allowedReactions
            } else {
              allowedReactions + emoji
            }
          },
          enabled = reactionsEnabled,
          shape = CircleShape,
          color = if (selected) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceVariant,
          modifier = Modifier.size(48.dp)
        ) {
          Box(contentAlignment = Alignment.Center) {
            Text(emoji, fontSize = 24.sp,
              color = if (reactionsEnabled) Color.Unspecified
                else MaterialTheme.colorScheme.onSurfaceVariant)
          }
        }
      }
    }
    Button(enabled = !busy, onClick = {
      busy = true; error = false
      scope.launch {
        runCatching {
          withContext(Dispatchers.IO) {
            CipherBackend.setChannelReactions(
              context, channel.id, reactionsEnabled,
              listOf("❤️", "👍", "🔥", "😂", "😮", "😢")
                .filter { it in allowedReactions })
          }
        }.onSuccess { channel = it }.onFailure { error = true }
        busy = false
      }
    }) { Text(stringResource(R.string.CipherChannel__save)) }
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
