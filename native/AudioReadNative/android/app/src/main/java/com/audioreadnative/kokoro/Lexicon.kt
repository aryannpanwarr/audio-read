package com.audioreadnative.kokoro

import java.io.BufferedReader
import java.text.Normalizer
import java.util.Locale

/**
 * misaki's English lexicon (misaki/en.py `Lexicon`), ported rule for rule.
 *
 * Kokoro was trained on misaki phonemes, and the 7M distill has too little
 * capacity to absorb a different phonemizer: through espeak its word error rate
 * goes from 2-3% to over 30%. So this file deliberately mirrors the Python, odd
 * corners included, rather than tidying it. Where a rule looks strange, it is
 * because misaki does it that way.
 *
 * Entries are either a plain pronunciation or a map from part-of-speech tag to
 * pronunciation (a null value means "no pronunciation for this tag").
 */
internal class Lexicon(golds: Map<String, Any>, silvers: Map<String, Any>) {

  private val golds: Map<String, Any> = grow(golds)
  private val silvers: Map<String, Any> = grow(silvers)

  /** Stress applied to capitalised and to all-caps words. */
  private val capStresses = doubleArrayOf(0.5, 2.0)

  data class Result(val phonemes: String?, val rating: Int?)

  private val none = Result(null, null)

  // ---- special cases -----------------------------------------------------

  private fun getNNP(word: String): Result {
    val parts = word.filter { it.isLetter() }.map { golds[it.toString().upperRoot()] as? String }
    if (parts.any { it == null }) return none
    var ps = applyStress(parts.joinToString(""), 0.0) ?: return none
    val last = ps.lastIndexOf(SECONDARY)
    if (last >= 0) ps = ps.substring(0, last) + PRIMARY + ps.substring(last + 1)
    return Result(ps, 3)
  }

  private fun getSpecialCase(word: String, tag: String?, stress: Double?, ctx: TokenContext): Result {
    val t = tag ?: ""
    return when {
      tag == "ADD" && word in ADD_SYMBOLS -> lookup(ADD_SYMBOLS.getValue(word), null, -0.5, ctx)
      word in SYMBOLS -> lookup(SYMBOLS.getValue(word), null, null, ctx)
      word.trim('.').contains('.') && word.replace(".", "").isAlpha() &&
        word.split('.').maxOf { it.length } < 3 -> getNNP(word)
      word == "a" || word == "A" -> Result(if (tag == "DT") "ɐ" else "ˈA", 4)
      word == "am" || word == "Am" || word == "AM" -> when {
        t.startsWith("NN") -> getNNP(word)
        ctx.futureVowel == null || word != "am" || (stress != null && stress > 0) ->
          Result(golds["am"] as String, 4)
        else -> Result("ɐm", 4)
      }
      word == "an" || word == "An" || word == "AN" ->
        if (word == "AN" && t.startsWith("NN")) getNNP(word) else Result("ɐn", 4)
      word == "I" && tag == "PRP" -> Result("${SECONDARY}I", 4)
      (word == "by" || word == "By" || word == "BY") && parentTag(tag) == "ADV" -> Result("bˈI", 4)
      word == "to" || word == "To" || (word == "TO" && (tag == "TO" || tag == "IN")) ->
        Result(
          when (ctx.futureVowel) {
            null -> golds["to"] as String
            false -> "tə"
            true -> "tʊ"
          },
          4,
        )
      word == "in" || word == "In" || (word == "IN" && tag != "NNP") -> {
        val s = if (ctx.futureVowel == null || tag != "IN") PRIMARY.toString() else ""
        Result(s + "ɪn", 4)
      }
      word == "the" || word == "The" || (word == "THE" && tag == "DT") ->
        Result(if (ctx.futureVowel == true) "ði" else "ðə", 4)
      tag == "IN" && VS_REGEX.matches(word) -> lookup("versus", null, null, ctx)
      word == "used" || word == "Used" || word == "USED" -> {
        @Suppress("UNCHECKED_CAST")
        val used = golds["used"] as Map<String, String?>
        if ((tag == "VBD" || tag == "JJ") && ctx.futureTo) Result(used["VBD"], 4)
        else Result(used["DEFAULT"], 4)
      }
      else -> none
    }
  }

  // ---- lookup and stemming -------------------------------------------------

  private fun isKnown(word: String, tag: String?): Boolean = when {
    word in golds || word in SYMBOLS || word in silvers -> true
    !word.isAlpha() || !word.all { it.code in LEXICON_ORDS } -> false
    word.length == 1 -> true
    word == word.upperRoot() && word.lowerRoot() in golds -> true
    else -> word.substring(1) == word.substring(1).upperRoot()
  }

