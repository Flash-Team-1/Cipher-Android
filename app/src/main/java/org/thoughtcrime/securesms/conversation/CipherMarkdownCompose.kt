/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import org.thoughtcrime.securesms.database.model.databaseprotos.BodyRangeList.BodyRange

/**
 * Compose rendering for [CipherMarkdown], used by Channels (whose posts
 * store raw text server-side) and any other Compose surface.
 *
 * [cipherMarkdownRendered] is for received/displayed text and is applied
 * for every viewer, beta or not, so a beta author's formatting is readable
 * by everyone. [CipherMarkdownPreviewTransformation] is the composing
 * live preview and must only be installed behind the accepted-beta gate.
 */

fun cipherMarkdownRendered(text: String): AnnotatedString {
  val parsed = CipherMarkdown.parse(text)
  if (parsed.isPlain) return AnnotatedString(text)
  return buildAnnotatedString {
    append(parsed.convertedText)
    parsed.convertedRanges.forEach { range ->
      addStyle(range.style.toSpanStyle(), range.start, range.start + range.length)
    }
    parsed.convertedQuoteLines.forEach { line ->
      addStyle(
        SpanStyle(background = Color(0x22888888)),
        line.first,
        line.last + 1
      )
    }
  }
}

/**
 * Live preview while typing: markers stay visible (dimmed), content is
 * styled, text and cursor offsets are untouched (identity mapping).
 */
object CipherMarkdownPreviewTransformation : VisualTransformation {
  override fun filter(text: AnnotatedString): TransformedText {
    val parsed = CipherMarkdown.parse(text.text)
    if (parsed.isPlain) return TransformedText(text, OffsetMapping.Identity)
    val styled = buildAnnotatedString {
      append(text.text)
      parsed.previewRanges.forEach { range ->
        addStyle(range.style.toSpanStyle(), range.start, range.start + range.length)
      }
      parsed.previewMarkers.forEach { marker ->
        val style = when (marker.kind) {
          CipherMarkdown.MarkerRange.Kind.QUOTE -> SpanStyle(background = Color(0x22888888))
          CipherMarkdown.MarkerRange.Kind.BULLET,
          CipherMarkdown.MarkerRange.Kind.NUMBERED -> SpanStyle(fontWeight = FontWeight.Bold)
          CipherMarkdown.MarkerRange.Kind.MARKER -> SpanStyle(color = Color.Gray)
        }
        addStyle(style, marker.start, marker.start + marker.length)
      }
    }
    return TransformedText(styled, OffsetMapping.Identity)
  }
}

private fun BodyRange.Style.toSpanStyle(): SpanStyle = when (this) {
  BodyRange.Style.BOLD -> SpanStyle(fontWeight = FontWeight.Bold)
  BodyRange.Style.ITALIC -> SpanStyle(fontStyle = FontStyle.Italic)
  BodyRange.Style.STRIKETHROUGH -> SpanStyle(textDecoration = TextDecoration.LineThrough)
  BodyRange.Style.MONOSPACE -> SpanStyle(fontFamily = FontFamily.Monospace)
  else -> SpanStyle()
}
