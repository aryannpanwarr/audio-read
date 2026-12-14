package com.audioreadnative.ribbit

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Session/stop interleavings for [RibbitPlayer] against a fake sink that "plays" in real time,
 * accelerated: [framesPerMs] frames are consumed per millisecond, with a bounded buffer so writes block.
 */
class RibbitPlayerTest {

  private class FakeSink(
    override val sampleRate: Int,
    private val capacity: Int = 6000,
    @Volatile var framesPerMs: Int = 240, // 10x real time at 24 kHz
    private val latencyFrames: Long = 0,
    @Volatile var presentedOvershoot: Long = 0,
  ) : PcmOut {
    private val lock = Object()
    @Volatile var released = false
    @Volatile var head = 0L
    var written = 0L
    /** Device time in frames: keeps running when the buffer is empty, as a real output does. */
    @Volatile private var clockFrames = 0L
    private val clock = Thread {
      while (!released) {
        synchronized(lock) {
          head = minOf(written, head + framesPerMs)
          clockFrames += framesPerMs
          lock.notifyAll()
        }
        Thread.sleep(1)
      }
    }.apply { isDaemon = true; start() }

    override fun write(samples: FloatArray, offset: Int, count: Int): Int = synchronized(lock) {
      while (!released && written - head + count > capacity) lock.wait(5)
      if (released) return -1
      written += count
      count
    }
    override fun headFrame() = head
    // What is audible trails the device clock by the output latency, and can't pass what was consumed
    // (the player clamps that); presentedOvershoot simulates a stale timestamp extrapolated forward.
    override fun presentedFrame(): Long? = minOf(head, (clockFrames - latencyFrames).coerceAtLeast(0)) + presentedOvershoot
    override fun ensurePlaying() {}
    override fun release() {
      synchronized(lock) { released = true; lock.notifyAll() }
    }
  }

  private val sinks = Collections.synchronizedList(mutableListOf<FakeSink>())
  private fun player(sink: () -> FakeSink = { FakeSink(24000) }, tailMs: Long = 400) =
    RibbitPlayer({ sink().also { sinks += it } }, tailMs)

  @After
  fun releaseSinks() = sinks.forEach { it.release() }

  private fun utterance(seconds: Double, wordsAt: List<Int>) =
    FloatArray((24000 * seconds).toInt()) to wordsAt.mapIndexed { i, at -> WordTiming(i * 10, i * 10 + 5, at) }

  @Test
  fun wordsFireInOrderNoEarlierThanTheirFrame() {
    val p = player()
    val (samples, words) = utterance(1.5, listOf(0, 12000, 24000, 30000))
    val fired = mutableListOf<Pair<Int, Long>>()
    lateinit var s: Session
    s = p.begin { start, _ -> fired += start to sinks.last().head }
    assertTrue(p.play(s, samples, 24000, words, textOffset = 100, waitForEnd = true))
    assertEquals(listOf(100, 110, 120, 130), fired.map { it.first })
    fired.zip(words).forEach { (f, w) -> assertTrue("word at ${w.atSample} fired at head ${f.second}", f.second >= w.atSample) }
  }

  @Test
  fun staleSessionCannotReopenTheSinkAfterStop() {
    val p = player()
    val (samples, words) = utterance(0.5, listOf(0))
    val s1 = p.begin { _, _ -> }
    p.stop()
    val opened = sinks.size
    assertFalse(p.play(s1, samples, 24000, words, 0, waitForEnd = true))
    assertEquals("a stopped session must not open a sink", opened, sinks.size)
  }

  @Test
  fun staleSessionCannotPlayIntoTheNextSentence() {
    val p = player()
    val (samples, words) = utterance(0.5, listOf(0))
    val s1 = p.begin { _, _ -> }
    p.stop()
    val s2Words = mutableListOf<Int>()
    val s2 = p.begin { start, _ -> s2Words += start }
    // s1's speak thread wakes up late, after the next sentence began
    assertFalse(p.play(s1, samples, 24000, words, textOffset = 999, waitForEnd = false))
    assertTrue(p.play(s2, samples, 24000, words, textOffset = 0, waitForEnd = true))
    assertEquals(listOf(0), s2Words)
  }

  @Test
  fun beginStopsThePreviousSessionPromptly() {
    val p = player({ FakeSink(24000, framesPerMs = 24) }) // real time: 5 s takes 5 s
    val (samples, words) = utterance(5.0, (0 until 50).map { it * 2400 })
    val late = AtomicInteger()
    val begun = CountDownLatch(1)
    var stoppedAt = 0L
    val s1 = p.begin { _, _ -> if (begun.count == 0L) late.incrementAndGet() }
    var result: Boolean? = null
    val t = Thread { result = p.play(s1, samples, 24000, words, 0, waitForEnd = true) }.apply { start() }
    Thread.sleep(300)
    p.begin { _, _ -> }
    begun.countDown()
    stoppedAt = System.nanoTime()
    t.join(2000)
    assertFalse("old play must return", t.isAlive)
    assertEquals(false, result)
    assertTrue("returned within 200 ms", (System.nanoTime() - stoppedAt) < 200_000_000L)
    assertTrue("at most one in-flight word after begin, got ${late.get()}", late.get() <= 1)
  }

  @Test
  fun stopUnblocksABlockedWrite() {
    val sink = FakeSink(24000, framesPerMs = 0) // never drains: write blocks once the buffer is full
    val p = player({ sink })
    val (samples, words) = utterance(2.0, listOf(0))
    val s = p.begin { _, _ -> }
    var result: Boolean? = null
    val t = Thread { result = p.play(s, samples, 24000, words, 0, waitForEnd = true) }.apply { start() }
    Thread.sleep(150)
    assertTrue("write should be blocked", t.isAlive)
    p.stop()
    t.join(500)
    assertFalse(t.isAlive)
    assertEquals(false, result)
  }

  @Test
  fun extrapolatedTimestampDuringUnderrunNeverFiresUnplayedWords() {
    val sink = FakeSink(24000, framesPerMs = 0, presentedOvershoot = 50_000) // timestamp runs ahead of the head
    val p = player({ sink }, tailMs = 50)
    val (samples, words) = utterance(1.0, listOf(0, 6000, 18000))
    val fired = Collections.synchronizedList(mutableListOf<Int>())
    val s = p.begin { start, _ -> fired += start }
    val t = Thread { p.play(s, samples, 24000, words, 0, waitForEnd = false) }.apply { start() }
    Thread.sleep(150) // buffer full, nothing consumed: head = 0
    assertEquals("only the word at frame 0 may fire", listOf(0), fired.toList())
    sink.framesPerMs = 240
    t.join(2000)
    p.stop()
  }

  @Test
  fun lastWordsStillFireWithOutputLatency() {
    val p = player({ FakeSink(24000, latencyFrames = 4800) }) // 200 ms of output latency
    val (samples, words) = utterance(1.0, listOf(0, 23000))
    val fired = mutableListOf<Int>()
    val s = p.begin { start, _ -> fired += start }
    assertTrue(p.play(s, samples, 24000, words, 0, waitForEnd = true))
    assertEquals(listOf(0, 10), fired)
  }
}
