package com.kamal.kanna

import com.kamal.kanna.core.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class BrowseTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private lateinit var store: InMemoryStore
    private lateinit var b: Browse
    private lateinit var impress: Project
    private lateinit var malari: Project
    private lateinit var kitchen: Project
    private val cats = listOf("Work", "Personal", "Friends", "Household")
    private fun at(d: Int, h: Int, m: Int = 0) = ZonedDateTime.of(2026, 12, d, h, m, 0, 0, zone).toInstant().toEpochMilli()

    @Before fun setUp() {
        store = InMemoryStore()
        b = Browse(store, zone)
        impress = store.addProject("Project Impress", "Work", Priority.MEDIUM, at(1, 9))
        malari = store.addProject("Malari", "Work", Priority.HIGH, at(1, 9))
        kitchen = store.addProject("Kitchen Repair", "Household", Priority.LOW, at(1, 9))
    }

    private fun req(s: String) = BrowseParser.parse(s)

    @Test fun listPhrases() {
        for (s in listOf("list my projects", "go through my projects", "show me all my projects", "what projects do I have",
            "which projects", "my projects", "projects", "read out my projects", "list all sub categories", "walk me through my projects"))
            assertEquals(s, BrowseParser.Req("", true), req(s))
        assertEquals(BrowseParser.Req("work", true), req("list my work projects"))
        assertEquals(BrowseParser.Req("work", true), req("go through projects under work"))
        assertEquals(BrowseParser.Req("household", true), req("what are my household projects"))
    }

    @Test fun oneProjectPhrases() {
        assertEquals(BrowseParser.Req("malari", false), req("go through Malari"))
        assertEquals(BrowseParser.Req("project impress", false), req("listen to Project Impress entries"))
        assertEquals(BrowseParser.Req("malari", false), req("play Malari entries"))
        assertEquals(BrowseParser.Req("kitchen repair", false), req("walk me through the kitchen repair journal"))
        assertEquals(BrowseParser.Req("malari", false), req("go through malari project"))
    }

    @Test fun notBrowse() {
        for (s in listOf("play my last talk", "play slap for Malari", "remind me to review projects tomorrow", "read Malari",
            "Malari need to send the quote", "play Malari", "journal brief", "morning brief", "review projects"))
            assertNull(s, req(s))
        assertTrue(Parser.parse("go through Malari") is Cmd.Browse)
        assertTrue(Parser.parse("read Malari") is Cmd.Read)
        assertTrue(Parser.parse("play my work talks") is Cmd.PlayTalk)
    }

    @Test fun resolveTargets() {
        assertEquals(Browse.Target.One(malari), b.resolve("malari", cats))
        assertEquals(Browse.Target.One(impress), b.resolve("project impress", cats))
        assertEquals(Browse.Target.Category("Work"), b.resolve("work", cats))
        assertEquals(Browse.Target.Category("Friends"), b.resolve("friends", cats))
        assertEquals(Browse.Target.All, b.resolve("", cats))
        assertEquals(Browse.Target.Unsorted, b.resolve("inbox", cats))
        assertTrue(b.resolve("zebra crossing", cats) is Browse.Target.NotFound)
    }

    @Test fun listOrderAndLine() {
        store.addEntry(Entry(projectId = impress.id, kind = Kind.NOTE, text = "met client", created = at(7, 10)))
        store.addEntry(Entry(projectId = impress.id, kind = Kind.NOTE, text = "logo bigger", created = at(8, 10)))
        val ps = b.projects()
        assertEquals(listOf("Malari", "Project Impress", "Kitchen Repair"), ps.map { it.name })   // high first, then recent
        assertEquals(listOf("Malari", "Project Impress"), b.projects("work").map { it.name })
        val line = b.listLine(ps, null)
        assertTrue(line, line.startsWith("You have 3 projects. One, Malari, no entries. Two, Project Impress, 2 entries."))
        assertTrue(line.endsWith("Which one?"))
        store.saveProject(kitchen.copy(status = Status.DONE))
        assertEquals(2, b.projects().size)
    }

    @Test fun pickProject() {
        val ps = b.projects()
        assertEquals(1, b.pickProject("two", ps))
        assertEquals(1, b.pickProject("2. Project Impress · 0", ps))
        assertEquals(2, b.pickProject("kitchen", ps))
        assertEquals(0, b.pickProject("malari", ps))
        assertNull(b.pickProject("zebra", ps))
    }

    @Test fun entriesNewestFirstWithHeads() {
        store.addEntry(Entry(projectId = malari.id, kind = Kind.NOTE, text = "pilot in Velachery", created = at(6, 9)))
        store.addEntry(Entry(projectId = malari.id, kind = Kind.TASK, text = "send quote", created = at(8, 16, 10), flag = Flag.ESCALATED))
        store.addEntry(Entry(projectId = impress.id, kind = Kind.NOTE, text = "other", created = at(8, 11)))
        val es = b.entries(malari.id)
        assertEquals(listOf("send quote", "pilot in Velachery"), es.map { it.text })
        assertEquals("One of 2. Today, 4:10 pm. Open task, escalated.", b.head(es[0], 0, 2, at(8, 20)))
        assertEquals("Two of 2. Sunday, 9:00 am.", b.head(es[1], 1, 2, at(8, 20)))
        assertEquals("Malari, 2 entries, newest first.", b.intro("Malari", 2))
    }

    @Test fun navigation() {
        assertEquals(Nav.Next, b.nav("next", 5)); assertEquals(Nav.Next, b.nav("Yes", 5)); assertEquals(Nav.Next, b.nav("aduthu", 5))
        assertEquals(Nav.Previous, b.nav("go back", 5)); assertEquals(Nav.Repeat, b.nav("again please", 5))
        assertEquals(Nav.PlayAll, b.nav("Play all", 5)); assertEquals(Nav.Projects, b.nav("another project", 5))
        assertEquals(Nav.Stop, b.nav("stop", 5)); assertEquals(Nav.Stop, b.nav("podhum", 5))
        assertEquals(Nav.Jump(2), b.nav("three", 5)); assertEquals(Nav.Jump(0), b.nav("first", 5)); assertEquals(Nav.Jump(4), b.nav("oldest", 5))
        assertNull(b.nav("seven", 5)); assertNull(b.nav(null, 5)); assertNull(b.nav("remind me tomorrow", 5))
    }
}
