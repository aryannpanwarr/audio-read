package com.audioreadnative.kokoro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SentenceChunksTest {
  private fun chunks(text: String) = KokoroEngine.chunkRanges(text).map { text.substring(it) }

  @Test
  fun coversTheTextExactlyOnce() {
    val text = "One two. Three four! Five six? Seven."
    val r = KokoroEngine.chunkRanges(text)
    assertEquals(0, r.first().first)
    assertEquals(text.length - 1, r.last().last)
    r.zipWithNext().forEach { (a, b) -> assertEquals(a.last + 1, b.first) }
  }

  @Test
  fun cutsOnlyAtSentenceEnds() {
    assertEquals(
      listOf("He came in, sat down, and waited. ", "Nobody spoke! ", "\"Why?\" ", "she asked."),
      chunks("He came in, sat down, and waited. Nobody spoke! \"Why?\" she asked."),
    )
  }

  @Test
  fun shortTextIsOneChunk() {
    assertEquals(listOf("Yes."), chunks("Yes."))
    assertEquals(listOf(""), chunks(""))
  }

  @Test
  fun keepsAbbreviationsAndInitials() {
    assertEquals(
      listOf("Dr. Hooker met Mr. Wallace and J. Smith in St. Ives. ", "Then they left."),
      chunks("Dr. Hooker met Mr. Wallace and J. Smith in St. Ives. Then they left."),
    )
  }

  @Test
  fun neverSplitsAnEllipsisOff() {
    val parts = chunks("He spoke of growth. . . Even more interesting is time.")
    assertEquals(listOf("He spoke of growth. . . ", "Even more interesting is time."), parts)
  }

  @Test
  fun longSentenceCutsAtSemicolonThenComma() {
    val a = (1..30).joinToString(" ") { "w$it" } + ";"
    val b = (1..40).joinToString(" ") { "x$it" } + "."
    val parts = chunks("$a $b")
    assertEquals(2, parts.size)
    assertTrue(parts[0].trimEnd().endsWith("w30;"))

    val c = (1..25).joinToString(" ") { "y$it" } + ","
    val d = (1..50).joinToString(" ") { "z$it" } + "."
    val p2 = chunks("$c $d")
    assertTrue(p2[0].trimEnd().endsWith("y25,"))
    assertTrue(p2.all { it.trim().split(" ").size <= 60 })
  }

  @Test
  fun neverCutsBeforeWordTwentyAndCapsAtSixty() {
    // A comma at word 5 must not be used; with no punctuation in 20..60 the cut is hard at 60.
    val text = "a1 a2 a3 a4 a5, " + (6..130).joinToString(" ") { "a$it" } + "."
    val parts = chunks(text)
    assertEquals(listOf(60, 60, 10), parts.map { it.trim().split(" ").size })
  }
}
