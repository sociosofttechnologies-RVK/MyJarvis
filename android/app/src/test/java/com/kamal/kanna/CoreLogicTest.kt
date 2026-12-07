package com.kamal.kanna

import com.kamal.kanna.core.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class CoreLogicTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private lateinit var store: InMemoryStore
    private lateinit var actions: Actions
    private fun at(d: Int, h: Int, m: Int = 0) = ZonedDateTime.of(2026, 12, d, h, m, 0, 0, zone).toInstant().toEpochMilli()
    private var now = 0L
    private fun say(s: String) = actions.handle(s, now)

    @Before fun setUp() {
        store = InMemoryStore()
        actions = Actions(store, zone)
        now = at(5, 20, 40) // Saturday 5 Dec 2026, 8:40 pm
        say("Create project Malari under Work")
        say("Create project Bharath under Work with high priority")
        say("Create project Home Maintenance under Personal")
    }

    private fun reminder(): Entry {
        val home = store.projects().first { it.name == "Home Maintenance" }
        return store.addEntry(Entry(projectId = home.id, kind = Kind.REMINDER, text = "Call plumber Ravi",
            dueAt = at(6, 10), hasTime = true, created = now))
    }

    @Test fun commentOnReminderIsSavedAsLinkedNote() {
        val r = reminder()
        assertEquals("Comment saved to Home Maintenance.", actions.comment(r.id, "Ravi said the pipe is cracked", now).say)
        val note = store.openEntries().first { it.kind == Kind.NOTE }
        assertTrue(note.text, note.text.contains("(on reminder: Call plumber Ravi)"))
        assertEquals(r.projectId, note.projectId)
    }

    @Test fun commentCanBeANewReminderOrCloseThisOne() {
        val r = reminder()
        actions.comment(r.id, "Remind me in 2 days to buy the pipe", now)
        assertEquals(2, store.openEntries().count { it.kind == Kind.REMINDER })
        assertTrue(actions.comment(r.id, "done", now).say.startsWith("Done"))
        assertEquals(false, store.entry(r.id)!!.open)
    }

    @Test fun createsProjectsInStreams() {
        assertEquals(3, store.projects().size)
        assertEquals("Personal", store.projects().first { it.name == "Home Maintenance" }.stream)
        assertEquals(Priority.HIGH, store.projects().first { it.name == "Bharath" }.priority)
    }

    @Test fun logsMixedLanguageUpdateToProject() {
        assertEquals("Logged to Malari.", say("Malari, onboarding screens mudinjiruchu").say)
        assertEquals("Logged to Malari.", say("Malarila designs review panniten").say)
    }

    @Test fun blockerAndTaskDetection() {
        assertEquals("Blocker noted on Bharath.", say("Bharath blocked on Play Store review").say)
        assertTrue(say("Malari need to start payment integration tomorrow").say.startsWith("Task added to Malari"))
        val task = store.openEntries().first { it.kind == Kind.TASK }
        assertEquals("Start payment integration", task.text)
    }

    @Test fun reminderInTwoDaysIsBriefOnlyOnDayAfterTomorrow() {
        val r = say("Remind me in 2 days to call the plumber")
        assertTrue(r.say, r.say.contains("Monday"))
        val e = store.openEntries().first { it.kind == Kind.REMINDER }
        assertEquals(false, e.hasTime)
        assertEquals(at(7, 0), e.dueAt)
        // shows up in Monday's morning brief
        val brief = Briefs(store, MapNudgeMemory(), "Kamal", zone).morning(at(7, 8, 30))
        assertTrue(brief.any { it is BriefItem.Say && it.text.contains("Call the plumber") })
        // and is called missed on Monday evening if still open
        val wrap = Briefs(store, MapNudgeMemory(), "Kamal", zone).evening(at(7, 21))
        assertTrue(wrap.any { it is BriefItem.Say && it.text.startsWith("Missed") && it.text.contains("Call the plumber") })
    }

    @Test fun timedReminderAndOwnVoice() {
        assertEquals("Reminder set for tomorrow, 6 pm.", say("Remind me tomorrow at 6 p.m. to pay the electricity bill").say)
        val r = say("remind me tomorrow 6 am in my voice get up and run")
        assertTrue(r.follow is Follow.RecordVoice)
    }

    @Test fun priorityStatusAskCloseUndo() {
        say("Malari need to start payment integration tomorrow")
        assertEquals("Malari is now high priority.", say("Make Malari high priority").say)
        assertTrue(say("payment integration task urgent").say.startsWith("Marked"))
        assertEquals("Bharath marked at risk.", say("Bharath at risk").say)
        assertTrue(say("what's high priority").say.contains("payment integration"))
        say("Remind me in 2 days to call the plumber")
        assertEquals("Done: Call the plumber.", say("plumber task done").say)
        assertEquals("Reopened.", say("undo").say)
    }

    @Test fun correctionMovesLastEntry() {
        say("Malari designs reviewed")
        assertEquals("Moved to Bharath.", say("not Malari Bharath").say)
    }

    @Test fun projectNameAloneAsksForUpdate() {
        val r = say("Malari")
        assertTrue(r.follow is Follow.ListenAgain)
        assertEquals("Logged to Malari.", say("API keys rotated").say)
    }

    @Test fun coachNudgesStaleHighPriorityProject() {
        say("Bharath release build uploaded")
        val nudges = Briefs(store, MapNudgeMemory(), "Kamal", zone).coach(at(5, 20, 40) + 4 * Briefs.DAY, morning = true)
        assertTrue(nudges.joinToString(), nudges.any { it.contains("Bharath has had no update for 4 days") })
    }

    @Test fun timeParser() {
        val base = ZonedDateTime.of(2026, 12, 5, 20, 40, 0, 0, zone)
        assertEquals(7, TimeParser.parse("naalaikku kaalaila 7 mani", base).due!!.hour)
        assertEquals(18, TimeParser.parse("at 6 meet ravi", base).due!!.hour)
        assertNotNull(TimeParser.parse("in rendu naal", base).due)
        assertEquals(7, TimeParser.parse("day after tomorrow", base).due!!.dayOfMonth)
    }

    @Test fun brainCommandsAreRecognised() {
        assertEquals(Cmd.Brain("learned", "what have you learned about me"), Parser.parse("What have you learned about me?"))
        assertEquals("plan", (Parser.parse("Plan my day") as Cmd.Brain).kind)
        assertEquals("now", (Parser.parse("what should I do now") as Cmd.Brain).kind)
        assertEquals(Cmd.Brain("why", "bharath first"), Parser.parse("Why is Bharath first?"))
        assertEquals(Cmd.Brain("teach", "i work best in the mornings"), Parser.parse("I work best in the mornings"))
        assertEquals(Cmd.Brain("teach", "malari comes first this month"), Parser.parse("Remember that Malari comes first this month"))
        assertEquals("question", (Parser.parse("When did I last update Malari?") as Cmd.Brain).kind)
        // existing commands still work
        assertTrue(Parser.parse("what's high priority") is Cmd.Ask)
        assertTrue(Parser.parse("remind me tomorrow to call Ravi") is Cmd.Remind)
        assertTrue(say("plan my day").follow is Follow.AskBrain)
    }

    @Test fun unclearSentencesGoToTheBrain() {
        assertTrue(actions.isUnclear("bathroom kozhaya leak romba aagudhu"))
        assertEquals(false, actions.isUnclear("Malari, onboarding screens done"))
        assertEquals(false, actions.isUnclear("make Malari high priority"))
    }

    @Test fun morningBriefUsesBrainPlanWhenFresh() {
        say("Malari need to start payment integration tomorrow")
        val view = BrainView("2026-12-06", "Start with Razorpay, because it's due today.", listOf("The plumber call keeps slipping. Fix a slot?"))
        val brief = Briefs(store, MapNudgeMemory(), "Kamal", zone).morning(at(6, 8, 30), view)
        assertTrue(brief.any { it is BriefItem.Say && it.text.startsWith("Here's your plan. Start with Razorpay") })
        assertTrue(brief.any { it is BriefItem.Say && it.text.contains("plumber call keeps slipping") })
        assertTrue(brief.none { it is BriefItem.Say && it.text.startsWith("High priority") })
        // a stale plan (other day) is ignored
        val old = Briefs(store, MapNudgeMemory(), "Kamal", zone).morning(at(7, 8, 30), view)
        assertTrue(old.none { it is BriefItem.Say && it.text.startsWith("Here's your plan") })
    }

    @Test fun behaviourEventsAreLogged() {
        say("Remind me in 2 days to call the plumber")
        say("plumber task done")
        assertTrue(store.events.any { it.startsWith("created:") })
        assertTrue(store.events.any { it.startsWith("done:") })
    }

    @Test fun selfTalkCommands() {
        val mirror = say("self talk")
        assertEquals(Follow.RecordTalk(null), mirror.follow)
        val future = say("talk to me tomorrow at 7 am")
        val f = future.follow as Follow.RecordTalk
        assertEquals(at(6, 7), f.playAt)
        assertTrue(future.say, future.say.contains("tomorrow, 7 am"))
        val dayOnly = say("self talk for Monday")
        assertEquals(at(7, 7), (dayOnly.follow as Follow.RecordTalk).playAt) // a day alone means 7 am
        assertEquals(Cmd.PlayTalk("from yesterday"), Parser.parse("play my talk from yesterday"))
        assertEquals(Cmd.PlayTalk(""), Parser.parse("play my last talk"))
        assertEquals("You have no self talks yet. Say: self talk.", say("play my last talk").say)
    }

    @Test fun slapAndQuietCommands() {
        val r = say("record a slap for Malari")
        val f = r.follow as Follow.RecordSlap
        assertEquals("Malari", f.label)
        assertTrue(f.projectId != null)
        assertEquals("Personal", (say("record a slap for personal").follow as Follow.RecordSlap).stream)
        assertEquals("anything", (say("record a slap").follow as Follow.RecordSlap).label)
        assertEquals(Follow.SetPref("slap", "off"), say("slap me mode off").follow)
        assertEquals(Follow.SetPref("slapLevel", "slap"), say("slap level hard").follow)
        assertEquals(Follow.SetPref("quiet", "on"), say("go quiet").follow)
        assertEquals(Follow.SetPref("quiet", "off"), say("quiet mode off").follow)
        assertTrue(Parser.parse("be quiet") is Cmd.Stop)   // stop talking now, not a mode
    }

    @Test fun slapTriggersOncePerDay() {
        say("Remind me tomorrow to call the plumber")          // due Sun 6 Dec
        val mem = MapNudgeMemory()
        val b = Briefs(store, mem, "Kamal", zone, slapOn = true)
        // Sunday evening, still open -> missed today -> slap
        val wrap = b.evening(at(6, 21))
        assertTrue(wrap.any { it is BriefItem.Slap })
        assertTrue(wrap.any { it is BriefItem.Say && it.text == "Call the plumber was missed today." })
        // same day again: no second slap
        assertTrue(b.evening(at(6, 21, 30)).none { it is BriefItem.Slap })
        // Tuesday morning: overdue 2 days -> slipped again
        val tue = b.morning(at(8, 8, 30))
        assertTrue(tue.any { it is BriefItem.Say && it.text == "Call the plumber has slipped again." })
        // slap mode off: nothing
        assertTrue(Briefs(store, MapNudgeMemory(), "Kamal", zone, slapOn = false).evening(at(6, 21)).none { it is BriefItem.Slap })
    }

    @Test fun slapPickerPrefersProjectThenStreamThenGeneral() {
        val general = Clip(1, "SLAP", path = "g.wav", title = "g")
        val personal = Clip(2, "SLAP", stream = "Personal", path = "p.wav", title = "p")
        val malari = Clip(3, "SLAP", projectId = 1, path = "m.wav", title = "m")
        val all = listOf(general, personal, malari)
        assertEquals(malari, SlapPicker.pick(all, 1, "Work"))
        assertEquals(personal, SlapPicker.pick(all, 3, "Personal"))
        assertEquals(general, SlapPicker.pick(all, 2, "Work"))
        assertEquals(null, SlapPicker.pick(emptyList(), 1, "Work"))
    }

    // ---------- reading back by voice ----------

    private fun talk(title: String, d: Int, h: Int, vararg tags: String) =
        store.clipList.add(Clip(store.clipList.size + 1L, "TALK", path = "$title.wav", title = title, created = at(d, h), tags = tags.toList()))

    @Test fun talksArePickedByTagDayOrTitle() {
        now = at(7, 18) // Monday 7 Dec
        talk("Talk · Sat 5 Dec, 9:00 AM", 5, 9, "Ideas")
        talk("Malari pricing thoughts", 6, 10, "Work")
        talk("Gratitude list", 6, 22, "Gratitude")
        talk("Morning plan", 7, 8, "Work", "Plans")
        fun play(s: String) = (say(s).follow as Follow.PlayClips).clips.map { it.path }
        assertEquals(listOf("Morning plan.wav"), play("play my last talk"))
        assertEquals(listOf("Morning plan.wav", "Malari pricing thoughts.wav"), play("play my work talks"))
        assertEquals(listOf("Gratitude list.wav"), play("play my gratitude talk"))
        assertEquals(listOf("Malari pricing thoughts.wav"), play("play my talk about malari pricing"))
        assertEquals(listOf("Gratitude list.wav"), play("play my talk from yesterday"))
        assertEquals(listOf("Gratitude list.wav", "Malari pricing thoughts.wav"), play("play all my talks from yesterday"))
        val list = say("list my talks").say
        assertTrue(list, list.startsWith("4 talks: Morning plan, today; Gratitude list, yesterday"))
        assertTrue(say("how many talks do I have").say.startsWith("4 talks"))
        assertTrue(say("play my cricket talk").say.startsWith("No talk matches cricket"))
        assertEquals("Malari pricing thoughts, yesterday", (say("play talk tagged work from yesterday").follow as Follow.PlayClips).clips[0].name)
    }

    @Test fun slapsPlayByVoice() {
        assertEquals("You have no slap clips yet. Say: record a slap.", say("slap me").say)
        val malari = store.projects().first { it.name == "Malari" }
        store.clipList.add(Clip(1, "SLAP", path = "general.wav", title = "Slap · anything", created = 1))
        store.clipList.add(Clip(2, "SLAP", projectId = malari.id, path = "malari.wav", title = "Slap · Malari", created = 2))
        store.clipList.add(Clip(3, "SLAP", stream = "Personal", path = "personal.wav", title = "Slap · Personal", created = 3))
        fun play(s: String) = (say(s).follow as Follow.PlayClips).clips.map { it.path }
        assertEquals(listOf("general.wav"), play("slap me"))
        assertEquals(listOf("general.wav"), play("play my slap"))
        assertEquals(listOf("malari.wav"), play("play slap for Malari"))
        assertEquals(listOf("personal.wav"), play("play slap for home maintenance"))   // Personal stream
        assertEquals(3, play("play all my slaps").size)
        assertTrue(say("play slap for cricket").say.startsWith("No slap for cricket"))
        val list = say("what slaps do I have").say
        assertTrue(list, list.startsWith("3 slaps:") && list.contains("one for Malari"))
        assertEquals(Follow.SetPref("slap", "on"), say("slap me mode on").follow)   // still a mode switch
    }

    @Test fun projectEntriesAreReadOut() {
        say("Malari, onboarding screens mudinjiruchu")                 // update
        say("Malari need to start payment integration tomorrow")      // task
        say("Malari blocked on Razorpay KYC")                          // blocker
        say("Note for Malari: try Tamil voice prompts")                // note
        say("Remind me tomorrow to call the plumber about home maintenance")
        val r = say("read Malari").say
        assertTrue(r, r.startsWith("Malari, blocked. 2 open: blocked: Blocked on razorpay kyc"))
        assertTrue(r, r.contains("Start payment integration, tomorrow"))
        assertTrue(r, r.contains("Latest: today,"))
        assertTrue(r, r.contains("Onboarding screens") && r.contains("Try tamil voice prompts"))
        assertEquals(r, say("what's in Malari").say)
        assertEquals(r, say("Malari enna irukku").say)
        val notes = say("Malari notes").say
        assertTrue(notes, notes.startsWith("Malari, blocked. Notes: today, Try tamil voice prompts"))
        assertTrue(say("read my tasks").say.contains("Malari, Start payment integration"))
        assertTrue(say("show Personal").say.contains("Call the plumber"))
        assertEquals("Bharath, high priority. Nothing open or logged in the last two weeks.", say("read Bharath").say)
        assertTrue(say("read cricket").say.startsWith("I couldn't find cricket"))
        assertEquals("Task added to Inbox.", say("need to send updates").say)   // not a read: no project named
        assertTrue(Parser.parse("play morning brief") is Cmd.Brief)
        assertTrue(actions.localAnswer("how is Malari going", now)!!.startsWith("Malari"))
    }

    // ---------- confirm before saving, "done" / "that's it" ----------

    @Test fun readsBackTaskBeforeSavingAndNoTakesItBack() {
        val m = actions.mark()
        val r = say("Malari need to start payment integration tomorrow")
        val line = actions.confirmLine(m, r, now)
        assertEquals("Malari, task: Start payment integration, tomorrow. Shall I save it?", line)
        assertEquals(1, store.openEntries().count { it.kind == Kind.TASK })
        assertTrue(actions.discard())
        assertEquals(0, store.openEntries().count { it.kind == Kind.TASK })
    }

    @Test fun readsBackNewProjectAndNothingForQuestions() {
        val m = actions.mark()
        val r = say("Create project Kanna under Personal")
        assertEquals("Created Kanna in Personal. Shall I save it?", actions.confirmLine(m, r, now))
        val m2 = actions.mark()
        val q = say("what's pending in Malari")
        assertEquals(null, actions.confirmLine(m2, q, now))
    }

    @Test fun stopPhrasesEndDictation() {
        assertEquals("" to true, Dialog.split("done"))
        assertEquals("" to true, Dialog.split("That's it."))
        assertEquals("Malari need to fix login" to true, Dialog.split("Malari need to fix login, that's it"))
        assertEquals("onboarding screens done" to false, Dialog.split("onboarding screens done"))
        assertEquals("pay the electrician" to false, Dialog.split("pay the electrician"))
    }

    @Test fun yesNoOrCorrection() {
        assertEquals(true, Dialog.answer("Yes"))
        assertEquals(true, Dialog.answer("ok save it"))
        assertEquals(true, Dialog.answer("aama"))
        assertEquals(false, Dialog.answer("No"))
        assertEquals(false, Dialog.answer("venda"))
        assertEquals(null, Dialog.answer("Bharath need to fix the login page"))
    }

    @Test fun updatesKeepListeningQuestionsDont() {
        assertTrue(actions.expectsMore("Malari onboarding screens are ready"))
        assertTrue(actions.expectsMore("remind me tomorrow to call Ravi"))
        assertEquals(false, actions.expectsMore("read my tasks"))
    }
}
