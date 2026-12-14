package com.audioreadnative.ribbit

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Where PCM goes: an AudioTrack on the phone ([AudioTrackPcmOut]), a fake in tests.
 * Frame positions are absolute since the sink was opened.
 */
internal interface PcmOut {
  val sampleRate: Int
  /** Blocking write; returns frames written, or <= 0 once released. */
  fun write(samples: FloatArray, offset: Int, count: Int): Int
  /** Frames the mixer has consumed (playbackHeadPosition). */
  fun headFrame(): Long
  /** Frame being heard now including output latency (getTimestamp), or null if unknown. */
  fun presentedFrame(): Long?
  fun ensurePlaying()
  /** Stop now (unblocks a write in progress) and free the sink. */
  fun release()
}

/** One sentence's playback: stopping it never affects the next one. */
internal class Session(val onWord: (Int, Int) -> Unit) {
  @Volatile var stopped = false
  val signal = CompletableFuture<Unit>()
  val pending = ArrayDeque<Triple<Long, Int, Int>>() // frame, text start, text end

  fun stop() {
    stopped = true
    signal.complete(Unit)
  }
}

/**
 * The engine's player, extracted so it can be tested with a fake sink. Behaviour is the same as the
 * in-engine version except: [heard] is clamped to the mixer head, so an extrapolated timestamp during
 * an underrun can never fire words that have not been played; and there is no shared AudioTimestamp.
 */
internal class RibbitPlayer(
  private val open: (sampleRate: Int) -> PcmOut,
  /** After the mixer has consumed a sentence, how long to let its last words catch up (output latency). */
  private val tailWaitMs: Long = 400,
) {
  private var sink: PcmOut? = null
  private var written = 0L
  @Volatile private var current: Session? = null

  /** A new sentence; whatever was playing before is finished with. */
  @Synchronized
  fun begin(onWord: (Int, Int) -> Unit): Session {
    current?.stop()
    return Session(onWord).also { current = it }
  }

  private fun sinkFor(rate: Int): PcmOut {
    sink?.takeIf { it.sampleRate == rate }?.let { return it }
    sink?.release()
    return open(rate).also {
      sink = it
      written = 0
    }
  }

  /** Frame heard now: the presented position, never ahead of what the mixer has consumed. */
  private fun heard(s: PcmOut): Long? = runCatching {
    val head = s.headFrame()
    minOf(s.presentedFrame() ?: head, head)
  }.getOrNull()

  private fun emitDue(session: Session, s: PcmOut) {
    val heard = heard(s) ?: return
    while (!session.stopped) {
      val w = synchronized(session.pending) {
        session.pending.firstOrNull()?.takeIf { it.first <= heard }?.also { session.pending.removeFirst() }
      } ?: break
      session.onWord(w.second, w.third)
    }
  }

  private fun waitTick(session: Session) {
    try {
      session.signal.get(15, TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
    }
  }

  /** Queue [samples] after whatever is already written; see RibbitEngine for the contract. */
  fun play(session: Session, samples: FloatArray, sampleRate: Int, words: List<WordTiming>, textOffset: Int, waitForEnd: Boolean): Boolean {
    val (s, base) = synchronized(this) {
      // A stale sentence must never reopen the sink that stop() just closed.
      if (session.stopped || session !== current) return false
      val s = runCatching { sinkFor(sampleRate).also { it.ensurePlaying() } }.getOrNull() ?: return false
      s to written
    }
    synchronized(session.pending) {
      words.forEach { session.pending.addLast(Triple(base + it.atSample, textOffset + it.start, textOffset + it.end)) }
    }
    var offset = 0
    val block = sampleRate / 10
    while (offset < samples.size && !session.stopped) {
      val n = runCatching { s.write(samples, offset, minOf(block, samples.size - offset)) }.getOrDefault(-1)
      if (n <= 0) break
      offset += n
      synchronized(this) { written += n }
      emitDue(session, s)
    }
    if (!waitForEnd || session.stopped) return !session.stopped
    val end = synchronized(this) { written }
    while (!session.stopped && (runCatching { s.headFrame() }.getOrDefault(end)) < end) {
      emitDue(session, s)
      waitTick(session)
    }
    val deadline = System.nanoTime() + tailWaitMs * 1_000_000L
    while (!session.stopped && synchronized(session.pending) { session.pending.isNotEmpty() } && System.nanoTime() < deadline) {
      emitDue(session, s)
      waitTick(session)
    }
    return !session.stopped
  }

  @Synchronized
  fun stop() {
    current?.stop()
    current = null
    sink?.let { runCatching { it.release() } }
    sink = null
    written = 0
  }
}
