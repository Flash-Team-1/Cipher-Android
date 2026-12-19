/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation

import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.database.model.databaseprotos.BodyRangeList
import org.thoughtcrime.securesms.database.model.databaseprotos.BodyRangeList.BodyRange

/**
 * WhatsApp-style text formatting for Cipher (Beta-only composing).
 *
 * Grammar (deliberately small and WhatsApp-shaped, not CommonMark):
 *  - `*bold*`, `_italic_`, `~strikethrough~` — nestable with each other
 *    (`*_both_*`), content may span single newlines but not a blank line.
 *  - `` `inline code` `` and triple-backtick monospace blocks — content is
 *    literal, nothing inside is parsed, escapes are not processed inside.
 *  - Bullet lines: `- item` or `* item` at line start.
 *  - Numbered lines: `1. item` at line start (the typed number is kept).
 *  - Quote lines: `> text` at line start.
 *  - Escapes: `\*`, `\_`, `\~`, `` \` ``, `\\`, and `\-` / `\>` at line
 *    start produce the literal character and suppress formatting.
 *
 * Boundary rules keep ordinary text literal: an opening marker must be at
 * the start or after whitespace/punctuation and must not be followed by
 * whitespace; a closing marker must not be preceded by whitespace and must
 * be followed by the end, whitespace, or punctuation. So `snake_case`,
 * `a*b*c`, and `2 * 3 * 4` never format, and an unmatched marker is text.
 *
 * Conversion on send (chat/groups/business chat): inline markers are
 * stripped and become ordinary [BodyRange] styles merged with any existing
 * Signal formatting, so every receiver — beta, stable, or an older build —
 * renders the result through the original [MessageStyler] path with no
 * render-time parsing and no change to old messages. Bullet/quote markers
 * become same-length glyphs (`• ` / `▎ `) and numbered lines are kept
 * as typed, so they are readable on every client too.
 *
 * Channels store the raw text server-side (no BodyRange column), so there
 * the same parser renders at display time for every viewer instead.
 *
 * This object is pure text processing: callers own the Beta gate
 * (`CipherBackend.cachedBetaOptedIn`, accepted subscribers only).
 */
object CipherMarkdown {

  /** A style span. Coordinates depend on which list of [Parsed] it is in. */
  data class StyleRange(val start: Int, val length: Int, val style: BodyRange.Style)

  /** A marker/prefix span in original-text coordinates (live preview). */
  data class MarkerRange(val start: Int, val length: Int, val kind: Kind) {
    enum class Kind { MARKER, BULLET, NUMBERED, QUOTE }
  }

  data class Parsed(
    /** Text with inline markers stripped and bullet/quote glyphs applied. */
    val convertedText: String,
    /** Style ranges in [convertedText] coordinates (send/render). */
    val convertedRanges: List<StyleRange>,
    /** Style ranges over the content in original coordinates (preview). */
    val previewRanges: List<StyleRange>,
    /** Marker and line-prefix ranges in original coordinates (preview). */
    val previewMarkers: List<MarkerRange>,
    /** Whole quote lines in [convertedText] coordinates (render tint). */
    val convertedQuoteLines: List<IntRange>,
    /** offsetMap[i] = position in [convertedText] of original index i. */
    val offsetMap: IntArray
  ) {
    /** True when conversion changes nothing (no formatting found). */
    val isPlain: Boolean get() = convertedRanges.isEmpty() && previewMarkers.isEmpty()
  }

  data class ConvertedMessage(
    val body: String,
    val mentions: List<Mention>,
    val bodyRanges: BodyRangeList?
  )

  private val ESCAPABLE = setOf('*', '_', '~', '`', '\\', '-', '>')

  fun parse(text: String): Parsed {
    val parser = Parser(text)
    parser.parseRange(0, text.length, allowBlocks = true)
    return parser.finish()
  }

