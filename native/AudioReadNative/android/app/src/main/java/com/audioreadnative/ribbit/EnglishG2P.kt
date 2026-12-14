package com.audioreadnative.ribbit

import java.io.InputStream

/** One token on its way through the G2P; mirrors misaki's MToken. */
internal class MToken(
  var text: String,
  var tag: String?,
  var whitespace: String,
  var phonemes: String? = null,
  var isHead: Boolean = true,
  var alias: String? = null,
  var stress: Double? = null,
  var currency: String? = null,
  var numFlags: String = "",
  var prespace: Boolean = false,
  var rating: Int? = null,
) {
  fun copy(text: String = this.text, whitespace: String = this.whitespace) = MToken(
    text, tag, whitespace, phonemes, isHead, alias, stress, currency, numFlags, prespace, rating,
  )
}

/** What the next word starts with, which changes "the", "to", "a"... */
internal data class TokenContext(val futureVowel: Boolean? = null, val futureTo: Boolean = false)

/**
 * Pronunciation for words the dictionaries do not know (names, Latin, coinages).
 * Returns misaki-style phonemes, or null to drop the word.
 */
fun interface G2PFallback {
  fun phonemize(word: String): String?
}

/**
 * English text to phonemes: misaki's G2P without spaCy.
 *
 * Ribbit was trained on misaki's output, so this follows misaki/en.py `G2P`
 * step for step. The one substitution is spaCy: its tokenizer is approximated
 * by [tokenize], and its part-of-speech tagger by [tag], a rule table measured
 * to give the same word error rate as full misaki (0.016 over 25 sentences;
 * 1 word in 303 pronounced differently, a "read" heteronym).
 *
 * @param fallback for out-of-dictionary words; without one they are silent,
 *   which is how a 7M distill run through stock misaki drops names.
 * @param heteronymRules small extras beyond the measured rule table ("had
 *   read" -> past tense). Off reproduces the measured configuration exactly.
 */
