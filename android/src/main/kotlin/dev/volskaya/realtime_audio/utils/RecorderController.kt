package dev.volskaya.realtime_audio.utils

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.core.app.ActivityCompat
import dev.volskaya.realtime_audio.getBitRatio
import dev.volskaya.realtime_audio.getDbfsFromByteArrays
import kotlin.math.roundToInt

/**
 * All AudioRecord calls (start/read/stop/release) and position callbacks run on a single
 * HandlerThread so a blocking read can never overlap stop/release. Chunks are delivered
 * to the main thread only while recording is still active in the same generation.
 */
class RecorderController(
  context: Context,
  format: AudioFormat,
  chunkIntervalMs: Long,
  private val onChunk: (ByteArray, Double) -> Unit,
) : AudioRecord.OnRecordPositionUpdateListener {

  private val mainLooperHandler = Handler(Looper.getMainLooper())
  private val recorderThread = HandlerThread("RealtimeAudio.recorder").apply { start() }
  private val recorderHandler = Handler(recorderThread.looper)

  private val bitRatio = format.getBitRatio()
  private val chunkFrames = (format.sampleRate * (chunkIntervalMs / 1000.0)).roundToInt()
    .coerceAtLeast(1)
  private val chunkBytesSize = chunkFrames * bitRatio
  private val readBuffer = ByteArray(chunkBytesSize)
  private val recorder: AudioRecord = createRecorder(context, format)

  @Volatile
  private var recordingActive = false
  @Volatile
  private var disposed = false
  @Volatile
  private var generation = 0

  private fun createRecorder(context: Context, format: AudioFormat): AudioRecord {
    val permission = ActivityCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
    if (permission != PackageManager.PERMISSION_GRANTED) throw Error("No permission to record.")

    val minBufferSize = AudioRecord.getMinBufferSize(format.sampleRate, format.channelMask, format.encoding)
    val bufferSize = maxOf(minBufferSize, chunkBytesSize)

    return AudioRecord(
      MediaRecorder.AudioSource.MIC,
      format.sampleRate,
      format.channelMask,
      format.encoding,
      bufferSize,
    ).also {
      it.positionNotificationPeriod = chunkFrames
      it.setRecordPositionUpdateListener(this, recorderHandler)
    }
  }

  fun start() {
    if (disposed) return
    recordingActive = true
    generation++
    recorderHandler.post { startOnRecorderThread() }
  }

  fun stop() {
    if (disposed) return
    recordingActive = false
    generation++
    mainLooperHandler.removeCallbacksAndMessages(null)
    recorderHandler.post { stopOnRecorderThread() }
  }

  fun dispose() {
    if (disposed) return
    disposed = true
    recordingActive = false
    generation++
    mainLooperHandler.removeCallbacksAndMessages(null)
    recorderHandler.post {
      stopOnRecorderThread()
      runCatching { recorder.release() }
      recorderThread.quitSafely()
    }
  }

  private fun startOnRecorderThread() {
    if (disposed || !recordingActive) return
    runCatching {
      if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) recorder.startRecording()
    }
  }

  private fun stopOnRecorderThread() {
    runCatching {
      if (recorder.recordingState != AudioRecord.RECORDSTATE_STOPPED) recorder.stop()
    }
  }

  override fun onMarkerReached(source: AudioRecord?) {}

  override fun onPeriodicNotification(source: AudioRecord?) {
    if (disposed || !recordingActive) return
    val activeRecorder = source ?: recorder
    val capturedGeneration = generation

    val bytesRead = runCatching {
      activeRecorder.read(readBuffer, 0, readBuffer.size)
    }.getOrDefault(0)
    if (bytesRead <= 0) return
    if (disposed || !recordingActive || capturedGeneration != generation) return

    val chunk = if (bytesRead == readBuffer.size) readBuffer.copyOf() else readBuffer.copyOf(bytesRead)
    val dbfs = getDbfsFromByteArraysSafe(chunk)

    mainLooperHandler.post {
      if (disposed || !recordingActive || capturedGeneration != generation) return@post
      onChunk(chunk, dbfs)
    }
  }

  private fun getDbfsFromByteArraysSafe(chunk: ByteArray): Double {
    return runCatching { getDbfsFromByteArrays(listOf(chunk), 0, chunk.size) }.getOrNull() ?: -96.0
  }
}
