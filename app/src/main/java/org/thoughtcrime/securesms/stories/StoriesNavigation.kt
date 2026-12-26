/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.stories

import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import androidx.core.os.bundleOf
import androidx.fragment.compose.AndroidFragment
import androidx.fragment.compose.rememberFragmentState
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.split.detailEntry
import org.signal.core.ui.navigation.TransitionSpecs
import org.thoughtcrime.securesms.MainNavigator
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.compose.FragmentBackHandler
import org.thoughtcrime.securesms.compose.FragmentBackPressedState
import org.thoughtcrime.securesms.compose.GraphNavHostFragment
import org.thoughtcrime.securesms.main.MainDetailRoute
import org.thoughtcrime.securesms.stories.archive.StoryArchiveScreen
import org.thoughtcrime.securesms.stories.landing.StoriesLandingFragment
import org.thoughtcrime.securesms.stories.my.MyStoriesFragment
import org.thoughtcrime.securesms.channels.ChannelsActivity
import org.thoughtcrime.securesms.conversation.CipherMarkdown
import org.thoughtcrime.securesms.supabase.CipherBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun EntryProviderScope<NavKey>.registerStoriesTabDetailRoutes() {
  detailEntry<MainDetailRoute.Stories.Archive>(
    metadata = TransitionSpecs.None.metadata
  ) {
    StoryArchiveEntry()
  }

  detailEntry<MainDetailRoute.Stories.MyStories>(
    metadata = TransitionSpecs.None.metadata
  ) {
    MyStoriesEntry()
  }

  detailEntry<MainDetailRoute.Stories.PrivacySettings>(
    metadata = TransitionSpecs.None.metadata
  ) {
    StoryPrivacySettingsEntry()
  }
}

/**
 * List pane content for the stories tab: compact WhatsApp-Updates
 * layout in Cipher design — Updates header (channel search + 3-dot
 * create/discover menu), Stories circles, then Channels rows with
 * last-post preview, time, unread badge and a Following pill, and
 * Find channels with Follow buttons, all on one scrolling page with
 * no empty gaps. Non-beta users get the original stories landing
 * exactly as before.
 */
