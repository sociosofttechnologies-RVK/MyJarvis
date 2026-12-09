package com.kamal.kanna.core

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** What the app should do after a command, beyond speaking the reply. */
sealed interface Follow {
    data class RecordVoice(val entryId: Long) : Follow
    data class PlayBrief(val kind: BriefKind) : Follow
    data object ListenAgain : Follow
    data object Silence : Follow
    data class AskBrain(val kind: String, val text: String) : Follow
    /** Record self talk. playAt null = Mirror (play straight back); else Future me. */
    data class RecordTalk(val playAt: Long?) : Follow
    /** Speak each clip's name, then play it in your own voice. */
    data class PlayClips(val clips: List<ClipItem>) : Follow
    data class RecordSlap(val projectId: Long?, val stream: String?, val label: String) : Follow
    data class SetPref(val key: String, val value: String) : Follow
    /** Go through projects / one project's entries; the app runs the back-and-forth. */
    data class Browse(val target: String, val list: Boolean) : Follow
}

data class ClipItem(val name: String, val path: String)

data class Reply(
    val say: String,
    val follow: Follow? = null,
    val alarmsChanged: Boolean = false,
)

/**
 * Turns a spoken sentence into a change in the store and a short spoken reply.
 * Holds the small amount of conversation state needed for undo, corrections and follow-up questions.
 */
class Actions(private val store: Store, private val zone: ZoneId = ZoneId.systemDefault()) {
    private var undo: (() -> String)? = null
        set(v) { field = v; if (v != null) changes++ }
    /** Counts saved changes, so the app can tell whether a command saved something. */
    private var changes = 0
    private var lastEntryId: Long? = null
    private var pendingLogProject: Long? = null
    var lastFiredReminderId: Long? = null

    fun handle(raw: String, nowMs: Long = System.currentTimeMillis()): Reply {
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        pendingLogProject?.let { pid ->
            pendingLogProject = null
            val clean = TextUtil.normalize(raw)
            if (clean.isNotBlank() && Parser.parse(raw) is Cmd.Log) return addEntry(pid, clean, now, nowMs)
        }
        return when (val c = Parser.parse(raw)) {
            is Cmd.Stop -> Reply("Okay.", Follow.Silence)
            is Cmd.Undo -> doUndo()
            is Cmd.Brief -> Reply("", Follow.PlayBrief(c.kind ?: if (now.hour < 14) BriefKind.MORNING else BriefKind.EVENING))
            is Cmd.CreateProject -> createProject(c, nowMs)
            is Cmd.Park -> park(c)
            is Cmd.Remind -> remind(c, now, nowMs)
            is Cmd.Snooze -> snooze(c, now)
            is Cmd.SetPriority -> setPriority(c)
            is Cmd.SetStatus -> setStatus(c, raw, now, nowMs)
            is Cmd.Close -> close(c, raw, now, nowMs)
            is Cmd.Ask -> ask(c, now)
            is Cmd.Note -> note(c, nowMs)
            is Cmd.Correct -> correct(c)
            is Cmd.Log -> log(c.text, now, nowMs)
            is Cmd.Brain -> Reply("", Follow.AskBrain(c.kind, c.text))
            is Cmd.SelfTalk -> selfTalk(c, now)
            is Cmd.PlayTalk -> talks(c, now)
            is Cmd.PlaySlaps -> slaps(c)
            is Cmd.Read -> read(c, raw, now, nowMs)
            is Cmd.RecordSlap -> recordSlap(c)
            is Cmd.SetMode -> setMode(c)
            is Cmd.Browse -> Reply("", Follow.Browse(c.target, c.list))
        }
    }

