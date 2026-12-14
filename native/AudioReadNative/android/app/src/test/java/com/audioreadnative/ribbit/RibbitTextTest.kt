package com.audioreadnative.ribbit

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Needs scripts/setup-ribbit.sh to have run (for the dictionaries). */
class RibbitTextTest {

  private val g2p by lazy {
    val dir = File("src/main/assets/ribbit/g2p")
    EnglishG2P.load(File(dir, "us_gold.tsv").inputStream(), File(dir, "us_silver.tsv").inputStream())
  }

  @Test
  fun shortTextIsOneChunk() {
    val text = "The village lay three miles north of the river."
    assertEquals(listOf(text.indices), RibbitEngine.chunkRanges(text))
  }

  @Test
  fun cutsOnlyAtSentenceEnds() {
    val text = "When on board H.M.S. Beagle, as naturalist, I was much struck with certain facts. " +
      "These facts seemed to me to throw some light on the origin of species. Dr. Smith agreed."
    val chunks = RibbitEngine.chunkRanges(text).map { text.substring(it).trim() }
    assertEquals(
      listOf(
        "When on board H.M.S. Beagle, as naturalist, I was much struck with certain facts.",
        "These facts seemed to me to throw some light on the origin of species.",
        "Dr. Smith agreed.",
      ),
      chunks,
    )
  }

  @Test
  fun splitsOnlyVeryLongSentencesAtNaturalBreaks() {
    val clause = "and the river ran on past the town where nobody remembered the old names"
    val text = "It began quietly, " + List(6) { clause }.joinToString(", ") + "; then it ended."
    val chunks = RibbitEngine.chunkRanges(text)
    val words = { r: IntRange -> text.substring(r).trim().split(Regex("\\s+")).size }
    assertTrue(chunks.size > 1)
    assertTrue("others bounded", chunks.all { words(it) <= 60 })
    assertTrue("cuts at punctuation", chunks.dropLast(1).all { text.substring(it).trim().last() in ",;:" })
    assertEquals("chunks tile the text", text, chunks.joinToString("") { text.substring(it) })
  }

  @Test
  fun wordSpansPointAtTheirWords() {
    val text = "  Mr. O'Brien paid \$3.50 for 2nd-hand stuff, didn't he?"
    val r = g2p.phonemizeWithWords(text)
    val spoken = r.words.map { text.substring(it.textStart, it.textEnd) }
    // misaki tokens: punctuation is its own token; O'Brien needs the
    // unknown-word fallback, which unit tests run without, so it has no phonemes here.
    assertEquals(listOf("Mr.", "paid", "3.50", "for", "2nd-hand", "stuff", "didn't", "he"), spoken)
    // Every span's phonemes are a slice of the full phoneme string, in order.
    var last = -1
    for (w in r.words) {
      assertTrue(w.phonemeStart >= last && w.phonemeEnd <= r.phonemes.length)
      last = w.phonemeEnd
    }
  }

  /** Golden word timings from Python (our export's durations), if present. */
  @Test
  fun wordTimingMatchesGolden() {
    val file = File(System.getenv("TIMING_GOLDEN") ?: "${System.getProperty("user.home")}/.cache/kokoro-eval/timing_golden.jsonl")
    if (!file.exists()) return
    var cases = 0
    file.forEachLine { line ->
      val j = org.json.JSONObject(line)
      val ids = j.getJSONArray("ids").let { a -> List(a.length()) { a.getLong(it) } }
      val pieces = j.getJSONArray("pieces").let { a -> List(a.length()) { a.getJSONObject(it) } }
      val ranges = RibbitVoice.pieceRanges(ids, 16L)
      assertEquals(j.getString("text"), pieces.map { it.getInt("idStart") until it.getInt("idEnd") }, ranges)
      val words = j.getJSONArray("words").let { a -> List(a.length()) { a.getJSONObject(it) } }
      val starts = RibbitVoice.wordStartSamples(
        words.map { it.getInt("idStart") }.toIntArray(),
        ranges,
        pieces.map { pc -> pc.getJSONArray("durations").let { d -> LongArray(d.length()) { d.getLong(it) } } },
        pieces.map { it.getInt("audioSamples") },
        600,
      )
      val expected = j.getJSONArray("expected_start_samples").let { a -> List(a.length()) { a.getInt(it) } }
      assertEquals(j.getString("text"), expected, starts.toList())
      cases++
    }
    println("TIMING GOLDEN $cases cases")
  }

