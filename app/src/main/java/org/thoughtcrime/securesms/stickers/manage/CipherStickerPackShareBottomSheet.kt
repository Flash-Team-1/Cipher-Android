/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.stickers.manage

import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ShareCompat
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.signal.core.ui.BottomSheetUtil
import org.signal.core.ui.util.ThemeUtil
import org.signal.core.util.Util
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.conversation.mutiselect.forward.MultiselectForwardFragment
import org.thoughtcrime.securesms.conversation.mutiselect.forward.MultiselectForwardFragmentArgs
import org.thoughtcrime.securesms.sharing.MultiShareArgs
import org.thoughtcrime.securesms.supabase.CipherBackend
import org.thoughtcrime.securesms.util.WindowUtil

/**
 * Sticker pack share sheet: the exact original group-link share bottom
 * sheet (same layout rows, icons, spacing and theme) adapted for a pack —
 * preview header, share via Cipher, copy, QR code, system share, and an
 * owner-only reset that regenerates the link key.
 */
class CipherStickerPackShareBottomSheet : BottomSheetDialogFragment() {

  companion object {
    private const val ARG_LOCAL_PACK_ID = "local_pack_id"
    private const val ARG_TITLE = "title"
    private const val ARG_AUTHOR = "author"
    private const val ARG_LINK = "link"
    private const val ARG_VERIFIED = "verified"
    private const val ARG_MINE = "mine"
    private const val ARG_SERVER_PACK_ID = "server_pack_id"
    private const val ARG_COVER_PATH = "cover_path"

    @JvmStatic
    fun show(manager: FragmentManager, pack: CipherBackend.CipherStickerPack) {
      show(
        manager, pack.localPackId, pack.title, pack.author, pack.shareLink,
        pack.isVerified, pack.mine, pack.id, pack.coverPath
      )
    }

    @JvmStatic
    fun show(
      manager: FragmentManager,
      localPackId: String,
      title: String,
      author: String,
      link: String,
      isVerified: Boolean = false,
      isMine: Boolean = false,
      serverPackId: String? = null,
      coverPath: String? = null
    ) {
      val fragment = CipherStickerPackShareBottomSheet()
      fragment.arguments = Bundle().apply {
        putString(ARG_LOCAL_PACK_ID, localPackId)
        putString(ARG_TITLE, title)
        putString(ARG_AUTHOR, author)
        putString(ARG_LINK, link)
        putBoolean(ARG_VERIFIED, isVerified)
        putBoolean(ARG_MINE, isMine)
        putString(ARG_SERVER_PACK_ID, serverPackId)
        putString(ARG_COVER_PATH, coverPath)
      }
      fragment.show(manager, BottomSheetUtil.STANDARD_BOTTOM_SHEET_FRAGMENT_TAG)
    }
  }

