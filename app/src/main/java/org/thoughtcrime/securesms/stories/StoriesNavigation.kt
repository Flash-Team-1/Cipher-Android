/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.stories

import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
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
 * List pane content for the stories tab.
 */
@Composable
fun StoriesListPane(modifier: Modifier = Modifier) {
  val context = LocalContext.current
  // Cipher Channels (Beta-only): entry row exists ONLY for accepted
  // beta subscribers with the 'channels' flag on. Everyone else gets
  // the original stories landing exactly as before. The server
  // re-checks accepted-beta on every channel RPC regardless.
  var channelsVisible by remember {
    mutableStateOf(CipherBackend.channelsVisible(context))
  }
  LaunchedEffect(Unit) {
    withContext(Dispatchers.IO) {
      runCatching { CipherBackend.refreshBetaStatus(context) }
    }
    channelsVisible = CipherBackend.channelsVisible(context)
  }
  Column(modifier = modifier) {
    if (channelsVisible) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .clickable { context.startActivity(ChannelsActivity.createIntent(context)) }
          .padding(horizontal = 16.dp, vertical = 14.dp)
      ) {
        Text(
          text = stringResource(R.string.CipherChannel__updates_section),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold
        )
      }
    }
    AndroidFragment(
      clazz = StoriesLandingFragment::class.java,
      fragmentState = rememberFragmentState(),
      modifier = Modifier.weight(1f).fillMaxWidth()
    )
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
