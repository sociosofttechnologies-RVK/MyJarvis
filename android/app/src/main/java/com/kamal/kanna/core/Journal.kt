package com.kamal.kanna.core

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Voice journal: categories (Work, Personal, Friends, Household…) hold sub-categories ("Project Impress"),
 * and each sub-category gets dated entries you speak. A sub-category is stored as a project whose stream is
 * the category, so briefs, reminders and the PC brain see the same thing.
 */
object Flag {
    const val MARKED = "MARKED"
    const val ESCALATED = "ESCALATED"
    fun words(f: String?) = when (f) { ESCALATED -> "escalated"; MARKED -> "marked"; else -> "" }
}

sealed interface JCmd {
    data class AddCategory(val name: String) : JCmd
    data class AddSub(val name: String, val category: String) : JCmd
    data class Find(val hints: String) : JCmd
    data object Brief : JCmd
    data class Entry(val text: String) : JCmd
}

/** What an entry will be saved as, before you say yes. */
data class Draft(
    val projectId: Long?,
    val text: String,
    val tags: List<String> = emptyList(),
    val flag: String? = null,
    val audioPath: String? = null,
    val durationMs: Long = 0L,
)

object JournalParser {
    private val verbs = "add|create|make|new|start|open"

    fun parse(raw: String, categories: List<String>): JCmd {
        val t = TextUtil.normalize(raw)
        Regex("^(?:please\\s+)?(?:$verbs)\\s+(?:a\\s+)?(?:new\\s+)?category\\s+(?:called\\s+|named\\s+)?(.+)$").find(t)?.let {
            return JCmd.AddCategory(TextUtil.titleCase(it.groupValues[1].removeSuffix(" category")))
        }
        Regex("^(?:please\\s+)?(?:$verbs)\\s+(?:a\\s+)?(?:new\\s+)?(?:sub ?categor(?:y|ies)|sub|topic|folder|section)?\\s*(?:called\\s+|named\\s+)?(.+?)\\s+(?:under|in|into|inside|to)\\s+(?:the\\s+|my\\s+)?(.+?)(?:\\s+category)?$")
            .find(t)?.let { m ->
                val cat = matchCategory(m.groupValues[2], categories)
                if (cat != null && m.groupValues[1].isNotBlank()) {
                    val name = m.groupValues[1].replace(Regex("^(?:sub ?category|sub|topic|folder|section)\\s+"), "")
                    return JCmd.AddSub(TextUtil.titleCase(name), cat)
                }
            }
        Regex("^(?:find|search(?: for)?|look for|look up|read back|play back|read me|read my|play my|show me|get me|pull up|what did i (?:say|log|write|record|note)(?: about| on| for)?|any entries|entries)\\b\\s*(.*)$")
            .find(t)?.let { if (!Regex("\\b(talks?|slaps?|brief|briefing|tasks?|reminders?)\\b").containsMatchIn(t)) return JCmd.Find(it.groupValues[1]) }
        Regex("^(?:(?:read|play|give me|tell me|show)\\s+)?(?:me\\s+)?(?:the\\s+|my\\s+)?(?:journal\\s+)?(?:brief|briefing|summary|recap)\\b.*$").find(t)?.let {
            if (TextUtil.tokens(t).size <= 7) return JCmd.Brief
        }
        return JCmd.Entry(raw.trim())
    }

    fun matchCategory(spoken: String, categories: List<String>): String? {
        val s = TextUtil.normalize(spoken)
        return categories.firstOrNull { TextUtil.normalize(it) == s }
            ?: categories.firstOrNull { c -> val n = TextUtil.normalize(c); TextUtil.tokens(s).size == TextUtil.tokens(n).size && TextUtil.tokens(s).zip(TextUtil.tokens(n)).all { (a, b) -> TextUtil.similar(a, b) } }
    }
}

class Journal(private val store: Store, private val zone: ZoneId = ZoneId.systemDefault()) {

    // ---------- building an entry from what you said ----------

