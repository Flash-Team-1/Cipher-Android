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
    assertTrue(CipherInviteLink.findAll("cipher://profile").isEmpty())
    assertTrue(CipherInviteLink.findAll("https://example.com/group/#$groupPayload").isEmpty())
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

  @Test
  fun httpsGroupLinkNormalises() {
    val text = "join https://flash.deltadev.me/group/#$groupPayload. See you"
    val (cleaned, matches) = CipherInviteLink.strip(text)
    assertEquals(1, matches.size)
    assertEquals(CipherInviteLink.Kind.GROUP, matches[0].kind)
    assertEquals("cipher://group/#$groupPayload", matches[0].url)
    assertEquals("join . See you", cleaned)
  }

  @Test
  fun httpsChannelLinkByIdAndHandle() {
    val byId = CipherInviteLink.findAll("https://flash.deltadev.me/channel/$channelId")
    assertEquals(1, byId.size)
    assertEquals(CipherInviteLink.Kind.CHANNEL, byId[0].kind)
    assertEquals(channelId, byId[0].channelRef)
    assertEquals("cipher://channel/$channelId", byId[0].url)

    val byHandle = CipherInviteLink.findAll("https://flash.deltadev.me/channel/@flash_news")
    assertEquals("@flash_news", byHandle[0].channelRef)
  }

  @Test
  fun userLinksAllForms() {
    val cipher = CipherInviteLink.findAll("cipher://u/naruto.29")
    assertEquals(1, cipher.size)
    assertEquals(CipherInviteLink.Kind.USER, cipher[0].kind)
    assertEquals("naruto.29", cipher[0].ref)

    val https = CipherInviteLink.findAll("msg https://flash.deltadev.me/u/naruto.29.")
    assertEquals(1, https.size)
    assertEquals("naruto.29", https[0].ref)
    assertEquals("cipher://u/naruto.29", https[0].url)
    // sentence-final dot stays ordinary text
    assertEquals(".", "msg https://flash.deltadev.me/u/naruto.29.".substring(https[0].end))

    val profile = CipherInviteLink.findAll("https://flash.deltadev.me/profile/@naruto.29")
    assertEquals(1, profile.size)
    assertEquals("naruto.29", profile[0].ref)
  }

  @Test
  fun stickerPackLinks() {
    val packId = "0123456789abcdef0123456789abcdef"
    val packKey = "ab".repeat(32)
    val matches = CipherInviteLink.findAll(
      "get cipher://addstickers/#pack_id=$packId&pack_key=$packKey now"
    )
    assertEquals(1, matches.size)
    assertEquals(CipherInviteLink.Kind.STICKER, matches[0].kind)
    assertEquals(packId, matches[0].ref)
    assertEquals(packKey, matches[0].packKey)
    assertEquals(
      "cipher://addstickers/#pack_id=$packId&pack_key=$packKey",
      matches[0].url
    )

    val legacy = CipherInviteLink.findAll(
      "https://signal.art/addstickers/#pack_key=$packKey&pack_id=$packId"
    )
    assertEquals(1, legacy.size)
    assertEquals(packId, legacy[0].ref)
    assertEquals(packKey, legacy[0].packKey)
  }

  @Test
  fun replaceWithLabelsHidesRawLinks() {
    val text = "a cipher://group/#$groupPayload b https://flash.deltadev.me/u/naruto.29 c"
    val labelled = CipherInviteLink.replaceWithLabels(
      text, "Group invite", "Channel invite", "Cipher profile", "Sticker pack"
    ).toString()
    assertEquals("a Group invite b Cipher profile c", labelled)
    assertEquals(
      "plain text",
      CipherInviteLink.replaceWithLabels(
        "plain text", "G", "C", "U", "S"
      ).toString()
    )
  }
}