  fun lookup(wordIn: String, tagIn: String?, stress: Double?, ctx: TokenContext?): Result {
    var word = wordIn
    var tag = tagIn
    var isNNP: Boolean? = null
    if (word == word.upperRoot() && word !in golds) {
      word = word.lowerRoot()
      isNNP = tag == "NNP"
    }
    var entry: Any? = golds[word]
    var rating = 4
    if (entry == null && isNNP != true) {
      entry = silvers[word]
      rating = 3
    }
    var ps: String? = when (entry) {
      is String -> entry
      is Map<*, *> -> {
        if (ctx != null && ctx.futureVowel == null && "None" in entry) {
          tag = "None"
        } else if (tag !in entry) {
          tag = parentTag(tag)
        }
        // dict.get(tag, default): a present key with a null value stays null.
        if (entry.containsKey(tag)) entry[tag] as String? else entry["DEFAULT"] as String?
      }
      else -> null
    }
    if (ps == null || (isNNP == true && PRIMARY !in ps)) {
      // misaki falls through with (None, None) when spelling fails too.
      return getNNP(word)
    }
    return Result(applyStress(ps, stress), rating)
  }

  private fun suffixS(stem: String?): String? = when {
    stem.isNullOrEmpty() -> null
    stem.last() in "ptkfθ" -> stem + "s"
    stem.last() in "szʃʒʧʤ" -> stem + "ᵻz"
    else -> stem + "z"
  }

  fun stemS(word: String, tag: String?, stress: Double?, ctx: TokenContext?): Result {
    if (word.length < 3 || !word.endsWith("s")) return none
    val stem = when {
      !word.endsWith("ss") && isKnown(word.dropLast(1), tag) -> word.dropLast(1)
      (word.endsWith("'s") || (word.length > 4 && word.endsWith("es") && !word.endsWith("ies"))) &&
        isKnown(word.dropLast(2), tag) -> word.dropLast(2)
      word.length > 4 && word.endsWith("ies") && isKnown(word.dropLast(3) + "y", tag) ->
        word.dropLast(3) + "y"
      else -> return none
    }
    val r = lookup(stem, tag, stress, ctx)
    return Result(suffixS(r.phonemes), r.rating)
  }

  private fun suffixEd(stem: String?): String? = when {
    stem.isNullOrEmpty() -> null
    stem.last() in "pkfθʃsʧ" -> stem + "t"
    stem.last() == 'd' -> stem + "ᵻd"
    stem.last() != 't' -> stem + "d"
    stem.length < 2 -> stem + "ɪd"
    stem[stem.length - 2] in US_TAUS -> stem.dropLast(1) + "ɾᵻd"
    else -> stem + "ᵻd"
  }

  private fun stemEd(word: String, tag: String?, stress: Double?, ctx: TokenContext?): Result {
    if (word.length < 4 || !word.endsWith("d")) return none
    val stem = when {
      !word.endsWith("dd") && isKnown(word.dropLast(1), tag) -> word.dropLast(1)
      word.length > 4 && word.endsWith("ed") && !word.endsWith("eed") && isKnown(word.dropLast(2), tag) ->
        word.dropLast(2)
      else -> return none
    }
    val r = lookup(stem, tag, stress, ctx)
    return Result(suffixEd(r.phonemes), r.rating)
  }

  private fun suffixIng(stem: String?): String? = when {
    stem.isNullOrEmpty() -> null
    stem.length > 1 && stem.last() == 't' && stem[stem.length - 2] in US_TAUS -> stem.dropLast(1) + "ɾɪŋ"
    else -> stem + "ɪŋ"
  }

  private fun stemIng(word: String, tag: String?, stress: Double?, ctx: TokenContext?): Result {
    if (word.length < 5 || !word.endsWith("ing")) return none
    val stem = when {
      word.length > 5 && isKnown(word.dropLast(3), tag) -> word.dropLast(3)
      isKnown(word.dropLast(3) + "e", tag) -> word.dropLast(3) + "e"
      word.length > 5 && DOUBLED_ING.containsMatchIn(word) && isKnown(word.dropLast(4), tag) -> word.dropLast(4)
      else -> return none
    }
    val r = lookup(stem, tag, stress, ctx)
    return Result(suffixIng(r.phonemes), r.rating)
  }