  @Test
  fun trimsEdgeSilenceAndMovesWordTimes() {
    val rate = 24000
    // 0.35 s silence, 1 s of "speech", 0.5 s silence.
    val samples = FloatArray((0.35 * rate).toInt()) + FloatArray(rate) { 0.2f } + FloatArray(rate / 2)
    val u = Utterance(samples, rate, listOf(WordTiming(0, 3, (0.35 * rate).toInt()), WordTiming(4, 9, (0.85 * rate).toInt())))
    val t = RibbitEngine.trimSilence(u, 200)
    val ms = rate / 1000
    assertEquals("50 ms kept before speech", 50 * ms, t.words[0].atSample)
    assertEquals("word spacing unchanged", u.words[1].atSample - u.words[0].atSample, t.words[1].atSample - t.words[0].atSample)
    assertEquals("200 ms kept after a sentence", 50 * ms + rate + 200 * ms, t.samples.size)
    assertEquals(50 * ms + rate + 120 * ms, RibbitEngine.trimSilence(u, 120).samples.size)
  }

  @Test
  fun readsCapitalisedHeadingsAsWordsButSpellsAcronyms() {
    val heading = g2p.phonemize("THE VIRTUES OF UNLIKENESS")
    assertEquals(g2p.phonemize("the virtues of unlikeness").replace("ˌ", "").replace("ˈ", ""), heading.replace("ˌ", "").replace("ˈ", ""))
    val method = g2p.phonemize("THE METHOD")
    assertTrue("METHOD read as a word: $method", method.contains("mˈɛθəd") || method.contains("mɛθəd"))
    val bbc = g2p.phonemize("BBC")
    assertTrue("acronym spelled: $bbc", bbc.count { it == 'ˈ' || it == 'ˌ' } >= 2)
  }

  @Test
  fun pausesFollowTheText() {
    assertEquals(RibbitEngine.HEADING_MS, RibbitEngine.pauseAfter("THE VIRTUES OF UNLIKENESS", unitEnd = true, paragraph = false))
    assertEquals(RibbitEngine.SENTENCE_MS, RibbitEngine.pauseAfter("He said no.", unitEnd = true, paragraph = false))
    assertEquals(RibbitEngine.PARAGRAPH_MS, RibbitEngine.pauseAfter("The end.", unitEnd = true, paragraph = true))
    assertEquals(RibbitEngine.SENTENCE_MS, RibbitEngine.pauseAfter("\"It rained.\"", unitEnd = false, paragraph = true))
    assertEquals(RibbitEngine.CLAUSE_MS, RibbitEngine.pauseAfter("and then, ", unitEnd = false, paragraph = true))
  }

  /** The voice often leaves less silence than the pause: it must be made up with zeros, not read past the end. */
  @Test
  fun pauseLongerThanTheAudioIsPaddedWithSilence() {
    val rate = 24000
    val ms = rate / 1000
    val speech = FloatArray(rate) { 0.5f }
    val u = Utterance(speech + FloatArray(20 * ms), rate, listOf(WordTiming(0, 4, 0)))
    for (pause in listOf(0, 20, 150, 400, 650, 700)) {
      val t = RibbitEngine.trimSilence(u, pause)
      assertEquals(rate + pause * ms, t.samples.size)
      assertTrue(t.samples.take(rate).all { it == 0.5f })
      assertTrue(t.samples.drop(rate).all { it == 0f })
    }
  }
}
