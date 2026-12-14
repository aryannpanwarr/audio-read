package com.audioreadnative.ribbit

import android.content.Context
import com.audioreadnative.LogStore
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

private const val TAG = "AudioReadRibbit"

/**
 * Speaks sentences with [RibbitVoice] the way the app drives Android's own TTS:
 * one sentence at a time, reporting each word as it is heard.
 *
 * - [enqueue] queues a sentence's synthesis; call it for the sentence about to
 *   be spoken *before* [prefetch]ing the next, so the current one is never
 *   queued behind it. [speak] then plays the queued job.
 * - Synthesis runs on one thread, in order. Long passages are split into
 *   chunks ([chunkRanges]) and written back to back, so sound starts after the
 *   first short chunk.
 * - [stop] ends playback immediately and drops unfinished work. A model call
 *   already running finishes in the background; it takes a fraction of a second.
 */
class RibbitEngine(private val context: Context) {

  /** Two threads: far ahead of playback on any recent phone, and it leaves cores
   *  free for the UI and keeps the phone cool. Both on the fastest cores. */
  private val threads = 2
  private val cores = CpuAffinity.fastest(threads)

  private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
    Thread({
      if (cores.isNotEmpty()) {
        val err = runCatching { CpuAffinity.pinCurrentThread(cores.toIntArray()) }.getOrDefault(-1)
        if (err != 0) LogStore.write(TAG, "could not pin synthesis thread: $err")
      }
      r.run()
    }, "ribbit-synth").apply { priority = Thread.NORM_PRIORITY + 1 }
  }

  /** Who reads. Applies to sentences queued from now on. */
  @Volatile var speaker: Speaker = Speaker.MALE

  @Volatile private var loggedThreads = false

  @Volatile private var voice: RibbitVoice? = null
  private var loading: Future<RibbitVoice>? = null

  /** Pre-generated sentences, keyed by text, speed and speaker. A handful at most. */
  private val ready = object : LinkedHashMap<String, Job>() {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Job>?): Boolean {
      if (size <= 4) return false
      eldest?.value?.cancel() // or it would still occupy the synthesis thread
      return true
    }
  }

  private val player = RibbitPlayer({ rate -> AudioTrackPcmOut(rate) })

  /** The sentence being spoken, so [stop] can drop its chunks still queued. */
  @Volatile private var speaking: Job? = null

  /** Load the model if it is not already. Blocks until it is ready. */
  fun load(): RibbitVoice {
    voice?.let { return it }
    val pending = synchronized(this) {
      loading ?: worker.submit<RibbitVoice> {
        val started = System.nanoTime()
        RibbitVoice.load(context, threads).also {
          // The engine's worker exists now; keep it on the fast cores too.
          if (cores.isNotEmpty()) CpuAffinity.pinThreadsNamed("ribbit-synth", cores.toIntArray())
          voice = it
          LogStore.write(TAG, "loaded in %.2fs".format((System.nanoTime() - started) / 1e9))
        }
      }.also { loading = it }
    }
    return try {
      pending.get()
    } catch (e: Exception) {
      synchronized(this) { loading = null }
      throw (e.cause ?: e)
    }
  }

  private fun key(text: String, speed: Float) = "${speaker.id}|$speed|$text"

  /** Synthesis of one sentence: its chunks, in order, each with its offset in the text. */
  class Job internal constructor(internal val chunks: List<Pair<Int, Future<Utterance>>>) {
    internal fun cancel() = chunks.forEach { it.second.cancel(false) }
    internal val isDone: Boolean get() = chunks.all { it.second.isDone && !it.second.isCancelled }
  }

  private fun submit(text: String, speed: Float): Job {
    val ranges = chunkRanges(text)
    val who = speaker // fixed for the whole sentence, even if the choice changes meanwhile
    return Job(
      ranges.mapIndexed { i, range ->
        val chunk = text.substring(range)
        val pause = pauseAfter(chunk, unitEnd = i == ranges.lastIndex, paragraph = ranges.size > 1)
        range.first to worker.submit<Utterance> { trimSilence(synthesize(chunk, speed, who), pause) }
      },
    )
  }

  // Runs on the synthesis thread, which also loads the model: so it must not
  // call load() (that would wait on itself). Speaking only starts after load.
  private fun synthesize(text: String, speed: Float, who: Speaker): Utterance {
    val v = voice ?: error("Ribbit is not loaded")
    val started = System.nanoTime()
    val u = v.synthesize(text, speed, who)
    if (!loggedThreads) {
      loggedThreads = true
      // Once, to confirm on a real phone where the work actually ran.
      LogStore.write(
        TAG,
        "first chunk: %.0f ms for %.1f s of audio; threads: %s".format(
          (System.nanoTime() - started) / 1e6,
          u.samples.size.toDouble() / u.sampleRate,
          CpuAffinity.describeThreads("ribbit"),
        ),
      )
    }
    return u
  }

  /** Begin synthesizing [text] in the background so a later [enqueue] finds it ready. */
  fun prefetch(text: String, speed: Float) {
    if (text.isBlank()) return
    synchronized(ready) {
      if (ready.containsKey(key(text, speed))) return
      ready[key(text, speed)] = submit(text, speed)
    }
  }

  /** The job for [text]: prefetched if it was, otherwise queued now. */
  fun enqueue(text: String, speed: Float): Job =
    synchronized(ready) { ready.remove(key(text, speed)) ?: submit(text, speed) }

  /**
   * Play [job], calling [onWord] with each word's character span as it is
   * heard. Blocks until it has finished playing; returns false if [stop] ended it.
   */
  fun speak(job: Job, onWord: (Int, Int) -> Unit): Boolean {
    val session = player.begin(onWord)
    speaking = job
    try {
      return speakChunks(job, session).also { lastEnded = System.nanoTime() }
    } finally {
      if (speaking === job) speaking = null
    }
  }

  // For the log: how long the speaker sits idle between consecutive sentences.
  @Volatile private var lastEnded = 0L
  private var gapsLogged = 0

  private fun speakChunks(job: Job, session: Session): Boolean {
    for ((i, chunk) in job.chunks.withIndex()) {
      val (offset, future) = chunk
      val utterance = try {
        future.get()
      } catch (e: CancellationException) {
        return false
      } catch (e: ExecutionException) {
        if (session.stopped) return false
        throw e.cause ?: e
      }
      if (session.stopped) {
        job.cancel()
        return false
      }
      val last = i == job.chunks.lastIndex
      if (i == 0 && lastEnded > 0 && gapsLogged < 20) {
        gapsLogged++
        LogStore.write(TAG, "between sentences: %.0f ms".format((System.nanoTime() - lastEnded) / 1e6))
      }
      if (!player.play(session, utterance.samples, utterance.sampleRate, utterance.words, offset, last)) {
        job.cancel()
        return false
      }
    }
    return true
  }

  /** Stop playback now and drop unfinished prefetches. */
  fun stop() {
    // The sentence being spoken may have chunks still queued behind the one
    // running; without this the next sentence would wait for them.
    speaking?.cancel()
    // Keep sentences already generated: "Next" usually lands on exactly the
    // one prefetched, which can then play at once. Drop only unfinished work.
    synchronized(ready) {
      val iterator = ready.values.iterator()
      while (iterator.hasNext()) {
        val job = iterator.next()
        if (!job.isDone) {
          job.cancel()
          iterator.remove()
        }
      }
    }
    player.stop()
  }

  fun release() {
    stop()
    // Drop queued work, and let the run in flight end before freeing the
    // engine it is using.
    worker.shutdownNow()
    val idle = runCatching { worker.awaitTermination(3, TimeUnit.SECONDS) }.getOrDefault(false)
    if (idle) voice?.close() // never free the engine under a running call
    voice = null
  }

  companion object {
    /** Silence below this is trimmed from the ends of each chunk. */
    private const val QUIET = 0.003f

    /**
     * The silence a model call leaves at its ends does not depend on what comes
     * next. Keep 50 ms before
     * speech and, after it, exactly the pause [pauseAfter] chose, so pauses
     * follow the text rather than the model. Word times move with the cut.
     */
    /**
     * How long to pause after a chunk, in ms, the way an audiobook narrator
     * does: short after a comma, a clear beat after a sentence, longer after a
     * paragraph, longest after a heading (text with no closing punctuation).
     */
    internal fun pauseAfter(chunk: String, unitEnd: Boolean, paragraph: Boolean): Int {
      val last = chunk.trimEnd().trimEnd('"', '”', '’', '\'', ')', ']').lastOrNull()
      val sentence = last != null && last in ".!?…"
      return when {
        unitEnd && !sentence && last != null && last !in ",;:" -> HEADING_MS
        unitEnd && paragraph -> PARAGRAPH_MS
        sentence || unitEnd -> SENTENCE_MS
        else -> CLAUSE_MS
      }
    }

    internal const val CLAUSE_MS = 150
    internal const val SENTENCE_MS = 400
    internal const val PARAGRAPH_MS = 650
    internal const val HEADING_MS = 700

    internal fun trimSilence(u: Utterance, tailMs: Int): Utterance {
      val s = u.samples
      val first = s.indexOfFirst { kotlin.math.abs(it) > QUIET }
      if (first < 0) return u
      val last = s.indexOfLast { kotlin.math.abs(it) > QUIET }
      val ms = u.sampleRate / 1000
      val start = (first - 50 * ms).coerceAtLeast(0)
      // The model may leave less silence than the pause needs: the rest is zeros.
      val end = last + 1 + tailMs * ms
      if (start == 0 && end == s.size) return u
      return Utterance(
        FloatArray(end - start).also { s.copyInto(it, 0, start, minOf(end, s.size)) },
        u.sampleRate,
        u.words.map { it.copy(atSample = (it.atSample - start).coerceIn(0, end - start)) },
      )
    }

    /** A sentence longer than this is split, preferably at ; or : and then at a comma. */
    private const val MAX_WORDS = 60

    private val WORD = Regex("\\S+")

    /** Words ending in "." that do not end a sentence: titles and initials. */
    private val ABBREVIATION = Regex(
      "(?:\\p{L}\\.){2,}|\\p{Lu}\\.|(?:Mr|Mrs|Ms|Dr|St|Mt|Jr|Sr|Prof|Rev|Gen|Gov|Capt|Col|Lt|Sgt|" +
        "Co|Corp|Inc|Ltd|No|Fig|Vol|Ch|vs|vol|fig|ch|pp|cf|viz|etc)\\.",
    )

    /**
     * Cut [text] into character ranges, one model call each. Each call is spoken
     * as a complete utterance, ending in a falling tone and a pause, so cuts go
     * at sentence ends. Only sentences over [MAX_WORDS] are split, at the most
     * natural break available (never before word 20). Measured on 10 book
     * paragraphs: 2 mid-sentence cuts in 84, against 52 for fixed-size chunks.
     */
    internal fun chunkRanges(text: String): List<IntRange> {
      val words = WORD.findAll(text).toList()
      if (words.isEmpty()) return listOf(text.indices)
      // Word index after which a sentence ends.
      val sentenceEnds = words.indices.filter { i ->
        val w = words[i].value.trimEnd('"', '”', '’', '\'', ')', ']')
        // Punctuation alone (". . .") never ends a chunk: it would be pure silence.
        i == words.lastIndex || w.any { it.isLetterOrDigit() } && (
          w.endsWith('!') || w.endsWith('?') ||
          (w.endsWith('.') && !ABBREVIATION.matches(w.trimStart('"', '“', '‘', '\'', '(', '[')))
        )
      }
      val cuts = mutableListOf<Int>() // exclusive word index where each chunk ends
      var from = 0
      for (sentenceEnd in sentenceEnds) {
        if (sentenceEnd < from) continue
        // Punctuation that trails the sentence (". . .") stays with it.
        var end = sentenceEnd
        while (end + 1 < words.size && words[end + 1].value.none { it.isLetterOrDigit() }) end++
        var start = from
        while (end + 1 - start > MAX_WORDS) {
          val cut = breakPoint(words, start, start + MAX_WORDS - 1, minWords = 20)
          cuts += cut
          start = cut
        }
        cuts += end + 1
        from = end + 1
      }
      val out = mutableListOf<IntRange>()
      var charStart = 0
      for (c in cuts) {
        val charEnd = if (c >= words.size) text.length else words[c].range.first
        if (charEnd > charStart) out += charStart until charEnd
        charStart = charEnd
      }
      return out.ifEmpty { listOf(text.indices) }
    }

    /** Where to split words [start..last]: after ; or :, else a comma, else at [last]. */
    private fun breakPoint(words: List<MatchResult>, start: Int, last: Int, minWords: Int): Int {
      val earliest = start + minWords - 1
      for (marks in listOf(";:", ",")) {
        val i = (last downTo earliest).firstOrNull { (words[it].value.trimEnd('"', '”', '’', '\'', ')', ']').lastOrNull() ?: ' ') in marks }
        if (i != null) return i + 1
      }
      return last + 1
    }
  }
}
