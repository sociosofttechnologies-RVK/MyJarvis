package com.kamal.kanna.core

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Go through your projects by voice (v0.9):
 *   "list my projects" / "go through my work projects" → Kanna names them, you say "two" or a name (or tap)
 *   "go through Malari" / "listen to Project Impress" / "play Malari entries" → straight to that project
 * Then it plays each entry, newest first (your own voice when it was kept, else the words), and asks
 * Next / Repeat / Previous / Play all / Stop. "Projects" goes back to the list.
 */
object BrowseParser {
    /** target: what was named (a project, a category, or empty); list = you asked for the list of projects. */
    data class Req(val target: String, val list: Boolean)

    private const val LISTVERB = "read out|read me|list|show|tell|name|read|give|go through|go thru|walk me through|walk through|run through|browse|open"
    private const val PLURAL = "projects|sub categories|subcategories|sub-categories|topics"
    private const val FILLER = "all|my|the|of|me|current|active|open|existing"
    private const val LISTEN = "go through|go thru|walk me through|walk through|run through|browse|listen to|let me listen to|let me hear|i want to hear|i want to listen to|play back|play"
    private const val SUFFIX = "entries|entry|journal|journals|diary|recordings|recording|voice notes|notes|updates|items|logs"

    fun parse(raw: String): Req? {
        val t = TextUtil.normalize(raw)
        if (t.isBlank()) return null
        if (Regex("\\b(talks?|slaps?|brief|briefing|wrap|summary|recap|plan|remind|reminder)\\b").containsMatchIn(t)) return null

        // the list
        if (Regex("^(?:my\\s+|all\\s+my\\s+)?(?:$PLURAL)(?:\\s+list)?$").matches(t)) return Req("", true)
        Regex("^(?:$LISTVERB)\\s+(?:me\\s+)?((?:(?:$FILLER)\\s+)*)(?:(.+?)\\s+)?(?:$PLURAL)(?:\\s+(?:under|in|for|from)\\s+(?:my\\s+|the\\s+)?(.+?))?$").find(t)?.let { m ->
            val pre = m.groupValues[2].trim(); val post = m.groupValues[3].trim()
            if (TextUtil.tokens(pre).size <= 3) return Req(post.ifBlank { pre }, true)
        }
        Regex("^(?:what|which|how many)\\s+(?:are\\s+)?(?:(?:$FILLER)\\s+)*(?:(\\w+(?:\\s\\w+)?)\\s+)?(?:$PLURAL)\\b(?:.*?\\b(?:under|in|for)\\s+(?:my\\s+|the\\s+)?(.+?))?(?:\\s+(?:do|did)\\s+i\\s+have)?$").find(t)?.let { m ->
            val pre = m.groupValues[1].trim().takeUnless { it in setOf("do", "did", "have") }.orEmpty()
            return Req(m.groupValues[2].trim().ifBlank { pre }, true)
        }

        // one project's entries
        Regex("^(?:please\\s+)?(?:$LISTEN)\\s+(?:me\\s+)?(?:all\\s+)?(?:of\\s+)?(?:the\\s+|my\\s+)?(.+?)(\\s+(?:$SUFFIX))?$").find(t)?.let { m ->
            val verb = t.substringBefore(' ')
            val hasSuffix = m.groupValues[2].isNotBlank()
            // plain "play X" is for clips; it needs "entries"/"journal" after the name to mean this
            if (verb == "play" && !t.startsWith("play back") && !hasSuffix) return null
            val target = m.groupValues[1].replace(Regex("\\s+project$"), "").trim()
            if (target.isNotBlank() && TextUtil.tokens(target).size <= 5) return Req(target, false)
        }
        Regex("^(.+?)\\s+(?:entries|journal|diary|recordings)\\s+(?:please|playback|play back)$").find(t)?.let { return Req(it.groupValues[1], false) }
        return null
    }
}

