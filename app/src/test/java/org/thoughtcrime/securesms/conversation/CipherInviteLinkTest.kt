/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CipherInviteLinkTest {

  private val groupPayload = "Q2lwaGVyR3JvdXBQYXlsb2FkMTIzNDU2Nzg5MGFiY2RlZg"
  private val channelId = "123e4567-e89b-12d3-a456-426614174000"

  @Test
  fun groupLinkAlone() {
    val matches = CipherInviteLink.findAll("cipher://group/#$groupPayload")
    assertEquals(1, matches.size)
    assertEquals(CipherInviteLink.Kind.GROUP, matches[0].kind)
    assertEquals("cipher://group/#$groupPayload", matches[0].url)
  }

  @Test
  fun groupLinkInSentenceKeepsPunctuation() {
    val text = "join us cipher://group/#$groupPayload. See you there"
    val (cleaned, matches) = CipherInviteLink.strip(text)
    assertEquals(1, matches.size)
    assertEquals("join us . See you there", cleaned)
  }

  @Test
  fun channelLinkByIdAndHandle() {
    val byId = CipherInviteLink.findAll("cipher://channel/$channelId")
    assertEquals(1, byId.size)
    assertEquals(CipherInviteLink.Kind.CHANNEL, byId[0].kind)
    assertEquals(channelId, byId[0].channelRef)

    val byHandle = CipherInviteLink.findAll("follow cipher://channel/@flash_news now")
    assertEquals(1, byHandle.size)
    assertEquals("@flash_news", byHandle[0].channelRef)
  }

  @Test
  fun multipleInvitesInOrder() {
    val text = "cipher://channel/$channelId and cipher://group/#$groupPayload"
    val (cleaned, matches) = CipherInviteLink.strip(text)
    assertEquals(2, matches.size)
    assertEquals(CipherInviteLink.Kind.CHANNEL, matches[0].kind)
    assertEquals(CipherInviteLink.Kind.GROUP, matches[1].kind)
    assertEquals("and", cleaned)
  }

  @Test
  fun ordinaryTextAndOtherLinksUntouched() {
    assertTrue(CipherInviteLink.findAll("hello world").isEmpty())
    assertTrue(CipherInviteLink.findAll("cipher://settings/updates").isEmpty())
    assertTrue(CipherInviteLink.findAll("cipher://u/naruto.29").isEmpty())
    assertTrue(CipherInviteLink.findAll(null).isEmpty())
    assertTrue(CipherInviteLink.findAll("").isEmpty())
  }

  @Test
  fun linkGluedToWordDoesNotMatch() {
    assertTrue(
      CipherInviteLink.findAll("xcipher://channel/$channelId").isEmpty()
    )
  }

  @Test
  fun stripCollapsesLeftoverBlankLines() {
    val text = "before\n\ncipher://channel/$channelId\n\nafter"
    val (cleaned, matches) = CipherInviteLink.strip(text)
    assertEquals(1, matches.size)
    assertEquals("before\n\nafter", cleaned)
  }
}
