package com.kamal.kanna.core

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

sealed interface BriefItem {
    data class Say(val text: String) : BriefItem
    data class Play(val path: String) : BriefItem
    /** Play one of Kamal's own slap clips for this item (the player picks the clip and the volume). */
    data class Slap(val entryId: Long, val projectId: Long?, val stream: String?) : BriefItem
}

/** Your own voice, chosen for the item: a clip for its project, else its stream, else a general one. */
object SlapPicker {
    fun pick(clips: List<Clip>, projectId: Long?, stream: String?): Clip? =
        clips.filter { it.kind == "SLAP" }.let { all ->
            all.lastOrNull { projectId != null && it.projectId == projectId }
                ?: all.lastOrNull { stream != null && it.projectId == null && it.stream.equals(stream, true) }
                ?: all.lastOrNull { it.projectId == null && it.stream == null }
                ?: all.lastOrNull()
        }
}

/** Builds the spoken morning brief and evening wrap, including progress-coach nudges. */
class Briefs(
    private val store: Store,
    private val nudges: NudgeMemory,
    private val userName: String = "Kamal",
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val slapOn: Boolean = false,
) {
    /**
     * Slap Me triggers: slipped twice, missed reminder, high-priority overdue, same nudge ignored 3 times.
     * Each item is slapped at most once a day, at most 2 per brief.
     */
    fun slaps(nowMs: Long, evening: Boolean): List<Pair<Entry, String>> {
        if (!slapOn) return emptyList()
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val dayStart = ms(now.toLocalDate().atStartOfDay(zone))
        val dayEnd = ms(now.toLocalDate().plusDays(1).atStartOfDay(zone))
        val projects = store.projects().associateBy { it.id }
        val out = mutableListOf<Pair<Entry, String>>()
        for (e in store.openEntries()) {
            if (e.kind !in setOf(Kind.TASK, Kind.REMINDER, Kind.BLOCKER)) continue
            val p = projects[e.projectId]
            if (p != null && (p.parked || p.status == Status.DONE)) continue
            val overdueDays = e.dueAt?.let { if (it < dayStart) ((dayStart - it) / DAY).toInt() + 1 else 0 } ?: 0
            val highPrio = e.priority == Priority.HIGH || p?.priority == Priority.HIGH
            val reason = when {
                e.missedCount >= 2 || overdueDays >= 2 -> "has slipped again"
                evening && e.kind == Kind.REMINDER && e.dueAt != null && e.dueAt < dayEnd && (!e.hasTime || e.dueAt <= nowMs) -> "was missed today"
                highPrio && overdueDays >= 1 -> "is high priority and overdue"
                nudges.count("slip:${e.id}") >= 3 || nudges.count("block:${e.id}") >= 3 -> "keeps getting ignored"
                else -> null
            } ?: continue
            val key = "slapped:${e.id}:${now.toLocalDate()}"
            if (nudges.lastShown(key) > 0) continue
            out += e to reason
        }
        return out.sortedBy { it.first.priority.ordinal }.take(2).onEach { (e, _) ->
            nudges.mark("slapped:${e.id}:${now.toLocalDate()}", nowMs)
            store.logEvent("slap", e.id, e.projectId, nowMs)
        }
    }

    private fun slapItems(nowMs: Long, evening: Boolean): List<BriefItem> {
        val projects = store.projects().associateBy { it.id }
        return slaps(nowMs, evening).flatMap { (e, why) ->
            listOf(BriefItem.Slap(e.id, e.projectId, projects[e.projectId]?.stream),
                BriefItem.Say("${Actions.short(e.text)} $why."))
        }
    }

    private fun ms(z: ZonedDateTime) = z.toInstant().toEpochMilli()

    fun morning(nowMs: Long = System.currentTimeMillis(), brain: BrainView? = null): List<BriefItem> {
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val dayStart = ms(now.toLocalDate().atStartOfDay(zone))
        val dayEnd = ms(now.toLocalDate().plusDays(1).atStartOfDay(zone))
        val projects = store.projects()
        val live = projects.filter { !it.parked && it.status != Status.DONE }
        val parkedIds = projects.filter { it.parked }.map { it.id }.toSet()
        val open = store.openEntries().filter { it.projectId !in parkedIds }
        val out = mutableListOf<BriefItem>()

        out += BriefItem.Say("Good morning $userName. It's ${now.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.ENGLISH))}.")

        val dueToday = open.filter { it.kind == Kind.REMINDER && it.dueAt != null && it.dueAt in dayStart until dayEnd }
            .sortedWith(compareBy({ it.priority.ordinal }, { it.dueAt }))
        if (dueToday.isNotEmpty()) {
            out += BriefItem.Say("Reminders for today:")
            for (e in dueToday) {
                val t = if (e.hasTime) " at " + Actions.whenWords(e.dueAt!!, true, now).substringAfter(", ") else ""
                if (e.audioPath != null && !e.hasTime) {
                    out += BriefItem.Say("In your own words$t:")
                    out += BriefItem.Play(e.audioPath)
                } else out += BriefItem.Say("${label(e, projects)}$t.")
            }
        } else out += BriefItem.Say("No reminders today.")

        val overdue = open.filter { (it.kind == Kind.REMINDER || it.kind == Kind.TASK) && it.dueAt != null && it.dueAt < dayStart }
        if (overdue.isNotEmpty()) out += BriefItem.Say("Overdue: " + overdue.take(5).joinToString("; ") { label(it, projects) } + more(overdue.size, 5))

        val plan = brain?.takeIf { it.planDate == now.toLocalDate().toString() && it.planSpoken.isNotBlank() }
        if (plan != null) {
            out += BriefItem.Say("Here's your plan. " + plan.planSpoken)
        } else {
            val high = open.filter { it.kind == Kind.TASK && it.priority == Priority.HIGH && it !in overdue }
                .sortedBy { it.dueAt ?: Long.MAX_VALUE }
            if (high.isNotEmpty()) out += BriefItem.Say("High priority: " + high.take(5).joinToString("; ") { label(it, projects) } + more(high.size, 5))
        }

        val blockers = open.filter { it.kind == Kind.BLOCKER }
        if (blockers.isNotEmpty()) out += BriefItem.Say("Still blocked: " + blockers.take(4).joinToString("; ") { label(it, projects) } + more(blockers.size, 4))

        // Journal: last few entries from each sub-category, then what's marked or escalated
        out += Journal(store, zone).brief(nowMs, todayOnly = false).map { BriefItem.Say(it) }

        val risky = live.filter { it.status == Status.AT_RISK || it.status == Status.BLOCKED }
        if (risky.isNotEmpty()) out += BriefItem.Say("Watch: " + risky.joinToString(", ") { "${it.name} is ${Actions.statusWords(it.status)}" } + ".")

        out += slapItems(nowMs, evening = false)
        val brainNudges = plan?.nudges?.filter { it.isNotBlank() }?.take(2).orEmpty()
        out += (brainNudges.ifEmpty { coach(nowMs, morning = true) }).map { BriefItem.Say(it) }
        out += BriefItem.Say("Have a good day.")
        return out
    }

    fun evening(nowMs: Long = System.currentTimeMillis()): List<BriefItem> {
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val today = now.toLocalDate()
        val dayStart = ms(today.atStartOfDay(zone))
        val dayEnd = ms(today.plusDays(1).atStartOfDay(zone))
        val tomorrowEnd = ms(today.plusDays(2).atStartOfDay(zone))
        val projects = store.projects()
        val byPrio = projects.sortedWith(compareBy({ it.priority.ordinal }, { it.name }))
        val live = projects.filter { !it.parked && it.status != Status.DONE }
        val todays = store.entriesSince(dayStart).filter { it.created < dayEnd }
        val out = mutableListOf<BriefItem>()

        val touched = todays.mapNotNull { it.projectId }.toSet()
        out += BriefItem.Say(
            if (todays.isEmpty()) "Good evening $userName. Nothing was logged today."
            else "Good evening $userName. Today you logged ${todays.size} ${plural(todays.size, "item")} across ${touched.size} ${plural(touched.size, "project")}."
        )

        for (p in byPrio) {
            val ups = todays.filter { it.projectId == p.id && it.kind == Kind.UPDATE }
            if (ups.isNotEmpty()) out += BriefItem.Say("${p.name}: " + ups.joinToString("; ") { Actions.short(it.text) } + ".")
        }

        out += Journal(store, zone).brief(nowMs, todayOnly = true, kinds = setOf(Kind.NOTE)).map { BriefItem.Say(it) }

        val missed = store.openEntries().filter {
            it.kind == Kind.REMINDER && it.dueAt != null && it.dueAt < dayEnd && (!it.hasTime || it.dueAt <= nowMs)
        }
        if (missed.isNotEmpty()) {
            out += BriefItem.Say("Missed: " + missed.joinToString("; ") { label(it, projects) } + ". They'll come back tomorrow morning.")
            val dayKey = today.toString()
            for (e in missed) if (e.lastMissedDay != dayKey) {
                store.saveEntry(e.copy(missedCount = e.missedCount + 1, lastMissedDay = dayKey))
                store.logEvent("missed", e.id, e.projectId, nowMs)
            }
        }

        val newBlockers = todays.filter { it.kind == Kind.BLOCKER && it.open }
        if (newBlockers.isNotEmpty()) out += BriefItem.Say("New blockers: " + newBlockers.joinToString("; ") { label(it, projects) } + ".")

        val tomorrow = store.openEntries().filter {
            (it.kind == Kind.TASK || it.kind == Kind.REMINDER) && it.dueAt != null && it.dueAt in dayEnd until tomorrowEnd
        } + todays.filter { it.kind == Kind.TASK && it.open && it.dueAt == null }
        if (tomorrow.isNotEmpty()) out += BriefItem.Say("Lined up next: " + tomorrow.distinctBy { it.id }.take(6).joinToString("; ") { label(it, projects) } + ".")

        val quiet = live.filter { it.id !in touched }
        if (quiet.isNotEmpty() && todays.isNotEmpty()) out += BriefItem.Say("No update today on " + quiet.joinToString(", ") { it.name } + ".")

        val inbox = store.openEntries().count { it.projectId == null && it.kind != Kind.NOTE }
        if (inbox > 0) out += BriefItem.Say("$inbox ${plural(inbox, "item")} in your Inbox without a project.")

        if (now.dayOfWeek == DayOfWeek.SUNDAY) out += weekly(nowMs, live)

        out += slapItems(nowMs, evening = true)
        out += coach(nowMs, morning = false).map { BriefItem.Say(it) }
        out += BriefItem.Say("Anything to add?")
        return out
    }

    private fun weekly(nowMs: Long, live: List<Project>): List<BriefItem> {
        val since = nowMs - 7 * DAY
        val week = store.entriesSince(since)
        if (live.isEmpty()) return emptyList()
        val parts = live.sortedBy { it.priority.ordinal }.joinToString("; ") { p ->
            val n = week.count { it.projectId == p.id }
            "${p.name}, $n ${plural(n, "entry")}"
        }
        return listOf(BriefItem.Say("Weekly review. This week: $parts."))
    }

    /** Progress coach: finds slow or stuck work and suggests one step. At most two nudges per brief. */
    fun coach(nowMs: Long, morning: Boolean): List<String> {
        val projects = store.projects()
        val live = projects.filter { !it.parked && it.status != Status.DONE }
        val liveIds = live.map { it.id }.toSet()
        val open = store.openEntries().filter { it.projectId == null || it.projectId in liveIds }
        val cands = mutableListOf<Pair<String, String>>() // key to sentence
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val dayStart = ms(now.toLocalDate().atStartOfDay(zone))

        // slipping tasks/reminders
        for (e in open.filter { (it.kind == Kind.TASK || it.kind == Kind.REMINDER) && it.dueAt != null && it.dueAt < dayStart }
            .sortedBy { it.priority.ordinal }) {
            val days = ((dayStart - e.dueAt!!) / DAY).toInt() + 1
            if (days >= 2 || e.missedCount >= 3)
                cands += "slip:${e.id}" to "${Actions.short(e.text)} has slipped $days ${plural(days, "day")}. Split it, move the date, or drop it?"
        }
        // ageing blockers
        for (e in open.filter { it.kind == Kind.BLOCKER }) {
            val days = ((nowMs - e.created) / DAY).toInt()
            if (days >= 3) cands += "block:${e.id}" to "${pname(e.projectId, projects)} has been stuck on ${Actions.short(e.text).replaceFirstChar { it.lowercase() }} for $days days. Who can you chase today?"
        }
        // stale projects
        for (p in live.sortedBy { it.priority.ordinal }) {
            val limit = when (p.priority) { Priority.HIGH -> 3; Priority.MEDIUM -> 7; Priority.LOW -> 14 }
            val last = store.lastEntryFor(p.id)?.created ?: p.created
            val days = ((nowMs - last) / DAY).toInt()
            if (days >= limit) cands += "stale:${p.id}" to "${p.name} has had no update for $days days. Want to log where it stands?"
        }
        // priority mismatch over the last 7 days
        val week = store.entriesSince(nowMs - 7 * DAY)
        val counts = live.associateWith { p -> week.count { it.projectId == p.id } }
        val busiest = counts.maxByOrNull { it.value }
        for (p in live.filter { it.priority == Priority.HIGH }) {
            val n = counts[p] ?: 0
            if (busiest != null && busiest.key.id != p.id && busiest.value >= 4 && n * 3 <= busiest.value)
                cands += "mismatch:${p.id}" to "${p.name} is high priority but got $n ${plural(n, "update")} this week, ${busiest.key.name} got ${busiest.value}. Still the right priority?"
        }
        // overload
        val highOpen = open.count { it.kind == Kind.TASK && it.priority == Priority.HIGH }
        if (highOpen > 8) cands += "overload" to "You have $highOpen high priority tasks. Pick three for today?"
        // momentum (evening only, encouragement)
        if (!morning) for (p in live) {
            val n = store.entriesSince(nowMs - 3 * DAY).count { it.projectId == p.id }
            if (n >= 5) cands += "momentum:${p.id}" to "${p.name} is moving well, $n entries in three days."
        }

        val out = mutableListOf<String>()
        for ((key, sentence) in cands) {
            if (out.size >= 2) break
            if (nowMs - nudges.lastShown(key) < 3 * DAY) continue
            nudges.mark(key, nowMs)
            val id = key.substringAfter(':', "").toLongOrNull()
            val isEntry = key.startsWith("slip:") || key.startsWith("block:")
            val pid = if (isEntry) store.openEntries().firstOrNull { it.id == id }?.projectId else id
            store.logEvent("nudge", if (isEntry) id else null, pid, nowMs, key)
            out += sentence
        }
        return out
    }

    private fun pname(id: Long?, ps: List<Project>) = ps.firstOrNull { it.id == id }?.name ?: "Inbox"
    private fun label(e: Entry, ps: List<Project>): String {
        val p = ps.firstOrNull { it.id == e.projectId }?.name
        return if (p != null) "$p, ${Actions.short(e.text)}" else Actions.short(e.text)
    }
    private fun more(n: Int, shown: Int) = if (n > shown) ". And ${n - shown} more." else "."
    private fun plural(n: Int, w: String) = if (n == 1) w else if (w.endsWith("y") && w.length > 1 && w[w.length - 2] !in "aeiou") w.dropLast(1) + "ies" else w + "s"

    companion object { const val DAY = 24L * 60 * 60 * 1000 }
}
