package com.kamal.kanna.core

/**
 * Manual edits and deletes from the screens (v0.8.1). Every item can be changed or removed by hand:
 * entries (tasks, reminders, notes, updates, blockers, journal entries), sub-categories/projects and categories.
 * Each change is logged so the PC brain sees it on the next sync (the phone's data replaces the brain's copy).
 */
class Edits(private val store: Store, private val clock: () -> Long = { System.currentTimeMillis() }) {

    // ---------- entries ----------

    /** Saves an edited entry. Reopening clears doneAt; closing sets it. */
    fun saveEntry(before: Entry, after: Entry): Entry {
        val now = clock()
        val fixed = when {
            after.open && !before.open -> after.copy(doneAt = null)
            !after.open && before.open -> after.copy(doneAt = after.doneAt ?: now)
            else -> after
        }.copy(text = after.text.trim().replace(Regex("\\s+"), " "))
        store.saveEntry(fixed)
        val what = buildList {
            if (fixed.text != before.text) add("text")
            if (fixed.kind != before.kind) add("kind")
            if (fixed.priority != before.priority) add("priority")
            if (fixed.dueAt != before.dueAt || fixed.hasTime != before.hasTime) add("due")
            if (fixed.projectId != before.projectId) add("moved")
            if (fixed.tags != before.tags) add("tags")
            if (fixed.flag != before.flag) add("flag")
        }
        when {
            !fixed.open && before.open -> store.logEvent("done", fixed.id, fixed.projectId, now, fixed.kind.name)
            fixed.open && !before.open -> store.logEvent("reopened", fixed.id, fixed.projectId, now)
        }
        if (what.isNotEmpty()) store.logEvent("edited", fixed.id, fixed.projectId, now, what.joinToString(","))
        return fixed
    }

    fun deleteEntry(e: Entry) {
        store.deleteEntry(e.id)
        store.logEvent("deleted", e.id, e.projectId, clock(), e.kind.name)
    }

    // ---------- sub-categories (projects) ----------

    /** Problem with the new name, or null if it's fine. */
    fun projectNameProblem(name: String, selfId: Long): String? = when {
        name.isBlank() -> "Name can't be empty"
        store.projects().any { it.id != selfId && it.name.equals(name.trim(), true) } -> "${name.trim()} already exists"
        else -> null
    }

    fun saveProject(before: Project, after: Project): Project {
        val p = after.copy(name = after.name.trim().replace(Regex("\\s+"), " "), stream = after.stream.trim())
        store.saveProject(p)
        val now = clock()
        if (p.priority != before.priority) store.logEvent("priority", null, p.id, now, p.priority.name)
        if (p.status != before.status) store.logEvent("status", null, p.id, now, p.status.name)
        if (p.name != before.name || p.stream != before.stream || p.parked != before.parked)
            store.logEvent("project_edited", null, p.id, now, "${p.stream}/${p.name}")
        return p
    }

    fun entriesOf(projectId: Long): List<Entry> = store.allEntries().filter { it.projectId == projectId }

    /**
     * Deletes a sub-category. keepEntries = true moves its entries to Unsorted (Inbox);
     * false deletes them too. Returns the entries that were deleted (so their recordings can go).
     */
    fun deleteProject(p: Project, keepEntries: Boolean): List<Entry> {
        val mine = entriesOf(p.id)
        val now = clock()
        if (keepEntries) mine.forEach { store.saveEntry(it.copy(projectId = null)) }
        else mine.forEach { store.deleteEntry(it.id) }
        store.deleteProject(p.id)
        store.logEvent("project_deleted", null, p.id, now, if (keepEntries) "kept ${mine.size}" else "deleted ${mine.size}")
        return if (keepEntries) emptyList() else mine
    }

    // ---------- categories ----------

    fun projectsIn(category: String) = store.projects().filter { it.stream.equals(category, true) }

    /** Renames a category (merges into an existing one of that name). Returns the new category list. */
    fun renameCategory(old: String, new: String, cats: List<String>): List<String> {
        val n = new.trim().replace(Regex("\\s+"), " ")
        if (n.isEmpty() || n == old) return cats
        projectsIn(old).forEach { store.saveProject(it.copy(stream = n)) }
        val existing = cats.firstOrNull { it.equals(n, true) && !it.equals(old, true) }
        val out = if (existing != null) cats.filterNot { it.equals(old, true) }
        else cats.map { if (it.equals(old, true)) n else it }.let { if (it.none { c -> c.equals(n, true) }) it + n else it }
        store.logEvent("category_renamed", null, null, clock(), "$old>$n")
        return out
    }

    /** Deletes a category with its sub-categories and all their entries. Returns (new list, deleted entries). */
    fun deleteCategory(name: String, cats: List<String>): Pair<List<String>, List<Entry>> {
        val gone = projectsIn(name).flatMap { deleteProject(it, keepEntries = false) }
        store.logEvent("category_deleted", null, null, clock(), name)
        return cats.filterNot { it.equals(name, true) } to gone
    }
}