    /**
     * A comment typed or spoken on a reminder. Commands work as usual ("remind me tomorrow to…" makes a new reminder,
     * "remind me again at 6" moves this one, "done" closes it). Anything else is kept as a note on the reminder's
     * project, linked to the reminder; a sentence with a plan in it ("need to buy pipe tomorrow") becomes a task there.
     */
    fun comment(reminderId: Long, raw: String, nowMs: Long = System.currentTimeMillis()): Reply {
        val r = store.entry(reminderId) ?: return handle(raw, nowMs)
        lastFiredReminderId = reminderId
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val clean = TextUtil.normalize(raw)
        if (clean.isBlank()) return Reply("I didn't catch that.")
        if (Regex("^(it'?s\\s+)?(done|finished|completed|over|mudinjiruchu|mudinjidichu|aachu)$").matches(clean)) {
            val before = r
            store.saveEntry(r.copy(open = false, doneAt = nowMs))
            store.logEvent("done", r.id, r.projectId, nowMs, r.kind.name)
            undo = { store.saveEntry(before); "Reopened." }
            return Reply("Done: ${short(r.text)}.", alarmsChanged = true)
        }
        val c = Parser.parse(raw)
        if (c !is Cmd.Log) return handle(raw, nowMs)
        val tokens = TextUtil.tokens(c.text)
        val m = Matcher.findProject(tokens, store.projects())
        val pid = m?.project?.id ?: r.projectId
        val body = if (m != null) Matcher.withoutSpan(tokens, m).joinToString(" ") else c.text
        if (body.isBlank()) return Reply("What's the comment?")
        val reply = addEntry(pid, body, now, nowMs)
        val e = lastEntryId?.let { store.entry(it) } ?: return reply
        if (e.kind != Kind.UPDATE) return reply
        store.saveEntry(e.copy(kind = Kind.NOTE, text = "${e.text} (on reminder: ${short(r.text)})"))
        store.logEvent("comment", r.id, pid, nowMs, e.text)
        return Reply("Comment saved${projectName(pid)?.let { " to $it" } ?: ""}.")
    }

    private fun selfTalk(c: Cmd.SelfTalk, now: ZonedDateTime): Reply {
        val rest = c.rest.replace(Regex("^(mode|for|at|on)\\s+"), "")
        val tr = if (rest.isBlank()) null else TimeParser.parse(rest, now)
        val at = tr?.due?.let { d -> if (tr.hasTime) d else d.withHour(7).withMinute(0) } // a day without a time: 7 am
        return if (at != null && at.isAfter(now)) {
            val ms = at.toInstant().toEpochMilli()
            Reply("Go ahead, I'm listening. I'll play it back ${whenWords(ms, true, now)}.", Follow.RecordTalk(ms))
        } else Reply("Go ahead, I'm listening. Pause when you're done.", Follow.RecordTalk(null))
    }

    private fun recordSlap(c: Cmd.RecordSlap): Reply {
        val target = c.target.replace(Regex("\\b(the|project|stream)\\b"), "").trim()
        if (target.isBlank()) return Reply("Say your slap after the beep. It's for anything that slips.", Follow.RecordSlap(null, null, "anything"))
        projectFrom(target)?.let { return Reply("Say your slap for ${it.name} after the beep.", Follow.RecordSlap(it.id, null, it.name)) }
        val streams = store.projects().map { it.stream }.distinct()
        streams.firstOrNull { TextUtil.similar(target, it.lowercase()) || target.contains(it.lowercase()) }?.let {
            return Reply("Say your slap for $it after the beep.", Follow.RecordSlap(null, it, it))
        }
        return Reply("I don't know $target. Say your slap after the beep and I'll use it for everything.", Follow.RecordSlap(null, null, "anything"))
    }

    private fun setMode(c: Cmd.SetMode): Reply = when (c.key) {
        "slap" -> Reply(if (c.value == "on") "Slap Me mode on. Your own voice will push you." else "Slap Me mode off.", Follow.SetPref("slap", c.value))
        "slapLevel" -> Reply("Slap level set to ${c.value}.", Follow.SetPref("slapLevel", c.value))
        else -> Reply(if (c.value == "on") "Quiet mode on. I'll show instead of speaking." else "Quiet mode off. I'll speak again.", Follow.SetPref("quiet", c.value))
    }

    /** True when this looks like something you're still telling (an update, note, reminder), so Kanna keeps listening for more. */
    fun expectsMore(raw: String): Boolean = when (Parser.parse(raw)) {
        is Cmd.Log, is Cmd.Note, is Cmd.Remind -> true
        else -> false
    }

    /** True when the rules would only drop this sentence into the Inbox: worth asking the PC brain to understand it. */
    fun isUnclear(raw: String): Boolean {
        if (pendingLogProject != null) return false
        val c = Parser.parse(raw)
        if (c !is Cmd.Log && c !is Cmd.Close) return false
        val text = if (c is Cmd.Log) c.text else (c as Cmd.Close).target
        return Matcher.findProject(TextUtil.tokens(text), store.projects()) == null
    }

    // ---------- projects ----------

    private fun createProject(c: Cmd.CreateProject, nowMs: Long): Reply {
        val existing = store.projects().firstOrNull { it.name.equals(c.name, ignoreCase = true) }
        if (existing != null) return Reply("${existing.name} already exists, in ${existing.stream}.")
        val p = store.addProject(c.name, c.stream ?: "General", c.priority ?: Priority.MEDIUM, nowMs)
        undo = { store.deleteProject(p.id); "Removed project ${p.name}." }
        val pr = if (c.priority != null) ", ${c.priority.name.lowercase()} priority" else ""
        return Reply("Created ${p.name} in ${p.stream}$pr.")
    }

