package org.thoughtcrime.securesms.recipients.ui.sharablegrouplink

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.signal.chatsettings.screens.sharablegrouplink.ShareableGroupLinkScreen
import org.signal.core.ui.compose.ComposeFragment
import org.signal.core.ui.viewModel
import org.thoughtcrime.securesms.conversation.CipherInviteCardsView
import org.thoughtcrime.securesms.conversation.CipherInviteLink
import org.thoughtcrime.securesms.groups.GroupId

/**
 * Fragment wrapping [ShareableGroupLinkScreen] to let a group's members share its link and its admins manage it.
 */
class ShareableGroupLinkFragment : ComposeFragment() {

  private val groupId: GroupId.V2
    get() = ShareableGroupLinkFragmentArgs.fromBundle(requireArguments()).groupId.requireV2()

  private val viewModel: ShareableGroupLinkViewModel by viewModel {
    ShareableGroupLinkViewModel(groupId)
  }

  @Composable
  override fun FragmentContent() {
    val state by viewModel.state.collectAsStateWithLifecycle()

    Column(Modifier.fillMaxSize()) {
      // The group's own link as a preview card (photo, name, members,
      // description, Open), never only a raw link row.
      val invites = if (state.groupLink.enabled) {
        CipherInviteLink.findAll(state.groupLink.url)
      } else {
        emptyList()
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
            .padding(horizontal = 16.dp, vertical = 8.dp)
        )
      }
      Box(Modifier.weight(1f)) {
    ShareableGroupLinkScreen(
      state = state,
      onEvent = viewModel::onEvent,
      onShareClick = {
        GroupLinkBottomSheetDialogFragment.show(childFragmentManager, groupId)
      },
      onNavigationClick = {
        requireActivity().onBackPressedDispatcher.onBackPressed()
      }
    )
      }
    }
  }
}
