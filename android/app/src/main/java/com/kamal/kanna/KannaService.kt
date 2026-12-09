package com.kamal.kanna

import android.Manifest
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.kamal.kanna.core.Actions
import com.kamal.kanna.core.BriefItem
import com.kamal.kanna.core.BriefKind
import com.kamal.kanna.core.Browse
import com.kamal.kanna.core.BrowseParser
import com.kamal.kanna.core.Nav
import com.kamal.kanna.core.Briefs
import com.kamal.kanna.core.Clip
import com.kamal.kanna.core.ClipItem
import com.kamal.kanna.core.Cmd
import com.kamal.kanna.core.Dialog
import com.kamal.kanna.core.Draft
import com.kamal.kanna.core.Entry
import com.kamal.kanna.core.Flag
import com.kamal.kanna.core.Follow
import com.kamal.kanna.core.JCmd
import com.kamal.kanna.core.Journal
import com.kamal.kanna.core.JournalParser
import com.kamal.kanna.core.Kind
import com.kamal.kanna.core.Matcher
import com.kamal.kanna.core.Parser
import com.kamal.kanna.core.Priority
import com.kamal.kanna.core.Reply
import com.kamal.kanna.core.Status
import com.kamal.kanna.core.TextUtil
import java.io.File

/**
 * Conversation engine, started when you tap the mic in the app. Listens to one command, answers,
 * and stops itself a little while after the conversation ends. No wake word, no background listening.
 */
class KannaService : Service() {