    private fun park(c: Cmd.Park): Reply {
        val p = projectFrom(c.target) ?: return Reply("Which project should I ${if (c.park) "park" else "unpark"}?")
        val before = p
        store.saveProject(p.copy(parked = c.park))
        undo = { store.saveProject(before); "Undone." }
        return Reply(if (c.park) "${p.name} parked. I won't nudge you about it." else "${p.name} is active again.")
    }

    private fun setPriority(c: Cmd.SetPriority): Reply {
        val tokens = TextUtil.tokens(TextUtil.normalize(c.target))
        val m = Matcher.findProject(tokens, store.projects())
        val leftover = TextUtil.significant(Matcher.withoutSpan(tokens, m).joinToString(" "))
        if (m != null && leftover.isEmpty()) {
            val before = m.project
            store.saveProject(m.project.copy(priority = c.priority))
            store.logEvent("priority", null, m.project.id, System.currentTimeMillis(), c.priority.name)
            undo = { store.saveProject(before); "Priority restored." }
            return Reply("${m.project.name} is now ${c.priority.name.lowercase()} priority.")
        }
        val e = findOpenEntry(c.target, setOf(Kind.TASK, Kind.REMINDER, Kind.BLOCKER))
            ?: return Reply("I couldn't find ${c.target}. Say the project or task name again.")
        val before = e
        store.saveEntry(e.copy(priority = c.priority))
        undo = { store.saveEntry(before); "Priority restored." }
        return Reply("Marked ${short(e.text)} as ${c.priority.name.lowercase()}.")
    }

    private fun setStatus(c: Cmd.SetStatus, raw: String, now: ZonedDateTime, nowMs: Long): Reply {
        val p = projectFrom(c.target) ?: return log(TextUtil.normalize(raw), now, nowMs)
        val before = p
        store.saveProject(p.copy(status = c.status))
        store.logEvent("status", null, p.id, nowMs, c.status.name)
        undo = { store.saveProject(before); "Status restored." }
        return Reply("${p.name} marked ${statusWords(c.status)}.")
    }

    /** A project only if the whole phrase names it (ignoring filler words). */
    private fun projectFrom(target: String): Project? {
        val tokens = TextUtil.tokens(TextUtil.normalize(target))
        val m = Matcher.findProject(tokens, store.projects()) ?: return null
        val leftover = TextUtil.significant(Matcher.withoutSpan(tokens, m).joinToString(" "))
        return if (leftover.isEmpty()) m.project else null
    }

    // ---------- entries ----------

    private fun log(text: String, now: ZonedDateTime, nowMs: Long): Reply {
        if (text.isBlank()) return Reply("I didn't catch that.")
        val tokens = TextUtil.tokens(text)
        val m = Matcher.findProject(tokens, store.projects())
        var body = Matcher.withoutSpan(tokens, m).joinToString(" ")
        body = body.replace(Regex("^(update|log|for|la|on|in|project)\\s+"), "").trim()
        if (m != null && TextUtil.significant(body).isEmpty()) {
            pendingLogProject = m.project.id
            return Reply("What's the update for ${m.project.name}?", Follow.ListenAgain)
        }
        return addEntry(m?.project?.id, body, now, nowMs)
    }

    private fun addEntry(projectId: Long?, body0: String, now: ZonedDateTime, nowMs: Long): Reply {
        val kind = when {
            Regex("\\b(blocked|blocker|stuck|waiting on|waiting for|depends on|held up|maattikichu)\\b").containsMatchIn(body0) -> Kind.BLOCKER
            Regex("\\b(tomorrow|next|need to|needs to|have to|has to|must|should|todo|to do|plan to|going to|will|pannanum|anum|naalaikku|nalaikku)\\b").containsMatchIn(body0) ||
                Regex("\\w+anum\\b").containsMatchIn(body0) -> Kind.TASK
            else -> Kind.UPDATE
        }
        var due: Long? = null
        var hasTime = false
        var body = body0
        if (kind == Kind.TASK) {
            val tr = TimeParser.parse(body0, now)
            if (tr.due != null) { due = tr.due.toInstant().toEpochMilli(); hasTime = tr.hasTime; body = tr.rest }
            body = body.replace(Regex("^(i\\s+)?(need to|needs to|have to|has to|must|should|plan to|going to|will)\\s+"), "")
        }
        val prio = if (Regex("\\b(urgent|important|high priority|asap)\\b").containsMatchIn(body)) Priority.HIGH else
            store.projects().firstOrNull { it.id == projectId }?.priority ?: Priority.MEDIUM
        body = body.replace(Regex("\\s+"), " ").trim().replaceFirstChar { it.titlecase(Locale.ROOT) }
        val e = store.addEntry(Entry(projectId = projectId, kind = kind, text = body, priority = prio, dueAt = due,
            hasTime = hasTime, created = nowMs))
        lastEntryId = e.id
        store.logEvent("created", e.id, projectId, nowMs, kind.name)
        undo = { store.deleteEntry(e.id); "Removed." }
        val where = projectName(projectId) ?: "Inbox"
        return when (kind) {
            Kind.BLOCKER -> {
                projectId?.let { pid -> store.projects().firstOrNull { it.id == pid } }?.let { p ->
                    if (p.status == Status.ON_TRACK) store.saveProject(p.copy(status = Status.BLOCKED))
                }
                Reply("Blocker noted on $where.")
            }
            Kind.TASK -> Reply("Task added to $where${due?.let { ", for " + whenWords(it, hasTime, now) } ?: ""}.", alarmsChanged = hasTime)
            else -> Reply(if (projectId == null) "Saved to Inbox." else "Logged to $where.")
        }
    }

