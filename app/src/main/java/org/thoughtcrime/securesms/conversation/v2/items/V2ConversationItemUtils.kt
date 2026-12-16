/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.v2.items

import android.content.Context
import android.text.Spannable
import android.text.Spanned
import android.text.style.URLSpan
import android.text.util.Linkify
import androidx.core.text.util.LinkifyCompat
import org.signal.core.util.addDetectedLinks
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.util.InterceptableLongClickCopyLinkSpan
import org.thoughtcrime.securesms.util.LinkUtil
import org.thoughtcrime.securesms.util.UrlClickHandler
import org.thoughtcrime.securesms.util.hasOnlyThumbnail

/**
 * Utilities for presenting the body of a conversation message.
 */
object V2ConversationItemUtils {

  fun MessageRecord.isThumbnailAtBottomOfBubble(context: Context): Boolean {
    return hasOnlyThumbnail(context) && isDisplayBodyEmpty(context)
  }

  /**
   * Detects links in [messageBody] and replaces them with clickable, long-press-copyable spans.
   *
   * @param isBodyTruncated True if [messageBody] is only a prefix of the full message text (i.e. the rest lives in a text slide).
   */
  @JvmStatic
  @JvmOverloads
  fun linkifyUrlLinks(messageBody: Spannable, shouldLinkifyAllLinks: Boolean, urlClickHandler: UrlClickHandler, isBodyTruncated: Boolean = false) {
    if (!shouldLinkifyAllLinks) {
      return
    }

    LinkifyCompat.addLinks(messageBody, Linkify.EMAIL_ADDRESSES or Linkify.PHONE_NUMBERS)
    messageBody.addDetectedLinks()

    // Cipher links (sections, group invites, users, stickers) are clickable too.
    val cipherPattern = Regex("cipher://[^\\s]+", RegexOption.IGNORE_CASE)
    cipherPattern.findAll(messageBody).forEach { match ->
      var end = match.range.last + 1
      while (end > match.range.first && messageBody[end - 1] in ".,;:!?)]}'\"") end--
      if (end <= match.range.first) return@forEach
      if (isBodyTruncated && (end until messageBody.length).none { Character.isWhitespace(messageBody[it]) }) return@forEach
      val url = messageBody.subSequence(match.range.first, end).toString()
      messageBody.setSpan(
        InterceptableLongClickCopyLinkSpan(url, urlClickHandler),
        match.range.first,
        end,
        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
      )
    }

    messageBody.getSpans(0, messageBody.length, URLSpan::class.java).forEach { urlSpan ->
      val url = urlSpan.url
      val start = messageBody.getSpanStart(urlSpan)
      val end = messageBody.getSpanEnd(urlSpan)
      messageBody.removeSpan(urlSpan)

      if (isBodyTruncated && (end until messageBody.length).none { Character.isWhitespace(messageBody[it]) }) {
        return@forEach
      }

      if (LinkUtil.isLegalUrl(url)) {
        messageBody.setSpan(InterceptableLongClickCopyLinkSpan(url, urlClickHandler), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }
    }
  }
}