  /**
   * Convert a composed message for sending: strip markers into
   * [BodyRange]s, remap existing Signal ranges (style/link/button) and
   * mention offsets through the offset map, and merge. Existing ranges
   * that collapse to zero length (they covered only a marker) are dropped.
   * Callers must apply the Beta gate before calling this.
   */
  fun convertForSend(body: String, mentions: List<Mention>, existing: BodyRangeList?): ConvertedMessage {
    if (body.isEmpty()) return ConvertedMessage(body, mentions, existing)
    val parsed = parse(body)
    if (parsed.isPlain && parsed.convertedText == body) {
      return ConvertedMessage(body, mentions, existing)
    }

    val map = parsed.offsetMap
    fun remap(start: Int, length: Int): IntRange? {
      val s = map[start.coerceIn(0, body.length)]
      val e = map[(start + length).coerceIn(0, body.length)]
      return if (e > s) s until e else null
    }

    val ranges = mutableListOf<BodyRange>()
    existing?.ranges?.forEach { range ->
      val mapped = remap(range.start, range.length) ?: return@forEach
      ranges += BodyRange(
        start = mapped.first,
        length = mapped.last - mapped.first + 1,
        style = range.style,
        link = range.link,
        button = range.button
      )
    }
    parsed.convertedRanges.forEach { range ->
      val candidate = BodyRange(start = range.start, length = range.length, style = range.style)
      val duplicate = ranges.any {
        it.start == candidate.start && it.length == candidate.length && it.style == candidate.style
      }
      if (!duplicate) ranges += candidate
    }
    ranges.sortWith(compareBy<BodyRange> { it.start }.thenByDescending { it.length })

    val mappedMentions = mentions.mapNotNull { mention ->
      val mapped = remap(mention.start, mention.length) ?: return@mapNotNull null
      Mention(mention.recipientId, mapped.first, mapped.last - mapped.first + 1)
    }

    return ConvertedMessage(
      body = parsed.convertedText,
      mentions = mappedMentions,
      bodyRanges = if (ranges.isEmpty()) null else BodyRangeList(ranges = ranges)
    )
  }

  private class Parser(private val text: String) {
    private val out = StringBuilder(text.length)
    private val offsetMap = IntArray(text.length + 1) { -1 }
    private val convertedRanges = mutableListOf<StyleRange>()
    private val previewRanges = mutableListOf<StyleRange>()
    private val previewMarkers = mutableListOf<MarkerRange>()
    private val convertedQuoteLines = mutableListOf<IntRange>()

    fun finish(): Parsed {
      offsetMap[text.length] = out.length
      // Emission is strictly left-to-right, so every index is assigned;
      // fill defensively to keep the map monotonic no matter what.
      var last = 0
      for (i in offsetMap.indices) {
        if (offsetMap[i] < 0) offsetMap[i] = last else last = offsetMap[i]
      }
      pendingQuotes.forEach { (convertedStart, originalLineEnd) ->
        val convertedEnd = offsetMap[originalLineEnd.coerceIn(0, text.length)]
        if (convertedEnd > convertedStart) {
          convertedQuoteLines += convertedStart until convertedEnd
        }
      }
      return Parsed(
        convertedText = out.toString(),
        convertedRanges = convertedRanges,
        previewRanges = previewRanges,
        previewMarkers = previewMarkers,
        convertedQuoteLines = convertedQuoteLines,
        offsetMap = offsetMap
      )
    }

    private fun emit(originalIndex: Int, char: Char) {
      offsetMap[originalIndex] = out.length
      out.append(char)
    }

    private fun drop(originalIndex: Int) {
      offsetMap[originalIndex] = out.length
    }

    private fun dropRange(start: Int, end: Int) {
      for (i in start until end) drop(i)
    }

    fun parseRange(start: Int, end: Int, allowBlocks: Boolean) {
      var i = start
      while (i < end) {
        val atLineStart = allowBlocks && (i == 0 || text[i - 1] == '\n')
        if (atLineStart) {
          val blockEnd = tryBlockPrefix(i, end)
          if (blockEnd > i) {
            i = blockEnd
            continue
          }
        }

        val char = text[i]
        when {
          char == '\\' && i + 1 < end && text[i + 1] in ESCAPABLE -> {
            // `\-` / `\>` only escape at line start; elsewhere the
            // backslash is ordinary text (e.g. a Windows path).
            val lineStartEscape = text[i + 1] == '-' || text[i + 1] == '>'
            if (!lineStartEscape || i == 0 || text[i - 1] == '\n') {
              drop(i)
              emit(i + 1, text[i + 1])
              i += 2
            } else {
              emit(i, char)
              i++
            }
          }
          char == '`' -> i = tryCode(i, end)
          char == '*' || char == '_' || char == '~' -> {
            val next = tryInlineStyle(i, end)
            if (next > i) {
              i = next
            } else {
              emit(i, char)
              i++
            }
          }
          else -> {
            emit(i, char)
            i++
          }
        }
      }
    }