  private fun getWord(wordIn: String, tag: String?, stress: Double?, ctx: TokenContext): Result {
    val special = getSpecialCase(wordIn, tag, stress, ctx)
    if (special.phonemes != null) return special
    var word = wordIn
    val wl = word.lowerRoot()
    if (word.length > 1 && word.replace("'", "").isAlpha() && word != wl &&
      (tag != "NNP" || word.length > 7) && word !in golds && word !in silvers &&
      (word == word.upperRoot() || word.substring(1) == word.substring(1).lowerRoot()) &&
      (wl in golds || wl in silvers ||
        stemS(wl, tag, stress, ctx).phonemes != null ||
        stemEd(wl, tag, stress, ctx).phonemes != null ||
        stemIng(wl, tag, stress, ctx).phonemes != null)
    ) {
      word = wl
    }
    when {
      isKnown(word, tag) -> return lookup(word, tag, stress, ctx)
      word.endsWith("s'") && isKnown(word.dropLast(2) + "'s", tag) ->
        return lookup(word.dropLast(2) + "'s", tag, stress, ctx)
      word.endsWith("'") && isKnown(word.dropLast(1), tag) -> return lookup(word.dropLast(1), tag, stress, ctx)
    }
    stemS(word, tag, stress, ctx).takeIf { it.phonemes != null }?.let { return it }
    stemEd(word, tag, stress, ctx).takeIf { it.phonemes != null }?.let { return it }
    stemIng(word, tag, stress ?: 0.5, ctx).takeIf { it.phonemes != null }?.let { return it }
    return none
  }

  // ---- numbers -----------------------------------------------------------

  private fun getNumber(wordIn: String, currency: String?, isHead: Boolean, numFlags: String): Result {
    val suffix = NUM_SUFFIX.find(wordIn)?.value
    var word = if (suffix != null) wordIn.dropLast(suffix.length) else wordIn
    val result = mutableListOf<Result>()
    if (word.startsWith("-")) {
      result += lookup("minus", null, null, null)
      word = word.substring(1)
    }

    fun extendNum(num: String, first: Boolean = true, escape: Boolean = false) {
      val text = if (escape) num else NumberWords.cardinal(num.toLong())
      val splits = text.split(NON_LETTERS)
      for ((i, w) in splits.withIndex()) {
        if (w != "and" || '&' in numFlags) {
          if (first && i == 0 && splits.size > 1 && w == "one" && 'a' in numFlags) {
            result += Result("ə", 4)
          } else {
            result += lookup(w, null, if (w == "point") -2.0 else null, null)
          }
        } else if (w == "and" && 'n' in numFlags && result.isNotEmpty()) {
          val last = result.last()
          result[result.size - 1] = Result((last.phonemes ?: "") + "ən", last.rating)
        }
      }
    }

    if (isDigits(word) && suffix in ORDINALS) {
      extendNum(NumberWords.ordinal(word.toLong()), escape = true)
    } else if (result.isEmpty() && word.length == 4 && currency !in CURRENCIES && isDigits(word)) {
      extendNum(NumberWords.year(word.toLong()), escape = true)
    } else if (!isHead && '.' !in word) {
      val num = word.replace(",", "")
      if (num[0] == '0' || num.length > 3) {
        num.forEach { extendNum(it.toString(), first = false) }
      } else if (num.length == 3 && !num.endsWith("00")) {
        extendNum(num[0].toString())
        if (num[1] == '0') {
          result += lookup("O", null, -2.0, null)
          extendNum(num[2].toString(), first = false)
        } else {
          extendNum(num.substring(1), first = false)
        }
      } else {
        extendNum(num)
      }
    } else if (word.count { it == '.' } > 1 || !isHead) {
      var first = true
      for (num in word.replace(",", "").split('.')) {
        if (num.isEmpty()) {
          // nothing
        } else if (num[0] == '0' || (num.length != 2 && num.substring(1).any { it != '0' })) {
          num.forEach { extendNum(it.toString(), first = false) }
        } else {
          extendNum(num, first = first)
        }
        first = false
      }
    } else if (currency in CURRENCIES && isCurrency(word)) {
      val units = CURRENCIES.getValue(currency!!)
      var pairs = word.replace(",", "").split('.').zip(units.toList()).map { (n, u) ->
        (if (n.isEmpty()) 0L else n.toLong()) to u
      }
      if (pairs.size > 1) {
        if (pairs[1].first == 0L) pairs = pairs.take(1)
        else if (pairs[0].first == 0L) pairs = pairs.drop(1)
      }
      for ((i, pair) in pairs.withIndex()) {
        val (num, unit) = pair
        if (i > 0) result += lookup("and", null, null, null)
        extendNum(num.toString(), first = i == 0)
        result += if (kotlin.math.abs(num) != 1L && unit != "pence") {
          stemS(unit + "s", null, null, null)
        } else {
          lookup(unit, null, null, null)
        }
      }
    } else {
      val words = when {
        isDigits(word) -> NumberWords.cardinal(word.toLong())
        '.' !in word -> word.replace(",", "").toLong().let {
          if (suffix in ORDINALS) NumberWords.ordinal(it) else NumberWords.cardinal(it)
        }
        else -> {
          val w = word.replace(",", "")
          if (w[0] == '.') "point " + w.substring(1).map { NumberWords.cardinal((it - '0').toLong()) }.joinToString(" ")
          else NumberWords.decimal(w)
        }
      }
      extendNum(words, escape = true)
    }
    if (result.isEmpty()) return none
    val joined = result.joinToString(" ") { it.phonemes ?: "" }
    val rating = result.mapNotNull { it.rating }.minOrNull()
    return when (suffix) {
      "s", "'s" -> Result(suffixS(joined), rating)
      "ed", "'d" -> Result(suffixEd(joined), rating)
      "ing" -> Result(suffixIng(joined), rating)
      else -> Result(joined, rating)
    }
  }

