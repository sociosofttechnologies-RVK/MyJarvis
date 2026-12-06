package com.kamal.kanna.core

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

data class TimeResult(val due: ZonedDateTime?, val hasTime: Boolean, val rest: String)

/** Understands "in 2 days", "tomorrow", "naalaikku", "on Monday", "at 6 pm", "in an hour", "day after tomorrow". */
object TimeParser {
    private val numberWords = mapOf(
        "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6,
        "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "couple" to 2, "few" to 3,
        "fifteen" to 15, "twenty" to 20, "thirty" to 30, "forty" to 40, "fortyfive" to 45,
        "onnu" to 1, "ondru" to 1, "rendu" to 2, "irandu" to 2, "moonu" to 3, "munu" to 3, "naalu" to 4,
        "nalu" to 4, "anju" to 5, "aaru" to 6, "ezhu" to 7, "ettu" to 8, "onbadhu" to 9, "pathu" to 10,
    )
    private const val NUM = "(\\d+|a couple of|a few|a|an|one|two|three|four|five|six|seven|eight|nine|ten|fifteen|twenty|thirty|forty|onnu|ondru|rendu|irandu|moonu|munu|naalu|nalu|anju|aaru|ezhu|ettu|onbadhu|pathu)"
    private val days = mapOf(
        "monday" to DayOfWeek.MONDAY, "tuesday" to DayOfWeek.TUESDAY, "wednesday" to DayOfWeek.WEDNESDAY,
        "thursday" to DayOfWeek.THURSDAY, "friday" to DayOfWeek.FRIDAY, "saturday" to DayOfWeek.SATURDAY,
        "sunday" to DayOfWeek.SUNDAY,
    )

    private fun num(s: String): Int {
        s.toIntOrNull()?.let { return it }
        val k = s.removePrefix("a ").removeSuffix(" of").trim()
        return numberWords[k] ?: numberWords[s] ?: 1
    }

    fun parse(text: String, now: ZonedDateTime): TimeResult {
        var t = " $text "
        var date: LocalDate? = null
        var time: LocalTime? = null
        var exact: ZonedDateTime? = null

        // relative minutes / hours -> exact time
        Regex("\\s(?:in|after)\\s+$NUM\\s+(minutes?|mins?|hours?|hrs?|mani neram)\\s").find(t)?.let { m ->
            val n = num(m.groupValues[1]).toLong()
            exact = if (m.groupValues[2].startsWith("h") || m.groupValues[2].startsWith("mani")) now.plusHours(n) else now.plusMinutes(n)
            t = t.replaceRange(m.range, " ")
        }
        Regex("\\s(?:in|after)\\s+(half an hour)\\s").find(t)?.let { m ->
            exact = now.plusMinutes(30); t = t.replaceRange(m.range, " ")
        }
        // relative days / weeks
        Regex("\\s(?:in|after)\\s+$NUM\\s+(days?|weeks?|naal|naatkal)\\s").find(t)?.let { m ->
            val n = num(m.groupValues[1]).toLong()
            date = if (m.groupValues[2].startsWith("w")) now.toLocalDate().plusWeeks(n) else now.toLocalDate().plusDays(n)
            t = t.replaceRange(m.range, " ")
        }
        Regex("\\s(day after tomorrow|nalanaikku|naalanaikku|naala maru naal|naalai marunaal)\\s").find(t)?.let { m ->
            date = now.toLocalDate().plusDays(2); t = t.replaceRange(m.range, " ")
        }
        Regex("\\s(tomorrow|naalaikku|nalaikku|naalaiku|nalaiku|naalai)\\s").find(t)?.let { m ->
            if (date == null) date = now.toLocalDate().plusDays(1)
            t = t.replaceRange(m.range, " ")
        }
        Regex("\\s(today|tonight|innaikku|inniku|indru)\\s").find(t)?.let { m ->
            if (date == null) date = now.toLocalDate()
            if (m.groupValues[1] == "tonight" && time == null) time = LocalTime.of(20, 0)
            t = t.replaceRange(m.range, " ")
        }
        Regex("\\s(?:on\\s+|this\\s+|next\\s+|coming\\s+)?(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\s").find(t)?.let { m ->
            val dow = days.getValue(m.groupValues[1])
            date = now.toLocalDate().with(TemporalAdjusters.next(dow))
            t = t.replaceRange(m.range, " ")
        }
        Regex("\\s(next week)\\s").find(t)?.let { m ->
            if (date == null) date = now.toLocalDate().with(TemporalAdjusters.next(DayOfWeek.MONDAY))
            t = t.replaceRange(m.range, " ")
        }
        // clock time
        Regex("\\s(?:at\\s+|by\\s+|around\\s+)?(\\d{1,2})(?:[:.](\\d{2}))?\\s*(am|pm|o'clock|oclock|mani)\\s").find(t)?.let { m ->
            time = clock(m.groupValues[1].toInt(), m.groupValues[2].ifEmpty { "0" }.toInt(), m.groupValues[3].takeIf { it == "am" || it == "pm" } ?: "")
            t = t.replaceRange(m.range, " ")
        } ?: Regex("\\s(?:at|by|around)\\s+(\\d{1,2})(?:[:.](\\d{2}))?\\s").find(t)?.let { m ->
            time = clock(m.groupValues[1].toInt(), m.groupValues[2].ifEmpty { "0" }.toInt(), "")
            t = t.replaceRange(m.range, " ")
        }
        // part of day refines a bare hour or sets a default
        Regex("\\s(?:in the\\s+)?(morning|afternoon|evening|night|kaalaila|kalaila|saayangaalam|raathiri)\\s").find(t)?.let { m ->
            val part = m.groupValues[1]
            val evening = part in setOf("evening", "night", "saayangaalam", "raathiri")
            val afternoon = part == "afternoon"
            time = when {
                time == null && evening -> LocalTime.of(if (part == "night" || part == "raathiri") 21 else 18, 0)
                time == null && afternoon -> LocalTime.of(14, 0)
                time == null -> LocalTime.of(9, 0)
                (evening || afternoon) && time!!.hour < 12 -> time!!.plusHours(12)
                !evening && !afternoon && time!!.hour >= 12 -> time!!.minusHours(12)
                else -> time
            }
            t = t.replaceRange(m.range, " ")
        }

        val rest = t.replace(Regex("\\s+"), " ").trim()
        exact?.let { return TimeResult(it.withSecond(0).withNano(0), true, rest) }
        if (date == null && time == null) return TimeResult(null, false, rest)
        if (date == null) {
            val today = now.toLocalDate().atTime(time).atZone(now.zone)
            return TimeResult(if (today.isAfter(now)) today else today.plusDays(1), true, rest)
        }
        return if (time != null) TimeResult(date!!.atTime(time).atZone(now.zone), true, rest)
        else TimeResult(date!!.atStartOfDay(now.zone), false, rest)
    }

    private fun clock(h: Int, m: Int, suffix: String): LocalTime {
        var hour = h % 24
        when (suffix) {
            "pm" -> if (hour < 12) hour += 12
            "am" -> if (hour == 12) hour = 0
            else -> if (hour in 1..7) hour += 12 // "at 6" most likely means 6 pm
        }
        return LocalTime.of(hour, m.coerceIn(0, 59))
    }
}
