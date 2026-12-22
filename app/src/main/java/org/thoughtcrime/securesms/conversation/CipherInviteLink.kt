/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation

/**
 * Finds Cipher app links inside message text so every surface can
 * render a rich preview card (or a short label where a card cannot
 * fit: quote, chat list, notification) instead of the raw link.
 *
 * Recognised forms (exactly the links the app itself shares, plus the
 * live HTTPS deep-link domain flash.deltadev.me, whose site routes
 * /group, /u and /channel into the app):
 *  - Group:   cipher://group/#<base64url invite payload>,
 *             https://flash.deltadev.me/group/#<payload>, and the
 *             legacy pre-rename group host over https/sgnl. All are
 *             normalised to the cipher:// form.
 *  - Channel: cipher://channel/<channel uuid|@handle>,
 *             https://flash.deltadev.me/channel/<uuid|@handle>
 *  - User:    cipher://u/<username>,
 *             https://flash.deltadev.me/u/<username> and
 *             https://flash.deltadev.me/profile/<username>
 *             (normalised to cipher://u/<username>; cipher://profile
 *             with no username stays the original own-profile deep
 *             link and never matches here)
 *  - Sticker pack: cipher://addstickers/#pack_id=<id>&pack_key=<key>
 *             plus the legacy sgnl:// and https://signal.art forms,
 *             normalised to the cipher:// form.
 *
 * External (non-Cipher) links never match and keep the original
 * link preview.
 *
 * Pure text logic, no Android dependencies, so it is unit-testable.
 * A malformed/truncated invite still matches (short payload floor) so
 * it renders an expired/error card rather than leaking raw link text.
 */
object CipherInviteLink {

  enum class Kind { GROUP, CHANNEL, USER, STICKER }

  data class Match(
    val kind: Kind,
    /** Start offset in the searched text (inclusive). */
    val start: Int,
    /** End offset in the searched text (exclusive). */
    val end: Int,
    /** Normalised link: cipher://group/#..., cipher://channel/...,
     *  cipher://u/... or cipher://addstickers/#... */
    val url: String,
    /** Channel uuid or @handle for [Kind.CHANNEL], null otherwise. */
    val channelRef: String?,
    /** Username for [Kind.USER], pack id for [Kind.STICKER],
     *  same as [channelRef] for [Kind.CHANNEL], null for groups. */
    val ref: String? = channelRef,
    /** Sticker pack share key for [Kind.STICKER], null otherwise. */
    val packKey: String? = null
  )

  // The lookbehind keeps a link glued to a word character (e.g. inside
  // another URL's path) from matching. The payload charsets exclude
  // sentence punctuation, so a trailing full stop stays ordinary text
  // (usernames may contain dots, so a trailing dot is trimmed in code).
  private val PATTERN = Regex(
    "(?<![A-Za-z0-9])(?:" +
      "(?:cipher://group/#|https://signal\\.group/#|sgnl://signal\\.group/#|" +
      "https://flash\\.deltadev\\.me/group/?#)([A-Za-z0-9_-]{10,}={0,2})" +
      "|(?:cipher://channel/|https://flash\\.deltadev\\.me/channel/)" +
      "(@?[A-Za-z0-9][A-Za-z0-9_-]{2,63})" +
      "|(?:cipher://u/|https://flash\\.deltadev\\.me/(?:u|profile)/)" +
      "(@?[A-Za-z0-9][A-Za-z0-9_.]{1,63})" +
      "|(?:cipher://addstickers/#|sgnl://addstickers/#|" +
      "https://signal\\.art/addstickers/#)" +
      "(pack_id=([A-Za-z0-9]{8,64})(?:&pack_key=([A-Za-z0-9]{8,128}))?" +
      "|pack_key=([A-Za-z0-9]{8,128})&pack_id=([A-Za-z0-9]{8,64}))" +
      ")",
    RegexOption.IGNORE_CASE
  )

  @JvmStatic
  fun findAll(text: CharSequence?): List<Match> {
    if (text.isNullOrEmpty()) return emptyList()
    val string = text.toString()
    // Cheap gate: the vast majority of messages contain no app link.
    if (!string.contains("cipher:", ignoreCase = true) &&
      !string.contains("sgnl:", ignoreCase = true) &&
      !string.contains("signal.group", ignoreCase = true) &&
      !string.contains("signal.art", ignoreCase = true) &&
      !string.contains("deltadev", ignoreCase = true)
    ) {
      return emptyList()
    }
    return PATTERN.findAll(string).map { match ->
      val start = match.range.first
      var end = match.range.last + 1
      val groupPayload = match.groupValues[1]
      val channelRef = match.groupValues[2]
      val username = match.groupValues[3]
      when {
        groupPayload.isNotEmpty() -> Match(
          kind = Kind.GROUP, start = start, end = end,
          url = "cipher://group/#$groupPayload", channelRef = null
        )
        channelRef.isNotEmpty() -> Match(
          kind = Kind.CHANNEL, start = start, end = end,
          url = "cipher://channel/$channelRef", channelRef = channelRef
        )
        username.isNotEmpty() -> {
          // A sentence-final full stop is not part of the username.
          var ref = username
          while (ref.endsWith(".")) { ref = ref.dropLast(1); end-- }
          Match(
            kind = Kind.USER, start = start, end = end,
            url = "cipher://u/${ref.removePrefix("@")}",
            channelRef = null, ref = ref.removePrefix("@")
          )
        }
        else -> {
          val packId = match.groupValues[5].ifEmpty { match.groupValues[8] }
          val packKey = match.groupValues[6].ifEmpty { match.groupValues[7] }
            .ifEmpty { null }
          val fragment = if (packKey != null) {
            "pack_id=$packId&pack_key=$packKey"
          } else {
            "pack_id=$packId"
          }
          Match(
            kind = Kind.STICKER, start = start, end = end,
            url = "cipher://addstickers/#$fragment",
            channelRef = null, ref = packId, packKey = packKey
          )
        }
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

  /**
   * [text] with every app link replaced by a short human label, for
   * surfaces where a card cannot fit (quoted reply, chat-list snippet,
   * notification). The raw link, which for groups/sticker packs
   * carries a secret, must never be shown there.
   */
  @JvmStatic
  fun replaceWithLabels(
    text: CharSequence,
    groupLabel: String,
    channelLabel: String,
    userLabel: String,
    stickerLabel: String
  ): CharSequence {
    val matches = findAll(text)
    if (matches.isEmpty()) return text
    val builder = StringBuilder(text)
    for (match in matches.asReversed()) {
      val label = when (match.kind) {
        Kind.GROUP -> groupLabel
        Kind.CHANNEL -> channelLabel
        Kind.USER -> userLabel
        Kind.STICKER -> stickerLabel
      }
      builder.replace(match.start, match.end, label)
    }
    return builder
  }
}