  private fun appendCurrency(ps: String, currency: String?): String {
    if (currency == null) return ps
    val units = CURRENCIES[currency] ?: return ps
    val c = stemS(units.first + "s", null, null, null).phonemes
    return if (c != null) "$ps $c" else ps
  }

  /** Whether a lower-case [word] is an ordinary dictionary word (directly or by -s/-ed/-ing). */
  fun isWord(word: String): Boolean = word in golds || word in silvers ||
    stemS(word, null, null, null).phonemes != null ||
    stemEd(word, null, null, null).phonemes != null ||
    stemIng(word, null, null, null).phonemes != null

  /** The phonemes for one token, or null when the lexicon has no answer. */
  fun phonemize(tk: MToken, ctx: TokenContext): Result {
    var word = (tk.alias ?: tk.text).replace('‘', '\'').replace('’', '\'')
    word = Normalizer.normalize(word, Normalizer.Form.NFKC)
    word = word.map { numericIfNeeded(it) }.joinToString("")
    val stress = if (word == word.lowerRoot()) null else capStresses[if (word == word.upperRoot()) 1 else 0]
    val r = getWord(word, tk.tag, stress, ctx)
    if (r.phonemes != null) {
      return Result(applyStress(appendCurrency(r.phonemes, tk.currency), tk.stress), r.rating)
    }
    if (isNumber(word, tk.isHead)) {
      // Past Long range, read the digits one by one rather than go silent.
      val n = runCatching { getNumber(word, tk.currency, tk.isHead, tk.numFlags) }.getOrElse {
        val digits = word.filter { it in '0'..'9' }.map { lookup(NumberWords.cardinal((it - '0').toLong()), null, null, null).phonemes }
        Result(digits.joinToString(" "), 3)
      }
      return Result(applyStress(n.phonemes, tk.stress), n.rating)
    }
    return none
  }