    private fun note(c: Cmd.Note, nowMs: Long): Reply {
        val tokens = TextUtil.tokens(c.rest)
        val m = Matcher.findProject(tokens, store.projects())?.takeIf { it.start <= 1 }
        val body = Matcher.withoutSpan(tokens, m).joinToString(" ").replaceFirstChar { it.titlecase(Locale.ROOT) }
        if (body.isBlank()) return Reply("What's the note?")
        val e = store.addEntry(Entry(projectId = m?.project?.id, kind = Kind.NOTE, text = body, created = nowMs))
        lastEntryId = e.id
        undo = { store.deleteEntry(e.id); "Removed." }
        return Reply("Noted${m?.let { " for " + it.project.name } ?: ""}.")
    }

    private fun remind(c: Cmd.Remind, now: ZonedDateTime, nowMs: Long): Reply {
        val tr = TimeParser.parse(c.body, now)
        val tokens = TextUtil.tokens(tr.rest)
        val m = Matcher.findProject(tokens, store.projects())
        var body = tr.rest.replace(Regex("^(to|that|about|for|me|on|in)\\s+"), "").trim()
        body = body.replace(Regex("^(to|that|about)\\s+"), "").trim()
        if (body.isBlank() && !c.myVoice) return Reply("What should I remind you about?")
        val due = tr.due ?: now.toLocalDate().plusDays(1).atStartOfDay(now.zone) // no date: tomorrow's brief
        val e = store.addEntry(Entry(projectId = m?.project?.id, kind = Kind.REMINDER,
            text = body.ifBlank { "Voice reminder" }.replaceFirstChar { it.titlecase(Locale.ROOT) },
            priority = m?.project?.priority ?: Priority.MEDIUM, dueAt = due.toInstant().toEpochMilli(),
            hasTime = tr.hasTime, created = nowMs))
        lastEntryId = e.id
        store.logEvent("created", e.id, e.projectId, nowMs, "REMINDER")
        undo = { store.deleteEntry(e.id); "Reminder removed." }
        val whenText = whenWords(e.dueAt!!, e.hasTime, now)
        if (c.myVoice) return Reply("Okay, for $whenText. Speak your reminder after the beep.", Follow.RecordVoice(e.id), alarmsChanged = true)
        val tail = if (e.hasTime) "" else ". It'll be in that morning's brief"
        return Reply("Reminder set for $whenText$tail.", alarmsChanged = true)
    }

    private fun snooze(c: Cmd.Snooze, now: ZonedDateTime): Reply {
        val id = lastFiredReminderId ?: return Reply("There's no reminder to snooze right now.")
        val e = store.entry(id) ?: return Reply("That reminder is gone.")
        val tr = TimeParser.parse(c.body, now)
        val due = tr.due?.takeIf { tr.hasTime } ?: now.plusHours(1)
        val before = e
        store.saveEntry(e.copy(dueAt = due.toInstant().toEpochMilli(), hasTime = true))
        store.logEvent("snoozed", e.id, e.projectId, now.toInstant().toEpochMilli())
        undo = { store.saveEntry(before); "Snooze undone." }
        return Reply("Okay, ${whenWords(due.toInstant().toEpochMilli(), true, now)}.", alarmsChanged = true)
    }