    private val escalate = Regex("\\b(?:please\\s+)?(?:escalate(?:d)?(?:\\s+(?:this|it|that))?|mark\\s+(?:this|it)\\s+(?:as\\s+)?escalated|this is an escalation|escalation)\\b", RegexOption.IGNORE_CASE)
    private val mark = Regex("\\b(?:mark|flag|star|highlight)\\s+(?:this|it|that)(?:\\s+(?:as\\s+)?important)?\\b", RegexOption.IGNORE_CASE)
    private val tagRx = Regex("[\\s,.]*\\b(?:tags?|tagged(?:\\s+(?:as|with))?|hash\\s?tags?)\\s+(.+?)[.\\s]*$", RegexOption.IGNORE_CASE)

    /** "Project Impress, met the client, they want a new logo, escalate this, tag design" → draft for Project Impress. */
    fun draft(raw: String, target: Long?, audioPath: String? = null, durationMs: Long = 0L): Draft {
        var text = raw.trim()
        var flag: String? = null
        if (escalate.containsMatchIn(text)) { flag = Flag.ESCALATED; text = escalate.replace(text, " ") }
        if (mark.containsMatchIn(text)) { if (flag == null) flag = Flag.MARKED; text = mark.replace(text, " ") }
        if (flag == null && Regex("\\b(important|urgent)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) flag = Flag.MARKED
        var tags = emptyList<String>()
        tagRx.find(text)?.let { m ->
            tags = splitTags(m.groupValues[1])
            text = text.substring(0, m.range.first)
        }
        Regex("\\bhash\\s?tag\\s+(\\w+)", RegexOption.IGNORE_CASE).findAll(text).forEach { tags = tags + TextUtil.titleCase(it.groupValues[1]) }
        text = text.replace(Regex("\\bhash\\s?tag\\s+\\w+", RegexOption.IGNORE_CASE), " ")

        // Which sub-category: named near the start ("Project Impress, …", "for Malari …"), else the one picked on screen.
        val (pid, body) = route(text, target)
        val clean = body.replace(Regex("\\s+([,.!?])"), "$1").replace(Regex("([.!?,])(\\s*[.,])+"), "$1")
            .replace(Regex("\\s+"), " ").trim().trim(',', ';', '-', ' ', '.')
            .replaceFirstChar { it.titlecase(Locale.ROOT) }
        return Draft(pid, clean, tags.distinctBy { it.lowercase() }, flag, audioPath, durationMs)
    }

    private fun splitTags(s: String): List<String> =
        s.split(Regex("\\s*(?:,|\\band\\b|&)\\s*")).map { it.trim().trim('.', ',') }.filter { it.isNotBlank() }
            .map { TextUtil.titleCase(TextUtil.tokens(TextUtil.normalize(it)).take(3).joinToString(" ")) }.filter { it.isNotBlank() }.take(5)

    /** Finds a sub-category named in the first few words and strips it (with filler like "for", "in", "add to"). */
    fun route(text: String, target: Long?): Pair<Long?, String> {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val norm = words.map { TextUtil.normalize(it) }
        val flat = mutableListOf<String>(); val owner = mutableListOf<Int>()
        norm.forEachIndexed { i, w -> TextUtil.tokens(w).forEach { flat += it; owner += i } }
        val m = Matcher.findProject(flat, store.projects())
        if (m != null && m.start <= 3) {
            val from = owner[m.start]; val to = owner[m.end - 1]
            var before = words.subList(0, from).filter { w -> TextUtil.normalize(w) !in fillers }
            // a category said just before the name ("Work, Project Impress …") goes too
            before = before.filterNot { w -> TextUtil.similar(TextUtil.normalize(w), TextUtil.normalize(m.project.stream)) }
            val after = words.subList(to + 1, words.size).toMutableList()
            while (after.isNotEmpty() && TextUtil.normalize(after.first()) in fillers) after.removeAt(0)
            return m.project.id to (before + after).joinToString(" ")
        }
        return (target ?: m?.project?.id) to text
    }

    private val fillers = setOf("", "for", "in", "on", "under", "to", "into", "add", "log", "entry", "note", "update", "la", "about", "journal", "the", "project's", "and")

    // ---------- finding entries by clues ----------

    private val findFiller = setOf("my", "the", "a", "an", "all", "entries", "entry", "notes", "note", "journal", "logs", "log", "about", "for", "on",
        "from", "in", "under", "of", "what", "did", "i", "say", "said", "with", "that", "this", "me", "back", "any", "some", "is", "are", "was",
        "were", "tag", "tags", "tagged", "category", "sub", "subcategory", "things", "stuff", "regarding", "related", "to", "and", "or", "there", "ones", "one")

    data class Hit(val entry: Entry, val score: Double)

    /** Entries matching the clues, best first: sub-category or category, tags, a day, flags, and words in the text. */
    fun find(hints: String, nowMs: Long, limit: Int = 8): List<Entry> {
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val t = TextUtil.normalize(hints)
        var tokens = TextUtil.tokens(t)
        val projects = store.projects()
        var all = store.allEntries().filter { it.kind == Kind.NOTE || it.kind == Kind.UPDATE || it.projectId != null }

        // sub-category
        val m = Matcher.findProject(tokens, projects)
        if (m != null) { all = all.filter { it.projectId == m.project.id }; tokens = Matcher.withoutSpan(tokens, m) }
        else {
            val cats = projects.map { it.stream }.distinct()
            val cat = cats.firstOrNull { c -> tokens.any { TextUtil.similar(it, TextUtil.normalize(c)) } }
            if (cat != null) {
                val ids = projects.filter { it.stream.equals(cat, true) }.map { it.id }.toSet()
                all = all.filter { it.projectId in ids }
                tokens = tokens.filterNot { TextUtil.similar(it, TextUtil.normalize(cat)) }
            }
        }
        // flags
        if (tokens.any { it.startsWith("escalat") }) { all = all.filter { it.flag == Flag.ESCALATED }; tokens = tokens.filterNot { it.startsWith("escalat") } }
        else if (tokens.any { it in setOf("marked", "flagged", "starred", "important") }) {
            all = all.filter { it.flag != null }; tokens = tokens.filterNot { it in setOf("marked", "flagged", "starred", "important") }
        }
        // day
        val (range, rest) = dayRange(tokens, now)
        tokens = rest
        if (range != null) all = all.filter { it.created >= range.first && it.created < range.second }
        // tags
        val tagWords = tokens.filter { w -> all.any { e -> e.tags.any { TextUtil.similar(w, TextUtil.normalize(it)) } } }
        val words = tokens.filter { it !in findFiller && it.length > 1 }
        val scored = all.map { e ->
            val tagHit = e.tags.count { tg -> tagWords.any { TextUtil.similar(it, TextUtil.normalize(tg)) } }
            val textHit = if (words.isEmpty()) 0.0 else TextUtil.overlap(words, TextUtil.significant(TextUtil.normalize(e.text)))
            Hit(e, tagHit * 1.0 + textHit)
        }
        val list = if (words.isEmpty()) scored else scored.filter { it.score >= 0.5 }
        return list.sortedWith(compareByDescending<Hit> { it.score }.thenByDescending { it.entry.created }).take(limit).map { it.entry }
    }

    /** today / yesterday / day before yesterday / Monday / this week / last week / 3 days ago / 5 December. */
    private fun dayRange(tokens: List<String>, now: ZonedDateTime): Pair<Pair<Long, Long>?, List<String>> {
        val today = now.toLocalDate()
        fun day(d: LocalDate) = ms(d) to ms(d.plusDays(1))
        val s = tokens.joinToString(" ")
        fun drop(vararg w: String) = tokens.filterNot { it in w }
        if (Regex("\\bday before yesterday\\b").containsMatchIn(s)) return day(today.minusDays(2)) to drop("day", "before", "yesterday")
        if (Regex("\\b(yesterday|netru|nethu)\\b").containsMatchIn(s)) return day(today.minusDays(1)) to drop("yesterday", "netru", "nethu")
        if (Regex("\\b(today|innaikku|innikku)\\b").containsMatchIn(s)) return day(today) to drop("today", "innaikku", "innikku")
        Regex("\\b(\\d+|two|three|four|five|six|seven)\\s+days\\s+(?:ago|back)\\b").find(s)?.let {
            val n = num(it.groupValues[1]); if (n != null) return day(today.minusDays(n.toLong())) to drop(it.groupValues[1], "days", "ago", "back")
        }
        Regex("\\b(?:last|past)\\s+(\\d+|two|three|four|five|six|seven|ten|fourteen)\\s+days\\b").find(s)?.let {
            val n = num(it.groupValues[1]); if (n != null) return (ms(today.minusDays(n.toLong() - 1)) to ms(today.plusDays(1))) to drop("last", "past", it.groupValues[1], "days")
        }
        if (Regex("\\bthis week\\b").containsMatchIn(s)) return (ms(today.with(DayOfWeek.MONDAY)) to ms(today.plusDays(1))) to drop("this", "week")
        if (Regex("\\blast week\\b").containsMatchIn(s)) {
            val mon = today.with(DayOfWeek.MONDAY).minusWeeks(1)
            return (ms(mon) to ms(mon.plusWeeks(1))) to drop("last", "week")
        }
        if (Regex("\\bthis month\\b").containsMatchIn(s)) return (ms(today.withDayOfMonth(1)) to ms(today.plusDays(1))) to drop("this", "month")
        DayOfWeek.values().firstOrNull { d -> tokens.any { it == d.name.lowercase() } }?.let { d ->
            var x = today; while (x.dayOfWeek != d) x = x.minusDays(1)
            return day(x) to tokens.filterNot { it == d.name.lowercase() || it == "last" || it == "on" }
        }
        // "5 december", "december 5th", "5th of december"
        val month = Month.values().firstOrNull { mo -> tokens.any { it == mo.name.lowercase() || (it.length in 3..4 && it != "mar" && mo.name.lowercase().startsWith(it) && it != "jun" && it != "jul") } }
        if (month != null) {
            val dn = Regex("\\b(\\d{1,2})(?:st|nd|rd|th)?\\b").find(s)?.groupValues?.get(1)?.toIntOrNull()
            if (dn != null && dn in 1..31) {
                var d = runCatching { LocalDate.of(today.year, month, dn) }.getOrNull()
                if (d != null && d.isAfter(today)) d = d.minusYears(1)
                if (d != null) return day(d) to tokens.filterNot { it.startsWith(month.name.lowercase().take(3)) || Regex("^\\d{1,2}(st|nd|rd|th)?$").matches(it) || it == "of" }
            }
        }
        return null to tokens
    }

    private fun num(w: String) = w.toIntOrNull() ?: mapOf("two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "ten" to 10, "fourteen" to 14)[w]
    private fun ms(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli()

    // ---------- speaking ----------

    fun subName(id: Long?) = id?.let { pid -> store.projects().firstOrNull { it.id == pid } }?.let { it.name } ?: "Unsorted"
    fun path(id: Long?) = id?.let { pid -> store.projects().firstOrNull { it.id == pid } }?.let { "${it.stream}, ${it.name}" } ?: "Unsorted"

    /** Read-back before saving. Long entries are cut after about 25 words. */
    fun confirmLine(d: Draft): String {
        val words = d.text.split(' ')
        val body = when {
            d.text.isBlank() && d.audioPath != null -> "a voice entry, ${seconds(d.durationMs)}. I couldn't get the words, your voice is kept"
            words.size > 25 -> words.take(22).joinToString(" ").trimEnd(',', '.') + ", and the rest"
            else -> d.text.trimEnd('.')
        }
        val tags = if (d.tags.isNotEmpty()) ". Tags: ${d.tags.joinToString(", ")}" else ""
        val flag = if (d.flag != null) ". ${Flag.words(d.flag).replaceFirstChar { it.titlecase(Locale.ROOT) }}" else ""
        return "${path(d.projectId)}: $body$tags$flag. Save it?"
    }

    fun seconds(ms: Long): String { val s = (ms / 1000).toInt(); return if (s < 60) "$s seconds" else "${s / 60} minute${if (s >= 120) "s" else ""} ${s % 60} seconds" }

    fun ago(ms: Long, nowMs: Long): String {
        val d = Instant.ofEpochMilli(ms).atZone(zone); val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val days = ChronoUnit.DAYS.between(d.toLocalDate(), now.toLocalDate())
        return when {
            days <= 0L -> "today"; days == 1L -> "yesterday"
            days < 7L -> d.dayOfWeek.name.lowercase().replaceFirstChar { it.titlecase(Locale.ROOT) }
            else -> "${d.dayOfMonth} ${d.month.name.lowercase().replaceFirstChar { it.titlecase(Locale.ROOT) }}"
        }
    }

    /** One line per search result: "One: Project Impress, yesterday, client wants a new logo". */
    fun listLine(results: List<Entry>, nowMs: Long): String {
        val n = results.size
        val items = results.mapIndexed { i, e ->
            val text = if (e.text.isBlank()) "voice entry" else Actions.short(e.text)
            "${ordinalWord(i + 1)}: ${subName(e.projectId)}, ${ago(e.created, nowMs)}, $text"
        }.joinToString(". ")
        return "I found ${if (n == 1) "one entry" else "$n entries"}. $items. Which one?"
    }

    fun ordinalWord(i: Int) = listOf("One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight").getOrElse(i - 1) { "$i" }

    /** "two", "the second one", "number 2", "last" → index (0-based); else matches words in the entry text. */
    fun pick(answer: String, results: List<Entry>): Int? {
        val t = TextUtil.normalize(answer).replace(Regex("\\b(the|one|number|no|entry|please|play|read|it|that)\\b"), " ").trim().replace(Regex("\\s+"), " ")
        val map = mapOf("1" to 0, "first" to 0, "won" to 0, "2" to 1, "two" to 1, "second" to 1, "to" to 1, "too" to 1, "3" to 2, "three" to 2, "third" to 2,
            "tree" to 2, "4" to 3, "four" to 3, "fourth" to 3, "5" to 4, "five" to 4, "fifth" to 4, "6" to 5, "six" to 5, "sixth" to 5,
            "7" to 6, "seven" to 6, "seventh" to 6, "8" to 7, "eight" to 7, "eighth" to 7, "1st" to 0, "2nd" to 1, "3rd" to 2, "4th" to 3, "5th" to 4)
        if (t.isEmpty() && Regex("\\bone\\b").containsMatchIn(TextUtil.normalize(answer))) return 0
        map[t]?.let { return it.takeIf { i -> i < results.size } }
        if (t == "last" || t == "last one") return results.size - 1
        val w = TextUtil.significant(t)
        if (w.isEmpty()) return null
        return results.indices.map { it to TextUtil.overlap(w, TextUtil.significant(TextUtil.normalize(results[it].text + " " + subName(results[it].projectId)))) }
            .filter { it.second >= 0.5 }.maxByOrNull { it.second }?.first
    }

    /**
     * Brief: the last few entries from each sub-category (newest first, last 7 days), then everything marked or escalated.
     * In the evening, only today's entries.
     */
    fun brief(nowMs: Long, todayOnly: Boolean = false, perSub: Int = 3, maxSubs: Int = 8, kinds: Set<Kind> = setOf(Kind.NOTE, Kind.UPDATE)): List<String> {
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val since = if (todayOnly) ms(now.toLocalDate()) else nowMs - 7 * 86_400_000L
        val projects = store.projects().filter { it.status != Status.DONE && !it.parked }
        val recent = store.entriesSince(since).filter { it.kind in kinds && it.projectId != null }
        val out = mutableListOf<String>()
        val bySub = recent.groupBy { it.projectId }.mapNotNull { (pid, es) -> projects.firstOrNull { it.id == pid }?.let { it to es.sortedByDescending { e -> e.created } } }
            .sortedWith(compareBy({ it.first.priority.ordinal }, { -it.second.first().created })).take(maxSubs)
        if (bySub.isNotEmpty()) out += if (todayOnly) "Journal today." else "From your journal."
        for ((p, es) in bySub) {
            out += "${p.name}: " + es.take(perSub).joinToString("; ") { e ->
                val text = if (e.text.isBlank()) "a voice entry" else Actions.short(e.text)
                (if (todayOnly) "" else ago(e.created, nowMs) + ", ") + text
            } + if (es.size > perSub) ", and ${es.size - perSub} more." else "."
        }
        val flagged = store.allEntries().filter { it.flag != null && it.projectId != null && projects.any { p -> p.id == it.projectId } }
            .sortedWith(compareBy({ if (it.flag == Flag.ESCALATED) 0 else 1 }, { -it.created }))
        if (flagged.isNotEmpty()) {
            out += "Marked and escalated: " + flagged.take(6).joinToString("; ") { e ->
                "${subName(e.projectId)}, ${Flag.words(e.flag)}: ${if (e.text.isBlank()) "voice entry" else Actions.short(e.text)}"
            } + if (flagged.size > 6) ". And ${flagged.size - 6} more." else "."
        }
        return out
    }
}
