package com.upcpocket.app.recording

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordedAudioDeviceTest {
    @Test
    fun wrapsSyntheticAdtsFramesAndDecodesAudibleMonoPcm() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val dir = File(instrumentation.targetContext.cacheDir, "synthetic-tone-" + UUID.randomUUID())
        check(dir.mkdir())
        val raw = File(dir, "capture.aac")
        val audio = File(dir, "合成测试1.m4a")
        try {
            instrumentation.context.assets.open("tone-16k.aac").use { input ->
                raw.outputStream().use { output -> input.copyTo(output) }
            }
            RecordedAudio.seal(raw, audio)
            assertTrue(audio.length() > 1000)
            var count = 0
            var peak = 0
            RecordedAudio.windows(audio) { offset, samples ->
                assertEquals(0L, offset)
                count += samples.size
                peak = maxOf(peak, samples.maxOf { abs(it.toInt()) })
            }
            // 0.75 s at 16 kHz, with encoder delay/padding of up to two AAC frames.
            assertTrue("PCM samples: $count", count in 11_700..14_100)
            assertTrue("Decoded PCM was silent", peak > 100)
        } finally {
            audio.delete()
            raw.delete()
            dir.delete()
        }
    }
}
