/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation

/**
 * Finds Cipher group/channel invite links inside message text so the
 * bubble can render a rich invite card instead of the raw link.
 *
 * Recognised forms (exactly the links the app itself shares):
 *  - Group:   cipher://group/#<base64url invite payload>, plus the
 *             legacy pre-rename group host over https/sgnl, which is
 *             normalised to the cipher:// form.
 *  - Channel: cipher://channel/<channel uuid>
 *             (cipher://channel/@<handle> is accepted as well; the
 *             preview RPC resolves either)
 *
 * Pure text logic, no Android dependencies, so it is unit-testable.
 * A malformed/truncated invite still matches (short payload floor) so
 * it renders an expired/error card rather than leaking raw link text.
 */
object CipherInviteLink {

  enum class Kind { GROUP, CHANNEL }

  data class Match(
    val kind: Kind,
    /** Start offset in the searched text (inclusive). */
    val start: Int,
    /** End offset in the searched text (exclusive). */
    val end: Int,
    /** Normalised link: cipher://group/#... or cipher://channel/... */
    val url: String,
    /** Channel uuid or @handle for [Kind.CHANNEL], null for groups. */
    val channelRef: String?
  )

  // The lookbehind keeps a link glued to a word character (e.g. inside
  // another URL's path) from matching. The payload charset excludes
  // sentence punctuation, so a trailing full stop stays ordinary text.
  private val PATTERN = Regex(
    "(?<![A-Za-z0-9])(?:(cipher://group/#|https://signal\\.group/#|sgnl://signal\\.group/#)([A-Za-z0-9_-]{10,}={0,2})|(cipher://channel/)(@?[A-Za-z0-9][A-Za-z0-9_-]{2,63}))",
    RegexOption.IGNORE_CASE
  )

  @JvmStatic
  fun findAll(text: CharSequence?): List<Match> {
    if (text.isNullOrEmpty()) return emptyList()
    val string = text.toString()
    // Cheap gate: the vast majority of messages contain no invite.
    if (!string.contains("cipher://", ignoreCase = true) &&
      !string.contains("signal.group", ignoreCase = true)
    ) {
      return emptyList()
    }
    return PATTERN.findAll(string).map { match ->
      val groupPayload = match.groupValues[2]
      if (groupPayload.isNotEmpty()) {
        Match(
          kind = Kind.GROUP,
          start = match.range.first,
          end = match.range.last + 1,
          url = "cipher://group/#$groupPayload",
          channelRef = null
        )
      } else {
        val ref = match.groupValues[4]
        Match(
          kind = Kind.CHANNEL,
          start = match.range.first,
          end = match.range.last + 1,
          url = "cipher://channel/$ref",
          channelRef = ref
        )
      }
    }.toList()
  }

  @JvmStatic
  fun containsInvite(text: CharSequence?): Boolean = findAll(text).isNotEmpty()

  /**
   * [text] with every invite link removed and the leftover whitespace
   * tidied (blank lines left behind by a link on its own line collapse
   * away). Returns the cleaned text plus the matches that were removed,
   * in order. Used by Compose surfaces (channel posts); the chat bubble
   * strips spans in place instead so formatting/mention offsets survive.
   */
  @JvmStatic
  fun strip(text: String): Pair<String, List<Match>> {
    val matches = findAll(text)
    if (matches.isEmpty()) return text to matches
    val builder = StringBuilder(text)
    for (match in matches.asReversed()) {
      builder.delete(match.start, match.end)
    }
    val cleaned = builder.toString()
      .replace(Regex("[ \\t]+\\n"), "\n")
      .replace(Regex("\\n[ \\t]+"), "\n")
      .replace(Regex("\\n{3,}"), "\n\n")
      .trim()
    return cleaned to matches
  }
}
