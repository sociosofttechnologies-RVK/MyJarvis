package com.kamal.kanna

import com.kamal.kanna.core.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EditsTest {
    private lateinit var store: InMemoryStore
    private lateinit var ed: Edits
    private lateinit var impress: Project
    private lateinit var malari: Project
    private lateinit var kitchen: Project
    private val cats = listOf("Work", "Personal", "Friends", "Household")

    @Before fun setUp() {
        store = InMemoryStore()
        ed = Edits(store) { 5_000L }
        impress = store.addProject("Project Impress", "Work", Priority.MEDIUM, 1)
        malari = store.addProject("Malari", "Work", Priority.HIGH, 1)
        kitchen = store.addProject("Kitchen Repair", "Household", Priority.LOW, 1)
    }

    private fun add(pid: Long?, text: String, kind: Kind = Kind.NOTE) = store.addEntry(Entry(projectId = pid, kind = kind, text = text, created = 2))

    @Test fun editTextKindPriorityDue() {
        val e = add(malari.id, "call vendor", Kind.TASK)
        val out = ed.saveEntry(e, e.copy(text = "  call  the vendor ", kind = Kind.REMINDER, priority = Priority.HIGH, dueAt = 9_000L, hasTime = true))
        val saved = store.entry(e.id)!!
        assertEquals("call the vendor", saved.text)
        assertEquals(Kind.REMINDER, saved.kind)
        assertEquals(Priority.HIGH, saved.priority)
        assertEquals(9_000L, saved.dueAt)
        assertEquals(out, saved)
        assertTrue(store.events.any { it.startsWith("edited:${e.id}") })
    }

    @Test fun markDoneThenReopen() {
        val e = add(malari.id, "send quote", Kind.TASK)
        val done = ed.saveEntry(e, e.copy(open = false))
        assertFalse(done.open); assertEquals(5_000L, done.doneAt)
        val again = ed.saveEntry(done, done.copy(open = true))
        assertTrue(again.open); assertNull(again.doneAt)
        assertTrue(store.events.any { it.startsWith("done:") }); assertTrue(store.events.any { it.startsWith("reopened:") })
    }

    @Test fun deleteEntryIsLogged() {
        val e = add(null, "random thought")
        ed.deleteEntry(e)
        assertNull(store.entry(e.id))
        assertTrue(store.events.contains("deleted:${e.id}:"))
    }

    @Test fun projectNameMustBeUnique() {
        assertNotNull(ed.projectNameProblem("malari", impress.id))
        assertNull(ed.projectNameProblem("Malari", malari.id))
        assertNotNull(ed.projectNameProblem("  ", malari.id))
        assertNull(ed.projectNameProblem("Impress Brand", impress.id))
    }

    @Test fun editProjectMovesCategory() {
        ed.saveProject(impress, impress.copy(name = " Impress  Brand ", stream = "Personal", priority = Priority.HIGH, status = Status.AT_RISK, parked = true))
        val p = store.projects().first { it.id == impress.id }
        assertEquals("Impress Brand", p.name); assertEquals("Personal", p.stream)
        assertEquals(Priority.HIGH, p.priority); assertEquals(Status.AT_RISK, p.status); assertTrue(p.parked)
    }

    @Test fun deleteProjectKeepingEntriesMovesThemToUnsorted() {
        val a = add(impress.id, "met client"); val b = add(impress.id, "logo bigger"); val other = add(malari.id, "pilot")
        val gone = ed.deleteProject(impress, keepEntries = true)
        assertTrue(gone.isEmpty())
        assertTrue(store.projects().none { it.id == impress.id })
        assertNull(store.entry(a.id)!!.projectId); assertNull(store.entry(b.id)!!.projectId)
        assertEquals(malari.id, store.entry(other.id)!!.projectId)
    }

    @Test fun deleteProjectWithEntries() {
        val a = add(impress.id, "met client"); val other = add(malari.id, "pilot")
        val gone = ed.deleteProject(impress, keepEntries = false)
        assertEquals(listOf(a.id), gone.map { it.id })
        assertNull(store.entry(a.id)); assertNotNull(store.entry(other.id))
    }

    @Test fun renameCategoryMovesSubCategories() {
        val out = ed.renameCategory("Household", "Home", cats)
        assertEquals(listOf("Work", "Personal", "Friends", "Home"), out)
        assertEquals("Home", store.projects().first { it.id == kitchen.id }.stream)
    }

    @Test fun renameCategoryIntoExistingMerges() {
        val out = ed.renameCategory("Household", "personal", cats)
        assertEquals(listOf("Work", "Personal", "Friends"), out)
        assertEquals(setOf("Malari", "Project Impress"), ed.projectsIn("Work").map { it.name }.toSet())
        assertEquals(listOf("Kitchen Repair"), ed.projectsIn("Personal").map { it.name })
    }

    @Test fun categoryOnlyFromProjectsCanBeRenamed() {
        store.addProject("Gym", "Health", Priority.LOW, 1)
        val out = ed.renameCategory("Health", "Fitness", cats)
        assertTrue(out.contains("Fitness"))
        assertEquals("Fitness", store.projects().first { it.name == "Gym" }.stream)
    }

    @Test fun deleteCategoryRemovesSubCategoriesAndEntries() {
        val a = add(impress.id, "met client"); val k = add(kitchen.id, "tap leaking")
        val (out, gone) = ed.deleteCategory("Work", cats)
        assertEquals(listOf("Personal", "Friends", "Household"), out)
        assertEquals(listOf(a.id), gone.map { it.id })
        assertTrue(store.projects().none { it.stream == "Work" })
        assertNotNull(store.entry(k.id))
    }
}
