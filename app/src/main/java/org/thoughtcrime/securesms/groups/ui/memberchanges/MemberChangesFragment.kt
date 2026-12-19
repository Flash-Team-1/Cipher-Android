/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.groups.ui.memberchanges

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.signal.core.ui.compose.ComposeFragment
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.util.logging.Log
import org.signal.core.util.requireParcelableCompat
import org.signal.emoji.EmojiText
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.avatar.AvatarImage
import org.thoughtcrime.securesms.components.settings.conversation.shared.ROW_AVATAR_SIZE
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.recipients.ui.bottomsheet.RecipientBottomSheetDialogFragment
import org.thoughtcrime.securesms.supabase.CipherBackend
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * Group member-changes history (last 60 days): joined / left / removed /
 * username created, changed or deleted. Admin promotion/demotion is not
 * shown here; it stays a group system message.
 *
 * Mirrors the original member surfaces only: the MemberSearchFragment
 * Scaffold/TopAppBar shell and the group-settings MemberRow design
 * (Rows.TextRow + AvatarImage at ROW_AVATAR_SIZE, bodyLarge name,
 * bodyMedium onSurfaceVariant subtitle). No invented screen design.
 */
class MemberChangesFragment : ComposeFragment() {

  companion object {
    private val TAG = Log.tag(MemberChangesFragment::class.java)
    private const val ARG_GROUP_ID = "group_id"
  }

  private val groupId: GroupId.V2 by lazy {
    requireArguments().requireParcelableCompat(ARG_GROUP_ID, GroupId.V2::class.java)
  }

  @Composable
  override fun FragmentContent() {
    MemberChangesScreen(
      groupId = groupId,
      onMemberClick = { change ->
        RecipientBottomSheetDialogFragment.show(
          childFragmentManager, change.recipient.id, groupId
        )
      }
    )
  }
}

private sealed interface MemberChangesState {
  data object Loading : MemberChangesState
  data object Failed : MemberChangesState
  data class Loaded(val changes: List<CipherBackend.GroupMemberChange>) : MemberChangesState
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MemberChangesScreen(
  groupId: GroupId.V2,
  onMemberClick: (CipherBackend.GroupMemberChange) -> Unit
) {
  val context = LocalContext.current
  val onBackPressedDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
  var state by remember { mutableStateOf<MemberChangesState>(MemberChangesState.Loading) }
  var reloadKey by remember { mutableIntStateOf(0) }

  LaunchedEffect(groupId, reloadKey) {
    state = MemberChangesState.Loading
    state = try {
      MemberChangesState.Loaded(CipherBackend.groupMemberChanges(context, groupId))
    } catch (e: Exception) {
      Log.w("MemberChangesFragment", "Member changes load failed", e)
      MemberChangesState.Failed
    }
  }

  Scaffold(
    topBar = {
      TopAppBar(
        title = {
          Text(
            text = stringResource(R.string.CipherGroup__member_changes),
            maxLines = 2, softWrap = true, overflow = TextOverflow.Visible
          )
        },
        navigationIcon = {
          IconButton(onClick = { onBackPressedDispatcher?.onBackPressed() }) {
            Icon(
              imageVector = SignalIcons.ArrowStart.imageVector,
              contentDescription = stringResource(R.string.DSLSettingsToolbar__navigate_up)
            )
          }
        }
      )
    }
  ) { padding ->
    Box(
      modifier = Modifier
        .padding(padding)
        .fillMaxSize()
    ) {
      when (val current = state) {
        MemberChangesState.Loading -> {
          CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
        }

        MemberChangesState.Failed -> {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
              .align(Alignment.Center)
              .padding(horizontal = 32.dp)
          ) {
            Text(
              text = stringResource(R.string.GroupErrors__failed_to_update_the_group_please_retry_later),
              style = MaterialTheme.typography.bodyLarge,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              textAlign = TextAlign.Center
            )
            TextButton(onClick = { reloadKey++ }) {
              Text(text = stringResource(R.string.NetworkFailure__retry))
            }
          }
        }

        is MemberChangesState.Loaded -> {
          LazyColumn(modifier = Modifier.fillMaxSize()) {
            item {
              Text(
                text = stringResource(R.string.CipherGroup__member_changes_subtitle) +
                  " \u00b7 " +
                  stringResource(R.string.CipherGroup__member_changes_last_60_days),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3, softWrap = true,
                overflow = TextOverflow.Visible,
                modifier = Modifier.fillMaxWidth()
                  .padding(horizontal = 24.dp, vertical = 12.dp)
              )
            }

            if (current.changes.isEmpty()) {
              item {
                Text(
                  text = stringResource(R.string.SearchFragment_no_results_empty),
                  style = MaterialTheme.typography.bodyLarge,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  textAlign = TextAlign.Center,
                  modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 32.dp, vertical = 24.dp)
                )
              }
            }

            items(
              items = current.changes,
              key = { it.id }
            ) { change ->
              MemberChangeRow(
                change = change,
                onClick = { onMemberClick(change) }
              )
            }
          }
        }
      }
    }
  }
}

