/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.supabase

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.thoughtcrime.securesms.R

/**
 * Report bottom sheet in Cipher's original design (rounded sheet, drag
 * handle, Signal text styles/colors in light and dark, clear Cancel/Send
 * buttons), shared by message/story/sticker/pack menus. Nothing is
 * submitted until the reporter confirms, and only the voluntarily
 * reported item's snapshot is sent — chats stay end-to-end encrypted.
 */
object CipherReportUi {

  fun show(context: Context, target: CipherBackend.CipherReportTarget) {
    runCatching { showInternal(context, target) }
  }

  private fun showInternal(context: Context, target: CipherBackend.CipherReportTarget) {
    val activity = context as? android.app.Activity
    if (activity != null && (activity.isFinishing || activity.isDestroyed)) return
    val density = context.resources.displayMetrics.density
    fun dp(value: Int): Int = (value * density).toInt()
    val textPrimary = ContextCompat.getColor(context, R.color.signal_text_primary)
    val textSecondary = ContextCompat.getColor(context, R.color.signal_text_secondary)
    val surface = ContextCompat.getColor(context, R.color.signal_background_secondary)

    val reasons = listOf(
      R.string.CipherReport__reason_spam,
      R.string.CipherReport__reason_harassment,
      R.string.CipherReport__reason_sexual,
      R.string.CipherReport__reason_violence,
      R.string.CipherReport__reason_misinformation,
      R.string.CipherReport__reason_other
    ).map { context.getString(it) }

    val sheet = BottomSheetDialog(context, R.style.Theme_Signal_RoundedBottomSheet)

    val handle = View(context).apply {
      background = GradientDrawable().apply {
        cornerRadius = dp(2).toFloat()
        setColor(textSecondary)
      }
      alpha = 0.4f
      layoutParams = LinearLayout.LayoutParams(dp(32), dp(4)).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        topMargin = dp(12)
        bottomMargin = dp(16)
      }
    }

    val title = TextView(context).apply {
      text = context.getString(R.string.CipherReport__title)
      textSize = 20f
      setTypeface(typeface, Typeface.BOLD)
      setTextColor(textPrimary)
    }

    val message = TextView(context).apply {
      text = context.getString(R.string.CipherReport__message)
      textSize = 14f
      setTextColor(textSecondary)
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { topMargin = dp(8); bottomMargin = dp(8) }
    }

    val radioGroup = RadioGroup(context).apply {
      orientation = RadioGroup.VERTICAL
    }
    reasons.forEachIndexed { index, reason ->
      radioGroup.addView(RadioButton(context).apply {
        id = index
        text = reason
        textSize = 16f
        setTextColor(textPrimary)
        minHeight = dp(48)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        if (index == 0) isChecked = true
      })
    }

    val details = EditText(context).apply {
      hint = context.getString(R.string.CipherReport__details_hint)
      minLines = 2
      maxLines = 5
      textSize = 16f
      setTextColor(textPrimary)
      setHintTextColor(textSecondary)
      background = GradientDrawable().apply {
        cornerRadius = dp(16).toFloat()
        setColor(surface)
      }
      setPadding(dp(16), dp(12), dp(16), dp(12))
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { topMargin = dp(12) }
    }

    val cancel = MaterialButton(
      context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
    ).apply {
      text = context.getString(android.R.string.cancel)
      layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
        marginEnd = dp(8)
      }
      setOnClickListener { sheet.dismiss() }
    }
    val send = MaterialButton(context).apply {
      text = context.getString(R.string.CipherReport__send)
      layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
        marginStart = dp(8)
      }
      setOnClickListener {
        val selected = radioGroup.checkedRadioButtonId.takeIf { it in reasons.indices } ?: 0
        val reason = reasons[selected]
        val text = details.text?.toString()
        sheet.dismiss()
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
    }
    val buttons = LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { topMargin = dp(20); bottomMargin = dp(8) }
      addView(cancel)
      addView(send)
    }

    val content = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(24), 0, dp(24), dp(24))
      addView(handle)
      addView(title)
      addView(message)
      addView(radioGroup)
      addView(details)
      addView(buttons)
    }
    sheet.setContentView(ScrollView(context).apply { addView(content) })
    sheet.show()
  }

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