    /**
     * Bullet / numbered / quote prefix at a line start. Returns the index
     * just past the prefix, or [start] when the line is not a block.
     * Bullet and quote prefixes are replaced by same-length glyphs so
     * offsets after them do not move.
     */
    private fun tryBlockPrefix(start: Int, end: Int): Int {
      var i = start
      while (i < end && (text[i] == ' ' || text[i] == '\t') && i - start < 4) i++
      if (i >= end) return start
      val indent = i - start

      fun emitIndent() {
        for (j in start until i) emit(j, text[j])
      }

      // Bullet: "- " or "* " (a following space, so "*bold*" is not one).
      if ((text[i] == '-' || text[i] == '*') && i + 2 < end &&
        text[i + 1] == ' ' && !text[i + 2].isWhitespace()
      ) {
        emitIndent()
        previewMarkers += MarkerRange(i, 2, MarkerRange.Kind.BULLET)
        emit(i, '•')
        emit(i + 1, ' ')
        return i + 2
      }

      // Quote: "> text" or ">text" — the rest of the line is the quote.
      // The no-space form is common in Arabic announcements.
      if (text[i] == '>' && i + 1 < end && !text[i + 1].isWhitespace() &&
        text[i + 1] != '>'
      ) {
        emitIndent()
        val lineEnd = lineEnd(i, end)
        previewMarkers += MarkerRange(start, lineEnd - start, MarkerRange.Kind.QUOTE)
        val convertedStart = out.length
        emit(i, '▎')
        pendingQuotes += convertedStart to lineEnd
        return i + 1
      }
      if (text[i] == '>' && i + 2 < end && text[i + 1] == ' ' && !text[i + 2].isWhitespace()) {
        emitIndent()
        val lineEnd = lineEnd(i, end)
        previewMarkers += MarkerRange(start, lineEnd - start, MarkerRange.Kind.QUOTE)
        val convertedStart = out.length
        emit(i, '▎')
        emit(i + 1, ' ')
        // Content is parsed by the caller's loop; the converted line
        // end is resolved from the offset map in finish().
        pendingQuotes += convertedStart to lineEnd
        return i + 2
      }

      // Numbered: "1. " .. "999. " — kept exactly as typed.
      if (text[i].isDigit()) {
        var j = i
        while (j < end && text[j].isDigit() && j - i < 3) j++
        if (j > i && j + 2 < end && text[j] == '.' && text[j + 1] == ' ' &&
          !text[j + 2].isWhitespace()
        ) {
          emitIndent()
          previewMarkers += MarkerRange(i, j + 2 - i, MarkerRange.Kind.NUMBERED)
          for (k in i until j + 2) emit(k, text[k])
          return j + 2
        }
      }

      if (indent > 0) return start
      return start
    }

    private val pendingQuotes = mutableListOf<Pair<Int, Int>>()

    private fun lineEnd(from: Int, end: Int): Int {
      var i = from
      while (i < end && text[i] != '\n') i++
      return i
    }

