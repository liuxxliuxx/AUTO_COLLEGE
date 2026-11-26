package com.upcpocket.app.recording

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExamSpeechTest {
    private val lesson = LocalDate.of(2026, 11, 26)

    @Test
    fun explicitExamTakesItsOwnTimeAndHypotheticalExamNeedsConfirmation() {
        val due = LocalDate.of(2026, 12, 2).atTime(14, 0).atZone(schoolZone).toInstant().toEpochMilli()
        assertEquals(due, ExamSpeech.identify("下周三下午两点考试。", lesson).single().dueAt)
        assertNull(ExamSpeech.identify("如果下周一上午八点考试，就把复习会改到下午。", lesson).firstOrNull()?.dueAt)
        val mixed = ExamSpeech.identify("下周一上午八点讲评作业，下周三下午两点考试。", lesson).single()
        // A cautious extractor may defer this mixed sentence. It must never use the homework time.
        if (mixed.dueAt != null) assertEquals(due, mixed.dueAt)
    }
}
