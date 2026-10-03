package com.audioreadnative.tts

/**
 * Finds a PDF's running headers and footers: the book or chapter title and page
 * number printed in the margin of every page. Read aloud they break the flow
 * mid-sentence ("...the river's THE CRUEL REDEEMER LAZARUS MORELL 7 waters were
 * his grave"), so they are dropped before text is grouped into paragraphs.
 *
 * A line counts as one when it sits in the top or bottom margin and either is
 * just a page number, or its letters (ignoring numbers) recur in the margin of
 * at least [MIN_PAGES] pages. A chapter title that opens a single page is kept.
 */
internal object RunningHeaders {
  private const val TOP = 0.12f
  private const val BOTTOM = 0.90f
  private const val MIN_PAGES = 3
  private val PAGE_NUMBER = Regex("^(?:page\\s*)?(?:\\d{1,4}|[ivxlcdm]{1,7})$", RegexOption.IGNORE_CASE)

  private class Line(val page: Int) {
    val indices = ArrayList<Int>()
    val text = StringBuilder()
    var minY = Float.MAX_VALUE
    var maxY = -Float.MAX_VALUE
  }

  /**
   * Indices of glyphs to drop. Glyphs arrive in reading order; [isLineBreak]
   * marks the separators between lines, which are never dropped. [y] is the
   * glyph's top, 0..1 from the top of the page.
   */
  fun <G> glyphsToDrop(
    glyphs: List<G>,
    page: (G) -> Int,
    y: (G) -> Float,
    char: (G) -> Char,
    isSeparator: (G) -> Boolean,
    isLineBreak: (G) -> Boolean,
  ): Set<Int> {
    val lines = ArrayList<Line>()
    var line: Line? = null
    for ((i, g) in glyphs.withIndex()) {
      if (isLineBreak(g)) {
        line = null
        continue
      }
      if (line == null || line.page != page(g)) line = Line(page(g)).also { lines += it }
      if (isSeparator(g)) {
        line.text.append(' ')
        continue
      }
      line.indices += i
      line.text.append(char(g))
      line.minY = minOf(line.minY, y(g))
      line.maxY = maxOf(line.maxY, y(g))
    }

    val margin = lines.filter { it.indices.isNotEmpty() && (it.maxY < TOP || it.minY > BOTTOM) }
    val key = { l: Line -> l.text.toString().lowercase().filter { it.isLetter() } }
    val pagesPerKey = margin.groupBy(key).mapValues { (_, ls) -> ls.map { it.page }.toSet().size }
    return margin.filter { l ->
      val text = l.text.toString().trim()
      PAGE_NUMBER.matches(text) || key(l).let { it.length >= 2 && (pagesPerKey[it] ?: 0) >= MIN_PAGES }
    }.flatMapTo(HashSet()) { it.indices }
  }
}
