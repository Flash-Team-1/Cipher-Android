/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.supabase

import android.app.AlertDialog
import android.content.Context
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.thoughtcrime.securesms.R

/**
 * Original-style report dialog (reason list + optional details) shared by
 * message/story/sticker/pack menus. Nothing is submitted until the reporter
 * confirms, and only the voluntarily reported item's snapshot is sent
 * (see CipherBackend.reportContent) — chats stay end-to-end encrypted.
 */
object CipherReportUi {

  fun show(context: Context, target: CipherBackend.CipherReportTarget) {
    // A report tap must never crash the app: a finishing activity or a
    // bad window token just drops the dialog.
    runCatching { showInternal(context, target) }
  }

  private fun showInternal(context: Context, target: CipherBackend.CipherReportTarget) {
    val activity = context as? android.app.Activity
    if (activity != null && (activity.isFinishing || activity.isDestroyed)) return
    val reasons = listOf(
      R.string.CipherReport__reason_spam,
      R.string.CipherReport__reason_harassment,
      R.string.CipherReport__reason_sexual,
      R.string.CipherReport__reason_violence,
      R.string.CipherReport__reason_misinformation,
      R.string.CipherReport__reason_other
    ).map { context.getString(it) }
    var selected = 0

    val details = EditText(context).apply {
      hint = context.getString(R.string.CipherReport__details_hint)
      minLines = 2
      maxLines = 5
    }
    val container = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      val pad = (24 * resources.displayMetrics.density).toInt()
      setPadding(pad, pad / 2, pad, 0)
      addView(TextView(context).apply {
        text = context.getString(R.string.CipherReport__message)
      })
      addView(details)
    }

    AlertDialog.Builder(context)
      .setTitle(R.string.CipherReport__title)
      .setSingleChoiceItems(reasons.toTypedArray(), 0) { _, which -> selected = which }
      .setView(container)
      .setNegativeButton(android.R.string.cancel, null)
      .setPositiveButton(R.string.CipherReport__send) { _, _ ->
        val reason = reasons[selected]
        val text = details.text?.toString()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.Main).launch {
          runCatching { CipherBackend.reportContent(appContext, target, reason, text) }
            .onSuccess {
              runCatching {
                Toast.makeText(appContext, R.string.CipherReport__sent, Toast.LENGTH_LONG).show()
              }
            }
            .onFailure {
              runCatching {
                Toast.makeText(
                  appContext,
                  it.message?.takeIf { m -> m.isNotBlank() }
                    ?: appContext.getString(R.string.CipherReport__failed),
                  Toast.LENGTH_LONG
                ).show()
              }
            }
        }
      }
      .show()
  }

  /** Convenience for one local message/story record; no-op for own content. */
  fun showForMessage(
    context: Context,
    record: org.thoughtcrime.securesms.database.model.MessageRecord,
    isGroup: Boolean,
    isStory: Boolean = false,
    isMedia: Boolean = false
  ) {
    val target = runCatching {
      CipherBackend.cipherReportTargetForMessage(
        context, record, isGroup, isStory, isMedia
      )
    }.getOrNull() ?: return
    show(context, target)
  }
}