/** What you said while going through entries. */
sealed interface Nav {
    data object Next : Nav
    data object Previous : Nav
    data object Repeat : Nav
    data object PlayAll : Nav
    data object Projects : Nav
    data object Stop : Nav
    data class Jump(val index: Int) : Nav
}

class Browse(private val store: Store, private val zone: ZoneId = ZoneId.systemDefault()) {

    /** Projects to go through: everything not finished, in one category if asked; high priority and recently used first. */
    fun projects(category: String? = null): List<Project> {
        val last = store.allEntries().groupBy { it.projectId }.mapValues { (_, es) -> es.maxOf { it.created } }
        return store.projects().filter { it.status != Status.DONE && (category == null || it.stream.equals(category, true)) }
            .sortedWith(compareBy({ it.parked }, { it.priority.ordinal }, { -(last[it.id] ?: it.created) }))
    }

    /** Every entry of a project (null = Unsorted), newest first. */
    fun entries(projectId: Long?): List<Entry> = store.allEntries().filter { it.projectId == projectId }.sortedByDescending { it.created }

    sealed interface Target {
        data class One(val project: Project) : Target
        data class Category(val name: String) : Target
        data object All : Target
        data object Unsorted : Target
        data class NotFound(val said: String) : Target
    }

    fun resolve(said: String, categories: List<String>): Target {
        val t = TextUtil.normalize(said).replace(Regex("\\b(my|the|all|of)\\b"), " ").replace(Regex("\\s+"), " ").trim()
        if (t.isBlank() || Regex("^(everything|projects?|all projects|sub ?categories)$").matches(t)) return Target.All
        if (Regex("^(unsorted|inbox|no project)$").matches(t)) return Target.Unsorted
        val ps = store.projects()
        val exact = ps.firstOrNull { TextUtil.normalize(it.name) == t }
        if (exact != null) return Target.One(exact)
        val cats = (categories + ps.map { it.stream }).distinctBy { it.lowercase() }
        JournalParser.matchCategory(t, cats)?.let { return Target.Category(it) }
        Matcher.findProject(TextUtil.tokens(t), ps)?.let { return Target.One(it.project) }
        val tokens = TextUtil.tokens(t)
        cats.firstOrNull { c -> tokens.size <= 2 && tokens.any { TextUtil.similar(it, c.lowercase()) } }?.let { return Target.Category(it) }
        return Target.NotFound(said.trim())
    }

    /** "You have 5 projects under Work. One, Malari, 8 entries. Two, … Which one?" (first 8 spoken; the rest on screen). */
    fun listLine(ps: List<Project>, category: String?): String {
        val where = category?.let { " under $it" } ?: ""
        if (ps.isEmpty()) return "No projects$where yet."
        val counts = store.allEntries().groupingBy { it.projectId }.eachCount()
        val shown = ps.take(8).mapIndexed { i, p ->
            val n = counts[p.id] ?: 0
            "${ordinal(i + 1)}, ${p.name}, ${if (n == 0) "no entries" else if (n == 1) "one entry" else "$n entries"}"
        }.joinToString(". ")
        val more = if (ps.size > 8) ". And ${ps.size - 8} more on the screen" else ""
        val head = if (ps.size == 1) "You have one project$where." else "You have ${ps.size} projects$where."
        return "$head $shown$more. Which one?"
    }

    fun choice(i: Int, p: Project): String {
        val n = store.allEntries().count { it.projectId == p.id }
        return "${i + 1}. ${p.name} · $n"
    }

    /** "Two, Project Impress", "malari", "the second one" → index; null if it can't tell. */
    fun pickProject(answer: String, ps: List<Project>): Int? {
        val a = answer.trim()
        Regex("^(\\d+)\\.").find(a)?.groupValues?.get(1)?.toIntOrNull()?.minus(1)?.let { if (it in ps.indices) return it }
        Matcher.findProject(TextUtil.tokens(TextUtil.normalize(a)), ps)?.let { m -> return ps.indexOfFirst { it.id == m.project.id } }
        return Journal(store, zone).pick(a, ps.map { Entry(projectId = it.id, kind = Kind.NOTE, text = it.name) })
    }