    private fun close(c: Cmd.Close, raw: String, now: ZonedDateTime, nowMs: Long): Reply {
        val tokens = TextUtil.tokens(TextUtil.normalize(c.target))
        val m = Matcher.findProject(tokens, store.projects())
        val leftover = TextUtil.significant(Matcher.withoutSpan(tokens, m).joinToString(" "))
        if (m != null && (leftover.isEmpty() || leftover == listOf("whole")) && tokens.contains("project")) {
            val before = m.project
            store.saveProject(m.project.copy(status = Status.DONE))
            undo = { store.saveProject(before); "Project reopened." }
            return Reply("${m.project.name} marked done. Well done.")
        }
        val e = findOpenEntry(c.target, setOf(Kind.TASK, Kind.REMINDER, Kind.BLOCKER))
            ?: return log(TextUtil.normalize(raw), now, nowMs) // "onboarding screens finished" is an update
        val before = e
        store.saveEntry(e.copy(open = false, doneAt = nowMs))
        store.logEvent("done", e.id, e.projectId, nowMs, e.kind.name)
        undo = { store.saveEntry(before); store.logEvent("reopened", e.id, e.projectId, nowMs); "Reopened." }
        val word = if (e.kind == Kind.BLOCKER) "Blocker resolved" else "Done"
        return Reply("$word: ${short(e.text)}.", alarmsChanged = e.kind == Kind.REMINDER)
    }

    private fun correct(c: Cmd.Correct): Reply {
        val id = lastEntryId ?: return Reply("There's nothing to move.")
        val e = store.entry(id) ?: return Reply("There's nothing to move.")
        val p = projectFrom(c.right) ?: return Reply("I don't know a project called ${c.right}.")
        val before = e
        store.saveEntry(e.copy(projectId = p.id))
        undo = { store.saveEntry(before); "Moved back." }
        return Reply("Moved to ${p.name}.")
    }

    private fun ask(c: Cmd.Ask, now: ZonedDateTime): Reply {
        val tokens = TextUtil.tokens(c.target)
        val m = Matcher.findProject(tokens, store.projects())
        var items = store.openEntries().filter { it.kind != Kind.UPDATE && it.kind != Kind.NOTE }
        if (m != null) items = items.filter { it.projectId == m.project.id }
        if (c.highOnly) items = items.filter { it.priority == Priority.HIGH }
        items = items.sortedWith(compareBy({ it.priority.ordinal }, { it.dueAt ?: Long.MAX_VALUE }))
        val scope = m?.project?.name ?: if (c.highOnly) "high priority" else "everything"
        if (items.isEmpty()) return Reply("Nothing open for $scope.")
        val list = items.take(6).joinToString("; ") { e ->
            val p = if (m == null) projectName(e.projectId)?.let { "$it, " } ?: "" else ""
            val k = if (e.kind == Kind.BLOCKER) "blocked: " else ""
            "$p$k${short(e.text)}"
        }
        val more = if (items.size > 6) ". And ${items.size - 6} more." else "."
        return Reply("${items.size} open for $scope: $list$more")
    }

    /** Where things stand before a command; pass it to [confirmLine] afterwards. */
    data class Mark(val changes: Int, val lastEntry: Long?)
    fun mark() = Mark(changes, lastEntryId)

    /**
     * If the command since [m] saved something, the sentence to read it back before keeping it
     * ("Malari, task: start payment integration, tomorrow. Shall I save it?"); null when nothing was saved.
     */
    fun confirmLine(m: Mark, r: Reply, nowMs: Long = System.currentTimeMillis()): String? {
        if (changes == m.changes || undo == null) return null
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val e = lastEntryId?.takeIf { it != m.lastEntry }?.let { store.entry(it) }
            ?: return "${r.say.trim().trimEnd('.')}. Shall I save it?"
        val where = projectName(e.projectId) ?: "Inbox"
        val what = when (e.kind) {
            Kind.TASK -> "task"; Kind.REMINDER -> "reminder"; Kind.BLOCKER -> "blocker"; Kind.NOTE -> "note"; else -> "update"
        }
        val due = e.dueAt?.let { ", " + whenWords(it, e.hasTime, now) } ?: ""
        return "$where, $what: ${e.text.trim().trimEnd('.')}$due. Shall I save it?"
    }

    /** You said no to the read-back: take the last change back. */
    fun discard(): Boolean {
        val u = undo ?: return false
        undo = null
        u()
        return true
    }

    private fun doUndo(): Reply {
        val u = undo ?: return Reply("Nothing to undo.")
        undo = null
        return Reply(u(), alarmsChanged = true)
    }

    // ---------- reading back: self talks, slaps, project entries ----------

