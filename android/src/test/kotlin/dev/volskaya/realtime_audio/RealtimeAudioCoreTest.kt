package dev.volskaya.realtime_audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RealtimeAudioCoreTest {
  @Test
  fun pcm16DbfsSilenceClampsToMinus96() {
    val silence = ByteArray(64)
    val dbfs = getDbfsFromByteArrays(listOf(silence), 0, 32)
    assertEquals(-96.0, dbfs)
  }

  @Test
  fun pcm16DbfsFullScaleNearZero() {
    val fullScale = ByteArray(128)
    for (i in fullScale.indices step 2) {
      fullScale[i] = 0xFF.toByte()
      fullScale[i + 1] = 0x7F.toByte()
    }
    val dbfs = getDbfsFromByteArrays(listOf(fullScale), 0, fullScale.size / 2)
    assertEquals(0.0, dbfs!!, 0.000001)
  }

  @Test
  fun pcm16DbfsZeroSamplesReturnsNull() {
    assertNull(getDbfsFromByteArrays(listOf(ByteArray(64)), 0, 0))
  }

  @Test
  fun stateToMapValueEqualitySupportsNativeDedup() {
    val first = RealtimeAudioState(isPlaying = true, isPaused = false, duration = 10, durationTotal = 100, chunkCount = 2)
    val second = RealtimeAudioState(isPlaying = true, isPaused = false, duration = 10, durationTotal = 100, chunkCount = 2)
    first.duration = 20

    assertTrue(RealtimeAudioState(true, false, 10, 100, 2).toMap() == second.toMap())
    assertTrue(first.toMap() != second.toMap())
  }
}