@Composable
fun StoriesListPane(modifier: Modifier = Modifier) {
  val context = LocalContext.current
  val scope = androidx.compose.runtime.rememberCoroutineScope()
  var channelsVisible by remember {
    mutableStateOf(CipherBackend.channelsVisible(context))
  }
  var myChannels by remember {
    mutableStateOf<List<CipherBackend.CipherChannel>>(emptyList())
  }
  var trendingChannels by remember {
    mutableStateOf<List<CipherBackend.CipherChannel>>(emptyList())
  }
  var menuOpen by remember { mutableStateOf(false) }
  // 8.38.25: the stories section is NOT capped or estimated here.
  // StoriesLandingFragment measures its real content (every story
  // row, any font scale) and sizes itself to exactly that height,
  // so this page is the one and only vertical scroll: Status rows,
  // then Channels, with nothing clipped in between.
  // 8.38.23: a failed load used to silently empty both channel
  // sections (same dead end as Explore). Keep whatever rows are
  // already shown, surface the error with a Retry, and let each list
  // fail without wiping the other.
  var channelsError by remember { mutableStateOf(false) }
  var channelsLoading by remember { mutableStateOf(false) }
  var followFailed by remember {
    mutableStateOf<CipherBackend.CipherChannel?>(null)
  }
  var followBusy by remember { mutableStateOf(false) }

  fun loadChannels() {
    if (channelsLoading) return
    scope.launch {
      channelsLoading = true
      var failed = false
      // 8.38.31: a beta gate reaching here already survived the
      // forced session refresh + fresh-JWT retry in
      // CipherBackend.rest(), so the fresh identity really is not
      // beta-accepted: clear the stale cache and hide the section
      // (original Stories page remains), with no connection error.
      // A dead session instead keeps the section, the rows and the
      // beta cache exactly as they are and routes to the original
      // session-ended / re-login path. Neither is a connection
      // error, and neither runs the second list.
      var terminal = false
      fun handleTerminal(e: Exception): Boolean = when {
        CipherBackend.isBetaGateError(e) -> {
          CipherBackend.clearBetaCache(context)
          channelsVisible = false
          myChannels = emptyList()
          trendingChannels = emptyList()
          followFailed = null
          true
        }
        CipherBackend.isSessionExpiredError(e) -> {
          CipherBackend.onChannelsSessionExpired(context)
          true
        }
        else -> false
      }
      try {
        myChannels = withContext(Dispatchers.IO) {
          CipherBackend.myChannels(context)
        }
      } catch (e: kotlinx.coroutines.CancellationException) {
        channelsLoading = false
        throw e
      } catch (e: Exception) {
        if (handleTerminal(e)) terminal = true else failed = true
      }
      if (!terminal) {
        val mineIds = myChannels.map { it.id }.toSet()
        val weekAgo = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        try {
          trendingChannels = withContext(Dispatchers.IO) {
            CipherBackend.discoverChannels(context, limit = 20)
          }.filter {
            it.id !in mineIds && !it.following && !it.isMine &&
              it.lastPostAtMillis >= weekAgo
          }.sortedWith(
            compareByDescending<CipherBackend.CipherChannel> { it.followerCount }
              .thenByDescending { it.lastPostAtMillis }
          ).take(3)
        } catch (e: kotlinx.coroutines.CancellationException) {
          channelsLoading = false
          throw e
        } catch (e: Exception) {
          if (handleTerminal(e)) terminal = true else failed = true
        }
      }
      channelsError = failed && !terminal
      channelsLoading = false
    }
  }

  fun followChannel(channel: CipherBackend.CipherChannel) {
    if (followBusy) return
    scope.launch {
      followBusy = true
      try {
        val followed = withContext(Dispatchers.IO) {
          CipherBackend.followChannel(context, channel.id)
        }
        followFailed = null
        trendingChannels = trendingChannels.filter { it.id != channel.id }
        myChannels = listOf(followed) +
          myChannels.filter { it.id != channel.id }
      } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (e: Exception) {
        followFailed = channel
      } finally {
        followBusy = false
      }
    }
  }

  LaunchedEffect(Unit) {
    withContext(Dispatchers.IO) {
      runCatching { CipherBackend.refreshBetaStatus(context) }
    }
    channelsVisible = CipherBackend.channelsVisible(context)
    if (channelsVisible) {
      loadChannels()
    }
  }
  // One scrolling Updates page like WhatsApp: Status/stories first,
  // Channels immediately below it — no full-height gap pushing the
  // channels to the very bottom, and no nested scroll inside the
  // stories section: dragging anywhere scrolls this whole page, so
  // every story row is reachable and Channels follow right after.
  Column(
    modifier = if (channelsVisible) {
      modifier.verticalScroll(rememberScrollState())
    } else {
      modifier
    }
  ) {
    if (channelsVisible) {
      Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = stringResource(R.string.CipherChannel__updates_tab),
          fontSize = 22.sp,
          fontWeight = FontWeight.Medium,
          color = MaterialTheme.colorScheme.onSurface,
          modifier = Modifier.weight(1f)
        )
        IconButton(onClick = {
          context.startActivity(ChannelsActivity.createIntent(context))
        }) {
          Icon(
            SignalIcons.Search.imageVector,
            contentDescription =
              stringResource(R.string.CipherChannel__search_hint),
            tint = MaterialTheme.colorScheme.onSurface
          )
        }
        Box {
          IconButton(onClick = { menuOpen = true }) {
            Icon(SignalIcons.MoreVertical.imageVector, contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurface)
          }
          DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(
              text = { Text(stringResource(R.string.CipherChannel__create)) },
              onClick = {
                menuOpen = false
                context.startActivity(ChannelsActivity.createChannelIntent(context))
              }
            )
            DropdownMenuItem(
              text = { Text(stringResource(R.string.CipherChannel__discover)) },
              onClick = {
                menuOpen = false
                context.startActivity(ChannelsActivity.createIntent(context))
              }
            )
          }
        }
      }
      // 8.38.28: the Stories heading (with See all / See less) is
      // the first row of StoriesLandingFragment itself, so the
      // toggle state stays with the section it expands; drawing
      // it here too would duplicate it.
    }
    AndroidFragment(
      clazz = StoriesLandingFragment::class.java,
      fragmentState = rememberFragmentState(),
      modifier = if (channelsVisible) {
        // Wrap the fragment's measured content height (it sets an
        // exact height on its root view); the minimum only covers
        // the first frame, before that measurement lands, roughly
        // the Stories heading plus the compact stories row, so the
        // Channels heading does not jump.
        Modifier.fillMaxWidth().heightIn(min = 120.dp)
      } else {
        Modifier.weight(1f).fillMaxWidth()
      }
    )
    if (channelsVisible) {
      Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = stringResource(R.string.CipherChannel__updates_section),
          fontSize = 17.sp,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colorScheme.onSurface,
          modifier = Modifier.weight(1f)
        )
        // Surface(onClick) bounds the press ripple to the pill shape;
        // Modifier.clickable on a Surface draws it outside the shape.
        Surface(
          onClick = {
            context.startActivity(ChannelsActivity.createIntent(context))
          },
          shape = androidx.compose.foundation.shape.RoundedCornerShape(50),
          color = androidx.compose.ui.graphics.Color.Transparent
        ) {
          Text(
            text = stringResource(R.string.CipherChannel__see_all),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
          )
        }
      }
      if (channelsError || followFailed != null) {
        Row(
          Modifier.fillMaxWidth().padding(horizontal = 16.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Text(
            text = stringResource(R.string.CipherChannel__error),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f)
          )
          androidx.compose.material3.TextButton(
            enabled = !channelsLoading && !followBusy,
            onClick = {
              val failed = followFailed
              if (failed != null) followChannel(failed) else loadChannels()
            }
          ) {
            Text(stringResource(R.string.CipherChannel__retry))
          }
        }
      }
      myChannels.forEach { channel ->
        UpdatesChannelRow(channel) {
          context.startActivity(
            ChannelsActivity.createIntent(context, channel.id))
        }
      }
      if (trendingChannels.isNotEmpty()) {
        Text(
          text = stringResource(R.string.CipherChannel__find_channels),
          fontSize = 15.sp,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(start = 16.dp, top = 10.dp, bottom = 2.dp)
        )
        trendingChannels.forEach { channel ->
          FindChannelRow(
            channel = channel,
            onOpen = {
              context.startActivity(
                ChannelsActivity.createIntent(context, channel.id))
            },
            onFollow = { followChannel(channel) }
          )
        }
      }
      // Bottom clearance so the last channel row can scroll clear of
      // the floating camera button (56.dp + its 16.dp spacing) that
      // overlays this page above the bottom navigation bar.
      Spacer(Modifier.height(80.dp))
    }
  }
}

