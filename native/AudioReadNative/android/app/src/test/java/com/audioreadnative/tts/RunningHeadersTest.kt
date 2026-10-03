package com.audioreadnative.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class RunningHeadersTest {
  private data class G(val c: Char, val page: Int, val y: Float, val sep: Boolean = false)

  /** Lines of text as glyphs: (page, y, text), separated by line breaks. */
  private fun glyphs(vararg lines: Triple<Int, Float, String>): List<G> = lines.flatMap { (page, y, text) ->
    text.map { if (it == ' ') G(' ', page, 0f, sep = true) else G(it, page, y) } + G('\n', page, 0f, sep = true)
  }

  private fun kept(gs: List<G>): String {
    val drop = RunningHeaders.glyphsToDrop(gs, { it.page }, { it.y }, { it.c }, { it.sep && it.c != '\n' }, { it.sep && it.c == '\n' })
    return gs.filterIndexed { i, g -> i !in drop || g.sep }.joinToString("") { if (it.c == '\n') "|" else it.c.toString() }
  }

  @Test
  fun dropsRepeatedHeaderWithChangingPageNumber() {
    val pages = (5..8).flatMap { p ->
      listOf(
        Triple(p, 0.05f, "THE CRUEL REDEEMER LAZARUS MORELL $p"),
        Triple(p, 0.30f, "Body text on page $p."),
        Triple(p, 0.95f, "$p"),
      )
    }
    val out = kept(glyphs(*pages.toTypedArray()))
    assertEquals(false, out.contains("CRUEL"))
    assertEquals(true, out.contains("Body text on page 6."))
    assertEquals(false, out.contains("|6|"))
  }

  @Test
  fun keepsAChapterTitleThatAppearsOnce() {
    val out = kept(glyphs(Triple(1, 0.06f, "THE PLACE"), Triple(1, 0.3f, "The Father of Waters.")))
    assertEquals(true, out.contains("THE PLACE"))
  }

  @Test
  fun keepsRepeatedTextOutsideTheMargins() {
    val pages = (1..4).flatMap { p -> listOf(Triple(p, 0.5f, "Chorus line"), Triple(p, 0.6f, "verse $p")) }
    assertEquals(true, kept(glyphs(*pages.toTypedArray())).contains("Chorus"))
  }
}