    private val talkFiller = setOf("all", "my", "the", "a", "an", "last", "latest", "about", "on", "of", "for", "from", "with",
        "tagged", "tag", "tags", "category", "under", "in", "me", "back", "self", "talk", "talks", "journal", "journals",
        "recording", "recordings", "one", "ones", "do", "did", "i", "have", "is", "are", "there", "that", "called", "named", "titled")

    /** Picks self talks from hints: a tag ("work talks"), a day ("yesterday", "Monday"), or words from the title. Newest first. */
    fun pickTalks(all: List<Clip>, hint: String, now: ZonedDateTime): List<Clip> {
        fun day(c: Clip) = Instant.ofEpochMilli(c.created).atZone(zone).toLocalDate()
        val today = now.toLocalDate()
        var words = TextUtil.tokens(TextUtil.normalize(hint)).filter { it !in talkFiller }
        var list = all.sortedByDescending { it.created }
        // day
        val dayFilter: ((Clip) -> Boolean)? = when {
            words.contains("today") || words.contains("innaikku") -> { c -> day(c) == today }
            words.contains("yesterday") || words.contains("netru") || words.contains("nethu") -> { c -> day(c) == today.minusDays(1) }
            words.contains("week") -> { c -> !day(c).isBefore(today.minusDays(6)) }
            else -> java.time.DayOfWeek.values().firstOrNull { d -> words.any { TextUtil.similar(it, d.name.lowercase()) } }?.let { d ->
                { c: Clip -> day(c).dayOfWeek == d && !day(c).isBefore(today.minusDays(7)) } }
        }
        if (dayFilter != null) {
            list = list.filter(dayFilter)
            words = words.filter { w -> w !in setOf("today", "innaikku", "yesterday", "netru", "nethu", "week", "this", "past") &&
                java.time.DayOfWeek.values().none { TextUtil.similar(w, it.name.lowercase()) } }
        }
        if (words.isEmpty()) return list
        // tag
        val tagged = list.filter { c -> c.tags.any { t -> words.any { w -> TextUtil.similar(w, t.lowercase()) } } }
        if (tagged.isNotEmpty()) return tagged
        // title words
        return list.map { it to TextUtil.overlap(words, TextUtil.significant(TextUtil.normalize(it.title))) }
            .filter { it.second >= 0.5 }.sortedByDescending { it.second }.map { it.first }
    }

    private fun talkName(c: Clip, now: ZonedDateTime): String {
        val d = Instant.ofEpochMilli(c.created).atZone(zone)
        val title = c.title.takeUnless { it.startsWith("Talk · ") }
        return listOfNotNull(title, agoWords(d, now)).joinToString(", ")
    }

    private fun talks(c: Cmd.PlayTalk, now: ZonedDateTime): Reply {
        val all = store.clips("TALK")
        if (all.isEmpty()) return Reply("You have no self talks yet. Say: self talk.")
        val many = c.rest.startsWith("all ") || c.rest == "all"
        val found = pickTalks(all, c.rest, now)
        val hint = TextUtil.tokens(TextUtil.normalize(c.rest)).filter { it !in talkFiller }.joinToString(" ")
        if (found.isEmpty()) return Reply("No talk matches $hint. You have ${all.size} talks. Say: list my talks.")
        if (c.list) {
            val names = found.take(8).joinToString("; ") { talkName(it, now) }
            val more = if (found.size > 8) ". And ${found.size - 8} more" else ""
            return Reply("${countWords(found.size, "talk")}${if (hint.isNotBlank()) " for $hint" else ""}: $names$more.")
        }
        val pick = if (many) found.take(3) else found.take(1)
        val intro = if (pick.size > 1) "Playing ${pick.size} of ${countWords(found.size, "talk")}." else ""
        return Reply(intro, Follow.PlayClips(pick.map { ClipItem(talkName(it, now), it.path) }))
    }

    private fun slapFor(c: Clip): String {
        val ps = store.projects()
        return c.projectId?.let { id -> ps.firstOrNull { it.id == id }?.name } ?: c.stream ?: "anything"
    }

