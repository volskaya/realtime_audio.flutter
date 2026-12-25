package dev.volskaya.realtime_audio.utils

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import dev.volskaya.realtime_audio.getBitRatio

class LoopAudioTrack(
  attributes: AudioAttributes,
  format: AudioFormat,
  bufferSizeInBytes: Int,
  mode: Int,
  sessionId: Int
) : AudioTrack(
  attributes,
  format,
  bufferSizeInBytes,
  mode,
  sessionId
) {
  private var playingId: String? = null
  @Volatile
  private var playingBytes: ByteArray? = null
  @Volatile
  private var playingLoop = false
  @Volatile
  private var thread: Thread? = null

  val bitRatio: Int get() = format.getBitRatio()
  private val dataPlaybackHeadPosition: Int get() = runCatching { playbackHeadPosition * bitRatio }.getOrDefault(0)

  val bytes: ByteArray?
    get() = playingBytes

  fun queue(id: String, data: ByteArray, loop: Boolean) {
    stop()
    playingId = id
    playingBytes = data
    playingLoop = loop
  }

  override fun play() {
    val data = playingBytes ?: return
    if (data.isEmpty() || thread != null) return

    runCatching { super.play() }
    val newThread = Thread {
      val worker = Thread.currentThread()
      val resumeOffset = dataPlaybackHeadPosition % data.size
      val startData = if (resumeOffset > 0) data.copyOfRange(resumeOffset, data.size) else data

      while (thread == worker && !worker.isInterrupted && isPlayingSafely()) {
        val written = runCatching { write(startData, 0, startData.size) }.getOrDefault(-1)
        if (written < 0 || !playingLoop) break
      }

      if (thread == worker && !worker.isInterrupted) stop()
    }
    thread = newThread
    newThread.start()
  }

  private fun isPlayingSafely(): Boolean =
    runCatching { playState == PLAYSTATE_PLAYING }.getOrDefault(false)

  override fun pause() {
    thread?.interrupt()
    thread = null
    runCatching { super.pause() }
  }

  override fun stop() {
    val activeThread = thread
    thread = null
    playingId = null
    playingBytes = null
    playingLoop = false
    activeThread?.interrupt()
    runCatching { super.pause() }
    runCatching { super.flush() }
    runCatching { super.stop() }
    if (activeThread != null && activeThread != Thread.currentThread()) {
      runCatching { activeThread.join(200) }
    }
  }
}
