package org.thoughtcrime.securesms.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.database.model.databaseprotos.BodyRangeList
import org.thoughtcrime.securesms.database.model.databaseprotos.BodyRangeList.BodyRange

class CipherMarkdownTest {

  private fun convert(body: String) = CipherMarkdown.convertForSend(body, emptyList(), null)

  @Test
  fun boldItalicStrikethrough() {
    val result = convert("*bold* _italic_ ~gone~")
    assertEquals("bold italic gone", result.body)
    assertEquals(
      listOf(
        BodyRange(start = 0, length = 4, style = BodyRange.Style.BOLD),
        BodyRange(start = 5, length = 6, style = BodyRange.Style.ITALIC),
        BodyRange(start = 12, length = 4, style = BodyRange.Style.STRIKETHROUGH)
      ),
      result.bodyRanges?.ranges
    )
  }

  @Test
  fun nestedStyles() {
    val result = convert("*_both_* and *_~all~_*")
    assertEquals("both and all", result.body)
    val ranges = result.bodyRanges!!.ranges
    assertTrue(ranges.contains(BodyRange(start = 0, length = 4, style = BodyRange.Style.BOLD)))
    assertTrue(ranges.contains(BodyRange(start = 0, length = 4, style = BodyRange.Style.ITALIC)))
    assertTrue(ranges.contains(BodyRange(start = 9, length = 3, style = BodyRange.Style.STRIKETHROUGH)))
  }

  @Test
  fun inlineCodeAndBlockAreLiteralInside() {
    val result = convert("`*not bold*` and ```_also not_\n*nope*```")
    assertEquals("*not bold* and _also not_\n*nope*", result.body)
    val ranges = result.bodyRanges!!.ranges
    assertEquals(2, ranges.size)
    assertTrue(ranges.all { it.style == BodyRange.Style.MONOSPACE })
  }

  @Test
  fun monospaceBlockStripsSurroundingNewlines() {
    val result = convert("```\ncode\n```")
    assertEquals("code", result.body)
    assertEquals(
      listOf(BodyRange(start = 0, length = 4, style = BodyRange.Style.MONOSPACE)),
      result.bodyRanges?.ranges
    )
  }

  @Test
  fun bulletsNumberedAndQuote() {
    val result = convert("- one\n* two\n1. first\n2. second\n> quoted *bold*")
    assertEquals("• one\n• two\n1. first\n2. second\n▎ quoted bold", result.body)
    assertEquals(
      listOf(BodyRange(start = 40, length = 4, style = BodyRange.Style.BOLD)),
      result.bodyRanges?.ranges
    )
  }

  @Test
  fun ordinaryTextStaysLiteral() {
    for (body in listOf(
      "snake_case_name",
      "a*b*c",
      "2 * 3 * 4",
      "unmatched *",
      "a * spaced * b",
      "**double**",
      "price is 5*3",
      "hello_world and goodbye_world"
    )) {
      val result = convert(body)
      assertEquals(body, result.body)
      assertEquals(null, result.bodyRanges)
    }
  }

  @Test
  fun escapesProduceLiteralMarkers() {
    val result = convert("\\*not bold\\* and \\_x\\_")
    assertEquals("*not bold* and _x_", result.body)
    assertEquals(null, result.bodyRanges)
  }

  @Test
  fun escapedLineStartIsNotAListOrQuote() {
    val result = convert("\\- not a bullet\n\\> not a quote")
    assertEquals("- not a bullet\n> not a quote", result.body)
  }

  @Test
  fun formattingDoesNotCrossBlankLine() {
    val body = "*start\n\nend*"
    val result = convert(body)
    assertEquals(body, result.body)
    assertEquals(null, result.bodyRanges)
  }

  @Test
  fun existingSignalRangesAndMentionsAreRemapped() {
    // "*hi* @Name" with an existing italic span over "@Name" (5..10)
    // and a mention at 5..10; markers before them shift both by -2.
    val existing = BodyRangeList(
      ranges = listOf(BodyRange(start = 5, length = 5, style = BodyRange.Style.ITALIC))
    )
    val mention = Mention(RecipientId.from(1), 5, 5)
    val result = CipherMarkdown.convertForSend("*hi* @Name", listOf(mention), existing)
    assertEquals("hi @Name", result.body)
    val ranges = result.bodyRanges!!.ranges
    assertTrue(ranges.contains(BodyRange(start = 0, length = 2, style = BodyRange.Style.BOLD)))
    assertTrue(ranges.contains(BodyRange(start = 3, length = 5, style = BodyRange.Style.ITALIC)))
    assertEquals(listOf(Mention(RecipientId.from(1), 3, 5)), result.mentions)
  }

  @Test
  fun plainTextIsUnchanged() {
    val result = convert("just a normal message.")
    assertEquals("just a normal message.", result.body)
    assertEquals(null, result.bodyRanges)
  }
}