    companion object {
        const val ACTION_LISTEN = "com.kamal.kanna.LISTEN"
        const val ACTION_STOP = "com.kamal.kanna.STOP"
        const val ACTION_SELFTALK = "com.kamal.kanna.SELFTALK"
        /** Tap on the mic while Kanna is busy: stop recording / finish listening / stop speaking. */
        const val ACTION_TAP_STOP = "com.kamal.kanna.TAP_STOP"
        const val EXTRA_TITLE = "title"
        const val EXTRA_TAGS = "tags"
        /** Speak a comment on a reminder (Voice button on the reminder notification). */
        const val ACTION_COMMENT = "com.kamal.kanna.COMMENT"
        /** Text heard by Google's voice box (title extra), to act on as if spoken here. */
        const val ACTION_TEXT = "com.kamal.kanna.TEXT"
        /** Journal mic: record an entry (your voice is kept), or a journal command (add category, find…). */
        const val ACTION_JOURNAL = "com.kamal.kanna.JOURNAL"
        /** A Yes / No (or pick) button tapped on screen; the choice is in EXTRA_TITLE. */
        const val ACTION_ANSWER = "com.kamal.kanna.ANSWER"
        const val EXTRA_SUB = "sub"
        @Volatile var instance: KannaService? = null
            private set

        fun start(ctx: Context, action: String? = null, title: String? = null, reminderId: Long? = null, tags: String? = null, sub: Long? = null): Boolean {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
            return try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, KannaService::class.java).setAction(action).putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_TAGS, tags).putExtra(Notifs.EXTRA_REMINDER, reminderId ?: -1L).putExtra(EXTRA_SUB, sub ?: -1L)); true
            } catch (e: Exception) {
                Bus.log("Could not start Kanna: ${e.message}"); false
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var db: Db
    private lateinit var actions: Actions
    private lateinit var speaker: Speaker
    private lateinit var listener: CommandListener
    private lateinit var brain: BrainClient
    private var tone: ToneGenerator? = null
    private var syncPending = false
    private val syncSoon = Runnable { syncPending = false; if (brain.configured()) brain.syncAsync() }
    private val idleStop = Runnable { if (!busy && holds == 0 && answerHandler == null) stopSelf() }
    /** Waiting for your answer (spoken, or a button on screen). */
    private var answerHandler: ((String?) -> Unit)? = null
    private lateinit var journal: Journal
    /** Sub-category picked on the Journal screen before tapping the mic. */
    private var journalTarget: Long? = null
    private var talkTitle: String? = null
    private var talkTags: String = ""
    /** The next thing you say is a comment on this reminder. */
    private var commentFor: Long? = null
    private var busy = false     // in a conversation
    private var holds = 0        // a brief or reminder is playing

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Crash.install(this)
        instance = this
        Notifs.channels(this)
        goForeground("Starting…")
        prefs = Prefs(this)
        db = Db.get(this)
        actions = Actions(db)
        journal = Journal(db)
        speaker = Speaker(this)
        listener = CommandListener(this, prefs)
        brain = BrainClient(this)
        tone = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 80) }.getOrNull()
        Scheduler.scheduleDaily(this)
        Scheduler.rescheduleReminders(this)
        Scheduler.rescheduleTalks(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground("Ready")
        main.removeCallbacks(idleStop)
        when (intent?.action) {
            ACTION_LISTEN -> main.post { onTap() }
            ACTION_SELFTALK -> {
                val title = intent?.getStringExtra(EXTRA_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
                val tags = intent?.getStringExtra(EXTRA_TAGS) ?: ""
                main.post { if (!busy && holds == 0) { busy = true; talkTitle = title; talkTags = tags; recordTalk(null) } }
            }
            ACTION_COMMENT -> {
                val id = intent?.getLongExtra(Notifs.EXTRA_REMINDER, -1L) ?: -1L
                main.post {
                    if (busy || holds > 0 || id <= 0) return@post
                    busy = true; commentFor = id
                    say("What's your comment?") { beep(); main.postDelayed({ listenOnce() }, 250) }
                }
            }
            ACTION_TEXT -> {
                val text = intent?.getStringExtra(EXTRA_TITLE)?.trim().orEmpty()
                val rid = intent?.getLongExtra(Notifs.EXTRA_REMINDER, -1L) ?: -1L
                main.post {
                    if (busy || holds > 0 || text.isEmpty()) { if (!busy) idle(); return@post }
                    busy = true; commentFor = rid.takeIf { it > 0 }
                    handle(text)
                }
            }
            ACTION_JOURNAL -> {
                val sub = intent.getLongExtra(EXTRA_SUB, -1L).takeIf { it > 0 }
                main.post {
                    if (answerHandler != null && LiveMic.mode == LiveMic.Mode.IDLE) { listenForAnswer(); return@post }
                    if (busy || holds > 0) { tapStop(); return@post }
                    busy = true
                    main.removeCallbacks(idleStop)
                    startJournal(sub)
                }
            }
            ACTION_ANSWER -> {
                val a = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                main.post { onButton(a) }
            }
            ACTION_TAP_STOP -> main.post { tapStop() }
            ACTION_STOP -> stopSelf()
            else -> main.post { if (!busy) idle() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
        answerHandler = null
        Ask.clear()
        main.removeCallbacks(syncSoon); main.removeCallbacks(idleStop)
        if (syncPending && brain.configured()) brain.syncAsync()
        LiveMic.set(LiveMic.Mode.IDLE)
        listener.destroy()
        speaker.shutdown()
        tone?.release()
        super.onDestroy()
    }

    private fun goForeground(text: String) {
        val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        ServiceCompat.startForeground(this, Notifs.LISTEN_ID, Notifs.listening(this, text), type)
    }

    private fun status(text: String) {
        sys<NotificationManager>().notify(Notifs.LISTEN_ID, Notifs.listening(this, text))
        Bus.log(text)
    }

    // ---------- conversation ----------

    /** Conversation over: go quiet, and stop the service if nothing else happens for a while. */
    fun idle() {
        busy = false
        LiveMic.set(LiveMic.Mode.IDLE)
        if (holds > 0) return
        status("Ready")
        main.removeCallbacks(idleStop); main.postDelayed(idleStop, 30_000)
    }

    /** Mic tapped in the app. */
    private fun onTap() {
        if (answerHandler != null && LiveMic.mode == LiveMic.Mode.IDLE) { listenForAnswer(); return }
        if (busy || holds > 0) { tapStop(); return }
        busy = true
        main.removeCallbacks(idleStop)
        beep()
        main.postDelayed({ listenOnce() }, 300)
    }

    /** Mic tapped while busy: finish what's happening. */
    private fun tapStop() {
        when (LiveMic.mode) {
            LiveMic.Mode.RECORDING -> LiveMic.stopRequested = true
            LiveMic.Mode.LISTENING -> listener.finish()
            LiveMic.Mode.SPEAKING -> speaker.skip()
            else -> if (!busy) idle()
        }
    }

    /** Listen for one command. You get up to 8 seconds to start talking; tap the mic to finish early. */
    /**
     * Listen to what you say. Short commands ("read my tasks") act straight away. Updates, notes and reminders keep
     * listening through pauses until you say "done" or "that's it", tap the mic, or stay quiet for about 7 seconds.
     */
    private fun listenOnce(onSilence: String = "I didn't catch that.") {
        if (prefs.voicePopup) { usePopup(); return }
        val parts = mutableListOf<String>()
        fun finish(saidDoneAlone: Boolean) {
            val text = parts.joinToString(" ").replace(Regex("\\s+"), " ").trim()
            LiveMic.heard = ""
            when {
                text.isNotEmpty() -> handle(text)
                saidDoneAlone && commentFor != null -> handle("done")   // "done" on a reminder closes it
                else -> {
                    commentFor = null
                    LiveMic.set(LiveMic.Mode.IDLE)
                    if (onSilence.isEmpty()) idle() else say(onSilence) { idle() }
                }
            }
        }
        fun next() {
            status(if (parts.isEmpty()) "Listening…" else "Go on… pause ${prefs.pauseSec} s when finished")
            LiveMic.set(LiveMic.Mode.LISTENING, "command")
            listener.listen(windowMs = if (parts.isEmpty()) 8_000L else pauseWindow()) { text ->
                when {
                    !text.isNullOrBlank() -> {
                        val (keep, stop) = Dialog.split(text)
                        if (keep.isNotBlank()) { parts += keep; LiveMic.heard = parts.joinToString(" "); Bus.changed() }
                        val sofar = parts.joinToString(" ")
                        val more = sofar.isNotEmpty() && (commentFor != null || actions.expectsMore(sofar))
                        if (stop || listener.stoppedByUser || !more) finish(stop && parts.isEmpty()) else next()
                    }
                    listener.fatal && parts.isEmpty() -> {
                        // Tell you what went wrong this time; nothing is switched permanently.
                        commentFor = null
                        LiveMic.set(LiveMic.Mode.IDLE)
                        say("I couldn't listen: ${listener.reason}.") { idle() }
                    }
                    else -> finish(false)   // a long pause also ends it
                }
            }
        }
        next()
    }

    /** Ask the screen to open Google's voice box; what it hears comes back as ACTION_TEXT. */
    private fun usePopup() {
        val rid = commentFor
        commentFor = null
        idle()
        VoicePopup.ask(rid)
    }

    private fun handle(text: String) {
        Bus.log("You: $text")
        LiveMic.set(LiveMic.Mode.THINKING)
        // Sentences the rules can't place go to the PC brain first (only when it's reachable on home Wi-Fi).
        if (commentFor == null && brain.configured() && actions.isUnclear(text)) {
            status("Thinking…")
            brain.understand(text) { canonical ->
                if (canonical != null && !canonical.equals(text, ignoreCase = true)) Bus.log("Understood as: $canonical")
                act(canonical ?: text)
            }
        } else act(text)
    }

    private fun act(text: String) {
        val commentOn = commentFor
        commentFor = null
        val mark = actions.mark()
        val r = try { if (commentOn != null) actions.comment(commentOn, text) else actions.handle(text) } catch (e: Exception) {
            Bus.log("Error: ${e.message}"); Reply("Sorry, something went wrong with that.")
        }
        // Something was saved: read it back and keep it only if you say yes.
        val check = if (prefs.confirmSaves && (r.follow == null || r.follow is Follow.Silence)) actions.confirmLine(mark, r) else null
        if (check != null) { Bus.changed(); confirm(check, r, commentOn); return }
        committed(r, commentOn)
        when (val f = r.follow) {
            is Follow.RecordVoice -> say(r.say) { recordVoice(f.entryId) }
            is Follow.PlayBrief -> playBrief(f.kind)
            is Follow.ListenAgain -> say(r.say) { listenOnce() }
            is Follow.AskBrain -> askBrain(f.kind, f.text)
            is Follow.RecordTalk -> say(r.say) { talkTitle = null; talkTags = ""; recordTalk(f.playAt) }
            is Follow.PlayClips -> playClips(r.say, f.clips)
            is Follow.RecordSlap -> say(r.say) { recordSlap(f.projectId, f.stream, f.label) }
            is Follow.SetPref -> say(r.say) { applyPref(f.key, f.value); idle() }
            is Follow.Browse -> browse(f.target, f.list)
            is Follow.Silence, null -> say(r.say) { idle() }
        }
    }

    /** A change is kept: tell the notification, alarms and the PC brain. */
    private fun committed(r: Reply, commentOn: Long?) {
        if (commentOn != null) db.entry(commentOn)?.let { Notifs.reminder(this, it, "✓ ${r.say}") }
        if (r.say.isNotBlank()) Bus.log("Kanna: ${r.say}")
        if (r.alarmsChanged) Scheduler.rescheduleReminders(this)
        Bus.changed()
        main.removeCallbacks(syncSoon); syncPending = true; main.postDelayed(syncSoon, 90_000)
    }

    /** Read back what was understood; yes keeps it, no takes it back, anything else replaces it. Buttons work too. */
    private fun confirm(line: String, r: Reply, commentOn: Long?, again: Boolean = false) {
        Bus.log("Kanna: $line")
        ask(line, listOf("Yes", "No"), speak = if (again) "Shall I save it? Say yes or no, or tap a button." else line) { ans ->
            LiveMic.set(LiveMic.Mode.THINKING)
            when (if (ans.isNullOrBlank()) null else Dialog.answer(ans)) {
                true -> { Bus.log("You: $ans"); committed(r, commentOn); say("Saved.") { idle() } }
                false -> { Bus.log("You: $ans"); dropIt(commentOn); say("Okay, not saved.") { idle() } }
                null -> when {
                    !ans.isNullOrBlank() -> {
                        // You said something else: take this one back and use what you just said instead.
                        Bus.log("You (instead): $ans")
                        dropIt(commentOn)
                        commentFor = commentOn
                        handle(ans)
                    }
                    !again -> confirm(line, r, commentOn, again = true)
                    else -> { dropIt(commentOn); say("Not saved. Tap the mic to say it again.") { idle() } }
                }
            }
        }
    }

    /** Silence that ends what you're saying: the recogniser waits ~1.5 s itself, this covers the rest of your 3–5 s. */
    private fun pauseWindow() = (prefs.pauseSec * 1000L - 1500L).coerceAtLeast(1500L)

    /**
     * Ask a question, show it on screen with [choices] as buttons, and listen for the spoken answer.
     * Whichever comes first (voice or a tap) is passed on, once. With listen = false it just waits for a tap
     * (or for you to tap the mic and answer).
     */
    private fun ask(question: String, choices: List<String>, speak: String = question, listen: Boolean = true, onAnswer: (String?) -> Unit) {
        var done = false
        val h: (String?) -> Unit = { a -> if (!done) { done = true; answerHandler = null; Ask.clear(); onAnswer(a) } }
        answerHandler = h
        Ask.show(question, choices)
        say(speak) {
            if (done) return@say
            if (!listen) {
                busy = false
                LiveMic.set(LiveMic.Mode.IDLE)
                status("Waiting for your answer: tap a button in Kanna")
                return@say
            }
            beep()
            status(if (choices.size > 2) "Which one?" else "Yes or no?")
            LiveMic.set(LiveMic.Mode.LISTENING, "confirm")
            main.postDelayed({ if (!done) listener.listen(windowMs = 7_000L) { a -> if (answerHandler === h) h(a) } }, 250)
        }
    }

    /** You tapped the mic while a question is waiting: listen for the answer. */
    private fun listenForAnswer() {
        val h = answerHandler ?: return
        busy = true
        main.removeCallbacks(idleStop)
        beep()
        status("Listening for your answer…")
        LiveMic.set(LiveMic.Mode.LISTENING, "confirm")
        main.postDelayed({ if (answerHandler === h) listener.listen(windowMs = 7_000L) { a -> if (answerHandler === h) h(a) } }, 250)
    }

    /** A button on screen: same as saying it. */
    private fun onButton(text: String) {
        val h = answerHandler ?: run { Ask.clear(); return }
        listener.cancel()
        speaker.stop()
        busy = true
        main.removeCallbacks(idleStop)
        Bus.log("You (tap): $text")
        h(text)
    }

    private fun dropIt(commentOn: Long?) {
        if (actions.discard()) Bus.log("Not saved")
        Scheduler.rescheduleReminders(this)
        if (commentOn != null) db.entry(commentOn)?.let { Notifs.reminder(this, it) }
        Bus.changed()
    }

    /** Questions that need thinking go to the PC brain; away from home, answer from the last saved plan and profile. */
    private fun askBrain(kind: String, text: String) {
        if (kind == "teach" && !brain.configured()) {
            brain.teachLater(text); say("Got it. I'll remember that.") { idle() }; return
        }
        status("Thinking…")
        say("Let me think.")
        brain.ask(kind, text) { answer ->
            val say = answer ?: when (kind) {
                "teach" -> { brain.teachLater(text); "Got it. I'll pass that to my home brain when you're back." }
                "learned" -> brain.profileSummary() ?: "I learn on your home PC. Ask me again when you're home."
                "plan" -> brain.view()?.planSpoken?.takeIf { it.isNotBlank() }?.let { "From this morning's plan: $it" }
                    ?: "I can't reach the home PC. Your open items are in the morning brief."
                "now" -> brain.topReason()?.let { "From my last check: $it" } ?: "I can't reach the home PC right now."
                "question" -> actions.localAnswer(text) ?: "I need the home PC for that. Ask me again when you're home."
                else -> "I need the home PC for that. Ask me again when you're home."
            }
            Bus.log("Kanna: $say")
            say(say) { idle() }
        }
    }

    private fun recordVoice(entryId: Long) {
        beep()
        status("Recording your voice…")
        main.postDelayed({
            LiveMic.set(LiveMic.Mode.RECORDING, "voice")
            val f = File(File(filesDir, "voice"), "r$entryId.wav")
            VoiceRecorder.record(f) { ok ->
                LiveMic.set(LiveMic.Mode.IDLE)
                if (ok) {
                    db.entry(entryId)?.let { db.saveEntry(it.copy(audioPath = f.path)) }
                    Bus.log("Saved your voice for reminder $entryId")
                    say("Saved in your voice.") { idle() }
                } else say("I didn't hear anything. The reminder is saved without your voice.") { idle() }
                Bus.changed()
            }
        }, 450)
    }

    /** A brief asked for by voice plays right here (no second service needed). */
    private fun playBrief(kind: BriefKind) {
        val b = Briefs(db, prefs, prefs.userName, slapOn = prefs.slapOn)
        val items = if (kind == BriefKind.MORNING) b.morning(brain = brain.view()) else b.evening()
        val text = BriefText.save(this, kind.name, items)
        if (!QuietState.canSpeak(this)) { Notifs.quietText(this, text); idle(); return }
        fun step(i: Int) {
            if (i >= items.size) {
                if (kind == BriefKind.EVENING) { beep(); listenOnce(onSilence = "") } else idle()
                return
            }
            when (val it = items[i]) {
                is BriefItem.Say -> say(it.text) { step(i + 1) }
                is BriefItem.Play -> { LiveMic.set(LiveMic.Mode.SPEAKING); speaker.play(it.path) { step(i + 1) } }
                is BriefItem.Slap -> SlapPlayer.play(this, speaker, it) { step(i + 1) }
            }
        }
        step(0)
    }

    private fun beep() { if (QuietState.canSpeak(this)) runCatching { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 150) } }

    /** Speak, or in Quiet mode show it as a silent notification instead. */
    private fun say(text: String, done: () -> Unit = {}) {
        if (text.isBlank()) { main.post(done); return }
        if (QuietState.canSpeak(this)) { LiveMic.set(LiveMic.Mode.SPEAKING); speaker.speak(text, done) }
        else { Notifs.quietText(this, text); main.post(done) }
    }

    // ---------- journal ----------

    private fun allCategories(): List<String> = (prefs.categories + db.projects().map { it.stream }).distinctBy { it.lowercase() }

    /** Journal mic: record your entry (kept as your voice) and write its words; or, with voice-keeping off, just listen. */
    private fun startJournal(target: Long?) {
        journalTarget = target
        if (!prefs.keepVoice || !Transcriber.available()) { journalByText(); return }
        beep()
        status("Listening… pause ${prefs.pauseSec} s when you're finished")
        LiveMic.set(LiveMic.Mode.RECORDING, "journal")
        main.postDelayed({
            val f = File(File(filesDir, "journal"), "j_${System.currentTimeMillis()}.wav")
            VoiceRecorder.capture(f, maxMs = 10 * 60_000L, silenceMs = prefs.pauseSec * 1000L, noSpeechMs = 8_000L) { rec ->
                if (!rec.ok) {
                    LiveMic.set(LiveMic.Mode.IDLE)
                    say("I didn't hear anything. Tap the mic and try again.") { idle() }
                    return@capture
                }
                LiveMic.set(LiveMic.Mode.THINKING)
                status("Writing it down…")
                Transcriber.transcribe(this, rec.speechPcm, prefs) { text -> journalHeard(text, f, rec.durationMs) }
            }
        }, 450)
    }

    /** Words only (no voice kept): listen through short pauses; a pause of your set length ends it. */
    private fun journalByText() {
        val parts = mutableListOf<String>()
        fun finish() {
            val t = parts.joinToString(" ").replace(Regex("\\s+"), " ").trim()
            LiveMic.heard = ""
            if (t.isEmpty()) { LiveMic.set(LiveMic.Mode.IDLE); say("I didn't catch that.") { idle() } } else journalHeard(t, null, 0L)
        }
        fun next() {
            status(if (parts.isEmpty()) "Listening…" else "Go on… pause ${prefs.pauseSec} s when finished")
            LiveMic.set(LiveMic.Mode.LISTENING, "command")
            listener.listen(windowMs = if (parts.isEmpty()) 8_000L else pauseWindow()) { text ->
                when {
                    !text.isNullOrBlank() -> {
                        val (keep, stop) = Dialog.split(text)
                        if (keep.isNotBlank()) { parts += keep; LiveMic.heard = parts.joinToString(" "); Bus.changed() }
                        if (stop || listener.stoppedByUser) finish() else next()
                    }
                    listener.fatal && parts.isEmpty() -> { LiveMic.set(LiveMic.Mode.IDLE); say("I couldn't listen: ${listener.reason}.") { idle() } }
                    else -> finish()
                }
            }
        }
        beep()
        main.postDelayed({ next() }, 300)
    }

    private fun isCommand(c: Cmd): Boolean = when (c) {
        is Cmd.Remind, is Cmd.Brief, is Cmd.Ask, is Cmd.Brain, is Cmd.SelfTalk, is Cmd.PlayTalk, is Cmd.PlaySlaps, is Cmd.RecordSlap,
        is Cmd.SetMode, is Cmd.Undo, is Cmd.Stop, is Cmd.CreateProject, is Cmd.Snooze, is Cmd.Park, is Cmd.Browse -> true
        is Cmd.Read -> !c.soft
        else -> false
    }

    /** What you said on the Journal mic: a journal command, a normal Kanna command, or an entry to read back and save. */
    private fun journalHeard(text: String?, file: File?, durationMs: Long) {
        val words = text?.trim().orEmpty()
        if (words.isNotEmpty()) Bus.log("You: $words")
        if (words.isEmpty()) {
            if (file == null) { LiveMic.set(LiveMic.Mode.IDLE); say("I didn't catch that.") { idle() }; return }
            withSub(journalTarget, "I kept your voice but couldn't get the words.") { pid ->
                confirmDraft(Draft(pid, "", audioPath = file.path, durationMs = durationMs))
            }
            return
        }
        // "list my projects", "go through Malari": listening, not a new entry
        if (durationMs < 12_000L && BrowseParser.parse(words) != null) { file?.delete(); handle(words); return }
        when (val c = JournalParser.parse(words, allCategories())) {
            is JCmd.AddCategory -> { file?.delete(); addCategory(c.name) }
            is JCmd.AddSub -> { file?.delete(); addSub(c.name, c.category) }
            is JCmd.Find -> { file?.delete(); findByVoice(c.hints) }
            is JCmd.Brief -> {
                file?.delete()
                val lines = journal.brief(System.currentTimeMillis())
                say(lines.joinToString(" ").ifBlank { "Nothing in your journal from the last week." }) { idle() }
            }
            is JCmd.Entry -> {
                if (durationMs < 8_000L && isCommand(Parser.parse(words))) { file?.delete(); handle(words); return }
                val said = Dialog.split(words).first.ifBlank { words }
                val d = journal.draft(said, journalTarget, file?.path, durationMs)
                if (d.text.isBlank() && file == null) { say("What should I write?") { idle() }; return }
                if (d.projectId == null) withSub(null, null) { pid -> confirmDraft(d.copy(projectId = pid)) } else confirmDraft(d)
            }
        }
    }

    /** Which sub-category? Already known, or asked (most recently used first, as buttons). Silence or "unsorted" = Unsorted. */
    private fun withSub(pre: Long?, intro: String?, then: (Long?) -> Unit) {
        if (pre != null) { then(pre); return }
        val subs = db.projects().filter { it.status != Status.DONE }
            .sortedByDescending { db.lastEntryFor(it.id)?.created ?: it.created }
        if (subs.isEmpty()) { then(null); return }
        val shown = subs.take(6)
        val q = "Which one is this for?"
        val speak = listOfNotNull(intro, "$q ${shown.joinToString(", ") { it.name }}.").joinToString(" ")
        ask(q, shown.map { it.name } + "Unsorted", speak) { ans ->
            val a = ans?.trim().orEmpty()
            val m = if (a.isEmpty()) null else Matcher.findProject(TextUtil.tokens(TextUtil.normalize(a)), subs)
            val idx = if (m == null && a.isNotEmpty()) journal.pick(a, shown.map { Entry(projectId = it.id, kind = Kind.NOTE, text = it.name) }) else null
            then(m?.project?.id ?: idx?.let { shown[it].id })
        }
    }

    /** Read the entry back; yes saves, no drops it; naming another sub-category or a tag/flag changes it. */
    private fun confirmDraft(d: Draft, tries: Int = 0) {
        val line = journal.confirmLine(d)
        if (tries == 0) Bus.log("Kanna: $line")
        LiveMic.heard = ""
        val speak = when (tries) { 0 -> line; 1 -> "Save it? Say yes or no, or tap a button."; else -> "" }
        ask(line, listOf("Yes", "No"), speak, listen = tries < 2) { ans ->
            val a = ans?.trim().orEmpty()
            when (if (a.isEmpty()) null else Dialog.answer(a)) {
                true -> saveDraft(d)
                false -> { d.audioPath?.let { runCatching { File(it).delete() } }; say("Okay, not saved.") { idle() } }
                null -> if (a.isEmpty()) confirmDraft(d, tries + 1) else adjust(d, a)
            }
        }
    }

    /** "put it in Malari", "escalate it", "tag design" while confirming. */
    private fun adjust(d: Draft, said: String) {
        Bus.log("You: $said")
        val tokens = TextUtil.tokens(TextUtil.normalize(said))
        val m = Matcher.findProject(tokens, db.projects())
        val extra = journal.draft(said, null)
        val moved = m?.project?.id
        if (moved != null || extra.tags.isNotEmpty() || extra.flag != null) {
            confirmDraft(d.copy(projectId = moved ?: d.projectId, tags = (d.tags + extra.tags).distinctBy { it.lowercase() }, flag = extra.flag ?: d.flag))
        } else confirmDraft(d, 1)
    }

    private fun saveDraft(d: Draft) {
        val now = System.currentTimeMillis()
        val prio = if (d.flag == Flag.ESCALATED) Priority.HIGH else db.projects().firstOrNull { it.id == d.projectId }?.priority ?: Priority.MEDIUM
        val e = db.addEntry(Entry(projectId = d.projectId, kind = Kind.NOTE, text = d.text, priority = prio, created = now,
            audioPath = d.audioPath, tags = d.tags, flag = d.flag))
        db.logEvent("created", e.id, d.projectId, now, "JOURNAL")
        Bus.log("Saved journal entry ${e.id} to ${journal.path(d.projectId)}")
        committed(Reply(""), null)
        say("Saved to ${journal.subName(d.projectId)}.") { idle() }
    }

    private fun addCategory(name: String) {
        if (allCategories().any { it.equals(name, true) }) { say("You already have $name.") { idle() }; return }
        ask("Add category $name?", listOf("Yes", "No")) { ans ->
            if (ans != null && Dialog.answer(ans) == true) {
                prefs.categories = prefs.categories + name; Bus.changed()
                say("Added $name. Now you can say: add a topic under $name.") { idle() }
            } else say("Okay, not added.") { idle() }
        }
    }

    private fun addSub(name: String, category: String) {
        db.projects().firstOrNull { it.name.equals(name, true) }?.let { say("${it.name} already exists, under ${it.stream}.") { idle() }; return }
        ask("Add $name under $category?", listOf("Yes", "No")) { ans ->
            if (ans != null && Dialog.answer(ans) == true) {
                db.addProject(name, category, Priority.MEDIUM, System.currentTimeMillis())
                if (prefs.categories.none { it.equals(category, true) }) prefs.categories = prefs.categories + category
                committed(Reply(""), null)
                say("Added $name under $category. To add an entry, tap the mic and start with $name.") { idle() }
            } else say("Okay, not added.") { idle() }
        }
    }

    /** "find Project Impress yesterday", "what did I say about the logo", "read back escalated": list, then you pick one. */
    private fun findByVoice(hints: String) {
        val now = System.currentTimeMillis()
        val results = journal.find(hints, now)
        Found.set(hints, results.map { it.id })
        if (results.isEmpty()) { say("Nothing found${if (hints.isNotBlank()) " for $hints" else ""}.") { idle() }; return }
        if (results.size == 1) { playEntry(results[0]); return }
        val choices = results.mapIndexed { i, e -> "${i + 1}. ${journal.subName(e.projectId)} · ${journal.ago(e.created, now)} · ${Actions.short(e.text.ifBlank { "voice entry" })}" }
        ask("Which one?", choices, speak = journal.listLine(results, now)) { ans ->
            val a = ans?.trim().orEmpty()
            val idx = Regex("^(\\d+)\\.").find(a)?.groupValues?.get(1)?.toIntOrNull()?.minus(1) ?: if (a.isEmpty()) null else journal.pick(a, results)
            when {
                idx != null && idx in results.indices -> playEntry(results[idx])
                a.isEmpty() -> say("They're on the Journal screen. Tap one to play it.") { idle() }
                else -> say("I couldn't tell which one. They're on the Journal screen.") { idle() }
            }
        }
    }

    /** Your own voice when it was kept, else the words. */
    private fun playEntry(e: Entry) {
        val head = "${journal.subName(e.projectId)}, ${journal.ago(e.created, System.currentTimeMillis())}."
        val path = e.audioPath?.takeIf { File(it).exists() }
        if (path != null && QuietState.canSpeak(this)) say(head) { LiveMic.set(LiveMic.Mode.SPEAKING); speaker.play(path) { idle() } }
        else say("$head ${e.text.ifBlank { "A voice entry. Use earphones to hear it." }}") { idle() }
    }


    // ---------- going through projects by voice (v0.9) ----------

    private val browser get() = Browse(db)

    /** "list my projects", "go through my work projects", "go through Malari", "listen to Project Impress". */
    private fun browse(target: String, list: Boolean) {
        when (val t = browser.resolve(target, allCategories())) {
            is Browse.Target.One -> browseEntries(t.project.id, t.project.name)
            is Browse.Target.Category -> browseList(t.name)
            is Browse.Target.All -> browseList(null)
            is Browse.Target.Unsorted -> browseEntries(null, "Unsorted")
            is Browse.Target.NotFound -> say("I couldn't find ${t.said}. Say: list my projects.") { idle() }
        }
    }

    /** Names the projects; you say "two", a name, or tap one. */
    private fun browseList(category: String?) {
        val ps = browser.projects(category)
        if (ps.isEmpty()) {
            say("No projects${category?.let { " under $it" } ?: ""} yet. Tap the mic and say: add Malari under Work.") { idle() }
            return
        }
        Bus.log("Kanna: ${browser.listLine(ps, category)}")
        ask(category?.let { "$it projects" } ?: "Your projects", ps.mapIndexed { i, p -> browser.choice(i, p) }, speak = browser.listLine(ps, category)) { ans ->
            val a = ans?.trim().orEmpty()
            if (a.isNotEmpty()) Bus.log("You: $a")
            val idx = if (a.isEmpty()) null else browser.pickProject(a, ps)
            when {
                idx != null -> browseEntries(ps[idx].id, ps[idx].name)
                a.isEmpty() -> say("Okay. Say: go through, and a project name, any time.") { idle() }
                browser.nav(a, 0) == Nav.Stop || Dialog.answer(a) == false -> say("Okay.") { idle() }
                else -> when (val t = browser.resolve(a, allCategories())) {
                    is Browse.Target.One -> browseEntries(t.project.id, t.project.name)
                    is Browse.Target.Category -> if (!t.name.equals(category, true)) browseList(t.name) else say("I couldn't tell which one. Tap one on the screen.") { idle() }
                    else -> say("I couldn't tell which one. Say the number, like two.") { idle() }
                }
            }
        }
    }

    /** Plays a project's entries one by one, newest first. */
    private fun browseEntries(projectId: Long?, name: String, start: Int = 0) {
        val es = browser.entries(projectId)
        Found.set(name, es.map { it.id })   // same list on the Journal screen
        if (es.isEmpty()) {
            ask("$name has no entries", listOf("Projects", "Stop"), speak = "$name has no entries yet. Another project?") { ans ->
                if (ans != null && (browser.nav(ans, 0) == Nav.Projects || Dialog.answer(ans) == true)) browseList(null) else say("Okay.") { idle() }
            }
            return
        }
        say(browser.intro(name, es.size)) { playOne(name, es, start.coerceIn(0, es.size - 1), all = false) }
    }

    private fun playOne(name: String, es: List<Entry>, i: Int, all: Boolean) {
        val e = es[i]
        val head = browser.head(e, i, es.size, System.currentTimeMillis())
        val path = e.audioPath?.takeIf { File(it).exists() }
        val after = { if (all && i + 1 < es.size) playOne(name, es, i + 1, true) else browseNext(name, es, i) }
        if (path != null && QuietState.canSpeak(this)) say(head) { LiveMic.set(LiveMic.Mode.SPEAKING); speaker.play(path) { after() } }
        else say("$head ${e.text.ifBlank { "A voice entry. Use earphones to hear it." }}") { after() }
    }

    /** After each entry: Next, Repeat, Previous, Play all, Stop (or "projects", or a number). */
    private fun browseNext(name: String, es: List<Entry>, i: Int) {
        val last = i == es.size - 1
        val choices = if (last) listOf("Repeat", "Previous", "Projects", "Stop") else listOf("Next", "Repeat", "Previous", "Play all", "Stop")
        val speak = when {
            es.size == 1 -> "That's all for $name. Repeat, or another project?"
            last -> "That was the last one for $name. Repeat, or another project?"
            else -> "Next?"
        }
        ask("$name · ${i + 1} of ${es.size}", choices, speak) { ans ->
            if (!ans.isNullOrBlank()) Bus.log("You: $ans")
            when (val n = browser.nav(ans, es.size)) {
                Nav.Next -> if (last) say("That was the last one.") { idle() } else playOne(name, es, i + 1, false)
                Nav.Previous -> if (i == 0) say("That's the newest one.") { browseNext(name, es, i) } else playOne(name, es, i - 1, false)
                Nav.Repeat -> playOne(name, es, i, false)
                Nav.PlayAll -> if (last) playOne(name, es, i, false) else playOne(name, es, i + 1, true)
                Nav.Projects -> browseList(null)
                is Nav.Jump -> playOne(name, es, n.index.coerceIn(0, es.size - 1), false)
                Nav.Stop -> say("Okay.") { idle() }
                null -> if (ans.isNullOrBlank()) say("Stopped. Say: go through $name, to hear it again.") { idle() }
                    else handle(ans)   // you said something else: treat it as a new command
            }
        }
    }

    // ---------- self talk and slap clips ----------

    private fun recordTalk(playAt: Long?) {
        beep()
        status("Listening to you…")
        LiveMic.set(LiveMic.Mode.RECORDING, "talk")   // show the effect straight away
        main.postDelayed({
            val f = File(File(filesDir, "talks"), "talk_${System.currentTimeMillis()}.wav")
            VoiceRecorder.record(f, maxMs = 5 * 60_000L, silenceMs = 3_500L, noSpeechMs = 10_000L) { ok ->
                LiveMic.set(LiveMic.Mode.IDLE)
                if (!ok) { say("I didn't hear anything.") { idle() }; return@record }
                val now = System.currentTimeMillis()
                val title = talkTitle ?: ("Talk · " + java.text.SimpleDateFormat("EEE d MMM, h:mm a", java.util.Locale.ENGLISH).format(java.util.Date(now)))
                talkTitle = null
                val tags = talkTags.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                talkTags = ""
                db.saveClip(Clip(kind = "TALK", path = f.path, title = title, playAt = playAt, created = now, tags = tags))
                Bus.changed()
                if (playAt != null) {
                    Scheduler.rescheduleTalks(this)
                    say("Saved. Future you will hear it.") { idle() }
                } else if (QuietState.canSpeak(this)) {
                    LiveMic.set(LiveMic.Mode.SPEAKING)
                    speaker.speak("Here's what you said.") { speaker.play(f.path) { idle() } }
                } else say("Saved to your talks. Play it with earphones.") { idle() }
            }
        }, 450)
    }

    /** Your own recordings (self talks or slaps) asked for by voice: say each name, then play it. */
    private fun playClips(intro: String, clips: List<ClipItem>) {
        val ok = clips.filter { File(it.path).exists() }
        if (ok.isEmpty()) { say(intro.ifBlank { "" } + " I couldn't find that recording on the phone.") { idle() }; return }
        if (!QuietState.canSpeak(this)) { say("Quiet mode is on. Connect earphones to hear it.") { idle() }; return }
        fun step(i: Int) {
            if (i >= ok.size) { idle(); return }
            val c = ok[i]
            say(c.name) { LiveMic.set(LiveMic.Mode.SPEAKING); speaker.play(c.path) { step(i + 1) } }
        }
        say(intro) { step(0) }
    }

    private fun recordSlap(projectId: Long?, stream: String?, label: String) {
        beep()
        status("Recording your slap…")
        main.postDelayed({
            LiveMic.set(LiveMic.Mode.RECORDING, "slap")
            val f = File(File(filesDir, "slaps"), "slap_${System.currentTimeMillis()}.wav")
            VoiceRecorder.record(f) { ok ->
                LiveMic.set(LiveMic.Mode.IDLE)
                if (!ok) { say("I didn't hear anything.") { idle() }; return@record }
                db.saveClip(Clip(kind = "SLAP", projectId = projectId, stream = stream, path = f.path,
                    title = "Slap · $label", created = System.currentTimeMillis()))
                Bus.changed()
                say("Saved. That's your slap for $label.") { idle() }
            }
        }, 450)
    }

    private fun applyPref(key: String, value: String) {
        when (key) {
            "slap" -> prefs.slapOn = value == "on"
            "slapLevel" -> prefs.slapLevel = value
            "quiet" -> prefs.quietManual = value == "on"
        }
        Bus.changed()
    }

    // ---------- called by BriefService ----------

    fun hold() {
        holds++
        main.removeCallbacks(idleStop)
        listener.cancel()
    }

    fun release(listenAfter: Boolean, firedReminderId: Long? = null) {
        holds = maxOf(0, holds - 1)
        if (firedReminderId != null) actions.lastFiredReminderId = firedReminderId
        if (holds > 0) return
        if (listenAfter) {
            busy = true
            commentFor = firedReminderId
            main.postDelayed({ beep(); listenOnce(onSilence = "") }, 300)
        } else idle()
    }
}