    fun intro(name: String, n: Int): String = when (n) {
        0 -> "$name has no entries yet."
        1 -> "$name, one entry."
        else -> "$name, $n entries, newest first."
    }

    /** Spoken before each entry: "Three of 8. Yesterday, 4:10 pm. Open task, escalated:" */
    fun head(e: Entry, i: Int, n: Int, nowMs: Long): String {
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val at = Instant.ofEpochMilli(e.created).atZone(zone)
        val time = at.format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)).lowercase()
        val kind = when (e.kind) {
            Kind.NOTE, Kind.UPDATE -> null
            Kind.TASK -> if (e.open) "open task" else "done task"
            Kind.BLOCKER -> if (e.open) "blocker" else "cleared blocker"
            Kind.REMINDER -> (if (e.open) "reminder" else "done reminder") + (e.dueAt?.let { ", for " + Actions.whenWords(it, e.hasTime, now) } ?: "")
        }
        val bits = listOfNotNull(kind, Flag.words(e.flag).ifBlank { null }, if (e.tags.isNotEmpty()) "tagged ${e.tags.joinToString(" and ")}" else null)
        val num = if (n > 1) "${ordinal(i + 1)} of $n. " else ""
        return "$num${day(at, now)}, $time." + if (bits.isNotEmpty()) " ${bits.joinToString(", ").replaceFirstChar { it.titlecase(Locale.ROOT) }}." else ""
    }

    private fun day(at: ZonedDateTime, now: ZonedDateTime): String = Journal(store, zone).ago(at.toInstant().toEpochMilli(), now.toInstant().toEpochMilli())
        .let { if (it == "today" || it == "yesterday") it.replaceFirstChar { c -> c.titlecase(Locale.ROOT) } else it }

    fun ordinal(i: Int) = Journal(store, zone).ordinalWord(i)

    /** Next / back / again / all / projects / stop, a number, or null (didn't understand). */
    fun nav(answer: String?, n: Int): Nav? {
        val t = TextUtil.normalize(answer ?: return null).replace(Regex("\\b(please|ok|okay|kanna|the|one|entry|go)\\b"), " ").replace(Regex("\\s+"), " ").trim()
        if (t.isEmpty()) return if (Regex("\\bone\\b").containsMatchIn(TextUtil.normalize(answer))) Nav.Jump(0) else null
        return when {
            Regex("^(next|yes|yeah|yep|continue|carry on|go on|more|older|aduthu|adutha(thu)?|next next)$").matches(t) -> Nav.Next
            Regex("^(previous|back|before|newer|munnadi|mundhaiya(thu)?)$").matches(t) -> Nav.Previous
            Regex("^(repeat|again|once more|replay|play again|say again|what|sorry|marupadiyum|thirumba)$").matches(t) -> Nav.Repeat
            Regex("^(play all|all|play rest|rest|play the rest|play everything|everything|keep going|keep playing|non ?stop)$").matches(t) -> Nav.PlayAll
            Regex("^(projects?|other projects?|another project|back to projects?|list|project list|change project|different project)$").matches(t) -> Nav.Projects
            Regex("^(stop|no|nope|enough|that's all|thats all|that's it|done|exit|quit|cancel|bye|podhum|pothum|illa)$").matches(t) -> Nav.Stop
            Regex("^(first|start|beginning|newest|latest)$").matches(t) -> Nav.Jump(0)
            Regex("^(oldest)$").matches(t) -> Nav.Jump(n - 1)
            else -> Journal(store, zone).pick(t.removePrefix("number ").trim(), List(n) { Entry(projectId = null, kind = Kind.NOTE, text = "") })?.let { Nav.Jump(it) }
        }
    }
}