class EnglishG2P internal constructor(
  private val lexicon: Lexicon,
  private val fallback: G2PFallback? = null,
  private val heteronymRules: Boolean = true,
) {
  /** Unknown words become this; empty means they are dropped. */
  private val unk = ""

  fun phonemize(text: String): String = phonemizeWithWords(text).phonemes

  /** Phonemes plus, for each spoken word, where it sits in [text] and in the phonemes. */
  class Result(val phonemes: String, val words: List<WordSpan>)

  /** A word's character span in the input and its phoneme span in [Result.phonemes]. */
  data class WordSpan(val textStart: Int, val textEnd: Int, val phonemeStart: Int, val phonemeEnd: Int)

  fun phonemizeWithWords(text: String): Result {
    val trimmed = text.trimStart()
    val tokens = retokenize(tokenize(trimmed))
    var ctx = TokenContext()
    for (i in tokens.indices.reversed()) {
      when (val w = tokens[i]) {
        is MToken -> {
          if (w.phonemes == null) {
            val r = lexicon.phonemize(w.copy(), ctx)
            w.phonemes = r.phonemes
            w.rating = r.rating
          }
          if (w.phonemes == null && fallback != null) {
            w.phonemes = fallback.phonemize(w.text)
            w.rating = 2
          }
          ctx = tokenContext(ctx, w.phonemes, w)
        }
        is List<*> -> {
          @Suppress("UNCHECKED_CAST")
          ctx = resolveGroup(w as List<MToken>, ctx)
        }
      }
    }
    val sb = StringBuilder()
    val words = mutableListOf<WordSpan>()
    // Tokens come out in input order, so each is found at or after the last one.
    var cursor = 0
    val lead = text.length - trimmed.length
    for (t in tokens) {
      @Suppress("UNCHECKED_CAST")
      val tk = if (t is List<*>) merge(t as List<MToken>, unk) else t as MToken
      // Kokoro v1.0 phoneme set, which Ribbit also uses (not misaki "2.0"): flap and glottal stop folded.
      val ps = tk.phonemes?.replace('ɾ', 'T')?.replace('ʔ', 't') ?: unk
      val at = trimmed.indexOf(tk.text, cursor)
      if (at >= 0) {
        cursor = at + tk.text.length
        if (ps.isNotEmpty() && tk.text.any { it.isLetterOrDigit() }) {
          words += WordSpan(lead + at, lead + cursor, sb.length, sb.length + ps.length)
        }
      }
      sb.append(ps).append(tk.whitespace)
    }
    return Result(sb.toString(), words)
  }

  /** misaki's multi-token word loop: longest known span first, right to left. */
  private fun resolveGroup(w: List<MToken>, ctxIn: TokenContext): TokenContext {
    var ctx = ctxIn
    var left = 0
    var right = w.size
    var shouldFallback = false
    while (left < right) {
      val span = w.subList(left, right)
      val tk = if (span.any { it.alias != null || it.phonemes != null }) null else merge(span, null)
      val r = if (tk == null) Lexicon.Result(null, null) else lexicon.phonemize(tk, ctx)
      if (r.phonemes != null) {
        w[left].phonemes = r.phonemes
        w[left].rating = r.rating
        for (x in w.subList(left + 1, right)) x.phonemes = ""
        ctx = tokenContext(ctx, r.phonemes, tk!!)
        right = left
        left = 0
      } else if (left + 1 < right) {
        left += 1
      } else {
        right -= 1
        val last = w[right]
        if (last.phonemes == null) {
          if (last.text.all { it in SUBTOKEN_JUNKS }) {
            last.phonemes = ""
            last.rating = 3
          } else if (fallback != null) {
            shouldFallback = true
            break
          }
        }
        left = 0
      }
    }
    if (shouldFallback) {
      val tk = merge(w, null)
      w[0].phonemes = fallback!!.phonemize(tk.text)
      w[0].rating = 2
      for (x in w.drop(1)) x.phonemes = ""
    } else {
      resolveTokens(w)
    }
    return ctx
  }

  // ---- tokenization: spaCy's tokenizer, approximately ---------------------

  internal fun tokenize(text: String): List<MToken> {
    val pieces = mutableListOf<Pair<String, Boolean>>() // text, followed by whitespace
    for (m in Regex("\\S+").findAll(text)) {
      val chunk = split(m.value)
      chunk.forEachIndexed { i, s -> pieces += s to (i == chunk.lastIndex && m.range.last + 1 < text.length) }
    }
    val out = ArrayList<MToken>(pieces.size)
    for ((i, p) in pieces.withIndex()) {
      val prevWs = i == 0 || pieces[i - 1].second
      out += MToken(p.first, tag(p.first, prevWs), if (p.second) " " else "")
    }
    if (heteronymRules) applyHeteronymRules(out)
    return out
  }

  /** Split one whitespace-free chunk into spaCy-like tokens. */
  private fun split(chunk: String): List<String> {
    val prefix = mutableListOf<String>()
    val suffix = ArrayDeque<String>()
    var s = chunk
    while (s.isNotEmpty()) {
      val c = s[0]
      if (c in PREFIX_CHARS && s.length > 0) {
        prefix += c.toString(); s = s.substring(1)
      } else if (s.startsWith("...")) {
        prefix += "..."; s = s.substring(3)
      } else {
        break
      }
    }
    while (s.isNotEmpty()) {
      if (s in ABBREVIATIONS || ABBREV_DOTTED.matches(s)) break
      when {
        s.endsWith("...") -> { suffix.addFirst("..."); s = s.dropLast(3) }
        s.last() in SUFFIX_CHARS -> { suffix.addFirst(s.last().toString()); s = s.dropLast(1) }
        s.last() == '.' && s.length > 1 -> { suffix.addFirst("."); s = s.dropLast(1) }
        s == "." -> { suffix.addFirst("."); s = "" }
        else -> break
      }
    }
    val middle = if (s.isEmpty()) emptyList() else INFIX.split(s).let { parts ->
      // Keep the dashes themselves as tokens.
      val dashes = INFIX.findAll(s).map { it.value }.toList()
      buildList {
        parts.forEachIndexed { i, part ->
          if (part.isNotEmpty()) add(part)
          if (i < dashes.size) add(dashes[i])
        }
      }
    }
    return prefix + middle + suffix
  }

  /** The part-of-speech rule table that replaces spaCy's tagger. */
  private fun tag(text: String, prevWs: Boolean): String = when {
    text.any { it.isDigit() } -> "CD"
    text in LITE_PUNCT -> text
    text == ";" -> ":"
    text == "!" || text == "?" -> "."
    text == "£" || text == "€" || text == "¥" -> "$"
    text == "..." || text == "…" -> ":"
    text == "\"" -> if (prevWs) "``" else "''"
    text == "“" -> "``"
    text == "”" -> "''"
    text == "-" && !prevWs -> "HYPH"
    text == "-" || text == "–" || text == "—" -> ":"
    text == "(" -> "-LRB-"
    text == ")" -> "-RRB-"
    text.lowerRoot() in CLOSED_CLASS -> CLOSED_CLASS.getValue(text.lowerRoot())
    // All capitals: an acronym ("BBC") is spelled out, but a heading word
    // ("VIRTUES") is read as the word. misaki keys this on a part-of-speech tag
    // and word length, which spelled out headings of seven letters or fewer.
    text.length > 1 && text == text.upperRoot() && text.any { it.isLetter() } &&
      !lexicon.isWord(text.lowerRoot()) -> "NNP"
    else -> "X"
  }

  /** A few heteronyms the rule table gets wrong, fixed from the previous word. */
  private fun applyHeteronymRules(tokens: List<MToken>) {
    for (i in 1 until tokens.size) {
      val prev = tokens[i - 1].text.lowerRoot()
      val word = tokens[i]
      if (word.tag != "X") continue
      when (prev) {
        in PERFECT_AUX -> word.tag = "VBN"
        in VERB_BEFORE -> word.tag = "VB"
      }
    }
  }

  // ---- misaki's post-tokenization steps ---------------------------------

  /** misaki `retokenize`: subtokenize, tag punctuation, group unspaced pieces. */
  internal fun retokenize(tokens: List<MToken>): List<Any> {
    val words = mutableListOf<Any>()
    var currency: String? = null
    for ((i, token) in tokens.withIndex()) {
      val tks = if (token.alias == null && token.phonemes == null) {
        subtokenize(token.text).map {
          MToken(it, token.tag, "", numFlags = token.numFlags, stress = token.stress)
        }
      } else {
        listOf(token)
      }
      if (tks.isEmpty()) continue
      tks.last().whitespace = token.whitespace
      for ((j, tk) in tks.withIndex()) {
        if (tk.alias != null || tk.phonemes != null) {
          // already resolved
        } else if (tk.tag == "$" && tk.text in Lexicon.CURRENCIES) {
          currency = tk.text
          tk.phonemes = ""
          tk.rating = 4
        } else if (tk.tag == ":" && (tk.text == "-" || tk.text == "–")) {
          tk.phonemes = "—"
          tk.rating = 3
        } else if (tk.tag in PUNCT_TAGS && !tk.text.all { it.lowercaseChar() in 'a'..'z' }) {
          tk.phonemes = PUNCT_TAG_PHONEMES[tk.tag] ?: tk.text.filter { it in PUNCTS }
          tk.rating = 4
        } else if (currency != null) {
          if (tk.tag != "CD") {
            currency = null
          } else if (j + 1 == tks.size && (i + 1 == tokens.size || tokens[i + 1].tag != "CD")) {
            tk.currency = currency
          }
        } else if (0 < j && j < tks.size - 1 && tk.text == "2" &&
          (tks[j - 1].text.last().toString() + tks[j + 1].text.first()).all { it.isLetter() }
        ) {
          tk.alias = "to"
        }

        val lastGroup = words.lastOrNull() as? MutableList<*>
        if (tk.alias != null || tk.phonemes != null) {
          words += tk
        } else if (lastGroup != null && (lastGroup.last() as MToken).whitespace.isEmpty()) {
          tk.isHead = false
          @Suppress("UNCHECKED_CAST")
          (lastGroup as MutableList<MToken>) += tk
        } else {
          words += if (tk.whitespace.isNotEmpty()) tk else mutableListOf(tk)
        }
      }
    }
    return words.map { if (it is MutableList<*> && it.size == 1) it[0]!! else it }
  }

  private fun tokenContext(ctx: TokenContext, ps: String?, token: MToken): TokenContext {
    var vowel = ctx.futureVowel
    if (!ps.isNullOrEmpty()) {
      val c = ps.firstOrNull { it in Lexicon.VOWELS || it in Lexicon.CONSONANTS || it in NON_QUOTE_PUNCTS }
      if (c != null) vowel = if (c in NON_QUOTE_PUNCTS) null else c in Lexicon.VOWELS
    }
    val futureTo = token.text == "to" || token.text == "To" ||
      (token.text == "TO" && (token.tag == "TO" || token.tag == "IN"))
    return TokenContext(vowel, futureTo)
  }

  /** misaki `resolve_tokens`: punctuation inside a word, and stress balance. */
  private fun resolveTokens(tokens: List<MToken>) {
    val text = tokens.dropLast(1).joinToString("") { it.text + it.whitespace } + tokens.last().text
    val kinds = text.filter { it !in SUBTOKEN_JUNKS }
      .map { if (it.isLetter()) 0 else if (it in '0'..'9') 1 else 2 }.toSet()
    val prespace = ' ' in text || '/' in text || kinds.size > 1
    for ((i, tk) in tokens.withIndex()) {
      if (tk.phonemes == null) {
        if (i == tokens.lastIndex && tk.text.length == 1 && tk.text[0] in NON_QUOTE_PUNCTS) {
          tk.phonemes = tk.text
          tk.rating = 3
        } else if (tk.text.all { it in SUBTOKEN_JUNKS }) {
          tk.phonemes = ""
          tk.rating = 3
        }
      } else if (i > 0) {
        tk.prespace = prespace
      }
    }
    if (prespace) return
    val indices = tokens.withIndex().filter { !it.value.phonemes.isNullOrEmpty() }.map { (i, tk) ->
      Triple(Lexicon.PRIMARY in tk.phonemes!!, stressWeight(tk.phonemes!!), i)
    }
    if (indices.size == 2 && tokens[indices[0].third].text.length == 1) {
      val i = indices[1].third
      tokens[i].phonemes = Lexicon.applyStress(tokens[i].phonemes, -0.5)
      return
    } else if (indices.size < 2 || indices.count { it.first } <= (indices.size + 1) / 2) {
      return
    }
    val sorted = indices.sortedWith(compareBy({ it.first }, { it.second }, { it.third }))
    for ((_, _, i) in sorted.take(indices.size / 2)) {
      tokens[i].phonemes = Lexicon.applyStress(tokens[i].phonemes, -0.5)
    }
  }

  companion object {
    /** Load from the dictionaries written by scripts/setup-ribbit.sh. */
    fun load(gold: InputStream, silver: InputStream, fallback: G2PFallback? = null, heteronymRules: Boolean = true) =
      EnglishG2P(
        Lexicon(
          Lexicon.readTsv(gold.bufferedReader(Charsets.UTF_8)),
          Lexicon.readTsv(silver.bufferedReader(Charsets.UTF_8)),
        ),
        fallback,
        heteronymRules,
      )

    private val SUBTOKEN = Regex(
      "^['‘’]+|\\p{Lu}(?=\\p{Lu}\\p{Ll})|(?:^-)?(?:\\d?[,.]?\\d)+|[-_]+|['‘’]{2,}|" +
        "\\p{L}*?(?:['‘’]\\p{L})*?\\p{Ll}(?=\\p{Lu})|\\p{L}+(?:['‘’]\\p{L})*|[^-_\\p{L}'‘’\\d]|['‘’]+$",
    )

    fun subtokenize(word: String): List<String> = SUBTOKEN.findAll(word).map { it.value }.toList()

    private val SUBTOKEN_JUNKS = "',-._‘’/".toSet()
    private val PUNCTS = ";:,.!?—…\"“”".toSet()
    private val NON_QUOTE_PUNCTS = PUNCTS - "\"“”".toSet()
    private val PUNCT_TAGS = setOf(".", ",", "-LRB-", "-RRB-", "``", "\"\"", "''", ":", "$", "#", "NFP")
    private val PUNCT_TAG_PHONEMES = mapOf(
      "-LRB-" to "(", "-RRB-" to ")", "``" to "“", "\"\"" to "”", "''" to "”",
    )
    private val DIPHTHONGS = "AIOQWYʤʧ".toSet()
    private fun stressWeight(ps: String) = ps.sumOf { if (it in DIPHTHONGS) 2L else 1L }.toInt()

    private val LITE_PUNCT = setOf(".", ",", ":", "$", "#", "``", "''")
    private val CLOSED_CLASS: Map<String, String> = buildMap {
      "a an the this these those every each some any no".split(" ").forEach { put(it, "DT") }
      // In running prose "that" is mostly a complementizer: unstressed ðæt.
      put("that", "IN")
      ("in on at of for with by from into onto upon about over under after before through during " +
        "without within between among against as than").split(" ").forEach { put(it, "IN") }
      "and or but nor".split(" ").forEach { put(it, "CC") }
      put("to", "TO")
      "i you he she it we they me him her us them".split(" ").forEach { put(it, "PRP") }
      "my your his its our their".split(" ").forEach { put(it, "PRP$") }
    }
    // Not was/were/been: there the next word is usually an adjective ("was close").
    private val PERFECT_AUX = setOf("had", "has", "have", "having", "'d", "'ve")
    private val VERB_BEFORE = setOf(
      "to", "will", "would", "can", "could", "shall", "should", "may", "might", "must",
      "do", "does", "did", "don't", "doesn't", "didn't", "won't", "can't", "couldn't", "wouldn't", "shouldn't",
    )

    private val PREFIX_CHARS = "\"“‘'([{¿¡*$£€#".toSet()
    private val SUFFIX_CHARS = "\"”’')]},;:!?…%*".toSet()
    private val INFIX = Regex("—|–|--+|(?<=\\p{L})-(?=\\p{L})")
    private val ABBREV_DOTTED = Regex("(?:\\p{L}\\.){2,}|\\p{Lu}\\.")
    private val ABBREVIATIONS = setOf(
      "Mr.", "Mrs.", "Ms.", "Dr.", "St.", "Mt.", "Jr.", "Sr.", "Prof.", "Rev.", "Gen.", "Gov.",
      "Sen.", "Rep.", "Capt.", "Col.", "Lt.", "Sgt.", "Co.", "Corp.", "Inc.", "Ltd.", "vs.", "etc.",
      "Jan.", "Feb.", "Mar.", "Apr.", "Jun.", "Jul.", "Aug.", "Sep.", "Sept.", "Oct.", "Nov.", "Dec.",
      "No.", "vol.", "pp.", "ed.", "Ave.", "Blvd.", "a.m.", "p.m.", "e.g.", "i.e.", "viz.", "cf.",
    )
  }

  /** misaki `merge_tokens`. */
  private fun merge(tokens: List<MToken>, unk: String?): MToken {
    val stresses = tokens.mapNotNull { it.stress }.toSet()
    val currencies = tokens.mapNotNull { it.currency }
    val ratings = tokens.map { it.rating }
    val phonemes = if (unk == null) {
      null
    } else {
      val sb = StringBuilder()
      for (tk in tokens) {
        if (tk.prespace && sb.isNotEmpty() && !sb.last().isWhitespace() && !tk.phonemes.isNullOrEmpty()) sb.append(' ')
        sb.append(tk.phonemes ?: unk)
      }
      sb.toString()
    }
    return MToken(
      text = tokens.dropLast(1).joinToString("") { it.text + it.whitespace } + tokens.last().text,
      tag = tokens.maxByOrNull { t -> t.text.sumOf { c -> if (c == c.lowercaseChar()) 1L else 2L } }!!.tag,
      whitespace = tokens.last().whitespace,
      phonemes = phonemes,
      isHead = tokens.first().isHead,
      stress = if (stresses.size == 1) stresses.first() else null,
      currency = currencies.maxOrNull(),
      numFlags = tokens.flatMap { it.numFlags.toList() }.toSortedSet().joinToString(""),
      prespace = tokens.first().prespace,
      rating = if (ratings.any { it == null }) null else ratings.filterNotNull().minOrNull(),
    )
  }
}