    private fun slaps(c: Cmd.PlaySlaps): Reply {
        val all = store.clips("SLAP").sortedByDescending { it.created }
        if (all.isEmpty()) return Reply("You have no slap clips yet. Say: record a slap.")
        if (c.list) {
            val groups = all.groupBy { slapFor(it) }.entries.joinToString("; ") { (k, v) -> if (v.size > 1) "${v.size} for $k" else "one for $k" }
            return Reply("${countWords(all.size, "slap")}: $groups.")
        }
        val many = c.target.startsWith("all")
        val target = c.target.removePrefix("all").replace(Regex("\\b(the|project|stream|my)\\b"), "").trim()
        var list = all
        var note = ""
        if (target.isNotBlank()) {
            val p = projectFrom(target)
            val stream = if (p == null) store.projects().map { it.stream }.distinct().firstOrNull { TextUtil.similar(target, it.lowercase()) } else null
            val match = all.filter { (p != null && it.projectId == p.id) || (stream != null && it.stream.equals(stream, true)) ||
                (p != null && it.projectId == null && it.stream.equals(p.stream, true)) }
            if (match.isNotEmpty()) list = match.sortedByDescending { it.projectId != null }
            else { note = "No slap for $target. "; list = all.filter { it.projectId == null && it.stream == null }.ifEmpty { all } }
        } else if (!many) list = all.filter { it.projectId == null && it.stream == null }.ifEmpty { all }
        val pick = if (many) list.take(3) else list.take(1)
        return Reply(note, Follow.PlayClips(pick.map { ClipItem(if (many) "For ${slapFor(it)}" else "", it.path) }))
    }

    /** Reads out a project's open items and latest updates; or a stream's, the Inbox's, or one kind across everything. */
    private fun read(c: Cmd.Read, raw: String, now: ZonedDateTime, nowMs: Long): Reply {
        val t = TextUtil.normalize(c.target)
        val tokens = TextUtil.tokens(t)
        val kindHint: Set<Kind>? = when {
            Regex("\\bnotes?\\b").containsMatchIn(t) -> setOf(Kind.NOTE)
            Regex("\\b(updates?|logs?)\\b").containsMatchIn(t) -> setOf(Kind.UPDATE)
            Regex("\\bblock(ers?|ed)\\b").containsMatchIn(t) -> setOf(Kind.BLOCKER)
            Regex("\\breminders?\\b").containsMatchIn(t) -> setOf(Kind.REMINDER)
            Regex("\\b(tasks?|todos?|to dos?)\\b").containsMatchIn(t) -> setOf(Kind.TASK)
            else -> null
        }
        val projects = store.projects()
        val m = Matcher.findProject(tokens, projects)
        val stream = if (m == null) projects.map { it.stream }.distinct().firstOrNull { s -> tokens.any { TextUtil.similar(it, s.lowercase()) } } else null
        val inbox = m == null && stream == null && Regex("\\binbox\\b").containsMatchIn(t)
        val everything = m == null && stream == null && !inbox && (kindHint != null || Regex("\\b(everything|all|entries|items)\\b").containsMatchIn(t))
        if (c.soft && m == null && stream == null && !inbox) return log(TextUtil.normalize(raw), now, nowMs)  // "need to send updates"
        if (m == null && stream == null && !inbox && !everything) {
            return Reply("I couldn't find ${c.target}. Say a project name, like: read Malari.")
        }
        val scope: (Entry) -> Boolean = when {
            m != null -> { e -> e.projectId == m.project.id }
            stream != null -> { e -> projects.firstOrNull { it.id == e.projectId }?.stream.equals(stream, true) }
            inbox -> { e -> e.projectId == null }
            else -> { _ -> true }
        }
        val name = m?.project?.name ?: stream ?: if (inbox) "the Inbox" else "everything"
        val openKinds = kindHint?.intersect(setOf(Kind.TASK, Kind.REMINDER, Kind.BLOCKER)) ?: setOf(Kind.TASK, Kind.REMINDER, Kind.BLOCKER)
        val logKinds = kindHint?.intersect(setOf(Kind.UPDATE, Kind.NOTE)) ?: setOf(Kind.UPDATE, Kind.NOTE)
        val open = store.openEntries().filter { scope(it) && it.kind in openKinds }
            .sortedWith(compareBy({ it.kind != Kind.BLOCKER }, { it.priority.ordinal }, { it.dueAt ?: Long.MAX_VALUE }))
        val logs = store.entriesSince(nowMs - 14 * 86_400_000L).filter { scope(it) && it.kind in logKinds }.sortedByDescending { it.created }
        val parts = mutableListOf<String>()
        val lead = m?.project?.let { p ->
            val bits = listOfNotNull(if (p.priority == Priority.HIGH) "high priority" else null,
                if (p.status != Status.ON_TRACK) statusWords(p.status) else null, if (p.parked) "parked" else null)
            p.name + if (bits.isNotEmpty()) ", " + bits.joinToString(", ") else ""
        } ?: name.replaceFirstChar { it.titlecase(Locale.ROOT) }
        val showProject = m == null && !inbox
        fun label(e: Entry) = if (showProject) projectName(e.projectId)?.let { "$it, " } ?: "" else ""
        if (open.isNotEmpty()) {
            val items = open.take(5).joinToString("; ") { e ->
                val k = when (e.kind) { Kind.BLOCKER -> "blocked: "; Kind.REMINDER -> "reminder: "; else -> "" }
                val due = e.dueAt?.let { ", " + whenWords(it, e.hasTime, now) } ?: ""
                "${label(e)}$k${short(e.text)}$due"
            }
            parts += "${open.size} open: $items${if (open.size > 5) ", and ${open.size - 5} more" else ""}"
        }
        if (logs.isNotEmpty()) {
            val n = if (kindHint != null) 5 else 3
            val items = logs.take(n).joinToString("; ") { e ->
                "${agoWords(Instant.ofEpochMilli(e.created).atZone(zone), now)}, ${label(e)}${short(e.text)}"
            }
            parts += (if (kindHint == setOf(Kind.NOTE)) "Notes" else "Latest") + ": $items"
        }
        if (parts.isEmpty()) {
            val what = kindHint?.joinToString(" or ") { it.name.lowercase() + "s" }
            return Reply("$lead. " + (if (what != null) "No $what" else "Nothing open or logged") + " in the last two weeks.")
        }
        return Reply("$lead. " + parts.joinToString(". ") + ".")
    }