    /** Inline `code` or triple-backtick block. Returns next index. */
    private fun tryCode(start: Int, end: Int): Int {
      val triple = start + 2 < end && text[start + 1] == '`' && text[start + 2] == '`'
      if (triple) {
        val close = text.indexOf("```", start + 3)
        if (close < 0 || close + 3 > end || close == start + 3) {
          emit(start, '`')
          return start + 1
        }
        var contentStart = start + 3
        var contentEnd = close
        // Block form: ```\ncode\n``` — drop one surrounding newline each.
        if (contentStart < contentEnd && text[contentStart] == '\n') contentStart++
        if (contentEnd > contentStart && text[contentEnd - 1] == '\n') contentEnd--
        if (contentStart >= contentEnd) {
          emit(start, '`')
          return start + 1
        }
        previewMarkers += MarkerRange(start, 3, MarkerRange.Kind.MARKER)
        previewMarkers += MarkerRange(close, 3, MarkerRange.Kind.MARKER)
        previewRanges += StyleRange(contentStart, contentEnd - contentStart, BodyRange.Style.MONOSPACE)
        dropRange(start, contentStart)
        val convertedStart = out.length
        for (k in contentStart until contentEnd) emit(k, text[k])
        convertedRanges += StyleRange(convertedStart, out.length - convertedStart, BodyRange.Style.MONOSPACE)
        dropRange(contentEnd, close + 3)
        return close + 3
      }

      // Inline code: same line, non-empty, not all whitespace.
      var close = start + 1
      while (close < end && text[close] != '`' && text[close] != '\n') close++
      if (close >= end || text[close] != '`' || close == start + 1 ||
        text.substring(start + 1, close).isBlank()
      ) {
        emit(start, '`')
        return start + 1
      }
      previewMarkers += MarkerRange(start, 1, MarkerRange.Kind.MARKER)
      previewMarkers += MarkerRange(close, 1, MarkerRange.Kind.MARKER)
      previewRanges += StyleRange(start + 1, close - start - 1, BodyRange.Style.MONOSPACE)
      drop(start)
      val convertedStart = out.length
      for (k in start + 1 until close) emit(k, text[k])
      convertedRanges += StyleRange(convertedStart, out.length - convertedStart, BodyRange.Style.MONOSPACE)
      drop(close)
      return close + 1
    }

    /** `*bold*` / `_italic_` / `~strikethrough~`. Returns next index or [start]. */
    private fun tryInlineStyle(start: Int, end: Int): Int {
      val marker = text[start]
      // **bold** double-star form, common in official announcements.
      val markerLength = if (marker == '*' && start + 1 < end &&
        text[start + 1] == '*') 2 else 1
      if (start + markerLength >= end ||
        text[start + markerLength].isWhitespace() ||
        text[start + markerLength] == marker) return start
      if (start > 0 && (text[start - 1].isLetterOrDigit() || text[start - 1] == marker)) return start

      val close = findClosing(marker, start + markerLength, end, markerLength)
      if (close < 0) return start

      val style = when (marker) {
        '*' -> BodyRange.Style.BOLD
        '_' -> BodyRange.Style.ITALIC
        else -> BodyRange.Style.STRIKETHROUGH
      }
      previewMarkers += MarkerRange(start, markerLength, MarkerRange.Kind.MARKER)
      previewMarkers += MarkerRange(close, markerLength, MarkerRange.Kind.MARKER)
      previewRanges += StyleRange(
        start + markerLength, close - start - markerLength, style)
      dropRange(start, start + markerLength)
      val convertedStart = out.length
      parseRange(start + markerLength, close, allowBlocks = false)
      if (out.length > convertedStart) {
        convertedRanges += StyleRange(convertedStart, out.length - convertedStart, style)
      }
      dropRange(close, close + markerLength)
      return close + markerLength
    }

    /**
     * First valid closing marker at/after [from]: content non-empty and
     * not ending in whitespace, closing followed by end/whitespace/
     * punctuation. Escaped markers and code spans are skipped, and a
     * blank line ends the search (formatting does not cross paragraphs).
     */
    private fun findClosing(marker: Char, from: Int, end: Int, markerLength: Int = 1): Int {
      var i = from
      while (i < end) {
        val char = text[i]
        when {
          char == '\\' && i + 1 < end && text[i + 1] in ESCAPABLE -> i += 2
          char == '`' -> {
            val triple = i + 2 < end && text[i + 1] == '`' && text[i + 2] == '`'
            val close = if (triple) text.indexOf("```", i + 3) else text.indexOf('`', i + 1)
            // An unmatched backtick is literal text, not a barrier.
            i = if (close < 0 || close >= end) i + 1 else close + if (triple) 3 else 1
          }
          char == '\n' && i + 1 < end && text[i + 1] == '\n' -> return -1
          char == marker -> {
            val doubleOk = markerLength == 1 ||
              (i + 1 < end && text[i + 1] == marker)
            val contentOk = i > from && !text[i - 1].isWhitespace()
            val afterIndex = i + markerLength
            val afterOk = afterIndex >= end ||
              !text[afterIndex].isLetterOrDigit()
            if (doubleOk && contentOk && afterOk) return i
            i++
          }
          else -> i++
        }
      }
      return -1
    }
  }
}
