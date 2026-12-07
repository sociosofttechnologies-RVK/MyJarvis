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
import com.kamal.kanna.core.Briefs
import com.kamal.kanna.core.Clip
import com.kamal.kanna.core.ClipItem
import com.kamal.kanna.core.Dialog
import com.kamal.kanna.core.Follow
import com.kamal.kanna.core.Reply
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
        @Volatile var instance: KannaService? = null
            private set

        fun start(ctx: Context, action: String? = null, title: String? = null, reminderId: Long? = null, tags: String? = null): Boolean {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
            return try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, KannaService::class.java).setAction(action).putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_TAGS, tags).putExtra(Notifs.EXTRA_REMINDER, reminderId ?: -1L)); true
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
    private val idleStop = Runnable { if (!busy && holds == 0) stopSelf() }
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
            ACTION_TAP_STOP -> main.post { tapStop() }
            ACTION_STOP -> stopSelf()
            else -> main.post { if (!busy) idle() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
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
            status(if (parts.isEmpty()) "Listening…" else "Go on… say “done” when finished")
            LiveMic.set(LiveMic.Mode.LISTENING, "command")
            listener.listen(windowMs = if (parts.isEmpty()) 8_000L else 7_000L) { text ->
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

    /** Read back what was understood; yes keeps it, no takes it back, anything else replaces it. */
    private fun confirm(line: String, r: Reply, commentOn: Long?, again: Boolean = false) {
        Bus.log("Kanna: $line")
        say(line) {
            beep()
            status("Yes or no?")
            LiveMic.set(LiveMic.Mode.LISTENING, "confirm")
            main.postDelayed({
                listener.listen(windowMs = 7_000L) { ans ->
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
                            !again -> confirm("Shall I save it? Say yes or no.", r, commentOn, again = true)
                            else -> { dropIt(commentOn); say("Not saved. Tap the mic to say it again.") { idle() } }
                        }
                    }
                }
            }, 250)
        }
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