  private var currentLink: String = ""
  private var serverPackId: String? = null
  private var isMine: Boolean = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setStyle(
      DialogFragment.STYLE_NORMAL,
      if (ThemeUtil.isDarkTheme(requireContext())) {
        R.style.Theme_Signal_RoundedBottomSheet
      } else {
        R.style.Theme_Signal_RoundedBottomSheet_Light
      }
    )
  }

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?
  ): View = inflater.inflate(R.layout.cipher_sticker_pack_share_bottom_sheet, container, false)

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)
    val args = requireArguments()
    val localPackId = args.getString(ARG_LOCAL_PACK_ID).orEmpty()
    currentLink = args.getString(ARG_LINK).orEmpty()
    serverPackId = args.getString(ARG_SERVER_PACK_ID)
    isMine = args.getBoolean(ARG_MINE)

    val titleView = view.findViewById<TextView>(R.id.cipher_sticker_share_title)
    val authorView = view.findViewById<TextView>(R.id.cipher_sticker_share_author)
    val linkView = view.findViewById<TextView>(R.id.cipher_sticker_share_link)
    val verifiedView = view.findViewById<ImageView>(R.id.cipher_sticker_share_verified)
    val coverView = view.findViewById<ImageView>(R.id.cipher_sticker_share_cover)
    val resetButton = view.findViewById<View>(R.id.cipher_sticker_share_reset_button)

    titleView.text = args.getString(ARG_TITLE).orEmpty()
    authorView.text = args.getString(ARG_AUTHOR).orEmpty()
    linkView.text = currentLink
    verifiedView.visibility = if (args.getBoolean(ARG_VERIFIED)) View.VISIBLE else View.GONE
    resetButton.visibility = if (isMine) View.VISIBLE else View.GONE

    // Refresh from the server so a reset link / verification / ownership
    // state is never stale, and load the real cover.
    CoroutineScope(Dispatchers.Main).launch {
      val pack = withContext(Dispatchers.IO) {
        runCatching {
          CipherBackend.cipherStickerPackByLocalId(requireContext(), localPackId)
        }.getOrNull()
      }
      if (pack != null && isAdded) {
        currentLink = pack.shareLink
        serverPackId = pack.id
        isMine = pack.mine
        titleView.text = pack.title
        authorView.text = pack.author
        linkView.text = currentLink
        verifiedView.visibility = if (pack.isVerified) View.VISIBLE else View.GONE
        resetButton.visibility = if (pack.mine) View.VISIBLE else View.GONE
        val coverPath = pack.coverPath
        if (coverPath != null) {
          val bitmap = withContext(Dispatchers.IO) {
            runCatching {
              val bytes = CipherBackend.downloadCipherSticker(requireContext(), coverPath)
              BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
          }
          if (bitmap != null && isAdded) coverView.setImageBitmap(bitmap)
        }
      }
    }

    view.findViewById<View>(R.id.cipher_sticker_share_via_cipher_button).setOnClickListener {
      MultiselectForwardFragment.showBottomSheet(
        parentFragmentManager,
        MultiselectForwardFragmentArgs(
          multiShareArgs = listOf(
            MultiShareArgs.Builder().withDraftText(currentLink).build()
          ),
          title = R.string.MultiselectForwardFragment__share_with
        )
      )
      dismiss()
    }

    view.findViewById<View>(R.id.cipher_sticker_share_copy_button).setOnClickListener {
      Util.copyToClipboard(requireContext(), currentLink)
      Toast.makeText(
        requireContext(), R.string.GroupLinkBottomSheet_copied_to_clipboard, Toast.LENGTH_SHORT
      ).show()
      dismiss()
    }

    view.findViewById<View>(R.id.cipher_sticker_share_qr_button).setOnClickListener {
      CipherStickerPackShareQrDialogFragment.showQr(parentFragmentManager, currentLink)
      dismiss()
    }

    view.findViewById<View>(R.id.cipher_sticker_share_system_button).setOnClickListener {
      ShareCompat.IntentBuilder.from(requireActivity())
        .setType("text/plain")
        .setText(currentLink)
        .startChooser()
      dismiss()
    }

    resetButton.setOnClickListener {
      val packId = serverPackId ?: return@setOnClickListener
      resetButton.isEnabled = false
      CoroutineScope(Dispatchers.Main).launch {
        val updated = withContext(Dispatchers.IO) {
          runCatching {
            CipherBackend.resetCipherStickerPackShareLink(requireContext(), packId)
          }.getOrNull()
        }
        if (!isAdded) return@launch
        if (updated != null) {
          currentLink = updated.shareLink
          linkView.text = currentLink
          Toast.makeText(
            requireContext(), R.string.CipherStickers__link_reset_done, Toast.LENGTH_SHORT
          ).show()
        } else {
          Toast.makeText(
            requireContext(), R.string.CipherStickers__link_reset_failed, Toast.LENGTH_LONG
          ).show()
        }
        resetButton.isEnabled = true
      }
    }
  }

  override fun onResume() {
    super.onResume()
    requireDialog().window?.let { WindowUtil.initializeScreenshotSecurity(requireContext(), it) }
  }

  override fun show(manager: FragmentManager, tag: String?) {
    BottomSheetUtil.show(manager, tag, this)
  }
}
