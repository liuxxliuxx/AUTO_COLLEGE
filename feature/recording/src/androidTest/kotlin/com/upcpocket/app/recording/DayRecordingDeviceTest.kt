package com.upcpocket.app.recording

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

class RecorderTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = "模拟课表录音测试" })
    }
}

@RunWith(AndroidJUnit4::class)
class DayRecordingDeviceTest {
    @Test
    fun foregroundPreparationRecordsAndSealsTwoClassesAcrossABreak() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("withRecorder") == "1")
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = instrumentation.targetContext
        val owner = "synthetic-" + UUID.randomUUID()
        val db = RecordingStore.get(context)
        val original = runCatching { ClassroomAudio.host }.getOrNull()
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val intent = Intent(context, RecorderTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent)
        try {
            val start = System.currentTimeMillis() + 5_000L
            val lessons = listOf(
                RecordingClass("first", "模拟课程", start, start + 6_000, "模拟房间"),
                RecordingClass("second", "模拟课程", start + 11_000, start + 17_000, "模拟房间"),
            )
            ClassroomAudio.host = object : RecordingHost {
                override fun currentOwner() = owner
                override suspend fun classes(date: LocalDate) = lessons
                override suspend fun addExam(owner: String, key: String, title: String, dueAt: Long?) = false
            }
            instrumentation.runOnMainSync { ClassRecordingService.prepare(activity) }
            await(4_000) { ClassRecordingService.armed() }
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "SYNTHETIC_RECORDING_ARMED\n") })
            await(65_000) {
                val clips = db.clips(owner)
                clips.size == 2 && !ClassRecordingService.armed() &&
                    clips.all { it.audio(context).length() > 0 && it.status.startsWith("已保存") }
            }
            val clips = db.clips(owner).sortedBy { it.number }
            assertEquals(listOf("模拟课程1.m4a", "模拟课程2.m4a"), clips.map { it.audio(context).name })
            assertTrue(clips[0].started in start until (start + 6_000))
            assertTrue(clips[1].started in (start + 11_000) until (start + 17_000))
            for (clip in clips) {
                val extractor = android.media.MediaExtractor()
                try {
                    extractor.setDataSource(clip.audio(context).absolutePath)
                    val duration = extractor.getTrackFormat(0).getLong(android.media.MediaFormat.KEY_DURATION)
                    assertTrue("Unexpected length: $duration", duration in 1_000_000..8_000_000)
                } finally { extractor.release() }
            }
        } finally {
            instrumentation.runOnMainSync { ClassRecordingService.stop(activity); activity.finish() }
            if (original != null) ClassroomAudio.host = original
        }
    }

    private fun await(timeoutMs: Long, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(100)
        assertTrue("Timed out waiting for recording state", condition())
    }
}
