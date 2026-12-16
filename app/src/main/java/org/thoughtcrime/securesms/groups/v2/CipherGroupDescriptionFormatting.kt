/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.groups.v2

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.InputFilter
import android.text.Layout
import android.text.Spannable
import android.text.Spanned
import android.text.TextPaint
import android.text.style.BulletSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import android.text.style.UnderlineSpan
import org.json.JSONArray
import org.json.JSONObject

/**
 * Group description formatting stored on the Cipher server as JSON ranges
 * in Unicode code-point offsets (letters, spaces and emoji all count),
 * matching Postgres char_length on the server. The editor works with
 * Android spans; this converts between spans and the stored ranges so
 * formatting round-trips through edit, preview and the bottom sheet.
 */
object CipherGroupDescriptionFormatting {

  const val MAX_DESCRIPTION_CHARACTERS = 2048
  const val MAX_GROUP_NAME_CHARACTERS = 100

  /** Marker spans so list items survive the editor round-trip. */
  class CipherBulletSpan : BulletSpan(56)
  class CipherNumberedSpan(private val number: Int) : LeadingMarginSpan {
    override fun getLeadingMargin(first: Boolean): Int = 84
    override fun drawLeadingMargin(
      canvas: Canvas, paint: Paint, x: Int, dir: Int,
      top: Int, baseline: Int, bottom: Int,
      text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout
    ) {
      if (first) {
        val label = "$number."
        val width = paint.measureText(label)
        canvas.drawText(label, x + dir * (84 - width - 14), baseline.toFloat(), paint)
      }
    }
  }
  class CipherLinkSpan(url: String) : URLSpan(url)

  @JvmStatic

  fun codePointCount(text: CharSequence): Int =
    Character.codePointCount(text, 0, text.length)

  /** Input filter counting code points, so emoji count like the server. */
  @JvmStatic
  fun codePointLimitFilter(max: Int): InputFilter = InputFilter { source, start, end, dest, dstart, dend ->
    val destCount = codePointCount(dest) - codePointCount(dest.subSequence(dstart, dend))
    val sourceCount = Character.codePointCount(source, start, end)
    if (destCount + sourceCount <= max) {
      null
    } else {
      val keep = (max - destCount).coerceAtLeast(0)
      if (keep == 0) {
        ""
      } else {
        val keepEnd = Character.offsetByCodePoints(source, start, keep)
        source.subSequence(start, keepEnd)
      }
    }
  }

  private fun utf16Offset(text: CharSequence, codePoints: Int): Int =
    Character.offsetByCodePoints(text, 0, codePoints.coerceIn(0, codePointCount(text)))

  private fun codePointOffset(text: CharSequence, utf16: Int): Int =
    Character.codePointCount(text, 0, utf16.coerceIn(0, text.length))

  /** Apply stored ranges to [spannable] (its text must be the description). */
  @JvmStatic
  fun applyRanges(spannable: Spannable, formattingJson: String?, linkColor: Int) {
    val ranges = parse(formattingJson)
    val text = spannable.toString()
    var numberedIndex = 0
    for (range in ranges.sortedBy { it.start }) {
      val start = utf16Offset(text, range.start)
      val end = utf16Offset(text, range.start + range.length)
      if (start >= end) continue
      val span: Any = when (range.type) {
        "bold" -> StyleSpan(Typeface.BOLD)
        "italic" -> StyleSpan(Typeface.ITALIC)
        "strike" -> StrikethroughSpan()
        "mono" -> TypefaceSpan("monospace")
        "link" -> CipherLinkSpan(range.url ?: continue)
        "bullet" -> CipherBulletSpan()
        "numbered" -> CipherNumberedSpan(++numberedIndex)
        else -> continue
      }
      spannable.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      if (range.type == "link") {
        spannable.setSpan(ForegroundColorSpan(linkColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        spannable.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }
    }
    // Plain URLs typed/pasted into the description are tappable too,
    // unless an explicit link range already covers them.
    val linked = spannable.getSpans(0, spannable.length, CipherLinkSpan::class.java)
      .map { spannable.getSpanStart(it) to spannable.getSpanEnd(it) }
    for (match in URL_REGEX.findAll(text)) {
      var end = match.range.last + 1
      while (end > match.range.first && text[end - 1] in ".,;:!?)]}\"'") end--
      val start = match.range.first
      if (end <= start || linked.any { start < it.second && end > it.first }) continue
      val raw = text.substring(start, end)
      val url = if (raw.startsWith("www.")) "https://$raw" else raw
      spannable.setSpan(CipherLinkSpan(url), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      spannable.setSpan(ForegroundColorSpan(linkColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      spannable.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
  }

  private val URL_REGEX = Regex("(?i)\\b(?:https?://|www\\.)[^\\s<>]+")

  /** Extract editor spans back into stored JSON ranges. */
  @JvmStatic
  fun extractRanges(editable: Editable): String {
    val text = editable.toString()
    val out = JSONArray()
    fun add(type: String, span: Any, url: String? = null) {
      val start = editable.getSpanStart(span)
      val end = editable.getSpanEnd(span)
      if (start < 0 || end <= start) return
      val obj = JSONObject()
        .put("type", type)
        .put("start", codePointOffset(text, start))
        .put("length", codePointOffset(text, end) - codePointOffset(text, start))
      if (url != null) obj.put("url", url)
      out.put(obj)
    }
    for (span in editable.getSpans(0, editable.length, StyleSpan::class.java)) {
      when (span.style) {
        Typeface.BOLD -> add("bold", span)
        Typeface.ITALIC -> add("italic", span)
        Typeface.BOLD_ITALIC -> { add("bold", span); add("italic", span) }
      }
    }
    for (span in editable.getSpans(0, editable.length, StrikethroughSpan::class.java)) add("strike", span)
    for (span in editable.getSpans(0, editable.length, TypefaceSpan::class.java)) {
      if (span.family == "monospace") add("mono", span)
    }
    for (span in editable.getSpans(0, editable.length, CipherLinkSpan::class.java)) add("link", span, span.url)
    for (span in editable.getSpans(0, editable.length, CipherBulletSpan::class.java)) add("bullet", span)
    for (span in editable.getSpans(0, editable.length, CipherNumberedSpan::class.java)) add("numbered", span)
    return out.toString()
  }

  data class Range(val type: String, val start: Int, val length: Int, val url: String?)

  @JvmStatic

  fun parse(formattingJson: String?): List<Range> {
    if (formattingJson.isNullOrBlank() || formattingJson == "[]") return emptyList()
    return runCatching {
      val array = JSONArray(formattingJson)
      (0 until array.length()).mapNotNull { i ->
        val obj = array.optJSONObject(i) ?: return@mapNotNull null
        val type = obj.optString("type")
        val start = obj.optInt("start", -1)
        val length = obj.optInt("length", 0)
        if (type.isBlank() || start < 0 || length <= 0) null
        else Range(type, start, length, obj.optString("url").takeIf { it.isNotBlank() })
      }
    }.getOrDefault(emptyList())
  }
}
