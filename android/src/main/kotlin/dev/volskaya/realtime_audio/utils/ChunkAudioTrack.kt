package dev.volskaya.realtime_audio.utils

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import dev.volskaya.realtime_audio.QueuedChunk
import dev.volskaya.realtime_audio.getBitRatio
import java.lang.ref.WeakReference

class ChunkAudioTrack(
  attributes: AudioAttributes,
  format: AudioFormat,
  bufferSizeInBytes: Int,
  mode: Int,
  sessionId: Int,
  chunkAudioEventListener: ChunkAudioEventListener
) : AudioTrack(
  attributes,
  format,
  bufferSizeInBytes,
  mode,
  sessionId
) {
  @Volatile
  private var thread: Thread? = null
  private val mainLooperHandler = Handler(Looper.getMainLooper())
  private val eventListener = WeakReference(chunkAudioEventListener)
  private val queueLock = Any()
  private val queuedChunks: MutableList<QueuedChunk> = mutableListOf()
  private var chunkQueueStartedNeeded = true

  val bitRatio: Int get() = format.getBitRatio()
  val dataPlaybackHeadPosition: Int get() = runCatching { playbackHeadPosition * bitRatio }.getOrDefault(0)
  val dataSampleRate: Int get() = sampleRate * bitRatio
  val totalSampleTime: Int get() = synchronized(queueLock) { totalDataSizeLocked() } / bitRatio
  val queuedChunkCount: Int get() = synchronized(queueLock) { queuedChunks.size }

  private fun totalDataSizeLocked(): Int =
    queuedChunks.lastOrNull()?.let { it.offset + it.data.size } ?: 0

  fun queueSnapshot(): List<QueuedChunk> = synchronized(queueLock) { queuedChunks.toList() }

  fun hasQueuedChunks(): Boolean = synchronized(queueLock) { queuedChunks.isNotEmpty() }

  fun queue(id: String, data: ByteArray) {
    if (data.isEmpty()) return

    synchronized(queueLock) {
      queuedChunks.add(QueuedChunk(id = id, data = data, offset = totalDataSizeLocked()))
    }
    postListenerEvent { listener -> listener.onChunkQueued(id) }
  }

  override fun play() {
    val firstId: String? = synchronized(queueLock) {
      val first = queuedChunks.firstOrNull()
      if (chunkQueueStartedNeeded && first != null) {
        chunkQueueStartedNeeded = false
        first.id
      } else {
        null
      }
    }
    if (firstId != null) postListenerEvent { listener -> listener.onChunkQueueStarted(firstId) }

    runCatching { super.play() }
    synchronized(queueLock) {
      if (thread != null) return
      val newThread = Thread { runWriteLoop(Thread.currentThread()) }
      thread = newThread
      newThread.start()
    }
  }

  private fun runWriteLoop(currentThread: Thread) {
    var resumeOffset: Int? = runCatching {
      dataPlaybackHeadPosition - (firstChunk()?.offset ?: 0)
    }.getOrDefault(0)

    while (thread == currentThread && !currentThread.isInterrupted) {
      val chunk = firstChunk() ?: break
      val data = chunkPayload(chunk, resumeOffset)
      resumeOffset = null

      val written = runCatching { write(data, 0, data.size) }.getOrDefault(-1)
      if (thread != currentThread || currentThread.isInterrupted || written < 0) break

      val removed = synchronized(queueLock) { queuedChunks.remove(chunk) }
      if (removed) postListenerEvent { listener -> listener.onChunkPlayed(chunk.id) }
    }

    val queueEnded = synchronized(queueLock) {
      if (thread == currentThread && !currentThread.isInterrupted && queuedChunks.isEmpty()) {
        thread = null
        true
      } else {
        false
      }
    }
    if (queueEnded) postListenerEvent { listener -> listener.onChunkQueueEnded() }
  }

  private fun firstChunk(): QueuedChunk? =
    synchronized(queueLock) { queuedChunks.firstOrNull() }

  private fun chunkPayload(chunk: QueuedChunk, resumeOffset: Int?): ByteArray {
    val pauseOffset = resumeOffset ?: 0
    if (pauseOffset <= 0 || pauseOffset >= chunk.data.size) return chunk.data
    return runCatching { chunk.data.copyOfRange(pauseOffset, chunk.data.size) }.getOrDefault(chunk.data)
  }

  private fun postListenerEvent(event: (ChunkAudioEventListener) -> Unit) {
    mainLooperHandler.post {
      val listener = eventListener.get() ?: return@post
      runCatching { event(listener) }
    }
  }

  override fun pause() {
    detachWriterThread()
    runCatching { super.pause() }
  }

  override fun stop() {
    val activeThread = detachWriterThread()
    chunkQueueStartedNeeded = true
    runCatching { super.stop() }
    runCatching { super.flush() }
    joinThread(activeThread)

    val removedIds = synchronized(queueLock) {
      val ids = queuedChunks.map { it.id }
      queuedChunks.clear()
      ids
    }
    if (removedIds.isEmpty()) return
    mainLooperHandler.post {
      removedIds.forEach { id -> eventListener.get()?.let { runCatching { it.onChunkPlayed(id) } } }
    }
  }

  private fun detachWriterThread(): Thread? {
    val activeThread: Thread?
    synchronized(queueLock) {
      activeThread = thread
      thread = null
    }
    activeThread?.interrupt()
    return activeThread
  }

  private fun joinThread(target: Thread?) {
    if (target == null || target == Thread.currentThread()) return
    runCatching { target.join(200) }
  }

  fun releaseTrack() {
    stop()
    runCatching { release() }
  }

  fun getCurrentChunkProps(): Map<String, Any>? {
    val sampleTime = runCatching { playbackHeadPosition }.getOrDefault(0)
    return synchronized(queueLock) {
      val chunk = queuedChunks.firstOrNull() ?: return@synchronized null
      val offset = chunk.offset / bitRatio
      val chunkSampleTime = sampleTime - offset
      mapOf(
        "id" to chunk.id,
        "sampleRate" to sampleRate,
        "sampleTime" to sampleTime,
        "sampleTimeTotal" to (totalDataSizeLocked() / bitRatio),
        "chunkSampleTime" to chunkSampleTime,
        "chunkSampleTimeTotal" to (chunk.data.size / bitRatio),
      )
    }
  }
}
