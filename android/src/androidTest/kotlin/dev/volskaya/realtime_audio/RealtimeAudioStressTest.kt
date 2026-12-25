package dev.volskaya.realtime_audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import dev.volskaya.realtime_audio.utils.ChunkAudioEventListener
import dev.volskaya.realtime_audio.utils.ChunkAudioTrack
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import junit.framework.TestCase

private class DummyMessenger : BinaryMessenger {
  override fun send(channel: String, message: ByteBuffer?) {}

  override fun send(channel: String, message: ByteBuffer?, reply: BinaryMessenger.BinaryReply?) {}

  override fun setMessageHandler(channel: String, handler: BinaryMessenger.BinaryMessageHandler?) {}
}

private class RecordingChannel : MethodChannel(DummyMessenger(), "test/recording") {
  @Volatile
  var disposed = false
  var attachedHandler: MethodChannel.MethodCallHandler? = null
  val clearedHandlerOnce = java.util.concurrent.atomic.AtomicBoolean(false)
  val offMainThreadCalls = AtomicInteger(0)
  val afterDisposeMethods = Collections.synchronizedList(mutableListOf<String>())
  val recorderChunkSizes = Collections.synchronizedList(mutableListOf<Int>())

  override fun invokeMethod(method: String, arguments: Any?) {
    if (Looper.myLooper() != Looper.getMainLooper()) offMainThreadCalls.incrementAndGet()
    if (disposed) {
      afterDisposeMethods.add(method)
      return
    }
    if (method == "recorderData" && arguments is ByteArray) recorderChunkSizes.add(arguments.size)
  }

  override fun setMethodCallHandler(handler: MethodCallHandler?) {
    attachedHandler = handler
    if (handler == null) clearedHandlerOnce.set(true)
  }
}

private object NoopResult : MethodChannel.Result {
  override fun success(result: Any?) {}
  override fun error(errorCode: String, errorMessage: String?, errorDetails: Any?) {
    throw AssertionError("Native error: $errorCode $errorMessage")
  }
  override fun notImplemented() {}
}

class RealtimeAudioStressTest : TestCase() {
  private val mainHandler = Handler(Looper.getMainLooper())

