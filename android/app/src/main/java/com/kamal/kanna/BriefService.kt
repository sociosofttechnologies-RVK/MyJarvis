package com.kamal.kanna

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.kamal.kanna.core.BriefItem
import com.kamal.kanna.core.BriefKind
import com.kamal.kanna.core.Briefs
import kotlin.concurrent.thread

/** Speaks the morning brief, evening wrap and timed reminders out loud, without any tap. */
class BriefService : Service() {

    companion object {
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_REMINDER = "reminder"
        private const val EXTRA_ATTEMPT = "attempt"
        private const val EXTRA_TALK = "talk"

        fun talk(ctx: Context, id: Long) =
            launch(ctx, Intent(ctx, BriefService::class.java).putExtra(EXTRA_TALK, id))

        fun brief(ctx: Context, kind: BriefKind, attempt: Int) =
            launch(ctx, Intent(ctx, BriefService::class.java).putExtra(EXTRA_KIND, kind.name).putExtra(EXTRA_ATTEMPT, attempt))

        fun reminder(ctx: Context, id: Long, attempt: Int) =
            launch(ctx, Intent(ctx, BriefService::class.java).putExtra(EXTRA_REMINDER, id).putExtra(EXTRA_ATTEMPT, attempt))

        private fun launch(ctx: Context, i: Intent) {
            try {
                ContextCompat.startForegroundService(ctx, i)
            } catch (e: Exception) {
                // Android refused to start audio from the background: fall back to a notification.
                Bus.log("Could not start speaking: ${e.message}")
                Notifs.channels(ctx)
                Notifs.alert(ctx, 50, "Kanna", "Your brief or reminder is ready. Open Kanna and tap the mic.")
            }
        }
    }

    private class Job(val items: List<BriefItem>, val listenAfter: Boolean, val reminderId: Long?)

    private var speaker: Speaker? = null
    private var ready = false
    private val queue = ArrayDeque<Job>()
    private var playing = false
    private var focus: AudioFocusRequest? = null
    private var holding = false
    private var pendingBuilds = 0
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Notifs.channels(this)
        foreground()
        speaker = Speaker(this) { ok -> ready = true; if (!ok) Bus.log("No voice engine; briefs shown as notifications"); next() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        foreground()
        intent ?: return START_NOT_STICKY
        val attempt = intent.getIntExtra(EXTRA_ATTEMPT, 0)
        val am = sys<AudioManager>()
        val db = Db.get(this)
        val prefs = Prefs(this)

        val kindName = intent.getStringExtra(EXTRA_KIND)
        val reminderId = intent.getLongExtra(EXTRA_REMINDER, -1L)

        // On a call: try again in 10 minutes (up to 3 times).
        if (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION) {
            Bus.log("On a call, will retry in 10 minutes")
            if (kindName != null) Scheduler.retryLater(this, if (kindName == "MORNING") Scheduler.ACTION_MORNING else Scheduler.ACTION_EVENING, -1, attempt)
            else Scheduler.retryLater(this, Scheduler.ACTION_REMINDER, reminderId, attempt)
            finishIfIdle(); return START_NOT_STICKY
        }

        if (kindName != null) {
            val kind = BriefKind.valueOf(kindName)
            val client = BrainClient(this)
            pendingBuilds++
            // Morning: fetch tonight's plan from the PC first (a few seconds at most). Evening: send today's data after.
            thread(name = "brief-prep") {
                if (kind == BriefKind.MORNING && client.configured()) client.syncBlocking(8000)
                main.post {
                    pendingBuilds--
                    val briefs = Briefs(db, prefs, prefs.userName, slapOn = prefs.slapOn)
                    val items = if (kind == BriefKind.MORNING) briefs.morning(brain = client.view()) else briefs.evening()
                    BriefText.save(this, kind.name, items)
                    Bus.log("Playing ${kind.name.lowercase()} brief")
                    Bus.changed()
                    deliver(Job(items, listenAfter = kind == BriefKind.EVENING, reminderId = null))
                    if (kind == BriefKind.EVENING && client.configured()) client.syncAsync()
                }
            }
            return START_NOT_STICKY
        }
        val talkId = intent.getLongExtra(EXTRA_TALK, -1L)
        if (talkId > 0) {
            val c = db.clip(talkId)
            if (c == null || c.played) { finishIfIdle(); return START_NOT_STICKY }
            db.saveClip(c.copy(played = true))
            Bus.log("Future me: ${c.title}")
            deliver(Job(listOf(BriefItem.Say("${prefs.userName}, here's what you told yourself."), BriefItem.Play(c.path)),
                listenAfter = false, reminderId = null))
            return START_NOT_STICKY
        }
        val job = run {
            val e = db.entry(reminderId)
            if (e == null || !e.open) { finishIfIdle(); return START_NOT_STICKY }
            Bus.log("Reminder: ${e.text}")
            Notifs.reminder(this, e)
            val items = buildList {
                if (e.audioPath != null) { add(BriefItem.Say("Reminder, in your own words.")); add(BriefItem.Play(e.audioPath)) }
                else add(BriefItem.Say("Reminder: ${e.text}."))
                if (KannaService.instance != null) add(BriefItem.Say("Any comment?"))
            }
            Job(items, listenAfter = true, reminderId = e.id)
        }
        deliver(job)
        return START_NOT_STICKY
    }

    private fun deliver(job: Job) {
        // Quiet mode (manual, Silent, Do not disturb or quiet hours) and no earphones: show it instead.
        if (!QuietState.canSpeak(this)) {
            val text = job.items.filterIsInstance<BriefItem.Say>().joinToString(" ") { it.text }
            if (job.reminderId == null) Notifs.quietText(this, text, 51)  // reminders already have their own notification
            if (job.reminderId != null) KannaService.instance?.let { it.hold(); it.release(false, job.reminderId) }
            finishIfIdle(); return
        }

        queue.addLast(job)
        next()
    }

    private fun foreground() {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        ServiceCompat.startForeground(this, Notifs.BRIEF_ID, Notifs.speaking(this, "Kanna is speaking"), type)
    }

    private fun next() {
        if (!ready || playing) return
        val job = queue.removeFirstOrNull() ?: run { finishIfIdle(); return }
        playing = true
        if (!holding) { KannaService.instance?.hold(); holding = true }
        requestFocus()
        play(job, 0)
    }

    private fun play(job: Job, i: Int) {
        val sp = speaker ?: return
        if (i >= job.items.size) {
            playing = false
            abandonFocus()
            if (queue.isEmpty()) {
                holding = false
                KannaService.instance?.release(job.listenAfter, job.reminderId)
            }
            next()
            return
        }
        when (val item = job.items[i]) {
            is BriefItem.Say -> sp.speak(item.text) { play(job, i + 1) }
            is BriefItem.Play -> sp.play(item.path) { play(job, i + 1) }
            is BriefItem.Slap -> SlapPlayer.play(this, sp, item) { play(job, i + 1) }
        }
    }

    private fun requestFocus() {
        val am = sys<AudioManager>()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .build()
        focus = req
        am.requestAudioFocus(req)
    }

    private fun abandonFocus() {
        focus?.let { sys<AudioManager>().abandonAudioFocusRequest(it) }
        focus = null
    }

    private fun finishIfIdle() {
        if (playing || queue.isNotEmpty() || pendingBuilds > 0) return
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        abandonFocus()
        if (holding) KannaService.instance?.release(false)
        speaker?.shutdown()
        super.onDestroy()
    }
}
