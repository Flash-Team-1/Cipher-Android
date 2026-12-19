/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.stories

import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
import org.thoughtcrime.securesms.supabase.CipherBackend
import kotlinx.coroutines.Dispatchers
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
 * List pane content for the stories tab: WhatsApp Updates layout in
 * Cipher design — Stories on top, Channels below it (accepted Beta
 * only), create channel from the section's top 3-dot menu. Everyone
 * else gets the original stories landing exactly as before.
 */
@Composable
fun StoriesListPane(modifier: Modifier = Modifier) {
  val context = LocalContext.current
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
  LaunchedEffect(Unit) {
    withContext(Dispatchers.IO) {
      runCatching { CipherBackend.refreshBetaStatus(context) }
    }
    channelsVisible = CipherBackend.channelsVisible(context)
    if (channelsVisible) {
      myChannels = withContext(Dispatchers.IO) {
        runCatching { CipherBackend.myChannels(context) }
          .getOrDefault(emptyList())
      }
      // Discovery under followed channels shows trending/active
      // channels only (posted in the last 7 days), never every
      // channel; the full list stays behind Discover/search.
      val mineIds = myChannels.map { it.id }.toSet()
      val weekAgo = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
      trendingChannels = withContext(Dispatchers.IO) {
        runCatching { CipherBackend.discoverChannels(context, limit = 20) }
          .getOrDefault(emptyList())
      }.filter {
        it.id !in mineIds && !it.following && !it.isMine &&
          it.lastPostAtMillis >= weekAgo
      }.sortedWith(
        compareByDescending<CipherBackend.CipherChannel> { it.followerCount }
          .thenByDescending { it.lastPostAtMillis }
      ).take(3)
    }
  }
  Column(modifier = modifier) {
    AndroidFragment(
      clazz = StoriesLandingFragment::class.java,
      fragmentState = rememberFragmentState(),
      modifier = Modifier.weight(1f).fillMaxWidth()
    )
    if (channelsVisible) {
      HorizontalDivider()
      Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = stringResource(R.string.CipherChannel__updates_section),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
          modifier = Modifier.weight(1f)
        )
        Box {
          IconButton(onClick = { menuOpen = true }) {
            Icon(SignalIcons.MoreVertical.imageVector, contentDescription = null)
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
      myChannels.take(3).forEach { channel ->
        Row(
          Modifier.fillMaxWidth()
            .clickable {
              context.startActivity(
                ChannelsActivity.createIntent(context, channel.id))
            }
            .padding(horizontal = 16.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.size(52.dp)
          ) {
            Box(contentAlignment = Alignment.Center) {
              Text(
                channel.name.trim().firstOrNull()?.uppercase() ?: "C",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer
              )
            }
          }
          Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(channel.name, style = MaterialTheme.typography.bodyLarge,
              fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(
              "@${channel.handle} · " + stringResource(
                R.string.CipherChannel__followers,
                channel.followerCount.toInt()),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1
            )
          }
          Icon(SignalIcons.ChevronRight.imageVector, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
      }
      if (trendingChannels.isNotEmpty()) {
        Text(
          text = stringResource(R.string.CipherChannel__discover),
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.primary,
          modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp)
        )
        trendingChannels.forEach { channel ->
          Row(
            Modifier.fillMaxWidth()
              .clickable {
                context.startActivity(
                  ChannelsActivity.createIntent(context, channel.id))
              }
              .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            Surface(
              shape = CircleShape,
              color = MaterialTheme.colorScheme.primaryContainer,
              modifier = Modifier.size(52.dp)
            ) {
              Box(contentAlignment = Alignment.Center) {
                Text(
                  channel.name.trim().firstOrNull()?.uppercase() ?: "C",
                  style = MaterialTheme.typography.titleMedium,
                  color = MaterialTheme.colorScheme.onPrimaryContainer
                )
              }
            }
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
              Text(channel.name, style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold, maxLines = 1)
              Text(
                "@${channel.handle} · " + stringResource(
                  R.string.CipherChannel__followers,
                  channel.followerCount.toInt()),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
              )
            }
            Icon(SignalIcons.ChevronRight.imageVector, contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurfaceVariant)
          }
        }
      }
      Row(
        Modifier.fillMaxWidth()
          .clickable {
            context.startActivity(ChannelsActivity.createIntent(context))
          }
          .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        Icon(SignalIcons.Search.imageVector, contentDescription = null,
          tint = MaterialTheme.colorScheme.primary)
        Text(
          stringResource(R.string.CipherChannel__discover),
          style = MaterialTheme.typography.bodyLarge,
          color = MaterialTheme.colorScheme.primary,
          modifier = Modifier.padding(start = 12.dp)
        )
      }
    }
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
