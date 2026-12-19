/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.Spanned
import android.text.TextPaint
import android.text.TextWatcher
import android.text.style.CharacterStyle
import android.text.style.UpdateAppearance
import org.thoughtcrime.securesms.conversation.CipherMarkdown
import org.thoughtcrime.securesms.database.model.databaseprotos.BodyRangeList.BodyRange
import org.thoughtcrime.securesms.supabase.CipherBackend

/**
 * Live preview for WhatsApp-style formatting while typing in [ComposeText]
 * (shared by 1:1 chat, groups, and business chat/quick replies).
 *
 * Beta-only: preview spans are applied only for admin-accepted beta
 * subscribers ([CipherBackend.formattingVisible]); everyone else's
 * composer is byte-for-byte the original Signal behaviour. The check runs
 * on every change (cached briefly) so acceptance/removal or an account
 * switch takes effect without recreating the composer, and any preview
 * spans are stripped the moment the gate closes.
 *
 * Preview spans are custom [CharacterStyle]s, deliberately NOT
 * StyleSpan/StrikethroughSpan/TypefaceSpan: [org.thoughtcrime.securesms
 * .conversation.MessageStyler.getStyling] only recognises those, so
 * preview spans can never leak into drafts or sent BodyRanges. Markers
 * stay visible (dimmed), exactly like WhatsApp; conversion to BodyRanges
 * happens once, on send.
 */
class ComposeTextMarkdownWatcher(private val context: Context) : TextWatcher {

  private var gateCheckedAt = 0L
  private var gateOpen = false

  override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

  override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

  override fun afterTextChanged(s: Editable) {
    // Remove the previous preview first, whatever the gate says now.
    s.getSpans(0, s.length, CipherMarkdownPreviewSpan::class.java)
      .forEach { s.removeSpan(it) }

    if (s.isEmpty() || !isGateOpen()) return

    val parsed = CipherMarkdown.parse(s.toString())
    if (parsed.isPlain) return

    parsed.previewRanges.forEach { range ->
      val span: CharacterStyle = when (range.style) {
        BodyRange.Style.BOLD -> PreviewBoldSpan()
        BodyRange.Style.ITALIC -> PreviewItalicSpan()
        BodyRange.Style.STRIKETHROUGH -> PreviewStrikethroughSpan()
        BodyRange.Style.MONOSPACE -> PreviewMonospaceSpan()
        else -> return@forEach
      }
      s.setSpan(span, range.start, range.start + range.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    parsed.previewMarkers.forEach { marker ->
      val span: CharacterStyle = when (marker.kind) {
        CipherMarkdown.MarkerRange.Kind.QUOTE -> PreviewQuoteSpan()
        CipherMarkdown.MarkerRange.Kind.BULLET,
        CipherMarkdown.MarkerRange.Kind.NUMBERED -> PreviewBoldSpan()
        CipherMarkdown.MarkerRange.Kind.MARKER -> PreviewMarkerSpan()
      }
      s.setSpan(span, marker.start, marker.start + marker.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
  }

  private fun isGateOpen(): Boolean {
    val now = System.currentTimeMillis()
    if (now - gateCheckedAt > GATE_CACHE_MS) {
      gateCheckedAt = now
      gateOpen = runCatching { CipherBackend.formattingVisible(context) }.getOrDefault(false)
    }
    return gateOpen
  }

  private companion object {
    const val GATE_CACHE_MS = 1_000L
  }
}

/** Marker interface so preview spans can be found and removed as a set. */
interface CipherMarkdownPreviewSpan

private class PreviewBoldSpan : CharacterStyle(), UpdateAppearance, CipherMarkdownPreviewSpan {
  override fun updateDrawState(tp: TextPaint) {
    tp.typeface = Typeface.create(tp.typeface, Typeface.BOLD)
  }
}

private class PreviewItalicSpan : CharacterStyle(), UpdateAppearance, CipherMarkdownPreviewSpan {
  override fun updateDrawState(tp: TextPaint) {
    tp.textSkewX = -0.25f
  }
}

private class PreviewStrikethroughSpan : CharacterStyle(), UpdateAppearance, CipherMarkdownPreviewSpan {
  override fun updateDrawState(tp: TextPaint) {
    tp.flags = tp.flags or Paint.STRIKE_THRU_TEXT_FLAG
  }
}

private class PreviewMonospaceSpan : CharacterStyle(), UpdateAppearance, CipherMarkdownPreviewSpan {
  override fun updateDrawState(tp: TextPaint) {
    tp.typeface = Typeface.MONOSPACE
  }
}

/** Dimmed formatting markers, still visible and editable. */
private class PreviewMarkerSpan : CharacterStyle(), UpdateAppearance, CipherMarkdownPreviewSpan {
  override fun updateDrawState(tp: TextPaint) {
    tp.color = Color.GRAY
  }
}

/** Translucent tint behind a quote line; works on light and dark themes. */
private class PreviewQuoteSpan : CharacterStyle(), UpdateAppearance, CipherMarkdownPreviewSpan {
  override fun updateDrawState(tp: TextPaint) {
    tp.bgColor = QUOTE_TINT
  }

  private companion object {
    const val QUOTE_TINT = 0x22888888
  }
}