/** Same row design as the original group-settings MemberRow. */
@Composable
private fun MemberChangeRow(
  change: CipherBackend.GroupMemberChange,
  onClick: () -> Unit,
  modifier: Modifier = Modifier
) {
  val context = LocalContext.current
  val recipient = change.recipient
  val name = when {
    recipient.isSelf -> stringResource(R.string.Recipient_you)
    !change.subjectName.isNullOrBlank() -> change.subjectName
    else -> recipient.getDisplayName(context)
      .takeIf { it.isNotBlank() }
      ?: stringResource(R.string.Recipient_unknown)
  }
  val date = remember(change.createdAtMillis) {
    val locale = Locale.getDefault()
    val day = DateFormat.getDateInstance(DateFormat.MEDIUM, locale).format(Date(change.createdAtMillis))
    val time = DateFormat.getTimeInstance(DateFormat.SHORT, locale).format(Date(change.createdAtMillis))
    "$day, $time"
  }

  Rows.TextRow(
    text = {
      Column(modifier = Modifier.weight(1f)) {
        EmojiText(
          text = name,
          style = MaterialTheme.typography.bodyLarge
        )

        EmojiText(
          text = memberChangeDescription(change, name),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
      }

      Text(
        text = date,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp)
      )
    },
    icon = {
      AvatarImage(
        recipient = recipient,
        modifier = Modifier
          .size(ROW_AVATAR_SIZE)
          .clickable(onClick = onClick)
      )
    },
    onClick = onClick,
    modifier = modifier
  )
}

@Composable
private fun memberChangeDescription(change: CipherBackend.GroupMemberChange, name: String): String {
  val actor = change.actorName?.takeIf { it.isNotBlank() }
  val self = change.recipient.isSelf
  return when (change.event) {
    "joined" -> when {
      actor != null && !change.actorIsSubject -> stringResource(R.string.CipherGroup__member_change_added, actor, name)
      self -> stringResource(R.string.CipherGroup__member_change_you_joined)
      else -> stringResource(R.string.CipherGroup__member_change_joined, name)
    }
    "left" -> if (self) stringResource(R.string.CipherGroup__member_change_you_left)
      else stringResource(R.string.CipherGroup__member_change_left, name)
    "removed" -> when {
      actor != null && !change.actorIsSubject && self -> stringResource(R.string.CipherGroup__member_change_removed_you, actor)
      actor != null && !change.actorIsSubject -> stringResource(R.string.CipherGroup__member_change_removed, actor, name)
      else -> stringResource(R.string.CipherGroup__member_change_left, name)
    }
    "username_created" -> if (self) stringResource(R.string.CipherGroup__you_changed_your_username_to, "@" + change.newUsername.orEmpty())
      else stringResource(R.string.CipherGroup__username_changed_to, name, "@" + change.newUsername.orEmpty())
    "username_changed" -> if (self) stringResource(R.string.CipherGroup__you_changed_your_username_from_to, "@" + change.oldUsername.orEmpty(), "@" + change.newUsername.orEmpty())
      else stringResource(R.string.CipherGroup__username_changed_from_to, name, "@" + change.oldUsername.orEmpty(), "@" + change.newUsername.orEmpty())
    "username_deleted" -> if (self) stringResource(R.string.CipherGroup__you_removed_your_username)
      else stringResource(R.string.CipherGroup__username_removed, name)
    else -> change.event
  }
}
