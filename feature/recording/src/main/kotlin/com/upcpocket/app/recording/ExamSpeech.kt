package com.upcpocket.app.recording

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.TemporalAdjusters

internal data class SpokenExam(val text: String, val dueAt: Long?)

/** All relative dates refer to the lesson's Shanghai calendar date. */
internal object ExamSpeech {
    private val subject = Regex("考试|考試|期中考|期末考|测验|測驗|随堂考|隨堂考")
    private val uncertain =
        Regex("待定|另行|再定|可能|未定|再通知|是否|会不会|會不會|取消|不考|没有考试|沒有考試|上次|上周|昨天|如果|假如|假设|假設|未确定|还没定")
    private val symbols = "零一二三四五六七八九"
    private const val NUMBER = "[0-9零〇一二两兩三四五六七八九十]{1,3}"

    private fun number(value: String): Int? {
        value.toIntOrNull()?.let {
            return it
        }
        val chinese = value.replace('两', '二').replace('兩', '二').replace('〇', '零')
        if ('十' in chinese) {
            val left = chinese.substringBefore('十')
            val right = chinese.substringAfter('十')
            val tens =
                if (left.isEmpty()) 1 else symbols.indexOf(left.singleOrNull() ?: return null)
            val units =
                if (right.isEmpty()) 0 else symbols.indexOf(right.singleOrNull() ?: return null)
            return if (tens in 1..9 && units >= 0) tens * 10 + units else null
        }
        return chinese
            .map { symbols.indexOf(it) }
            .takeIf { digits -> digits.all { it >= 0 } }
            ?.joinToString("")
            ?.toIntOrNull()
    }

    fun identify(text: String, today: LocalDate): List<SpokenExam> =
        text
            .split(Regex("[。！？!?；;\n]+"))
            .map { it.trim() }
            .filter { subject.containsMatchIn(it) }
            .map { sentence ->
                val due =
                    if (uncertain.containsMatchIn(sentence)) null
                    else
                        runCatching {
                                val clauses = sentence.split('，', ',')
                                val examClauses = clauses.filter(subject::containsMatchIn)
                                if (examClauses.size != 1) return@runCatching null
                                val schedule = examClauses.single()
                                val date = dateOf(schedule, today) ?: return@runCatching null
                                if (date < today) return@runCatching null
                                val time =
                                    Regex(
                                            "(上午|早上|中午|下午|晚上)?\\s*($NUMBER)\\s*(?:[:：]([0-9]{2})|[点點时時](半|$NUMBER)?分?)"
                                        )
                                        .findAll(schedule)
                                        .singleOrNull() ?: return@runCatching null
                                var hour = number(time.groupValues[2]) ?: return@runCatching null
                                if (time.groupValues[1] in listOf("中午", "下午", "晚上") && hour < 12)
                                    hour += 12
                                val minuteText = time.groupValues[3].ifEmpty { time.groupValues[4] }
                                val minute =
                                    when (minuteText) {
                                        "" -> 0
                                        "半" -> 30
                                        else -> number(minuteText) ?: return@runCatching null
                                    }
                                date
                                    .atTime(LocalTime.of(hour, minute))
                                    .atZone(schoolZone)
                                    .toInstant()
                                    .toEpochMilli()
                            }
                            .getOrNull()
                SpokenExam(sentence.take(240), due)
            }

    private fun dateOf(s: String, today: LocalDate): LocalDate? {
        val numeric = Regex("(?:([0-9]{4})年)?($NUMBER)月($NUMBER)[日号號]").find(s)
        if (numeric != null) {
            val year = numeric.groupValues[1].toIntOrNull() ?: today.year
            return LocalDate.of(
                year,
                number(numeric.groupValues[2]) ?: return null,
                number(numeric.groupValues[3]) ?: return null,
            )
        }
        val weekday = Regex("(下下|下|本|这|這)?(?:周|週|星期)([一二三四五六日天])").find(s)
        if (weekday != null) {
            val day = "一二三四五六日".indexOf(weekday.groupValues[2].replace("天", "日")).toLong()
            val week =
                when (weekday.groupValues[1]) {
                    "下下" -> 2L
                    "下" -> 1L
                    else -> 0L
                }
            return today
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                .plusWeeks(week)
                .plusDays(day)
        }
        return when {
            "后天" in s || "後天" in s -> today.plusDays(2)
            "明天" in s -> today.plusDays(1)
            "今天" in s -> today
            else -> null
        }
    }
}
