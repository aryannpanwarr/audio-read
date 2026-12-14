package com.audioreadnative.ribbit

import android.content.Context
import com.audioreadnative.LogStore
import java.io.File
import java.io.InputStream

/** One synthesized sentence, with when each word starts. */
class Utterance(
  val samples: FloatArray,
  val sampleRate: Int,
  /** Character span [start, end) in the spoken text, and its start in samples. */
  val words: List<WordTiming>,
)

data class WordTiming(val start: Int, val end: Int, val atSample: Int)

/** The two voices the model carries. [id] is what the app saves and passes around. */
enum class Speaker(val id: String, internal val male: Float, internal val female: Float) {
  MALE("ribbit-male", 1f, 0f),
  FEMALE("ribbit-female", 0f, 1f);

  companion object {
    fun of(id: String?): Speaker? = entries.firstOrNull { it.id == id }
  }
}

/**
 * The natural voice: Ribbit, a 9 MB two-voice model on its own C++ engine (libribbit.so).
 *
 * Text goes through [EnglishG2P], a port of misaki, the front end the model was
 * trained with; it mispronounces with anything else. Words missing from the
 * dictionaries go to [RibbitFallback].
 *
 * Assets and the native library come from scripts/setup-ribbit.sh.
 */
class RibbitVoice private constructor(
  private val engine: Long,
  private val g2p: EnglishG2P,
  private val vocab: Map<Char, Long>,
) {
  /** One model call: its audio, and how many frames each input id lasts. */
  private class Part(val samples: FloatArray, val durations: LongArray)

  /** Synthesize [text]. Blocking; call off the main thread. */
  @Synchronized
  fun synthesize(text: String, speed: Float, speaker: Speaker): Utterance {
    val g = g2p.phonemizeWithWords(text)
    // idAt[i] = how many model ids come before phoneme character i (unknown symbols are dropped).
    val idAt = IntArray(g.phonemes.length + 1)
    val ids = ArrayList<Long>(g.phonemes.length)
    g.phonemes.forEachIndexed { i, ch ->
      idAt[i] = ids.size
      vocab[ch]?.let { ids += it }
    }
    idAt[g.phonemes.length] = ids.size

    val pieces = pieceRanges(ids, vocab[' '])
    val parts = pieces.map { run(ids.subList(it.first, it.last + 1), speed, speaker) }
    val samples = if (parts.size == 1) {
      parts[0].samples
    } else {
      FloatArray(parts.sumOf { it.samples.size }).also { out ->
        var at = 0
        for (p in parts) {
          System.arraycopy(p.samples, 0, out, at, p.samples.size)
          at += p.samples.size
        }
      }
    }
    val starts = wordStartSamples(
      g.words.map { idAt[it.phonemeStart] }.toIntArray(),
      pieces,
      parts.map { it.durations },
      parts.map { it.samples.size },
      SAMPLES_PER_FRAME,
    )
    val words = g.words.indices.filter { starts[it] >= 0 }
      .map { WordTiming(g.words[it].textStart, g.words[it].textEnd, starts[it]) }
    return Utterance(samples, SAMPLE_RATE, words)
  }

  private fun run(ids: List<Long>, speed: Float, speaker: Speaker): Part {
    if (ids.isEmpty()) return Part(FloatArray(0), LongArray(0))
    val padded = LongArray(ids.size + 2).also { ids.forEachIndexed { i, id -> it[i + 1] = id } }
    val durations = LongArray(padded.size)
    return Part(RibbitNative.synth(engine, padded, speaker.male, speaker.female, speed, durations), durations)
  }

  fun close() = RibbitNative.free(engine)

  companion object {
    private const val MAX_IDS = 510
    private const val ASSET_DIR = "ribbit"
    private const val SAMPLE_RATE = 24000

    /** Audio samples per duration frame. */
    private const val SAMPLES_PER_FRAME = 256

    /** Load from the APK's assets. Takes about a second; call off the main thread. */
    fun load(context: Context, threads: Int): RibbitVoice {
      val assets = context.assets
      val t0 = System.nanoTime()
      // The engine maps its weights from a real file: copied once per app version.
      val dir = File(context.noBackupFilesDir, ASSET_DIR)
      val marker = File(dir, ".version")
      val version = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
      if (!marker.isFile || marker.readText() != version) {
        dir.deleteRecursively()
        dir.mkdirs()
        for (name in listOf("ribbit.bin", "g2p.bin")) {
          assets.open("$ASSET_DIR/$name").use { i -> File(dir, name).outputStream().use { o -> i.copyTo(o) } }
        }
        File(context.noBackupFilesDir, "kokoro").deleteRecursively() // the voice before 1.1
        marker.writeText(version) // last, so an interrupted copy is redone
      }
      val g2p = EnglishG2P.load(
        assets.open("$ASSET_DIR/g2p/us_gold.tsv"),
        assets.open("$ASSET_DIR/g2p/us_silver.tsv"),
        RibbitFallback.create(assets.open("$ASSET_DIR/oov_table.tsv"), File(dir, "g2p.bin")),
      )
      val vocab = readVocab(assets.open("$ASSET_DIR/tokens.txt").bufferedReader(Charsets.UTF_8).readLines())
      val t1 = System.nanoTime()
      val engine = RibbitNative.load(File(dir, "ribbit.bin").absolutePath, threads)
      check(engine != 0L) { "Ribbit engine failed to load" }
      LogStore.write(
        "AudioReadRibbit",
        "load: data+g2p %.2fs, model %.2fs, threads=%d".format((t1 - t0) / 1e9, (System.nanoTime() - t1) / 1e9, threads),
      )
      return RibbitVoice(engine, g2p, vocab)
    }

    /** tokens.txt: "<symbol> <id>" per line; the space symbol's line starts with a space. */
    private fun readVocab(lines: List<String>): Map<Char, Long> = buildMap {
      for (line in lines) {
        val cut = line.lastIndexOf(' ')
        if (cut < 0) continue
        val symbol = line.substring(0, cut).ifEmpty { " " }
        symbol.singleOrNull()?.let { put(it, line.substring(cut + 1).trim().toLong()) }
      }
    }

    /**
     * Split ids into model-sized pieces of at most [MAX_IDS]: cut at the last
     * space at or before the limit and drop that space, so no piece starts or
     * ends with a pause token; cut hard only if a run has no space at all.
     */
    internal fun pieceRanges(ids: List<Long>, space: Long?): List<IntRange> {
      val out = mutableListOf<IntRange>()
      var start = 0
      while (ids.size - start > MAX_IDS) {
        val cut = (start + MAX_IDS downTo start + 1).firstOrNull { ids[it] == space }
        if (cut != null) {
          out += start until cut
          start = cut + 1
        } else {
          out += start until start + MAX_IDS
          start += MAX_IDS
        }
      }
      if (start < ids.size || out.isEmpty()) out += start until ids.size
      return out
    }

    /**
     * Sample at which each word starts, from the model's durations; -1 for a
     * word whose first id was dropped at a piece cut. In each piece,
     * durations[0] is the leading pad and durations[k + 1] belongs to its k-th
     * id; pieces play one after another. Starts move one frame early, so the
     * highlight lands as the word begins (measured bias +23 ms vs forced alignment).
     */
    internal fun wordStartSamples(
      wordIdStarts: IntArray,
      pieces: List<IntRange>,
      durations: List<LongArray>,
      pieceSamples: List<Int>,
      samplesPerFrame: Int,
    ): IntArray {
      val idSample = IntArray((pieces.lastOrNull()?.last ?: -1) + 1) { -1 }
      var sampleBase = 0
      for ((p, range) in pieces.withIndex()) {
        val d = durations[p]
        var frames = d.getOrElse(0) { 0L }
        for ((k, id) in range.withIndex()) {
          idSample[id] = sampleBase + (frames * samplesPerFrame).toInt()
          frames += d.getOrElse(k + 1) { 0L }
        }
        sampleBase += pieceSamples[p]
      }
      return IntArray(wordIdStarts.size) { i ->
        val a = wordIdStarts[i]
        val at = if (a in idSample.indices) idSample[a] else -1
        if (at < 0) -1 else (at - samplesPerFrame).coerceAtLeast(0)
      }
    }
  }
}