/** Updates channel row: avatar, name + time, last-post preview,
 *  unread badge and a trailing Following pill (Owner for own channels)
 *  — the conversation-list row pattern in Cipher design. */
@Composable
private fun UpdatesChannelRow(
  channel: CipherBackend.CipherChannel,
  onOpen: () -> Unit
) {
  val unread = channel.unreadCount > 0
  Row(
    Modifier.fillMaxWidth().clickable { onOpen() }
      .padding(horizontal = 16.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    UpdatesChannelAvatar(channel)
    Column(Modifier.weight(1f).padding(start = 12.dp, end = 12.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(channel.name, fontSize = 16.sp,
          color = MaterialTheme.colorScheme.onSurface,
          fontWeight = FontWeight.Medium, maxLines = 1,
          overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f))
        if (channel.lastPostAtMillis > 0) {
          Text(
            updatesTimeLabel(channel.lastPostAtMillis),
            style = MaterialTheme.typography.labelMedium,
            color = if (unread) MaterialTheme.colorScheme.primary
              else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal
          )
        }
      }
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
          channelPreviewText(channel),
          style = MaterialTheme.typography.bodyMedium,
          color = if (unread) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant,
          fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal,
          maxLines = 1,
          overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f)
        )
        if (unread) {
          Surface(shape = CircleShape,
            color = MaterialTheme.colorScheme.primary) {
            Text(
              if (channel.unreadCount > 99) "99+" else channel.unreadCount.toString(),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onPrimary,
              modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
            )
          }
        }
      }
    }
    Surface(onClick = onOpen,
      shape = androidx.compose.foundation.shape.RoundedCornerShape(50),
      color = MaterialTheme.colorScheme.surfaceVariant) {
      Text(
        stringResource(
          if (channel.isMine) R.string.CipherChannel__owner
          else R.string.CipherChannel__following
        ),
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
      )
    }
  }
}

