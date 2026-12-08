package com.kamal.kanna.core

enum class Priority { HIGH, MEDIUM, LOW }
enum class Status { ON_TRACK, AT_RISK, BLOCKED, DONE }
enum class Kind { UPDATE, TASK, BLOCKER, NOTE, REMINDER }
enum class BriefKind { MORNING, EVENING }

data class Project(
    val id: Long,
    val name: String,
    val stream: String,
    val priority: Priority = Priority.MEDIUM,
    val status: Status = Status.ON_TRACK,
    val parked: Boolean = false,
    val created: Long = 0L,
)

data class Entry(
    val id: Long = 0L,
    val projectId: Long?,          // null = Inbox
    val kind: Kind,
    val text: String,
    val priority: Priority = Priority.MEDIUM,
    val dueAt: Long? = null,       // epoch millis
    val hasTime: Boolean = false,  // false = date only (brief-only reminder)
    val open: Boolean = true,
    val created: Long = 0L,
    val doneAt: Long? = null,
    val audioPath: String? = null,
    val missedCount: Int = 0,
    val lastMissedDay: String? = null,
    val tags: List<String> = emptyList(),   // journal: your own labels ("design", "client")
    val flag: String? = null,              // journal: Flag.MARKED or Flag.ESCALATED
)

/** Storage used by the logic. Android implements it with SQLite; tests use InMemoryStore. */
interface Store {
    fun projects(): List<Project>
    fun addProject(name: String, stream: String, priority: Priority, now: Long): Project
    fun saveProject(p: Project)
    fun deleteProject(id: Long)
    fun entry(id: Long): Entry?
    fun addEntry(e: Entry): Entry
    fun saveEntry(e: Entry)
    fun deleteEntry(id: Long)
    fun openEntries(): List<Entry>
    fun entriesSince(ts: Long): List<Entry>
    fun lastEntryFor(projectId: Long): Entry?
    /** Every entry, oldest first (journal search). */
    fun allEntries(): List<Entry> = entriesSince(0L)
    /** Behaviour log the PC brain learns from (created, done, snoozed, missed, nudge…). */
    fun logEvent(type: String, entryId: Long?, projectId: Long?, at: Long, info: String = "") {}
    fun clips(kind: String): List<Clip> = emptyList()
}

/** Your own recorded voice: SLAP clips (wake-up calls) and TALK clips (self talk). Never sent to the PC. */
data class Clip(
    val id: Long = 0L,
    val kind: String,              // "SLAP" or "TALK"
    val projectId: Long? = null,   // slap for one project
    val stream: String? = null,    // or for a whole stream (Personal, Work)
    val path: String,
    val title: String,
    val playAt: Long? = null,      // TALK: "Future me" time
    val played: Boolean = false,
    val created: Long = 0L,
    val tags: List<String> = emptyList(),   // TALK: categories like Work, Ideas, Personal
)

/** What the PC brain last sent: tomorrow's plan and its nudges. */
data class BrainView(val planDate: String, val planSpoken: String, val nudges: List<String>)

class InMemoryStore : Store {
    private val ps = mutableListOf<Project>()
    private val es = mutableListOf<Entry>()
    private var nextP = 1L
    private var nextE = 1L
    override fun projects() = ps.toList()
    override fun addProject(name: String, stream: String, priority: Priority, now: Long): Project =
        Project(nextP++, name, stream, priority, created = now).also { ps += it }
    override fun saveProject(p: Project) { ps.replaceAll { if (it.id == p.id) p else it } }
    override fun deleteProject(id: Long) { ps.removeAll { it.id == id } }
    override fun entry(id: Long) = es.firstOrNull { it.id == id }
    override fun addEntry(e: Entry): Entry = e.copy(id = nextE++).also { es += it }
    override fun saveEntry(e: Entry) { es.replaceAll { if (it.id == e.id) e else it } }
    override fun deleteEntry(id: Long) { es.removeAll { it.id == id } }
    override fun openEntries() = es.filter { it.open }
    override fun entriesSince(ts: Long) = es.filter { it.created >= ts }
    override fun lastEntryFor(projectId: Long) = es.filter { it.projectId == projectId }.maxByOrNull { it.created }
    val events = mutableListOf<String>()
    val clipList = mutableListOf<Clip>()
    override fun clips(kind: String) = clipList.filter { it.kind == kind }
    override fun logEvent(type: String, entryId: Long?, projectId: Long?, at: Long, info: String) { events += "$type:${entryId ?: ""}:${projectId ?: ""}" }
}

/** Remembers when a coach nudge was last spoken, so it does not repeat too often. */
interface NudgeMemory {
    fun lastShown(key: String): Long
    fun mark(key: String, at: Long)
    /** How many times this nudge has been given (for "ignored 3 times"). */
    fun count(key: String): Int = 0
}

class MapNudgeMemory : NudgeMemory {
    private val m = mutableMapOf<String, Long>()
    private val n = mutableMapOf<String, Int>()
    override fun lastShown(key: String) = m[key] ?: 0L
    override fun mark(key: String, at: Long) { m[key] = at; n[key] = (n[key] ?: 0) + 1 }
    override fun count(key: String) = n[key] ?: 0
}
