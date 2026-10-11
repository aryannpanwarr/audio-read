package com.audioreadnative.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class LetterSpacingTest {
  /** Lay out [text] on one line: letters [letter] wide, [tracking] apart, words [space] apart. */
  private fun line(text: String, letter: Float = 0.013f, tracking: Float = 0.0035f, space: Float = 0.012f): List<WordBox> {
    val out = mutableListOf<WordBox>()
    var x = 0.1f
    for (word in text.split(" ")) {
      for (c in word) {
        out += WordBox(c.toString(), x, 0.2f, letter, 0.015f)
        x += letter + tracking
      }
      x += space
    }
    return out
  }

  private fun texts(ws: List<WordBox>) = ws.joinToString(" ") { it.text }

  @Test
  fun joinsTrackedCapitals() {
    assertEquals("THE FINAL FREEDOM", texts(LetterSpacing.join(line("THE FINAL FREEDOM"))))
    assertEquals("JORGE LUIS BORGES", texts(LetterSpacing.join(line("JORGE LUIS BORGES"))))
  }

  @Test
  fun keepsSingleLetterWordsApart() {
    assertEquals("A HISTORY OF I", texts(LetterSpacing.join(line("A HISTORY OF I"))))
  }

  @Test
  fun joinsUnevenFragments() {
    // How extraction actually splits some tracked headings: "COLL E CT ED  F ICT I ONS".
    val l = 0.013f
    val t = 0.0035f
    val parts = listOf("COLL", "E", "CT", "ED", "F", "ICT", "I", "ONS")
    var x = 0.1f
    val ws = parts.mapIndexed { i, p ->
      val w = WordBox(p, x, 0.2f, l * p.length + t * (p.length - 1), 0.015f)
      x += w.w + if (i == 3) 0.03f else t
      w
    }
    assertEquals("COLLECTED FICTIONS", texts(LetterSpacing.join(ws)))
  }

  @Test
  fun leavesOrdinaryCapitalsAlone() {
    // No tracking: words of capitals separated by ordinary spaces.
    assertEquals("THE END OF IT", texts(LetterSpacing.join(line("THE END OF IT", tracking = 0f, space = 0.006f).let { mergeLetters(it) })))
  }

  /** Builds whole-word boxes from per-letter boxes with no tracking. */
  private fun mergeLetters(letters: List<WordBox>): List<WordBox> {
    val words = mutableListOf<WordBox>()
    for (b in letters) {
      val last = words.lastOrNull()
      if (last != null && b.x - (last.x + last.w) < 1e-4f) {
        words[words.size - 1] = WordBox(last.text + b.text, last.x, last.y, b.x + b.w - last.x, last.h)
      } else {
        words += b
      }
    }
    return words
  }

  @Test
  fun leavesNormalWordsAlone() {
    val words = listOf("The", "village", "lay", "AT", "a", "bend").mapIndexed { i, t -> WordBox(t, 0.1f + i * 0.1f, 0.2f, 0.05f, 0.015f) }
    assertEquals("The village lay AT a bend", texts(LetterSpacing.join(words)))
  }
}

class HeadingsTest {
  private fun w(t: String, y: Float) = WordBox(t, 0.1f, y, 0.05f, 0.015f)

  @Test
  fun splitsACapitalisedFirstLine() {
    val words = listOf(w("THE", 0.1f), w("VIRTUES", 0.1f), w("OF", 0.1f), w("UNLIKENESS", 0.1f), w("Tichborne", 0.15f), w("had", 0.15f))
    val (heading, body) = Headings.split(words)
    assertEquals(listOf("THE", "VIRTUES", "OF", "UNLIKENESS"), heading.map { it.text })
    assertEquals(listOf("Tichborne", "had"), body.map { it.text })
  }

  @Test
  fun leavesOrdinaryParagraphsAlone() {
    val words = listOf(w("The", 0.1f), w("Father", 0.1f), w("of", 0.1f), w("Waters", 0.15f))
    assertEquals(0, Headings.split(words).first.size)
    // A line of capitals with nothing after it is not split off from itself.
    assertEquals(0, Headings.split(listOf(w("THE", 0.1f), w("END", 0.1f))).first.size)
  }
}

class HyphenationTest {
  private fun w(t: String, y: Float = 0.1f) = WordBox(t, 0.1f, y, 0.05f, 0.015f)

  @Test
  fun joinsSoftHyphenatedWords() {
    val out = Hyphenation.join(listOf(w("an"), w("irra­"), w("tional", 0.12f), w("genius")))
    assertEquals(listOf("an", "irrational", "genius"), out.map { it.text })
    assertEquals("keeps the first half's box", 0.1f, out[1].y)
  }

  @Test
  fun leavesPrintedHyphensAndStraySoftHyphens() {
    assertEquals(listOf("well-", "known"), Hyphenation.join(listOf(w("well-"), w("known"))).map { it.text })
    assertEquals(listOf("some", "what"), Hyphenation.join(listOf(w("so­me"), w("what"))).map { it.text })
  }
}
