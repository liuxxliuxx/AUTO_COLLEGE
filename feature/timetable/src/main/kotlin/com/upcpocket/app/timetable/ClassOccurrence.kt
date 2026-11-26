package com.upcpocket.app.timetable

import java.time.LocalDate
import java.util.UUID

class TimetableSyncException(val connection: TimetableConnection) : Exception()

data class ClassOccurrence(
    val id: String,
    val courseName: String,
    val location: String?,
    val date: LocalDate,
    val startAt: Long?,
    val endAt: Long?,
    val periodLabel: String,
    val recordingPeriods: List<Pair<Long, Long>> = emptyList(),
)

fun TimetableWeek.occurrences(): List<ClassOccurrence> {
    val counts = mutableMapOf<String, Int>()
    return meetings.sortedWith(compareBy({ it.date }, { it.startPeriod }, { it.order }, { it.teacher }, { it.instanceId }))
        .map { meeting ->
            val course = meeting.courseId?.takeIf { it.isNotBlank() } ?: meeting.courseName
            val key = listOf(term.year, term.term, week, course, meeting.date, meeting.startPeriod).joinToString("\u0000")
            val number = counts.getOrDefault(key, 0)
            counts[key] = number + 1
            val range = UpcTimetableSchedule.range(meeting)
            val midnight = meeting.date.atStartOfDay(TIMETABLE_ZONE)
            fun instant(minute: Int) = midnight.plusMinutes(minute.toLong()).toInstant().toEpochMilli()
            ClassOccurrence(
                id = UUID.nameUUIDFromBytes("$key\u0000$number".toByteArray()).toString(),
                courseName = meeting.courseName,
                location = meeting.location,
                date = meeting.date,
                startAt = range?.let { instant(it.startMinute) },
                endAt = range?.let { instant(it.endMinute) },
                periodLabel = "第${meeting.startPeriod}–${meeting.endPeriod}节",
                recordingPeriods = UpcTimetableSchedule.recordingRanges(meeting, range).map {
                    instant(it.startMinute) to instant(it.endMinute)
                },
            )
        }
}