/** JNI binding to libribbit.so, Ribbit's own C++ engine (int8, ARM NEON). */
internal object RibbitNative {
  init {
    System.loadLibrary("ribbit")
  }

  @JvmStatic external fun load(path: String, threads: Int): Long

  /** [ids] with the 0 pads; fills [durOut] (same length) with frames per id; returns 24 kHz audio. */
  @JvmStatic external fun synth(handle: Long, ids: LongArray, male: Float, female: Float, speed: Float, durOut: LongArray): FloatArray

  @JvmStatic external fun free(handle: Long)

  @JvmStatic external fun g2pLoad(path: String): Long

  /** Phonemes for an unknown word, or null when it has symbols the guesser does not know. */
  @JvmStatic external fun g2pGuess(handle: Long, word: String): String?
}

/**
 * Pronunciations for words the dictionaries do not know, about 1 in 150-200 in
 * book text: first the guesses the voice was trained on (oov_table.tsv, so
 * training and phone agree exactly), then the guesser model (g2p.bin).
 */
class RibbitFallback private constructor(private val table: Map<String, String>, private val handle: Long) : G2PFallback {
  private val cache = HashMap<String, String?>()

  @Synchronized
  override fun phonemize(word: String): String? =
    table[word] ?: cache.getOrPut(word) { RibbitNative.g2pGuess(handle, word) }

  companion object {
    /** Null if its files are missing or broken: unknown words are then skipped. */
    fun create(table: InputStream, model: File): RibbitFallback? = runCatching {
      val known = table.bufferedReader(Charsets.UTF_8).useLines { lines ->
        lines.mapNotNull { l -> l.split('\t').takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
      }
      val handle = RibbitNative.g2pLoad(model.absolutePath)
      check(handle != 0L)
      RibbitFallback(known, handle)
    }.onFailure { LogStore.write("AudioReadRibbit", "word guesser failed to load: $it") }.getOrNull()
  }
}
