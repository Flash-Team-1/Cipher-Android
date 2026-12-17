/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.stickers.manage

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import androidx.core.app.ShareCompat
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import org.signal.core.ui.BottomSheetUtil
import org.signal.core.ui.WindowExtensionsKt
import org.signal.core.ui.util.ThemeUtil
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.qr.QrView
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.qr.QrCodeUtil
import org.thoughtcrime.securesms.util.SystemWindowInsetsSetter
import java.io.ByteArrayOutputStream
import java.io.IOException

/** QR code for a sticker pack link, in the exact original group-link QR dialog. */
class CipherStickerPackShareQrDialogFragment : DialogFragment() {

  companion object {
    private const val ARG_LINK = "link"

    @JvmStatic
    fun show(manager: FragmentManager, link: String) {
      val fragment = CipherStickerPackShareQrDialogFragment()
      fragment.arguments = Bundle().apply { putString(ARG_LINK, link) }
      fragment.show(manager, BottomSheetUtil.STANDARD_BOTTOM_SHEET_FRAGMENT_TAG)
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setStyle(
      STYLE_NO_FRAME,
      if (ThemeUtil.isDarkTheme(requireActivity())) R.style.TextSecure_DarkTheme
      else R.style.TextSecure_LightTheme
    )
  }

  override fun onGetLayoutInflater(savedInstanceState: Bundle?): LayoutInflater {
    val inflater = super.onGetLayoutInflater(savedInstanceState)
    val dialog: Dialog? = dialog
    dialog?.window?.let { WindowExtensionsKt.enableEdgeToEdge(it) }
    return inflater
  }

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?
  ): View = inflater.inflate(R.layout.group_link_share_qr_dialog_fragment, container, false)

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)
    SystemWindowInsetsSetter.attach(view, viewLifecycleOwner)
    val link = requireArguments().getString(ARG_LINK).orEmpty()

    view.findViewById<Toolbar>(R.id.group_link_share_qr_toolbar)
      .setNavigationOnClickListener { dismissAllowingStateLoss() }
    view.findViewById<TextView>(R.id.group_link_share_explain)
      .setText(R.string.CipherStickers__qr_explain)
    view.findViewById<QrView>(R.id.group_link_share_qr_image).setQrText(link)

    val shareButton = view.findViewById<View>(R.id.group_link_share_code_button)
    if (Build.VERSION.SDK_INT >= 26) {
      shareButton.visibility = View.VISIBLE
      shareButton.setOnClickListener {
        val uri: Uri = try {
          createTemporaryPng(link)
        } catch (e: IOException) {
          return@setOnClickListener
        }
        val intent = ShareCompat.IntentBuilder.from(requireActivity())
          .setType("image/png")
          .setStream(uri)
          .createChooserIntent()
          .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        requireContext().startActivity(intent)
      }
    } else {
      shareButton.visibility = View.GONE
    }
  }

  private fun createTemporaryPng(link: String): Uri {
    val bitmap = QrCodeUtil.create(link, Color.BLACK, Color.WHITE)
    try {
      val stream = ByteArrayOutputStream()
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
      stream.flush()
      return AppDependencies.getBlobs()
        .forData(stream.toByteArray())
        .withMimeType("image/png")
        .withFileName("CipherStickerPackQr.png")
        .createForSingleSessionInMemory()
    } finally {
      bitmap.recycle()
    }
  }
}
