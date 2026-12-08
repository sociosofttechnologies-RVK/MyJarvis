package com.kamal.kanna

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.kamal.kanna.core.Clip
import com.kamal.kanna.core.Entry
import com.kamal.kanna.core.Kind
import com.kamal.kanna.core.Priority
import com.kamal.kanna.core.Project
import com.kamal.kanna.core.Status
import com.kamal.kanna.core.Store

/** All data lives in this SQLite file on the phone. Nothing is sent anywhere. */
class Db private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "kanna.db", null, 5), Store {

    companion object {
        @Volatile private var inst: Db? = null
        fun get(ctx: Context): Db = inst ?: synchronized(this) { inst ?: Db(ctx.applicationContext).also { inst = it } }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE projects(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, stream TEXT NOT NULL, " +
                "priority TEXT NOT NULL, status TEXT NOT NULL, parked INTEGER NOT NULL DEFAULT 0, created INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE entries(id INTEGER PRIMARY KEY AUTOINCREMENT, project_id INTEGER, kind TEXT NOT NULL, " +
                "text TEXT NOT NULL, priority TEXT NOT NULL, due_at INTEGER, has_time INTEGER NOT NULL, open INTEGER NOT NULL, " +
                "created INTEGER NOT NULL, done_at INTEGER, audio_path TEXT, missed_count INTEGER NOT NULL DEFAULT 0, last_missed_day TEXT, " +
                "tags TEXT NOT NULL DEFAULT '', flag TEXT)"
        )
        db.execSQL("CREATE INDEX idx_entries_open ON entries(open)")
        db.execSQL("CREATE INDEX idx_entries_created ON entries(created)")
        createEvents(db)
        createClips(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createEvents(db)
        if (oldVersion < 3) createClips(db)
        if (oldVersion < 4 && oldVersion >= 3) db.execSQL("ALTER TABLE clips ADD COLUMN tags TEXT NOT NULL DEFAULT ''")
        if (oldVersion < 5) {
            // v0.8 journal: tags and marked/escalated on entries
            runCatching { db.execSQL("ALTER TABLE entries ADD COLUMN tags TEXT NOT NULL DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE entries ADD COLUMN flag TEXT") }
        }
    }

    private fun createClips(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS clips(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, project_id INTEGER, stream TEXT, path TEXT NOT NULL, title TEXT NOT NULL, play_at INTEGER, played INTEGER NOT NULL DEFAULT 0, created INTEGER NOT NULL, tags TEXT NOT NULL DEFAULT '')")
    }

    override fun clips(kind: String): List<Clip> =
        readableDatabase.rawQuery("SELECT * FROM clips WHERE kind=? ORDER BY created", arrayOf(kind)).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val pi = c.getColumnIndexOrThrow("project_id"); val si = c.getColumnIndexOrThrow("stream"); val ai = c.getColumnIndexOrThrow("play_at")
                    add(Clip(c.getLong(c.getColumnIndexOrThrow("id")), c.getString(c.getColumnIndexOrThrow("kind")),
                        if (c.isNull(pi)) null else c.getLong(pi), if (c.isNull(si)) null else c.getString(si),
                        c.getString(c.getColumnIndexOrThrow("path")), c.getString(c.getColumnIndexOrThrow("title")),
                        if (c.isNull(ai)) null else c.getLong(ai), c.getInt(c.getColumnIndexOrThrow("played")) == 1,
                        c.getLong(c.getColumnIndexOrThrow("created")),
                        c.getString(c.getColumnIndexOrThrow("tags")).split(',').map { it.trim() }.filter { it.isNotEmpty() }))
                }
            }
        }

    fun clip(id: Long): Clip? = (clips("SLAP") + clips("TALK")).firstOrNull { it.id == id }

    fun saveClip(k: Clip): Clip {
        val v = ContentValues().apply {
            put("kind", k.kind)
            if (k.projectId == null) putNull("project_id") else put("project_id", k.projectId)
            if (k.stream == null) putNull("stream") else put("stream", k.stream)
            put("path", k.path); put("title", k.title)
            if (k.playAt == null) putNull("play_at") else put("play_at", k.playAt)
            put("played", if (k.played) 1 else 0); put("created", k.created); put("tags", k.tags.joinToString(","))
        }
        return if (k.id == 0L) k.copy(id = writableDatabase.insert("clips", null, v))
        else { writableDatabase.update("clips", v, "id=?", arrayOf(k.id.toString())); k }
    }

    fun deleteClip(id: Long) {
        clip(id)?.let { runCatching { java.io.File(it.path).delete() } }
        writableDatabase.delete("clips", "id=?", arrayOf(id.toString()))
    }

    private fun createEvents(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS events(id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT NOT NULL, entry_id INTEGER, project_id INTEGER, at INTEGER NOT NULL, info TEXT)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_events_at ON events(at)")
    }

    override fun logEvent(type: String, entryId: Long?, projectId: Long?, at: Long, info: String) {
        writableDatabase.insert("events", null, ContentValues().apply {
            put("type", type)
            if (entryId == null) putNull("entry_id") else put("entry_id", entryId)
            if (projectId == null) putNull("project_id") else put("project_id", projectId)
            put("at", at); put("info", info)
        })
    }

    data class Event(val id: Long, val type: String, val entryId: Long?, val projectId: Long?, val at: Long, val info: String)

    fun events(since: Long): List<Event> =
        readableDatabase.rawQuery("SELECT * FROM events WHERE at>=? ORDER BY at", arrayOf(since.toString())).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val ei = c.getColumnIndexOrThrow("entry_id"); val pi = c.getColumnIndexOrThrow("project_id")
                    add(Event(c.getLong(c.getColumnIndexOrThrow("id")), c.getString(c.getColumnIndexOrThrow("type")),
                        if (c.isNull(ei)) null else c.getLong(ei), if (c.isNull(pi)) null else c.getLong(pi),
                        c.getLong(c.getColumnIndexOrThrow("at")), c.getString(c.getColumnIndexOrThrow("info")) ?: ""))
                }
            }
        }

    // ---------- projects ----------

    override fun projects(): List<Project> =
        readableDatabase.rawQuery("SELECT * FROM projects ORDER BY name", null).use { c -> buildList { while (c.moveToNext()) add(project(c)) } }

    override fun addProject(name: String, stream: String, priority: Priority, now: Long): Project {
        val p = Project(0, name, stream, priority, Status.ON_TRACK, false, now)
        val id = writableDatabase.insert("projects", null, values(p))
        return p.copy(id = id)
    }

    override fun saveProject(p: Project) {
        writableDatabase.update("projects", values(p), "id=?", arrayOf(p.id.toString()))
    }

    override fun deleteProject(id: Long) {
        writableDatabase.delete("projects", "id=?", arrayOf(id.toString()))
    }

    private fun values(p: Project) = ContentValues().apply {
        put("name", p.name); put("stream", p.stream); put("priority", p.priority.name)
        put("status", p.status.name); put("parked", if (p.parked) 1 else 0); put("created", p.created)
    }

    private fun project(c: Cursor) = Project(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        name = c.getString(c.getColumnIndexOrThrow("name")),
        stream = c.getString(c.getColumnIndexOrThrow("stream")),
        priority = Priority.valueOf(c.getString(c.getColumnIndexOrThrow("priority"))),
        status = Status.valueOf(c.getString(c.getColumnIndexOrThrow("status"))),
        parked = c.getInt(c.getColumnIndexOrThrow("parked")) == 1,
        created = c.getLong(c.getColumnIndexOrThrow("created")),
    )

    // ---------- entries ----------

    override fun entry(id: Long): Entry? =
        readableDatabase.rawQuery("SELECT * FROM entries WHERE id=?", arrayOf(id.toString())).use { c -> if (c.moveToFirst()) entry(c) else null }

    override fun addEntry(e: Entry): Entry {
        val id = writableDatabase.insert("entries", null, values(e))
        return e.copy(id = id)
    }

    override fun saveEntry(e: Entry) {
        writableDatabase.update("entries", values(e), "id=?", arrayOf(e.id.toString()))
    }

    override fun deleteEntry(id: Long) {
        entry(id)?.audioPath?.let { p -> if (p.contains("/journal/")) runCatching { java.io.File(p).delete() } }
        writableDatabase.delete("entries", "id=?", arrayOf(id.toString()))
    }

    override fun allEntries(): List<Entry> = query("SELECT * FROM entries ORDER BY created")
    fun entriesBetween(from: Long, to: Long): List<Entry> =
        query("SELECT * FROM entries WHERE created>=? AND created<? ORDER BY created DESC", from.toString(), to.toString())

    override fun openEntries(): List<Entry> = query("SELECT * FROM entries WHERE open=1 ORDER BY created")
    override fun entriesSince(ts: Long): List<Entry> = query("SELECT * FROM entries WHERE created>=? ORDER BY created", ts.toString())
    override fun lastEntryFor(projectId: Long): Entry? =
        query("SELECT * FROM entries WHERE project_id=? ORDER BY created DESC LIMIT 1", projectId.toString()).firstOrNull()

    fun recent(limit: Int): List<Entry> = query("SELECT * FROM entries ORDER BY created DESC LIMIT $limit")

    private fun query(sql: String, vararg args: String): List<Entry> =
        readableDatabase.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) add(entry(c)) } }

    private fun values(e: Entry) = ContentValues().apply {
        if (e.projectId == null) putNull("project_id") else put("project_id", e.projectId)
        put("kind", e.kind.name); put("text", e.text); put("priority", e.priority.name)
        if (e.dueAt == null) putNull("due_at") else put("due_at", e.dueAt)
        put("has_time", if (e.hasTime) 1 else 0); put("open", if (e.open) 1 else 0); put("created", e.created)
        if (e.doneAt == null) putNull("done_at") else put("done_at", e.doneAt)
        if (e.audioPath == null) putNull("audio_path") else put("audio_path", e.audioPath)
        put("missed_count", e.missedCount)
        if (e.lastMissedDay == null) putNull("last_missed_day") else put("last_missed_day", e.lastMissedDay)
        put("tags", e.tags.joinToString(","))
        if (e.flag == null) putNull("flag") else put("flag", e.flag)
    }

    private fun entry(c: Cursor): Entry {
        fun longOrNull(col: String): Long? { val i = c.getColumnIndexOrThrow(col); return if (c.isNull(i)) null else c.getLong(i) }
        fun strOrNull(col: String): String? { val i = c.getColumnIndexOrThrow(col); return if (c.isNull(i)) null else c.getString(i) }
        return Entry(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            projectId = longOrNull("project_id"),
            kind = Kind.valueOf(c.getString(c.getColumnIndexOrThrow("kind"))),
            text = c.getString(c.getColumnIndexOrThrow("text")),
            priority = Priority.valueOf(c.getString(c.getColumnIndexOrThrow("priority"))),
            dueAt = longOrNull("due_at"),
            hasTime = c.getInt(c.getColumnIndexOrThrow("has_time")) == 1,
            open = c.getInt(c.getColumnIndexOrThrow("open")) == 1,
            created = c.getLong(c.getColumnIndexOrThrow("created")),
            doneAt = longOrNull("done_at"),
            audioPath = strOrNull("audio_path"),
            missedCount = c.getInt(c.getColumnIndexOrThrow("missed_count")),
            lastMissedDay = strOrNull("last_missed_day"),
            tags = (strOrNull("tags") ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() },
            flag = strOrNull("flag"),
        )
    }
}