/** Find-channels row: avatar, name, followers, Follow pill button. */
@Composable
private fun FindChannelRow(
  channel: CipherBackend.CipherChannel,
  onOpen: () -> Unit,
  onFollow: () -> Unit
) {
  Row(
    Modifier.fillMaxWidth().clickable { onOpen() }
      .padding(horizontal = 16.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    UpdatesChannelAvatar(channel)
    Column(Modifier.weight(1f).padding(start = 12.dp, end = 12.dp)) {
      Text(channel.name, fontSize = 16.sp,
        color = MaterialTheme.colorScheme.onSurface,
        fontWeight = FontWeight.Medium, maxLines = 1,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
      Text(
        stringResource(R.string.CipherChannel__followers,
          channel.followerCount.toInt()),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1
      )
    }
    Surface(onClick = onFollow,
      shape = androidx.compose.foundation.shape.RoundedCornerShape(50),
      color = MaterialTheme.colorScheme.primaryContainer) {
      Text(stringResource(R.string.CipherChannel__follow),
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
    }
  }
}

@Composable
private fun UpdatesChannelAvatar(channel: CipherBackend.CipherChannel) {
  val context = LocalContext.current
  var bitmap by remember(channel.avatarPath) {
    mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
  }
  LaunchedEffect(channel.avatarPath) {
    bitmap = channel.avatarPath?.let { path ->
      withContext(Dispatchers.IO) {
        runCatching {
          val bytes = CipherBackend.downloadChannelMedia(context, path)
          android.graphics.BitmapFactory
            .decodeByteArray(bytes, 0, bytes.size)
            ?.asImageBitmap()
        }.getOrNull()
      }
    }
  }
  val loaded = bitmap
  if (loaded != null) {
    androidx.compose.foundation.Image(
      loaded, contentDescription = null,
      contentScale = androidx.compose.ui.layout.ContentScale.Crop,
      modifier = Modifier.size(48.dp)
        .clip(CircleShape)
    )
  } else {
    Surface(
      shape = CircleShape,
      color = MaterialTheme.colorScheme.primaryContainer,
      modifier = Modifier.size(48.dp)
    ) {
      Box(contentAlignment = Alignment.Center) {
        Text(
          channel.name.trim().firstOrNull()?.uppercase() ?: "C",
          style = MaterialTheme.typography.titleMedium,
          color = MaterialTheme.colorScheme.onPrimaryContainer
        )
      }
    }
  }
}

@Composable
private fun channelPreviewText(channel: CipherBackend.CipherChannel): String {
  channel.lastPostPreview?.takeIf { it.isNotBlank() }?.let {
    // Never show a raw invite/channel link as the row preview (WA shows
    // the last post text); strip cipher:// links, fall back if empty.
    val cleaned = CipherMarkdown.parse(it).convertedText
      .replace(Regex("cipher://\\S+"), "")
      .replace(Regex("\\s+"), " ").trim()
    if (cleaned.isNotBlank()) return cleaned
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

private fun updatesTimeLabel(millis: Long): String {
  val date = java.util.Calendar.getInstance().apply { timeInMillis = millis }
  val today = java.util.Calendar.getInstance()
  val yesterday = java.util.Calendar.getInstance()
    .apply { add(java.util.Calendar.DAY_OF_YEAR, -1) }
  fun sameDay(a: java.util.Calendar, b: java.util.Calendar) =
    a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR) &&
      a.get(java.util.Calendar.DAY_OF_YEAR) ==
        b.get(java.util.Calendar.DAY_OF_YEAR)
  return when {
    sameDay(date, today) -> java.text.DateFormat
      .getTimeInstance(java.text.DateFormat.SHORT)
      .format(java.util.Date(millis))
    sameDay(date, yesterday) -> java.text.DateFormat
      .getDateInstance(java.text.DateFormat.SHORT)
      .format(java.util.Date(millis))
    else -> java.text.DateFormat
      .getDateInstance(java.text.DateFormat.SHORT)
      .format(java.util.Date(millis))
  }
}

@Composable
private fun StoryArchiveEntry() {
  val backPressedDispatcherOwner = LocalOnBackPressedDispatcherOwner.current
  informNavigatorWeAreReady()

  StoryArchiveScreen(
    onNavigationClick = { backPressedDispatcherOwner?.onBackPressedDispatcher?.onBackPressed() }
  )
}

@Composable
private fun MyStoriesEntry() {
  val fragmentState = key(MainDetailRoute.Stories.MyStories) { rememberFragmentState() }

  informNavigatorWeAreReady()

  // No FragmentBackHandler: the fragment has no back state of its own, so back belongs to the display
  // that put this entry on the stack.
  AndroidFragment(
    clazz = MyStoriesFragment::class.java,
    fragmentState = fragmentState,
    modifier = Modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background)
      .statusBarsPadding()
      .navigationBarsPadding()
  )
}

@Composable
private fun StoryPrivacySettingsEntry() {
  val fragmentState = key(MainDetailRoute.Stories.PrivacySettings) { rememberFragmentState() }
  val backPressedState = remember { FragmentBackPressedState() }
  FragmentBackHandler(backPressedState)

  informNavigatorWeAreReady()

  AndroidFragment(
    clazz = GraphNavHostFragment::class.java,
    fragmentState = fragmentState,
    arguments = GraphNavHostFragment.createArgs(
      graphId = R.navigation.story_privacy_settings,
      startArgs = bundleOf("title_id" to R.string.StoriesPrivacySettingsFragment__story_privacy)
    ),
    modifier = Modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background)
      .statusBarsPadding()
      .navigationBarsPadding()
  ) { fragment ->
    backPressedState.attach(fragment)
  }
}

@Composable
private fun informNavigatorWeAreReady() {
  val navigator = LocalActivity.current as? MainNavigator.NavigatorProvider
  LaunchedEffect(navigator) {
    navigator?.onFirstRender()
  }
}
