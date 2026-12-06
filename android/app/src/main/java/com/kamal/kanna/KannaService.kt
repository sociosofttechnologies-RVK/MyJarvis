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
import com.kamal.kanna.core.Follow
import com.kamal.kanna.core.Reply
import java.io.File

/**
 * Always-on companion: waits for "Hey Kanna", listens to one command, answers, goes back to waiting.
 * Runs as a microphone foreground service (Android shows a small permanent notification).
 */
class KannaService : Service() {

    companion object {
        const val ACTION_LISTEN = "com.kamal.kanna.LISTEN"
        const val ACTION_STOP = "com.kamal.kanna.STOP"
        @Volatile var instance: KannaService? = null
            private set

        fun start(ctx: Context, action: String? = null): Boolean {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
            return try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, KannaService::class.java).setAction(action)); true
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
    private lateinit var wake: WakeEngine
    private lateinit var brain: BrainClient
    private var tone: ToneGenerator? = null
    private val syncEvery = 20 * 60_000L
    private val periodicSync = object : Runnable {
        override fun run() { if (brain.configured()) brain.syncAsync(); main.postDelayed(this, syncEvery) }
    }
    private val syncSoon = Runnable { if (brain.configured()) brain.syncAsync() }
    private var busy = false     // in a conversation
    private var holds = 0        // a brief or reminder is playing

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        Notifs.channels(this)
        goForeground("Starting…")
        prefs = Prefs(this)
        db = Db.get(this)
        actions = Actions(db)
        speaker = Speaker(this)
        listener = CommandListener(this, prefs)
        brain = BrainClient(this)
        main.postDelayed(periodicSync, 15_000)
        wake = WakeEngine { onWake() }
        tone = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 80) }.getOrNull()
        Scheduler.scheduleDaily(this)
        Scheduler.rescheduleReminders(this)
        if (ModelManager.ready(this)) {
            wake.load(ModelManager.dir(this).path) { ok ->
                if (ok) { Bus.log("Wake model loaded"); resumeWake() } else status("Wake model failed to load. Use Talk now.")
            }
        } else status("Wake model not downloaded. Open the app.")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground(if (wake.running) "Say “Hey Kanna”" else "Ready")
        when (intent?.action) {
            ACTION_LISTEN -> main.post { onWake() }
            ACTION_STOP -> { prefs.enabled = false; stopSelf() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        main.removeCallbacks(periodicSync); main.removeCallbacks(syncSoon)
        wake.release()
        listener.destroy()
        speaker.shutdown()
        tone?.release()
        Bus.log("Kanna stopped")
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

    fun resumeWake() {
        busy = false
        if (holds > 0) return
        if (wake.loaded) {
            wake.start(prefs.phrases(), prefs.openWake)
            status("Say “Hey Kanna”")
        } else status("Ready. Tap Talk now.")
    }

    private fun onWake() {
        if (busy || holds > 0) return
        busy = true
        wake.stop()
        beep()
        main.postDelayed({ listenOnce() }, 350)
    }

    private var useVoskForCommands = false

    private fun listenOnce(onSilence: String = "I didn't catch that.") {
        status("Listening…")
        val got: (String?) -> Unit = { text ->
            if (text.isNullOrBlank()) {
                if (onSilence.isEmpty()) resumeWake() else speaker.speak(onSilence) { resumeWake() }
            } else handle(text)
        }
        if (useVoskForCommands && wake.loaded) { wake.transcribeOnce(got); return }
        listener.listen { text ->
            if (text.isNullOrBlank() && listener.lastError in setOf(3, 9) && wake.loaded) {
                // Android's recogniser couldn't get the mic from the background on this phone: use Kanna's own model.
                Bus.log("Switching to Kanna's offline transcription for commands (English only)")
                useVoskForCommands = true
                wake.transcribeOnce(got)
            } else got(text)
        }
    }

    private fun handle(text: String) {
        Bus.log("You: $text")
        // Sentences the rules can't place go to the PC brain first (only when it's reachable on home Wi-Fi).
        if (brain.configured() && actions.isUnclear(text)) {
            status("Thinking…")
            brain.understand(text) { canonical ->
                if (canonical != null && !canonical.equals(text, ignoreCase = true)) Bus.log("Understood as: $canonical")
                act(canonical ?: text)
            }
        } else act(text)
    }

    private fun act(text: String) {
        val r = try { actions.handle(text) } catch (e: Exception) {
            Bus.log("Error: ${e.message}"); Reply("Sorry, something went wrong with that.")
        }
        if (r.say.isNotBlank()) Bus.log("Kanna: ${r.say}")
        if (r.alarmsChanged) Scheduler.rescheduleReminders(this)
        Bus.changed()
        main.removeCallbacks(syncSoon); main.postDelayed(syncSoon, 90_000)
        when (val f = r.follow) {
            is Follow.RecordVoice -> speaker.speak(r.say) { recordVoice(f.entryId) }
            is Follow.PlayBrief -> playBrief(f.kind)
            is Follow.ListenAgain -> speaker.speak(r.say) { listenOnce() }
            is Follow.AskBrain -> askBrain(f.kind, f.text)
            is Follow.Silence, null -> speaker.speak(r.say) { resumeWake() }
        }
    }

    /** Questions that need thinking go to the PC brain; away from home, answer from the last saved plan and profile. */
    private fun askBrain(kind: String, text: String) {
        if (kind == "teach" && !brain.configured()) {
            brain.teachLater(text); speaker.speak("Got it. I'll remember that.") { resumeWake() }; return
        }
        status("Thinking…")
        speaker.speak("Let me think.")
        brain.ask(kind, text) { answer ->
            val say = answer ?: when (kind) {
                "teach" -> { brain.teachLater(text); "Got it. I'll pass that to my home brain when you're back." }
                "learned" -> brain.profileSummary() ?: "I learn on your home PC. Ask me again when you're home."
                "plan" -> brain.view()?.planSpoken?.takeIf { it.isNotBlank() }?.let { "From this morning's plan: $it" }
                    ?: "I can't reach the home PC. Your open items are in the morning brief."
                "now" -> brain.topReason()?.let { "From my last check: $it" } ?: "I can't reach the home PC right now."
                else -> "I need the home PC for that. Ask me again when you're home."
            }
            Bus.log("Kanna: $say")
            speaker.speak(say) { resumeWake() }
        }
    }

    private fun recordVoice(entryId: Long) {
        beep()
        status("Recording your voice…")
        main.postDelayed({
            val f = File(File(filesDir, "voice"), "r$entryId.wav")
            VoiceRecorder.record(f) { ok ->
                if (ok) {
                    db.entry(entryId)?.let { db.saveEntry(it.copy(audioPath = f.path)) }
                    Bus.log("Saved your voice for reminder $entryId")
                    speaker.speak("Saved in your voice.") { resumeWake() }
                } else speaker.speak("I didn't hear anything. The reminder is saved without your voice.") { resumeWake() }
                Bus.changed()
            }
        }, 450)
    }

    /** A brief asked for by voice plays right here (no second service needed). */
    private fun playBrief(kind: BriefKind) {
        val b = Briefs(db, prefs, prefs.userName)
        val items = if (kind == BriefKind.MORNING) b.morning(brain = brain.view()) else b.evening()
        Bus.changed()
        fun step(i: Int) {
            if (i >= items.size) {
                if (kind == BriefKind.EVENING) { beep(); listenOnce(onSilence = "") } else resumeWake()
                return
            }
            when (val it = items[i]) {
                is BriefItem.Say -> speaker.speak(it.text) { step(i + 1) }
                is BriefItem.Play -> speaker.play(it.path) { step(i + 1) }
            }
        }
        step(0)
    }

    private fun beep() { runCatching { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 150) } }

    // ---------- called by BriefService ----------

    fun hold() {
        holds++
        wake.stop()
        listener.cancel()
    }

    fun release(listenAfter: Boolean, firedReminderId: Long? = null) {
        holds = maxOf(0, holds - 1)
        if (firedReminderId != null) actions.lastFiredReminderId = firedReminderId
        if (holds > 0) return
        if (listenAfter) {
            busy = true
            main.postDelayed({ beep(); listenOnce(onSilence = "") }, 300)
        } else resumeWake()
    }
}
