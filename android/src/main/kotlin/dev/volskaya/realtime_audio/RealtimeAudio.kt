package dev.volskaya.realtime_audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import dev.volskaya.realtime_audio.utils.ChunkAudioEventListener
import dev.volskaya.realtime_audio.utils.ChunkAudioTrack
import dev.volskaya.realtime_audio.utils.LoopAudioTrack
import dev.volskaya.realtime_audio.utils.RecorderController
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.Timer
import kotlin.math.roundToInt

data class QueuedChunk(
  val id: String,
  val data: ByteArray,
  val offset: Int,
  val pauseOffset: Int? = null,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (javaClass != other?.javaClass) return false

    other as QueuedChunk

    return id == other.id
  }

  override fun hashCode(): Int {
    return id.hashCode()
  }
}

class RealtimeAudio(
  private val id: String,
  private val arguments: CreateArguments,
  private val context: Context,
  private val methodChannel: MethodChannel,
) : MethodChannel.MethodCallHandler, ChunkAudioEventListener {

  private val mainLooperHandler = Handler(Looper.getMainLooper())

  private val recorderFormat = AudioFormat.Builder()
    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
    .setSampleRate(arguments.recorderSampleRate)
    .build()

  private val playerOutputFormat = AudioFormat.Builder()
    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
    .setSampleRate(arguments.playerSampleRate)
    .build()

  private val recorderController: RecorderController?
  private val audioTrack: ChunkAudioTrack
  private val audioBackgroundTrack: LoopAudioTrack?
  private val audioManager: AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

  @Volatile
  private var isRunning = false
  @Volatile
  private var isDisposed = false
  private var shouldBeRunning = false
  private var shouldBePaused = false
  private var lastSentStateMap: Map<String, Any>? = null

  private var playerProgressTimer: Timer? = null
  private var playerVolumeTimer: Timer? = null
  private val state: RealtimeAudioState = RealtimeAudioState(
    isPlaying = false,
    isPaused = false,
    duration = 0,
    durationTotal = 0,
    chunkCount = 0
  )

  init {
    val audioSessionId = audioManager.generateAudioSessionId()

    recorderController = if (arguments.recorderEnabled) {
      RecorderController(context, recorderFormat, arguments.recorderChunkInterval, ::handleRecorderChunk)
    } else {
      null
    }
    audioTrack = getAudioTrack(audioSessionId)
    audioBackgroundTrack = if (arguments.backgroundEnabled) getBackgroundTrack(audioSessionId) else null
    audioManager.mode = AudioManager.MODE_NORMAL
    methodChannel.setMethodCallHandler(this)

    audioBackgroundTrack?.setVolume(arguments.backgroundVolume.toFloat())
  }

  fun dispose() {
    if (isDisposed) return
    isDisposed = true
    shouldBeRunning = false
    isRunning = false
    mainLooperHandler.removeCallbacksAndMessages(null)
    methodChannel.setMethodCallHandler(null)
    detachPlayerTimers()

    stopBackground()
    runCatching { audioTrack.releaseTrack() }
    runCatching { audioBackgroundTrack?.release() }
    recorderController?.dispose()
  }

  private fun attachPlayerTimers() {
    if (isDisposed) return
    playerProgressTimer?.cancel()
    playerProgressTimer = Timer().schedule(arguments.playerProgressInterval) {
      mainLooperHandler.post { notifyPlayerProgress() }
    }

    playerVolumeTimer?.cancel()
    playerVolumeTimer = Timer().schedule(arguments.playerVolumeInterval) {
      mainLooperHandler.post { notifyPlayerVolume() }
    }
  }

  private fun detachPlayerTimers() {
    playerProgressTimer?.cancel()
    playerProgressTimer = null
    playerVolumeTimer?.cancel()
    playerVolumeTimer = null
  }

  override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
    runCatching { handleMethodCallSafe(call, result) }
      .onFailure {
        result.error(
          "INTERNAL",
          it.localizedMessage ?: "Undefined message.",
          it.stackTraceToString()
        )
      }
  }

  private fun handleMethodCallSafe(call: MethodCall, result: MethodChannel.Result) {
    if (isDisposed) {
      result.error("DISPOSED", "RealtimeAudio instance is disposed.", null)
      return
    }
    var value: Any? = true

    when (call.method) {
      "queue" -> {
        val id = call.argument<String>("id") ?: throw Error("Missing id for ${call.method}.")
        val data = call.argument<ByteArray>("data") ?: throw Error("Missing data for ${call.method}.")

        queueAudio(id, data)
      }

      "clearQueue" -> {
        value = mapOf("chunk" to audioTrack.getCurrentChunkProps())
        stopAudio()
      }

      "start" -> start()
      "pause" -> pause()
      "resume" -> resume()
      "stop" -> stop()

      "stopBackground" -> stopBackground()
      "playBackground" -> {
        val id = call.argument<String>("id") ?: throw Error("Missing id for ${call.method}.")
        val data = call.argument<ByteArray>("data") ?: throw Error("Missing data for ${call.method}.")
        val loop = call.argument<Boolean>("loop") ?: throw Error("Missing loop for ${call.method}.")

        queueBackground(id, data, loop)
      }

      else -> value = null
    }

    value?.let { result.success(it) } ?: run { result.notImplemented() }
  }

  // All calls into the Flutter engine funnel through here: main thread + disposed guard.

  private fun sendToFlutter(method: String, arguments: Any? = null) {
    if (isDisposed) return
    if (Looper.myLooper() != Looper.getMainLooper()) {
      mainLooperHandler.post { sendToFlutter(method, arguments) }
      return
    }
    runCatching { methodChannel.invokeMethod(method, arguments) }
  }

  private fun notifyState() {
    if (isDisposed) return
    val snapshot = state.toMap()
    if (snapshot == lastSentStateMap) return
    lastSentStateMap = snapshot
    sendToFlutter("state", snapshot)
  }

  private fun notifyPlayerProgress() {
    if (isDisposed) return

    var secondsTotal = 0.0
    var seconds = 0.0

    runCatching {
      secondsTotal = audioTrack.totalSampleTime.toDouble() / audioTrack.sampleRate
      seconds = audioTrack.playbackHeadPosition.toDouble() / audioTrack.sampleRate
    }

    state.duration = (seconds * 1000).roundToInt()
    state.durationTotal = (secondsTotal * 1000).roundToInt()

    notifyState()
  }

  private fun notifyPlayerState() {
    if (isDisposed) return

    state.chunkCount = audioTrack.queuedChunkCount
    state.isPaused = runCatching { audioTrack.playState == AudioTrack.PLAYSTATE_PAUSED }.getOrDefault(false)
    val playState = runCatching { audioTrack.playState }.getOrDefault(AudioTrack.PLAYSTATE_STOPPED)
    state.isPlaying = playState == AudioTrack.PLAYSTATE_PAUSED || playState == AudioTrack.PLAYSTATE_PLAYING

    notifyState()
  }

  private fun notifyPlayerVolume() {
    if (isDisposed) return

    val dbfs = runCatching {
      getDbfsFromChunks(
        audioTrack.queueSnapshot(),
        audioTrack.dataPlaybackHeadPosition,
        (audioTrack.dataSampleRate * 0.3).toInt()
      )
    }.getOrNull() ?: -96.0

    sendToFlutter("playerVolume", dbfs)
  }

  private fun notifyRecorderVolume() {
    if (isDisposed || recorderController == null) return
    sendToFlutter("recorderVolume", -96.0)
  }

  //

  private fun mediaAudioAttributes(): AudioAttributes =
    AudioAttributes.Builder()
      .setLegacyStreamType(AudioManager.STREAM_MUSIC)
      .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
      .setUsage(AudioAttributes.USAGE_MEDIA)
      .build()

  private fun getAudioTrack(audioSessionId: Int? = null) =
    ChunkAudioTrack(
      mediaAudioAttributes(),
      playerOutputFormat,
      playerOutputFormat.getMinBufferSizeTrack(),
      AudioTrack.MODE_STREAM,
      audioSessionId ?: AudioManager.AUDIO_SESSION_ID_GENERATE,
      this
    )

  private fun getBackgroundTrack(audioSessionId: Int? = null) =
    LoopAudioTrack(
      mediaAudioAttributes(),
      playerOutputFormat,
      playerOutputFormat.getMinBufferSizeTrack(),
      AudioTrack.MODE_STREAM,
      audioSessionId ?: AudioManager.AUDIO_SESSION_ID_GENERATE,
    )

  //

  override fun onChunkQueued(id: String) = sendToFlutter("chunkQueued", id)
  override fun onChunkPlayed(id: String) = sendToFlutter("chunkPlayed", id)
  override fun onChunkQueueStarted(id: String) = sendToFlutter("chunkQueueStarted", id)
  override fun onChunkQueueEnded() {
    if (isDisposed) return
    stopAudio()
  }

  //

  private fun queueAudio(id: String, data: ByteArray) {
    if (data.isEmpty()) return

    audioTrack.queue(id, data)
    if (audioTrack.playState != AudioTrack.PLAYSTATE_PAUSED) {
      playAudio()
    }
  }

  private fun playAudio() {
    if (!shouldBeRunning || shouldBePaused) return
    if (!audioTrack.hasQueuedChunks()) return
    if (audioTrack.playState == AudioTrack.PLAYSTATE_PLAYING) return

    audioTrack.play()
    attachPlayerTimers()
    notifyPlayerState()
  }

  private fun pauseAudio() {
    if (audioTrack.playState != AudioTrack.PLAYSTATE_PLAYING) return
    if (audioTrack.playState == AudioTrack.PLAYSTATE_PAUSED) return

    detachPlayerTimers()
    audioTrack.pause()
    notifyPlayerState()
  }

  private fun stopAudio() {
    if (isDisposed) return
    if (runCatching { audioTrack.playState }.getOrDefault(AudioTrack.PLAYSTATE_STOPPED) == AudioTrack.PLAYSTATE_STOPPED) return

    detachPlayerTimers()
    runCatching {
      audioTrack.stop()
      audioTrack.flush()
    }

    notifyPlayerState()
    notifyPlayerProgress()
    notifyPlayerVolume()
  }

  //

  private fun startRecording() {
    val controller = recorderController ?: return
    controller.start()
  }

  private fun stopRecording() {
    val controller = recorderController ?: return
    controller.stop()
    notifyRecorderVolume()
  }

  private fun handleRecorderChunk(buffer: ByteArray, dbfs: Double) {
    if (isDisposed || !isRunning || shouldBePaused) return
    sendToFlutter("recorderData", buffer)
    sendToFlutter("recorderVolume", dbfs)
  }

  //

  private fun queueBackground(id: String, data: ByteArray, loop: Boolean) {
    audioBackgroundTrack ?: return
    audioBackgroundTrack.queue(id, data, loop)
    playBackground()
  }

  private fun playBackground() {
    audioBackgroundTrack ?: return

    if (!isRunning) return
    if (audioBackgroundTrack.playState == AudioTrack.PLAYSTATE_PLAYING) return
    if (audioBackgroundTrack.bytes?.isNotEmpty() != true) return

    audioBackgroundTrack.play()
  }

  private fun pauseBackground() {
    audioBackgroundTrack ?: return
    audioBackgroundTrack.pause()
  }


  private fun stopBackground() {
    runCatching {
      audioBackgroundTrack ?: return
      audioBackgroundTrack.stop()
      audioBackgroundTrack.flush()
    }
  }

  //

  private fun start() {
    shouldBeRunning = true
    isRunning = true
    startRecording()
    playAudio()
  }

  private fun pause() {
    shouldBePaused = true
    pauseBackground()
    pauseAudio()
    stopRecording()
    isRunning = false
  }

  private fun resume() {
    shouldBePaused = false
    isRunning = true
    playBackground()
    playAudio()
    startRecording()
  }

  private fun stop() {
    shouldBeRunning = false
    stopBackground()
    stopAudio()
    stopRecording()
    isRunning = false
  }
}
