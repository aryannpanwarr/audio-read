package com.audioreadnative.tts

/**
 * Rejoins letter-spaced words. Book headings are often set in widely tracked
 * capitals ("T H E   F I N A L"); PDF extraction reads the tracking as spaces,
 * sometimes unevenly ("COLL E CT ED"), and the voice then spells the words out.
 *
 * Within a run of short all-capital fragments on one line, the gaps fall into
 * two groups: small ones (tracking inside a word) and ones at least twice as
 * large (a real space plus tracking). Small gaps are closed and large ones kept.
 * When all gaps are alike the run is either one tracked word, if every fragment
 * is a single letter ("T I T L E"), or ordinary capitals ("THE END"), left alone.
 */
internal object LetterSpacing {
  private const val MIN_RUN = 3
  private const val MAX_FRAGMENT = 6

  private fun isFragment(w: WordBox) =
    w.text.length <= MAX_FRAGMENT && w.text.all { it.isLetter() && it.isUpperCase() }

  fun join(words: List<WordBox>): List<WordBox> {
    val out = ArrayList<WordBox>(words.size)
    var i = 0
    while (i < words.size) {
      var j = i
      while (j < words.size && isFragment(words[j]) && (j == i || sameLine(words[j - 1], words[j]))) j++
      if (j - i < MIN_RUN) {
        out += words[i]
        i++
        continue
      }
      out += joinRun(words.subList(i, j))
      i = j
    }
    return out
  }

  private fun joinRun(run: List<WordBox>): List<WordBox> {
    val gaps = (1 until run.size).map { run[it].x - (run[it - 1].x + run[it - 1].w) }
    val letter = run.map { it.w / it.text.length }.sorted()[run.size / 2]
    val sorted = gaps.sorted()
    val small = maxOf(sorted[sorted.size / 4], letter * 0.1f)
    val large = sorted.last()
    val threshold = when {
      large > small * 2.2f -> (small + large) / 2f // two groups: split between them
      run.all { it.text.length == 1 } -> Float.MAX_VALUE // one tracked word
      else -> Float.NEGATIVE_INFINITY // ordinary capitals: leave alone
    }
    val out = mutableListOf<WordBox>()
    var current = run[0]
    for (k in 1 until run.size) {
      current = if (gaps[k - 1] < threshold) {
        merge(current, run[k])
      } else {
        out += current
        run[k]
      }
    }
    out += current
    return out
  }

  private fun sameLine(a: WordBox, b: WordBox) = kotlin.math.abs(a.y - b.y) < maxOf(a.h, b.h) * 0.5f

  private fun merge(a: WordBox, b: WordBox): WordBox {
    val x = minOf(a.x, b.x)
    val y = minOf(a.y, b.y)
    return WordBox(a.text + b.text, x, y, maxOf(a.x + a.w, b.x + b.w) - x, maxOf(a.y + a.h, b.y + b.h) - y)
  }
}

/**
 * Separates a heading from the paragraph it sits on top of. PDF paragraphing
 * groups lines by spacing, so a section title like "THE VIRTUES OF UNLIKENESS"
 * often joins the text below it and is read with no pause. A first line of a
 * few words, all in capitals, followed by more lines, is taken as a heading.
 */
internal object Headings {
  private const val MAX_WORDS = 12

  /** (heading words, the rest); the heading is empty when there is none. */
  fun split(words: List<WordBox>): Pair<List<WordBox>, List<WordBox>> {
    if (words.size < 2) return emptyList<WordBox>() to words
    val first = words[0]
    val line = words.takeWhile { kotlin.math.abs(it.y - first.y) < maxOf(it.h, first.h) * 0.5f }
    val capitals = line.all { w -> w.text.any { it.isLetter() } && w.text.filter { it.isLetter() }.all { it.isUpperCase() } }
    return if (line.size in 1..MAX_WORDS && line.size < words.size && capitals) {
      line to words.drop(line.size)
    } else {
      emptyList<WordBox>() to words
    }
  }
}

/**
 * Rejoins words hyphenated across a line break with a soft hyphen (U+00AD):
 * "irra­ tional" would otherwise be read as two words. Only soft hyphens
 * are joined; a printed hyphen may be a real compound ("well-known").
 */
internal object Hyphenation {
  private const val SOFT_HYPHEN = '­'

  fun join(words: List<WordBox>): List<WordBox> {
    val out = ArrayList<WordBox>(words.size)
    for (w in words) {
      val last = out.lastOrNull()
      if (last != null && last.text.endsWith(SOFT_HYPHEN) && w.text.firstOrNull()?.isLetter() == true) {
        // Keep the first half's box: a merged box would span two lines.
        out[out.size - 1] = last.copy(text = last.text.dropLast(1) + w.text)
      } else {
        out += w
      }
    }
    // Any soft hyphen left over is invisible and only confuses the voice.
    return out.map { if (SOFT_HYPHEN in it.text) it.copy(text = it.text.replace(SOFT_HYPHEN.toString(), "")) else it }
  }
}
