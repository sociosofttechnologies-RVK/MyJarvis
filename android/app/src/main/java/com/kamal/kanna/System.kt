package com.kamal.kanna

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.kamal.kanna.core.Actions
import com.kamal.kanna.core.Entry
import com.kamal.kanna.core.BriefKind
import com.kamal.kanna.core.Kind
import java.time.LocalDate
import java.time.ZoneId

object Notifs {
    const val LISTEN_ID = 1
    const val BRIEF_ID = 2
    private const val CH_LISTEN = "listen"
    private const val CH_BRIEF = "brief"
    private const val CH_ALERT = "alert"

    fun channels(ctx: Context) {
        val nm = ctx.sys<NotificationManager>()
        nm.createNotificationChannel(NotificationChannel(CH_LISTEN, "Kanna listening", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_BRIEF, "Kanna speaking", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_ALERT, "Kanna alerts", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun openApp(ctx: Context, autostart: Boolean = false): PendingIntent =
        PendingIntent.getActivity(ctx, if (autostart) 11 else 10,
            Intent(ctx, MainActivity::class.java).putExtra("autostart", autostart).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun listening(ctx: Context, text: String): Notification {
        val talk = PendingIntent.getForegroundService(ctx, 20,
            Intent(ctx, KannaService::class.java).setAction(KannaService.ACTION_LISTEN), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(ctx, CH_LISTEN)
            .setSmallIcon(R.drawable.ic_kanna)
            .setContentTitle("Kanna")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openApp(ctx))
            .addAction(0, "Talk now", talk)
            .build()
    }

    fun speaking(ctx: Context, text: String): Notification =
        NotificationCompat.Builder(ctx, CH_BRIEF)
            .setSmallIcon(R.drawable.ic_kanna)
            .setContentTitle("Kanna")
            .setContentText(text)
            .setSilent(true)
            .setContentIntent(openApp(ctx))
            .build()

    /** Quiet mode: what Kanna would have said, as a silent notification. */
    fun quietText(ctx: Context, text: String, id: Int = 60) {
        Bus.log("(quiet) $text")
        val n = NotificationCompat.Builder(ctx, CH_BRIEF)
            .setSmallIcon(R.drawable.ic_kanna)
            .setContentTitle("Kanna")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(openApp(ctx))
            .build()
        runCatching { ctx.sys<NotificationManager>().notify(id, n) }
    }

    const val KEY_COMMENT = "comment"
    const val EXTRA_REMINDER = "reminder"
    fun reminderId(id: Long) = 3000 + (id % 1000).toInt()

    /** The reminder itself, with a box to type a comment and a Voice button to speak one. */
    fun reminder(ctx: Context, e: Entry, note: String? = null) {
        val id = reminderId(e.id)
        val reply = PendingIntent.getBroadcast(ctx, id,
            Intent(ctx, CommentReceiver::class.java).putExtra(EXTRA_REMINDER, e.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        val typeIt = NotificationCompat.Action.Builder(0, "Comment", reply)
            .addRemoteInput(RemoteInput.Builder(KEY_COMMENT).setLabel("Comment, or “remind me tomorrow at 10…”").build())
            .setAllowGeneratedReplies(false)
            .build()
        val voice = PendingIntent.getActivity(ctx, id,
            Intent(ctx, MainActivity::class.java).putExtra(EXTRA_REMINDER, e.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val text = note?.let { "${e.text}\n$it" } ?: e.text
        val n = NotificationCompat.Builder(ctx, CH_ALERT)
            .setSmallIcon(R.drawable.ic_kanna)
            .setContentTitle("Reminder")
            .setContentText(e.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setSilent(note != null)
            .setContentIntent(openApp(ctx))
            .addAction(typeIt)
            .addAction(0, "Voice", voice)
            .build()
        runCatching { ctx.sys<NotificationManager>().notify(id, n) }
    }

    fun alert(ctx: Context, id: Int, title: String, text: String, autostart: Boolean = false) {
        val n = NotificationCompat.Builder(ctx, CH_ALERT)
            .setSmallIcon(R.drawable.ic_kanna)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp(ctx, autostart))
            .build()
        runCatching { ctx.sys<NotificationManager>().notify(id, n) }
    }
}

object Scheduler {
    const val ACTION_MORNING = "com.kamal.kanna.MORNING"
    const val ACTION_EVENING = "com.kamal.kanna.EVENING"
    const val ACTION_REMINDER = "com.kamal.kanna.REMINDER"
    const val ACTION_TALK = "com.kamal.kanna.TALK"
    private const val REQ_MORNING = 1
    private const val REQ_EVENING = 2

    fun scheduleDaily(ctx: Context) {
        val p = Prefs(ctx)
        val (mh, mm) = p.hm(p.morning, 8, 30)
        val (eh, em) = p.hm(p.evening, 21, 0)
        set(ctx, REQ_MORNING, nextAt(mh, mm), ACTION_MORNING)
        set(ctx, REQ_EVENING, nextAt(eh, em), ACTION_EVENING)
    }

    /** Sets an exact alarm for every open reminder that has a time; cancels alarms for ones that are gone or done. */
    fun rescheduleReminders(ctx: Context) {
        val prefs = Prefs(ctx)
        val now = System.currentTimeMillis()
        val due = Db.get(ctx).openEntries().filter { it.kind == Kind.REMINDER && it.hasTime && (it.dueAt ?: 0) > now }
        val ids = due.map { it.id.toString() }.toSet()
        for (old in prefs.scheduledReminderIds - ids) cancel(ctx, reqFor(old.toLong()), ACTION_REMINDER)
        for (e in due) set(ctx, reqFor(e.id), e.dueAt!!, ACTION_REMINDER, e.id)
        prefs.scheduledReminderIds = ids
    }

    /** "Future me" self talks: one exact alarm each. */
    fun rescheduleTalks(ctx: Context) {
        val prefs = Prefs(ctx)
        val now = System.currentTimeMillis()
        val due = Db.get(ctx).clips("TALK").filter { !it.played && (it.playAt ?: 0) > now }
        val ids = due.map { it.id.toString() }.toSet()
        for (old in prefs.scheduledTalkIds - ids) cancel(ctx, 200_000 + (old.toLong() % 100_000).toInt(), ACTION_TALK)
        for (c in due) set(ctx, 200_000 + (c.id % 100_000).toInt(), c.playAt!!, ACTION_TALK, c.id)
        prefs.scheduledTalkIds = ids
    }

    fun retryLater(ctx: Context, action: String, id: Long, attempt: Int) {
        if (attempt >= 3) return
        val base = when (action) { ACTION_MORNING -> 500; ACTION_EVENING -> 510; else -> 600 + (id % 300).toInt() * 4 }
        set(ctx, base + attempt, System.currentTimeMillis() + 10 * 60_000L, action, id, attempt + 1)
    }

    private fun reqFor(id: Long) = 1000 + (id % 1_000_000).toInt()

    private fun nextAt(h: Int, m: Int): Long {
        val zone = ZoneId.systemDefault()
        var t = LocalDate.now(zone).atTime(h, m).atZone(zone)
        if (!t.toInstant().isAfter(java.time.Instant.now().plusSeconds(30))) t = t.plusDays(1)
        return t.toInstant().toEpochMilli()
    }

    private fun intent(ctx: Context, req: Int, action: String, id: Long = -1, attempt: Int = 0) =
        PendingIntent.getBroadcast(ctx, req,
            Intent(ctx, AlarmReceiver::class.java).setAction(action).putExtra("id", id).putExtra("attempt", attempt),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun set(ctx: Context, req: Int, at: Long, action: String, id: Long = -1, attempt: Int = 0) {
        val am = ctx.sys<AlarmManager>()
        val pi = intent(ctx, req, action, id, attempt)
        val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        try {
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    private fun cancel(ctx: Context, req: Int, action: String) {
        ctx.sys<AlarmManager>().cancel(intent(ctx, req, action))
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val attempt = i.getIntExtra("attempt", 0)
        when (i.action) {
            Scheduler.ACTION_MORNING -> { BriefService.brief(ctx, BriefKind.MORNING, attempt); if (attempt == 0) Scheduler.scheduleDaily(ctx) }
            Scheduler.ACTION_EVENING -> { BriefService.brief(ctx, BriefKind.EVENING, attempt); if (attempt == 0) Scheduler.scheduleDaily(ctx) }
            Scheduler.ACTION_REMINDER -> BriefService.reminder(ctx, i.getLongExtra("id", -1), attempt)
            Scheduler.ACTION_TALK -> BriefService.talk(ctx, i.getLongExtra("id", -1))
        }
    }
}

/** A comment typed on a reminder notification: becomes a note, a task or another reminder. */
class CommentReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val id = i.getLongExtra(Notifs.EXTRA_REMINDER, -1L)
        val text = RemoteInput.getResultsFromIntent(i)?.getCharSequence(Notifs.KEY_COMMENT)?.toString()?.trim()
        val db = Db.get(ctx)
        val e = db.entry(id)
        if (text.isNullOrEmpty() || e == null) { e?.let { Notifs.reminder(ctx, it) }; return }
        val r = runCatching { Actions(db).comment(id, text) }.getOrElse { com.kamal.kanna.core.Reply("Couldn't save that: ${it.message}") }
        Bus.log("You (comment): $text")
        Bus.log("Kanna: ${r.say}")
        if (r.alarmsChanged) Scheduler.rescheduleReminders(ctx)
        Bus.changed()
        // Show what happened, keep the box there for another comment.
        Notifs.reminder(ctx, db.entry(id) ?: e, "✓ ${r.say}")
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        Scheduler.scheduleDaily(ctx)
        Scheduler.rescheduleReminders(ctx)
        Scheduler.rescheduleTalks(ctx)
    }
}