  companion object {
    const val PRIMARY = 'ˈ'
    const val SECONDARY = 'ˌ'
    val VOWELS: Set<Char> = "AIOQWYaiuæɑɒɔəɛɜɪʊʌᵻ".toSet()
    val CONSONANTS: Set<Char> = "bdfhjklmnpstvwzðŋɡɹɾʃʒʤʧθ".toSet()
    private val US_TAUS = "AIOWYiuæɑəɛɪɹʊʌ".toSet()
    private val LEXICON_ORDS: Set<Int> = (listOf(39, 45) + (65..90) + (97..122)).toSet()
    val CURRENCIES = mapOf("$" to ("dollar" to "cent"), "£" to ("pound" to "pence"), "€" to ("euro" to "cent"))
    private val ORDINALS = setOf("st", "nd", "rd", "th")
    private val ADD_SYMBOLS = mapOf("." to "dot", "/" to "slash")
    private val SYMBOLS = mapOf("%" to "percent", "&" to "and", "+" to "plus", "@" to "at")
    private val VS_REGEX = Regex("(?i)vs\\.?")
    private val DOUBLED_ING = Regex("([bcdgklmnprstvxz])\\1ing$|cking$")
    private val NUM_SUFFIX = Regex("[a-z']+$")
    private val NON_LETTERS = Regex("[^a-z]+")
    private val DIGITS = Regex("^[0-9]+$")

    fun isDigits(s: String) = DIGITS.matches(s)

    private fun String.isAlpha() = isNotEmpty() && all { it.isLetter() }

    fun parentTag(tag: String?): String? = when {
      tag == null -> null
      tag.startsWith("VB") -> "VERB"
      tag.startsWith("NN") -> "NOUN"
      tag.startsWith("ADV") || tag.startsWith("RB") -> "ADV"
      tag.startsWith("ADJ") || tag.startsWith("JJ") -> "ADJ"
      else -> tag
    }

    private fun isCurrency(word: String): Boolean {
      if ('.' !in word) return true
      if (word.count { it == '.' } > 1) return false
      val cents = word.split('.')[1]
      // misaki compares to {0}, an int, so the second test never passes.
      return cents.length < 3
    }

    /** Python's str.isdigit also accepts superscripts and other No digits (²). */
    private fun numericIfNeeded(c: Char): Char {
      if (!Character.isDigit(c) && Character.getType(c) != Character.OTHER_NUMBER.toInt()) return c
      val n = Character.getNumericValue(c)
      return if (n in 0..9) '0' + n else c
    }

    private fun isNumber(word: String, isHead: Boolean): Boolean {
      if (word.none { it in '0'..'9' }) return false
      var w = word
      for (s in listOf("ing", "'d", "ed", "'s", "st", "nd", "rd", "th", "s")) {
        if (w.endsWith(s)) {
          w = w.dropLast(s.length)
          break
        }
      }
      return w.withIndex().all { (i, c) -> c in '0'..'9' || c == ',' || c == '.' || (isHead && i == 0 && c == '-') }
    }

    /** Python-style stress placement; see misaki `apply_stress`. */
    fun applyStress(ps: String?, stress: Double?): String? {
      if (ps == null || stress == null) return ps
      val hasStress = PRIMARY in ps || SECONDARY in ps
      return when {
        stress < -1 -> ps.replace(PRIMARY.toString(), "").replace(SECONDARY.toString(), "")
        stress == -1.0 || ((stress == 0.0 || stress == -0.5) && PRIMARY in ps) ->
          ps.replace(SECONDARY.toString(), "").replace(PRIMARY, SECONDARY)
        (stress == 0.0 || stress == 0.5 || stress == 1.0) && !hasStress ->
          if (ps.none { it in VOWELS }) ps else restress(SECONDARY + ps)
        stress >= 1 && PRIMARY !in ps && SECONDARY in ps -> ps.replace(SECONDARY, PRIMARY)
        stress > 1 && !hasStress -> if (ps.none { it in VOWELS }) ps else restress(PRIMARY + ps)
        else -> ps
      }
    }

    /** Move each stress mark to just before the next vowel. */
    private fun restress(ps: String): String {
      val positioned = ps.mapIndexed { i, c ->
        if (c == PRIMARY || c == SECONDARY) {
          val j = (i until ps.length).first { ps[it] in VOWELS }
          (j - 0.5) to c
        } else {
          i.toDouble() to c
        }
      }
      return positioned.sortedWith(compareBy({ it.first }, { it.second })).map { it.second }.joinToString("")
    }

    /** Python's grow_dictionary: add capitalised / lower-case variants. */
    private fun grow(d: Map<String, Any>): Map<String, Any> {
      val out = HashMap<String, Any>(d.size * 2)
      for ((k, v) in d) {
        if (k.length < 2) continue
        val lower = k.lowerRoot()
        if (k == lower) {
          val cap = k.capitalizePy()
          if (k != cap) out[cap] = v
        } else if (k == lower.capitalizePy()) {
          out[lower] = v
        }
      }
      out.putAll(d)
      return out
    }

    /** Read a dictionary written by scripts/setup-kokoro.sh. */
    fun readTsv(reader: BufferedReader): Map<String, Any> {
      val out = HashMap<String, Any>(200_000)
      reader.forEachLine { line ->
        if (line.isEmpty()) return@forEachLine
        val cols = line.split('\t')
        if (cols.size == 2 && '=' !in cols[1]) {
          out[cols[0]] = cols[1]
        } else {
          val map = LinkedHashMap<String, String?>()
          for (c in cols.drop(1)) {
            val eq = c.indexOf('=')
            map[c.substring(0, eq)] = c.substring(eq + 1).ifEmpty { null }
          }
          out[cols[0]] = map
        }
      }
      return out
    }
  }
}

internal fun String.lowerRoot() = lowercase(Locale.ROOT)
internal fun String.upperRoot() = uppercase(Locale.ROOT)
internal fun String.capitalizePy() = if (isEmpty()) this else substring(0, 1).upperRoot() + substring(1).lowerRoot()
