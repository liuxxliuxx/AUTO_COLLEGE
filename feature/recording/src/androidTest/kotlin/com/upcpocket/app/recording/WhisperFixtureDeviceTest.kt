package com.upcpocket.app.recording

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WhisperFixtureDeviceTest {
    @Test
    fun localModelTranscribesChineseExamAndPreservesPlaybackOffset() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("withWhisper") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = File(context.filesDir, "ggml-base.bin")
        val fixture = File(context.filesDir, "exam-16k.pcm")
        assertTrue("Missing staged model", model.isFile)
        assertTrue("Expected a short signed 16-bit mono PCM fixture", fixture.length() in 2L..(16_000L * 24L * 2L))
        val bytes = fixture.readBytes()
        assertEquals(0, bytes.size % 2)
        val samples = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        val handle = WhisperNative.open(model.absolutePath)
        assertTrue("Could not open the native speech model", handle != 0L)
        val text = try {
            requireNotNull(WhisperNative.decode(handle, samples)).toString(Charsets.UTF_8)
        } finally { WhisperNative.close(handle) }
        val exam = ExamSpeech.identify(text, LocalDate.of(2026, 11, 26)).firstOrNull()
        assertTrue("No exam recognized in the synthetic speech", exam != null)
        // Simulate analysis of this fixture as the second 24-second decoding window.
        val offset = 24_000L
        val db = RecordingStore.get(context)
        val clip = db.begin("synthetic-owner", "语音识别测试", 0)
        try {
            db.mention(clip.id, offset, requireNotNull(exam).text, exam.dueAt)
            assertEquals(offset, db.mentions(clip.id).single().offset)
        } finally {
            db.writableDatabase.delete("mention", "clip=?", arrayOf(clip.id))
            db.writableDatabase.delete("clip", "id=?", arrayOf(clip.id))
        }
    }
}
