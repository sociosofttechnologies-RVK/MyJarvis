package com.kamal.kanna

import com.kamal.kanna.core.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class JournalTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private lateinit var store: InMemoryStore
    private lateinit var j: Journal
    private val cats = listOf("Work", "Personal", "Friends", "Household")
    private fun at(d: Int, h: Int, m: Int = 0) = ZonedDateTime.of(2026, 12, d, h, m, 0, 0, zone).toInstant().toEpochMilli()
    private lateinit var impress: Project
    private lateinit var malari: Project
    private lateinit var kitchen: Project

    @Before fun setUp() {
        store = InMemoryStore()
        j = Journal(store, zone)
        impress = store.addProject("Project Impress", "Work", Priority.MEDIUM, at(1, 9))
        malari = store.addProject("Malari", "Work", Priority.HIGH, at(1, 9))
        kitchen = store.addProject("Kitchen Repair", "Household", Priority.LOW, at(1, 9))
    }

    private fun save(d: Draft, at: Long) = store.addEntry(Entry(projectId = d.projectId, kind = Kind.NOTE, text = d.text, created = at, tags = d.tags, flag = d.flag))

    @Test fun parsesSetupCommands() {
        assertEquals(JCmd.AddCategory("Friends"), JournalParser.parse("Add category Friends", cats))
        assertEquals(JCmd.AddSub("Project Impress", "Work"), JournalParser.parse("add Project Impress under work", cats))
        assertEquals(JCmd.AddSub("Plumbing", "Household"), JournalParser.parse("create sub category plumbing in household", cats))
        // "under review" isn't a category: it's an entry
        assertTrue(JournalParser.parse("add notes to the report under review", cats) is JCmd.Entry)
        assertEquals(JCmd.Find("project impress yesterday"), JournalParser.parse("Find Project Impress yesterday", cats))
        assertEquals(JCmd.Find("the logo"), JournalParser.parse("What did I say about the logo", cats))
        assertEquals(JCmd.Brief, JournalParser.parse("journal brief", cats))
        // self talks and tasks stay normal Kanna commands
        assertTrue(JournalParser.parse("play my last talk", cats) is JCmd.Entry)
        assertTrue(JournalParser.parse("read my tasks", cats) is JCmd.Entry)
    }

    @Test fun entryIsRoutedTaggedAndFlagged() {
        val d = j.draft("Work, Project Impress, met the client, they want the logo bigger. Escalate this. Tag design and client", null)
        assertEquals(impress.id, d.projectId)
        assertEquals("Met the client, they want the logo bigger", d.text)
        assertEquals(listOf("Design", "Client"), d.tags)
        assertEquals(Flag.ESCALATED, d.flag)

        val two = j.draft("Project Impress, escalate this. Vendor missed the date. Tag vendor", null)
        assertEquals("Vendor missed the date", two.text)
        val m = j.draft("for Malari payment gateway is live, mark this as important", null)
        assertEquals(malari.id, m.projectId)
        assertEquals(Flag.MARKED, m.flag)
        assertTrue(m.text, m.text.startsWith("Payment gateway is live"))

        // nothing named: uses the one picked on screen, text untouched
        val k = j.draft("called the carpenter, coming Thursday", kitchen.id)
        assertEquals(kitchen.id, k.projectId)
        assertEquals("Called the carpenter, coming Thursday", k.text)

        // named late in the sentence with nothing picked: still routed, words kept
        val late = j.draft("spoke to Ravi about the pipes for kitchen repair", null)
        assertEquals(kitchen.id, late.projectId)
        assertNull(j.draft("bought milk", null).projectId)
    }

    @Test fun confirmLineReadsBackPathTagsAndFlag() {
        val d = j.draft("Project Impress, logo approved. Tag design", null)
        assertEquals("Work, Project Impress: Logo approved. Tags: Design. Save it?", j.confirmLine(d))
        val v = Draft(malari.id, "", audioPath = "/x/journal/j.wav", durationMs = 42_000)
        assertTrue(j.confirmLine(v), j.confirmLine(v).contains("a voice entry, 42 seconds"))
    }

    @Test fun findsByClues() {
        val now = at(8, 11, 42) // Tuesday
        save(j.draft("Project Impress, client wants logo bigger. Escalate this. Tag design", null), at(7, 10))
        save(j.draft("Project Impress, sent the new mockups", null), at(8, 9))
        save(j.draft("Malari, login bug fixed", null), at(7, 18))
        save(j.draft("Kitchen Repair, carpenter coming Thursday", null), at(4, 12))

        assertEquals(listOf("Client wants logo bigger"), j.find("project impress yesterday", now).map { it.text })
        assertEquals(2, j.find("project impress", now).size)
        assertEquals("Login bug fixed", j.find("yesterday malari", now).single().text)
        assertEquals("Client wants logo bigger", j.find("escalated", now).single().text)
        assertEquals("Client wants logo bigger", j.find("design", now).single().text)
        assertEquals("Carpenter coming Thursday", j.find("household", now).single().text)
        assertEquals("Carpenter coming Thursday", j.find("friday", now).single().text) // Fri 4 Dec
        assertEquals("Sent the new mockups", j.find("mockups", now).single().text)
        assertEquals(3, j.find("this week", now).size + 0) // Mon 7 and Tue 8
        assertTrue(j.find("bananas", now).isEmpty())
    }

    @Test fun pickByNumberOrWords() {
        val now = at(8, 11)
        save(Draft(impress.id, "Logo approved"), at(7, 10))
        save(Draft(malari.id, "Login bug fixed"), at(7, 11))
        save(Draft(kitchen.id, "Carpenter booked"), at(7, 12))
        val r = j.find("yesterday", now)
        assertEquals(3, r.size)
        assertEquals(1, j.pick("two", r))
        assertEquals(1, j.pick("the second one", r))
        assertEquals(0, j.pick("one", r))
        assertEquals(2, j.pick("last", r))
        assertEquals(r.indexOfFirst { it.text == "Carpenter booked" }, j.pick("the carpenter one", r))
        assertNull(j.pick("something else", r))
        assertTrue(j.listLine(r, now), j.listLine(r, now).startsWith("I found 3 entries. One: "))
    }

    @Test fun briefHasLastFewPerSubAndFlags() {
        val now = at(8, 8, 30)
        for (i in 1..5) save(Draft(impress.id, "Impress note $i"), at(7, 8 + i))
        save(Draft(malari.id, "Payment gateway down", flag = Flag.ESCALATED), at(6, 10))
        save(Draft(kitchen.id, "Old note", flag = Flag.MARKED), at(1, 10)) // older than a week, still flagged
        val lines = j.brief(now)
        assertEquals("From your journal.", lines.first())
        val imp = lines.first { it.startsWith("Project Impress:") }
        assertTrue(imp, imp.contains("Impress note 5") && imp.contains("Impress note 3") && !imp.contains("Impress note 2") && imp.endsWith("and 2 more."))
        val flags = lines.last()
        assertTrue(flags, flags.startsWith("Marked and escalated: Malari, escalated: Payment gateway down; Kitchen Repair, marked: Old note"))
        // morning brief carries it
        val brief = Briefs(store, MapNudgeMemory(), "Kamal", zone).morning(now)
        assertTrue(brief.any { it is BriefItem.Say && it.text.startsWith("Marked and escalated") })
    }

    @Test fun pauseAndYesNo() {
        assertEquals(true, Dialog.answer("Yes"))
        assertEquals(false, Dialog.answer("No"))
    }
}
