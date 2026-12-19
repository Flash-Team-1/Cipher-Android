/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.supabase.business

import android.text.SpannableString
import android.text.Spanned
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import org.thoughtcrime.securesms.conversation.MessageStyler
import org.thoughtcrime.securesms.database.model.databaseprotos.BodyRangeList
import org.thoughtcrime.securesms.database.model.databaseprotos.BodyRangeList.BodyRange

/**
 * WhatsApp-style text formatting for Cipher Business surfaces only
 * (quick replies, welcome/away, order messages, profile/catalog
 * descriptions). This branch has no general WhatsApp-syntax parser —
 * main Cipher formatting is the original selection-menu styling
 * ([MessageStyler] / [BodyRange]) — so this small parser converts the
 * syntax into exactly those original [BodyRange] styles. Receivers on
 * any build render through the original `MessageStyler.style` path;
 * nothing here invents a new message type or screen.
 *
 * Grammar: `*bold*`, `_italic_`, `~strikethrough~` (nestable, e.g.
 * `*_both_*`), `` `monospace` `` and ` ```monospace block``` `
 * (content literal), bullet lines `- item` / `* item`, numbered lines
 * kept as typed, quote lines `> text`. Bullet/quote markers become
 * same-length glyphs (`• ` / `▎ `) so they read correctly on every
 * client with no new BodyRange type. Escapes `\* \_ \~ \` \\` anywhere
 * and `\-` / `\>` at line start produce the literal character.
 * Boundary rules keep ordinary text literal: an opening marker must
 * follow start/whitespace/punctuation and not be followed by
 * whitespace, a closing marker must not follow whitespace or precede
 * a letter/digit — so `snake_case`, `a*b*c`, `2 * 3 * 4`,
 * `**double**` and unmatched markers stay text. A style may span a
 * single newline, never a blank line.
 */
object CipherBusinessFormatting {

  data class Parsed(val text: String, val ranges: BodyRangeList?)

  /** Parse [raw] into clean text plus original [BodyRange] styles. */
  fun parse(raw: String): Parsed {
    if (raw.isEmpty()) return Parsed(raw, null)
    val out = StringBuilder(raw.length)
    val ranges = mutableListOf<BodyRange>()
    parseInto(raw, 0, raw.length, out, ranges)
    return Parsed(
      text = out.toString(),
      ranges = if (ranges.isEmpty()) null else BodyRangeList(ranges = ranges)
    )
  }

