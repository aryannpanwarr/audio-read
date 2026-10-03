package com.audioreadnative.kokoro

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.audioreadnative.LogStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

/** One synthesized sentence, with when each word starts. */
class Utterance(
  val samples: FloatArray,
  val sampleRate: Int,
  /** Character span [start, end) in the spoken text, and its start in samples. */
  val words: List<WordTiming>,
)

data class WordTiming(val start: Int, val end: Int, val atSample: Int)

/**
 * The neural voice: Kokoro-7M-Distill (8.7 MB, one voice), run on the CPU.
 *
 * Text goes through [EnglishG2P], a port of misaki, Kokoro's own front end; the
 * model was trained on its phonemes and mispronounces with anything else.
 * Words missing from its dictionaries go to espeak-ng ([EspeakFallback]).
 *
 * Measured on a Snapdragon 8+ Gen 1 in normal mode: 0.07 s of work per second
 * of audio on 4 threads, 0.17 s on one, so mid-range phones keep well ahead.
 *
 * Assets come from scripts/setup-kokoro.sh.
 */
class KokoroVoice private constructor(
  private val session: OrtSession,
  private val g2p: EnglishG2P,
  private val vocab: Map<Char, Long>,
  private val voices: Array<FloatArray>,
  val sampleRate: Int,
  /** Audio samples per duration frame (600 at 24 kHz for Kokoro). */
  private val samplesPerFrame: Int,
) {
  private val inputNames: Triple<String, String, String>

  init {
    val names = session.inputNames.toList()
    inputNames = Triple(
      names.first { it == "input_ids" || it == "tokens" },
      names.first { it == "ref_s" || it == "style" },
      names.first { it == "speed" },
    )
  }

  /** One model call: its audio and, from our own export, frames per input token. */
  private class Part(val samples: FloatArray, val durations: LongArray?)

  /** Synthesize [text]. Blocking; call off the main thread. */
  @Synchronized
  fun synthesize(text: String, speed: Float): Utterance {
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
    val parts = pieces.map { run(ids.subList(it.first, it.last + 1), speed) }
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
    val words = if (parts.all { it.durations != null }) {
      val starts = wordStartSamples(
        g.words.map { idAt[it.phonemeStart] }.toIntArray(),
        pieces,
        parts.map { it.durations!! },
        parts.map { it.samples.size },
        samplesPerFrame,
      )
      g.words.indices.filter { starts[it] >= 0 }.map { WordTiming(g.words[it].textStart, g.words[it].textEnd, starts[it]) }
    } else {
      estimateWordTimes(text, samples.size)
    }
    return Utterance(samples, sampleRate, words)
  }

  private fun run(ids: List<Long>, speed: Float): Part {
    if (ids.isEmpty()) return Part(FloatArray(0), LongArray(0))
    val padded = LongArray(ids.size + 2).also { ids.forEachIndexed { i, id -> it[i + 1] = id } }
    // The style vector depends on utterance length: row len(ids) - 1.
    val style = voices[(ids.size - 1).coerceIn(0, voices.size - 1)]
    val env = OrtEnvironment.getEnvironment()
    return OnnxTensor.createTensor(env, LongBuffer.wrap(padded), longArrayOf(1, padded.size.toLong())).use { idT ->
      OnnxTensor.createTensor(env, FloatBuffer.wrap(style), longArrayOf(1, style.size.toLong())).use { styleT ->
        OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(speed)), longArrayOf(1)).use { speedT ->
          val options = OrtSession.RunOptions()
          synchronized(runLock) { running = options }
          val result = try {
            session.run(mapOf(inputNames.first to idT, inputNames.second to styleT, inputNames.third to speedT), options)
          } finally {
            // Under the lock, so abortRun() can never touch a closed handle.
            synchronized(runLock) {
              running = null
              options.close()
            }
          }
          result.use { out ->
            val buf = (out[0] as OnnxTensor).floatBuffer
            val audio = FloatArray(buf.remaining()).also { buf.get(it) }
            val durations = (out.get("durations").orElse(null) as? OnnxTensor)?.longBuffer?.let { d ->
              LongArray(d.remaining()).also { d.get(it) }
            }
            Part(audio, durations)
          }
        }
      }
    }
  }

  /** The model call in progress, so [abortRun] can end it early. */
  private var running: OrtSession.RunOptions? = null
  private val runLock = Any()

  /** End the model call in progress, if any; it then throws. Safe from any thread. */
  fun abortRun() {
    synchronized(runLock) { runCatching { running?.setTerminate(true) } }
  }

  fun close() = session.close()

  companion object {
    private const val MAX_IDS = 510
    private const val ASSET_DIR = "kokoro"

    /** Load from the APK's assets. Takes a second or two; call off the main thread. */
    fun load(context: Context, threads: Int, cores: List<Int>): KokoroVoice {
      val assets = context.assets
      val t0 = System.nanoTime()
      // espeak reads its data from real files; it is ~1 MB, copied once per app version.
      val dataParent = File(context.noBackupFilesDir, "kokoro")
      val marker = File(dataParent, ".version")
      val version = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
      if (!marker.isFile || marker.readText() != version) {
        dataParent.deleteRecursively()
        copyAssetDir(context, "$ASSET_DIR/espeak-ng-data", File(dataParent, "espeak-ng-data"))
        marker.writeText(version)
      }
      val g2p = EnglishG2P.load(
        assets.open("$ASSET_DIR/g2p/us_gold.tsv"),
        assets.open("$ASSET_DIR/g2p/us_silver.tsv"),
        EspeakFallback.create(dataParent.absolutePath),
      )
      val t1 = System.nanoTime()
      val vocab = readVocab(assets.open("$ASSET_DIR/tokens.txt").bufferedReader(Charsets.UTF_8).readLines())
      val voices = readVoices(assets.open("$ASSET_DIR/voices.bin").readBytes())

      val options = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        // The memory arena grows to the longest sentence and never shrinks; this
        // model's allocations are cheap, so keep memory flat instead.
        setCPUArenaAllocator(false)
      }
      val model = assets.open("$ASSET_DIR/model.onnx").readBytes()
      val session = OrtEnvironment.getEnvironment().createSession(model, options)
      LogStore.write(
        "AudioReadKokoro",
        "load: data+g2p %.2fs, model %.2fs, cores=%s".format((t1 - t0) / 1e9, (System.nanoTime() - t1) / 1e9, cores),
      )
      val meta = session.metadata.customMetadata
      val sampleRate = meta["sample_rate"]?.toIntOrNull() ?: 24000
      val samplesPerFrame = meta["samples_per_frame"]?.toIntOrNull() ?: 600
      return KokoroVoice(session, g2p, vocab, voices, sampleRate, samplesPerFrame)
    }

    private fun copyAssetDir(context: Context, path: String, target: File) {
      val children = context.assets.list(path).orEmpty()
      if (children.isEmpty()) {
        target.parentFile?.mkdirs()
        context.assets.open(path).use { input -> target.outputStream().use { input.copyTo(it) } }
      } else {
        target.mkdirs()
        children.forEach { copyAssetDir(context, "$path/$it", File(target, it)) }
      }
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

    /** voices.bin: float32 rows of 256, one per utterance length. */
    private fun readVoices(bytes: ByteArray): Array<FloatArray> {
      val floats = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
      return Array(floats.remaining() / 256) { FloatArray(256).also { row -> floats.get(row) } }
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

    private val WORD = Regex("\\S+")

    /**
     * When each word starts, estimated by sharing the audio out in proportion to
     * word length, with extra time for the pause after punctuation. Only for a
     * model without a durations output; ours has one.
     */
    internal fun estimateWordTimes(text: String, sampleCount: Int): List<WordTiming> {
      val words = WORD.findAll(text).toList()
      if (words.isEmpty() || sampleCount == 0) return emptyList()
      val weights = words.map { m ->
        val letters = m.value.count { it.isLetterOrDigit() }.coerceAtLeast(1).toDouble()
        val pause = when (m.value.last()) {
          '.', '!', '?', ';', ':' -> 4.0
          ',' -> 2.5
          else -> 0.0
        }
        letters + 1.0 + pause
      }
      // Kokoro leaves a little silence at each end of a sentence.
      val edge = (sampleCount * 0.04).toInt()
      val usable = (sampleCount - 2 * edge).coerceAtLeast(1)
      val total = weights.sum()
      var acc = 0.0
      return words.mapIndexed { i, m ->
        val at = edge + (acc / total * usable).toInt()
        acc += weights[i]
        WordTiming(m.range.first, m.range.last + 1, at)
      }
    }
  }
}