  private fun runOnMainSync(action: () -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
      action()
      return
    }
    val latch = CountDownLatch(1)
    val error = arrayOfNulls<Throwable>(1)
    mainHandler.post {
      try {
        action()
      } catch (t: Throwable) {
        error[0] = t
      } finally {
        latch.countDown()
      }
    }
    assertTrue("Main action timed out", latch.await(10, TimeUnit.SECONDS))
    error[0]?.let { throw AssertionError("Main action failed", it) }
  }

  private fun stressArguments(recorderChunkInterval: Long = 20): CreateArguments = CreateArguments(
    isFirstCreate = false,
    voiceProcessing = true,
    recorderEnabled = true,
    backgroundEnabled = false,
    backgroundVolume = 1.0,
    playerSampleRate = 24000,
    recorderSampleRate = 16000,
    playerProgressInterval = 10,
    playerVolumeInterval = 20,
    recorderChunkInterval = recorderChunkInterval,
  )

  private fun invokeOnMain(engine: RealtimeAudio, method: String, args: Map<String, Any>? = null) {
    runOnMainSync { engine.onMethodCall(MethodCall(method, args), NoopResult) }
  }

  private fun pcmChunk(samples: Int = 2400): ByteArray {
    val data = ByteArray(samples * 2)
    for (i in 0 until samples step 4) {
      data[i] = 0x10
      data[i + 1] = 0x01
    }
    return data
  }

  fun testRapidLifecycleCyclesNeverInvokeAfterDisposeOrOffMain() {
    val channels = Collections.synchronizedList(mutableListOf<RecordingChannel>())
    val pcm = pcmChunk()

    repeat(200) { cycle ->
      val channel = RecordingChannel()
      val engine = createOnMain(channel)

      invokeOnMain(engine, "start")
      invokeOnMain(engine, "queue", mapOf("id" to "c-$cycle-a", "data" to pcm))
      if (cycle % 2 == 0) invokeOnMain(engine, "clearQueue")
      invokeOnMain(engine, "queue", mapOf("id" to "c-$cycle-b", "data" to pcm))
      invokeOnMain(engine, "start")
      invokeOnMain(engine, "pause")
      invokeOnMain(engine, "resume")
      invokeOnMain(engine, "stop")

      runOnMainSync {
        engine.dispose()
        channel.disposed = true
      }
      channels.add(channel)
      Thread.sleep(2)
    }

    Thread.sleep(500)
    for (channel in channels) {
      assertEquals("off main thread invokeMethod", 0, channel.offMainThreadCalls.get())
      assertEquals("invokeMethod after dispose: ${channel.afterDisposeMethods}", 0, channel.afterDisposeMethods.size)
      assertTrue("method channel handler not cleared on dispose", channel.clearedHandlerOnce.get())
      assertNull("handler still attached after dispose", channel.attachedHandler)
    }
  }

  fun testRecordingStreamsPcm16OnMainAndStopsAfterDispose() {
    val channel = RecordingChannel()
    val engine = createOnMain(channel)
    invokeOnMain(engine, "start")

    Thread.sleep(1000)
    val sizesAtDispose = ArrayList<Int>()
    runOnMainSync {
      sizesAtDispose.addAll(channel.recorderChunkSizes)
      engine.dispose()
      channel.disposed = true
    }

    Thread.sleep(400)
    println("RECORDER_CHUNKS_IN_1S=${sizesAtDispose.size} SIZES=${sizesAtDispose.take(5)}")
    assertTrue("Expected recorderData chunks while recording, got 0", sizesAtDispose.isNotEmpty())
    assertTrue("All recorderData chunks must be non-empty even-sized PCM16", sizesAtDispose.all { it > 0 && it % 2 == 0 })
    assertEquals(0, channel.offMainThreadCalls.get())
    assertEquals(0, channel.afterDisposeMethods.size)
    assertEquals(sizesAtDispose.size, channel.recorderChunkSizes.size)
  }

  fun testChunkAudioTrackConcurrentQueueStopDeliversOnMain() {
    val callbackOffMain = AtomicInteger(0)
    val errors = Collections.synchronizedList(mutableListOf<Throwable>())
    val listener = object : ChunkAudioEventListener {
      private fun checkThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) callbackOffMain.incrementAndGet()
      }
      override fun onChunkQueued(id: String) = checkThread()
      override fun onChunkPlayed(id: String) = checkThread()
      override fun onChunkQueueStarted(id: String) = checkThread()
      override fun onChunkQueueEnded() = checkThread()
    }

    val format = AudioFormat.Builder()
      .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
      .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
      .setSampleRate(24000)
      .build()
    val track = ChunkAudioTrack(
      AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
      format,
      AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT),
      AudioTrack.MODE_STREAM,
      AudioManager.AUDIO_SESSION_ID_GENERATE,
      listener,
    )

    val pcm = pcmChunk(1200)
    val workers = listOf(
      Thread {
        runCatching { repeat(300) { i -> track.queue("q-$i", pcm) } }.onFailure { errors.add(it) }
      },
      Thread {
        runCatching { repeat(300) { track.play() } }.onFailure { errors.add(it) }
      },
      Thread {
        runCatching {
          repeat(120) {
            track.stop()
            track.pause()
          }
        }.onFailure { errors.add(it) }
      },
    )
    workers.forEach { it.start() }
    workers.forEach { it.join(10000) }

    runOnMainSync { track.stop() }
    Thread.sleep(300)
    assertEquals("Worker thread exceptions: $errors", 0, errors.size)
    assertEquals("track queue not empty after stop", 0, track.queuedChunkCount)
    assertEquals("Chunk callbacks delivered off main thread", 0, callbackOffMain.get())
    runOnMainSync { track.releaseTrack() }
  }

  private fun createOnMain(channel: RecordingChannel): RealtimeAudio {
    var created: RealtimeAudio? = null
    runOnMainSync {
      created = RealtimeAudio("stress", stressArguments(), androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext, channel)
    }
    return created!!
  }
}