  /**
   * Styled text for the original composer: markers are stripped and
   * the original [MessageStyler] spans applied, so the composer shows
   * a live preview and `ComposeText.getStyling()` turns the spans back
   * into [BodyRange]s on send (drafts keep them too). Spans are
   * EXCLUSIVE_EXCLUSIVE so typing after an inserted quick reply does
   * not grow its last style.
   */
  fun spannable(raw: String): SpannableString {
    val parsed = parse(raw)
    val spannable = SpannableString(parsed.text)
    parsed.ranges?.ranges?.forEach { range ->
      val span: Any? = when (range.style) {
        BodyRange.Style.BOLD -> MessageStyler.boldStyle()
        BodyRange.Style.ITALIC -> MessageStyler.italicStyle()
        BodyRange.Style.STRIKETHROUGH -> MessageStyler.strikethroughStyle()
        BodyRange.Style.MONOSPACE -> MessageStyler.monoStyle()
        else -> null
      }
      if (span != null && range.length > 0) {
        spannable.setSpan(
          span,
          range.start,
          (range.start + range.length).coerceAtMost(spannable.length),
          Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
      }
    }
    return spannable
  }

  /** Formatted text for Compose surfaces (profile/catalog rows). */
  fun annotated(raw: String): AnnotatedString {
    val parsed = parse(raw)
    val ranges = parsed.ranges?.ranges.orEmpty()
    if (ranges.isEmpty()) return AnnotatedString(parsed.text)
    return buildAnnotatedString {
      append(parsed.text)
      ranges.forEach { range ->
        val style = when (range.style) {
          BodyRange.Style.BOLD -> SpanStyle(fontWeight = FontWeight.Bold)
          BodyRange.Style.ITALIC -> SpanStyle(fontStyle = FontStyle.Italic)
          BodyRange.Style.STRIKETHROUGH -> SpanStyle(textDecoration = TextDecoration.LineThrough)
          BodyRange.Style.MONOSPACE -> SpanStyle(fontFamily = FontFamily.Monospace)
          else -> null
        }
        if (style != null && range.length > 0) {
          addStyle(
            style,
            range.start,
            (range.start + range.length).coerceAtMost(parsed.text.length)
          )
        }
      }
    }
  }

  /** Join already-built parts (plain + formatted) with [separator]. */
  fun joinAnnotated(parts: List<AnnotatedString>, separator: String): AnnotatedString {
    val nonEmpty = parts.filter { it.text.isNotBlank() }
    if (nonEmpty.isEmpty()) return AnnotatedString("")
    return buildAnnotatedString {
      nonEmpty.forEachIndexed { index, part ->
        if (index > 0) append(separator)
        append(part)
      }
    }
  }

  /** Escape formatting markers in a literal value (e.g. product name). */
  fun escapeLiteral(value: String): String = buildString(value.length) {
    for (c in value.trim()) {
      if (c == '*' || c == '_' || c == '~' || c == '`' || c == '\\') append('\\')
      append(if (c == '\n' || c == '\r') ' ' else c)
    }
  }

  // ------------------------------------------------------------- parser

  private fun parseInto(
    raw: String,
    start: Int,
    end: Int,
    out: StringBuilder,
    ranges: MutableList<BodyRange>
  ) {
    var i = start
    while (i < end) {
      val c = raw[i]
      val atLineStart = i == 0 || raw[i - 1] == '\n'

      // Escape: \* \_ \~ \` \\ anywhere, \- \> at line start.
      if (c == '\\' && i + 1 < end && isEscapable(raw[i + 1], atLineStart)) {
        out.append(raw[i + 1])
        i += 2
        continue
      }

      // Bullet / quote line prefixes -> same-length glyphs.
      if (atLineStart && i + 2 < end && raw[i + 1] == ' ' && !raw[i + 2].isWhitespace() &&
        (c == '-' || c == '*' || c == '>')
      ) {
        out.append(if (c == '>') "▎ " else "• ")
        i += 2
        continue
      }

      // Monospace block ```...``` (content literal).
      if (c == '`' && raw.startsWith("```", i) && i + 3 <= end) {
        val close = raw.indexOf("```", i + 3)
        if (close > i + 3 && close + 3 <= end) {
          var contentStart = i + 3
          var contentEnd = close
          if (contentStart < contentEnd && raw[contentStart] == '\n') contentStart++
          if (contentEnd > contentStart && raw[contentEnd - 1] == '\n') contentEnd--
          if (contentEnd > contentStart) {
            val rangeStart = out.length
            out.append(raw, contentStart, contentEnd)
            ranges += BodyRange(
              start = rangeStart,
              length = out.length - rangeStart,
              style = BodyRange.Style.MONOSPACE
            )
            i = close + 3
            continue
          }
        }
      }

      // Inline monospace `...` (content literal, single line).
      if (c == '`' && canOpen(raw, i, end)) {
        val close = findCodeClose(raw, i + 1, end)
        if (close > i + 1) {
          val rangeStart = out.length
          out.append(raw, i + 1, close)
          ranges += BodyRange(
            start = rangeStart,
            length = out.length - rangeStart,
            style = BodyRange.Style.MONOSPACE
          )
          i = close + 1
          continue
        }
      }

      // Inline styles *bold* _italic_ ~strikethrough~ (nestable).
      val style = when (c) {
        '*' -> BodyRange.Style.BOLD
        '_' -> BodyRange.Style.ITALIC
        '~' -> BodyRange.Style.STRIKETHROUGH
        else -> null
      }
      if (style != null) {
        // **double** / __ / ~~ stay literal.
        if (i + 1 < end && raw[i + 1] == c) {
          out.append(c).append(c)
          i += 2
          continue
        }
        if (canOpen(raw, i, end)) {
          val close = findStyleClose(raw, i, end)
          if (close > i + 1) {
            val rangeStart = out.length
            parseInto(raw, i + 1, close, out, ranges)
            if (out.length > rangeStart) {
              ranges += BodyRange(
                start = rangeStart,
                length = out.length - rangeStart,
                style = style
              )
            }
            i = close + 1
            continue
          }
        }
      }

      out.append(c)
      i++
    }
  }

  private fun isEscapable(c: Char, atLineStart: Boolean): Boolean =
    c == '*' || c == '_' || c == '~' || c == '`' || c == '\\' ||
      (atLineStart && (c == '-' || c == '>'))

  /** Opening marker: after start/whitespace/punctuation, before non-space. */
  private fun canOpen(raw: String, i: Int, end: Int): Boolean {
    if (i + 1 >= end || raw[i + 1].isWhitespace()) return false
    if (i == 0) return true
    val prev = raw[i - 1]
    // '_' only blocks another '_' (snake_case / nesting like _*both*_);
    // other markers may open right after an opening marker.
    return prev.isWhitespace() || (!prev.isLetterOrDigit() && !(prev == '_' && raw[i] == '_'))
  }

  /** Closing marker: after non-space, before end/whitespace/punctuation. */
  private fun canClose(raw: String, i: Int, end: Int): Boolean {
    if (i == 0 || raw[i - 1].isWhitespace()) return false
    if (i + 1 >= end) return true
    val next = raw[i + 1]
    return !next.isLetterOrDigit() && !(next == '_' && raw[i] == '_')
  }

  private fun findCodeClose(raw: String, from: Int, end: Int): Int {
    var i = from
    while (i < end) {
      val c = raw[i]
      if (c == '\n') return -1
      if (c == '`' && canClose(raw, i, end)) return i
      i++
    }
    return -1
  }

  /**
   * Find the closing marker for the style opened at [open], skipping
   * escapes, code spans and properly nested other styles. Returns -1
   * when unmatched or when a blank line intervenes.
   */
  private fun findStyleClose(raw: String, open: Int, end: Int): Int {
    val marker = raw[open]
    var i = open + 1
    while (i < end) {
      val c = raw[i]
      if (c == '\\' && i + 1 < end && isEscapable(raw[i + 1], i == 0 || raw[i - 1] == '\n')) {
        i += 2
        continue
      }
      if (c == '\n' && i + 1 < end && raw[i + 1] == '\n') return -1
      if (c == '`') {
        // Skip a code span/block so markers inside stay literal.
        if (raw.startsWith("```", i)) {
          val close = raw.indexOf("```", i + 3)
          if (close >= 0 && close + 3 <= end) {
            i = close + 3
            continue
          }
        } else if (canOpen(raw, i, end)) {
          val close = findCodeClose(raw, i + 1, end)
          if (close > i) {
            i = close + 1
            continue
          }
        }
      }
      if ((c == '*' || c == '_' || c == '~') && c != marker &&
        !(i + 1 < end && raw[i + 1] == c) && canOpen(raw, i, end)
      ) {
        // Skip a nested style so its content cannot close this one.
        val nestedClose = findStyleClose(raw, i, end)
        if (nestedClose > i) {
          i = nestedClose + 1
          continue
        }
      }
      if (c == marker) {
        if (i + 1 < end && raw[i + 1] == c) {
          i += 2
          continue
        }
        if (canClose(raw, i, end)) return i
      }
      i++
    }
    return -1
  }
}
