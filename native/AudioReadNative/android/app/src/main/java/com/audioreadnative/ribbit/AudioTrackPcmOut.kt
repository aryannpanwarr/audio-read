package com.audioreadnative.ribbit

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack

/** The phone's sink: the same AudioTrack setup RibbitEngine.Player uses today. */
internal class AudioTrackPcmOut(override val sampleRate: Int) : PcmOut {
  private val ts = AudioTimestamp() // per sink, read under the lock: no cross-thread sharing
  private val track: AudioTrack = run {
    val minBytes = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
    AudioTrack.Builder()
      .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
      .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
      .setBufferSizeInBytes(maxOf(minBytes, sampleRate * 4 / 4)) // ~250 ms
      .setTransferMode(AudioTrack.MODE_STREAM)
      .build()
      .also { it.play() }
  }

  override fun write(samples: FloatArray, offset: Int, count: Int) = track.write(samples, offset, count, AudioTrack.WRITE_BLOCKING)
  override fun headFrame() = track.playbackHeadPosition.toLong() and 0xffffffffL
  override fun presentedFrame(): Long? = synchronized(ts) {
    if (!track.getTimestamp(ts)) null
    else ts.framePosition + (System.nanoTime() - ts.nanoTime) * sampleRate / 1_000_000_000L
  }
  override fun ensurePlaying() {
    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
  }
  override fun release() {
    runCatching { track.pause(); track.flush(); track.stop() }
    track.release()
  }
}