    /** A spoken summary of a project for a question the PC brain can't answer right now; null if no project is named. */
    fun localAnswer(question: String, nowMs: Long = System.currentTimeMillis()): String? {
        val tokens = TextUtil.tokens(TextUtil.normalize(question))
        if (Matcher.findProject(tokens, store.projects()) == null) return null
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        return read(Cmd.Read(question), question, now, nowMs).say
    }

    private fun agoWords(d: ZonedDateTime, now: ZonedDateTime): String {
        val days = ChronoUnit.DAYS.between(d.toLocalDate(), now.toLocalDate())
        return when {
            days <= 0L -> "today"
            days == 1L -> "yesterday"
            days < 7L -> d.format(DateTimeFormatter.ofPattern("EEEE", Locale.ENGLISH))
            else -> d.format(DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH))
        }
    }

    private fun countWords(n: Int, word: String) = if (n == 1) "One $word" else "$n ${word}s"

    // ---------- helpers ----------

    fun findOpenEntry(target: String, kinds: Set<Kind>): Entry? {
        val tokens = TextUtil.tokens(TextUtil.normalize(target))
        val m = Matcher.findProject(tokens, store.projects())
        val rest = Matcher.withoutSpan(tokens, m)
        val kindHint: Set<Kind>? = when {
            rest.contains("blocker") || rest.contains("blocked") -> setOf(Kind.BLOCKER)
            rest.contains("reminder") -> setOf(Kind.REMINDER)
            rest.contains("task") -> setOf(Kind.TASK, Kind.REMINDER)
            else -> null
        }
        var cands = store.openEntries().filter { it.kind in kinds }
        if (m != null) cands = cands.filter { it.projectId == m.project.id }
        if (kindHint != null) cands = cands.filter { it.kind in kindHint }
        val sig = TextUtil.significant(rest.joinToString(" "))
        if (sig.isEmpty()) return cands.singleOrNull()?.takeIf { m != null || kindHint != null }
        return cands.map { it to TextUtil.overlap(sig, TextUtil.significant(TextUtil.normalize(it.text))) }
            .filter { it.second >= 0.5 }
            .maxWithOrNull(compareBy({ it.second }, { it.first.created }))?.first
    }

    private fun projectName(id: Long?) = id?.let { pid -> store.projects().firstOrNull { it.id == pid }?.name }

    companion object {
        fun short(s: String) = if (s.length <= 60) s.trimEnd('.') else s.take(57).trimEnd() + "…"

        fun statusWords(s: Status) = when (s) {
            Status.ON_TRACK -> "on track"; Status.AT_RISK -> "at risk"; Status.BLOCKED -> "blocked"; Status.DONE -> "done"
        }

        fun whenWords(ms: Long, hasTime: Boolean, now: ZonedDateTime): String {
            val d = ZonedDateTime.ofInstant(Instant.ofEpochMilli(ms), now.zone)
            val days = ChronoUnit.DAYS.between(now.toLocalDate(), d.toLocalDate())
            val dayWord = when (days) {
                0L -> "today"
                1L -> "tomorrow"
                in 2L..6L -> d.format(DateTimeFormatter.ofPattern("EEEE", Locale.ENGLISH))
                else -> d.format(DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.ENGLISH))
            }
            if (!hasTime) return dayWord
            val time = d.format(DateTimeFormatter.ofPattern(if (d.minute == 0) "h a" else "h:mm a", Locale.ENGLISH)).lowercase(Locale.ROOT)
            return "$dayWord, $time"
        }
    }
}
