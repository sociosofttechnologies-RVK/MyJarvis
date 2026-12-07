package com.kamal.kanna

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.kamal.kanna.core.BriefKind
import com.kamal.kanna.core.Clip
import com.kamal.kanna.core.Entry
import com.kamal.kanna.core.Kind
import com.kamal.kanna.core.Priority
import com.kamal.kanna.core.Status
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale

/**
 * Quick-reference screens (black, white, red). Day to day Kanna is voice-only;
 * these let you glance silently when others are around.
 */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var body: FrameLayout
    private lateinit var nav: LinearLayout
    private lateinit var livePanel: LinearLayout
    private lateinit var liveText: TextView
    private lateinit var liveTime: TextView
    private lateinit var fab: MicView
    private var talkStatus: TextView? = null
    private var tab = "today"
    private var talkTitle = ""
    private val talkTags = linkedSetOf<String>()
    private var talkFilter: String? = null
    private var player: MediaPlayer? = null
    private var reader: Speaker? = null
    private var lastMode = LiveMic.Mode.IDLE
    private var popupReminder = -1L
    private var resumed = false
    // Don't rebuild the screen while you're typing in a field; just update the live bits.
    private val refresh: () -> Unit = { if (currentFocus is EditText && LiveMic.mode == lastMode) updateLive() else render() }
    private val tick = object : Runnable {
        override fun run() { updateLive(); checkPopup(); body.postDelayed(this, 500) }
    }

    companion object {
        val BG = Color.BLACK
        val CARD = Color.parseColor("#141414")
        val LINE = Color.parseColor("#262626")
        val MUTED = Color.parseColor("#A3A3A3")
        val RED = Color.parseColor("#E11D2E")
        val RED_TEXT = Color.parseColor("#FF4D4D")
        val WHITE = Color.WHITE
        const val VOICE_BOX = 7
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Crash.install(this)
        prefs = Prefs(this)
        Notifs.channels(this)
        Scheduler.scheduleDaily(this)
        Scheduler.rescheduleReminders(this)
        Scheduler.rescheduleTalks(this)

        // Draw edge to edge, then pad by the status bar and navigation bar so nothing sits under them.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION") run { window.statusBarColor = Color.TRANSPARENT; window.navigationBarColor = CARD }
        window.decorView.setBackgroundColor(BG)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG) }
        val stage = FrameLayout(this)
        body = FrameLayout(this)
        stage.addView(body, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // Live panel: shows while Kanna listens, records, thinks or speaks
        liveText = tv("", 15f, WHITE, true)
        liveTime = tv("", 13f, MUTED)
        livePanel = row(12).apply {
            background = bg(CARD, 18, Color.parseColor("#333333")); setPadding(dp(16), dp(10), dp(88), dp(10))
            add(col(2).apply { add(liveText); add(liveTime) })
            addView(WaveView(this@MainActivity), LinearLayout.LayoutParams(0, dp(44), 1f))
            visibility = View.GONE
        }
        stage.addView(livePanel, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(dp(12), 0, dp(12), dp(14)) })

        // Mic button on every screen
        fab = MicView(this).apply { contentDescription = "Talk to Kanna"; setOnClickListener { micTap() } }
        stage.addView(fab, FrameLayout.LayoutParams(dp(96), dp(96), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(4), 0) })

        root.addView(stage, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(CARD) }
        root.addView(nav, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(root)

        WindowCompat.getInsetsController(window, root).apply { isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(0, ime.bottom - bars.bottom))
            nav.setPadding(dp(6), dp(6), dp(6), dp(10) + bars.bottom)
            nav.visibility = if (ime.bottom > 0) View.GONE else View.VISIBLE
            WindowInsetsCompat.CONSUMED
        }
        commentFromIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        commentFromIntent(intent)
    }

    /** Voice button on a reminder notification: open Kanna listening for your comment. */
    private fun commentFromIntent(i: Intent?) {
        val id = i?.getLongExtra(Notifs.EXTRA_REMINDER, -1L) ?: -1L
        if (id <= 0) return
        i?.removeExtra(Notifs.EXTRA_REMINDER)
        if (!has(Manifest.permission.RECORD_AUDIO)) { askPermissions(); return }
        tab = "today"
        if (prefs.voicePopup) { body.post { openVoiceBox(id) }; return }
        KannaService.start(this, KannaService.ACTION_COMMENT, reminderId = id)
    }

    override fun onResume() {
        super.onResume(); resumed = true; Bus.listen(refresh); render(); body.post(tick)
        BrainClient(this).let { if (it.configured() && System.currentTimeMillis() - prefs.lastSync > 15 * 60_000L) it.syncAsync() }
    }
    override fun onPause() { resumed = false; Bus.unlisten(refresh); body.removeCallbacks(tick); stopClip(); super.onPause() }
    override fun onDestroy() { reader?.shutdown(); super.onDestroy() }

    // ---------------------------------------------------------------- UI kit

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun bg(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat(); stroke?.let { setStroke(dp(1), it) }
    }

    private fun tv(text: String, size: Float = 15f, color: Int = WHITE, bold: Boolean = false) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setLineSpacing(0f, 1.15f)
    }

    private fun col(gap: Int = 10) = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE; dividerDrawable = GradientDrawable().apply { setSize(0, dp(gap)) } }
    private fun row(gap: Int = 10) = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE; dividerDrawable = GradientDrawable().apply { setSize(dp(gap), 0) } }

    private fun card(color: Int = CARD, radius: Int = 18, pad: Int = 14, gap: Int = 8, stroke: Int? = null) =
        col(gap).apply { background = bg(color, radius, stroke); setPadding(dp(pad), dp(pad), dp(pad), dp(pad)) }

    private fun LinearLayout.add(v: View, weight: Float = 0f): View {
        addView(v, if (orientation == LinearLayout.HORIZONTAL) LinearLayout.LayoutParams(if (weight > 0) 0 else WRAP_CONTENT, WRAP_CONTENT, weight)
        else LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)); return v
    }

    private fun pill(text: String, fill: Int, fg: Int) = tv(text, 13f, fg, true).apply {
        background = bg(fill, 999); setPadding(dp(12), dp(6), dp(12), dp(6))
    }

    private fun button(text: String, primary: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; textSize = 15f
        setTextColor(if (primary) WHITE else WHITE)
        background = bg(if (primary) RED else CARD, 14, if (primary) null else Color.parseColor("#333333"))
        minHeight = dp(48); stateListAnimator = null
        setOnClickListener { onClick() }
    }

    private fun toggleRow(label: String, on: Boolean, onClick: () -> Unit) = row().apply {
        setPadding(dp(2), dp(10), dp(2), dp(10))
        add(tv(label, 15f), 1f)
        add(tv(if (on) "On" else "Off", 15f, if (on) RED_TEXT else MUTED, on))
        setOnClickListener { onClick() }
        isClickable = true; contentDescription = "$label, ${if (on) "on" else "off"}"
    }

    private fun switch(on: Boolean, onClick: () -> Unit) = FrameLayout(this).apply {
        background = bg(if (on) WHITE else LINE, 999)
        val knob = View(this@MainActivity).apply { background = bg(if (on) BG else MUTED, 999) }
        addView(knob, FrameLayout.LayoutParams(dp(24), dp(24), if (on) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL).apply { setMargins(dp(3), 0, dp(3), 0) })
        layoutParams = LinearLayout.LayoutParams(dp(52), dp(30))
        contentDescription = if (on) "On" else "Off"
        setOnClickListener { onClick() }
    }

    private fun h1(text: String) = tv(text, 30f, WHITE, true)
    private fun h2(text: String) = tv(text, 16f, WHITE, true)

    private fun screen(build: LinearLayout.() -> Unit): View {
        val c = col(14).apply { setPadding(dp(20), dp(18), dp(20), dp(120)) }  // room for the mic button
        c.build()
        return ScrollView(this).apply { setBackgroundColor(BG); addView(c) }
    }

    // ---------------------------------------------------------------- navigation

    private fun render() {
        nav.removeAllViews()
        for ((id, label) in listOf("today" to "Today", "slap" to "Slap Me", "talk" to "Self talk", "quiet" to "Quiet", "setup" to "Setup")) {
            nav.add(tv(label, 13f, if (tab == id) WHITE else MUTED, tab == id).apply {
                gravity = Gravity.CENTER; minHeight = dp(44)
                if (tab == id) background = bg(LINE, 12)
                setOnClickListener { tab = id; render() }
            }, 1f)
        }
        val keepY = (body.getChildAt(0) as? ScrollView)?.takeIf { it.tag == tab }?.scrollY
        lastMode = LiveMic.mode
        talkStatus = null
        body.removeAllViews()
        body.addView(when (tab) {
            "slap" -> slapScreen(); "talk" -> talkScreen(); "quiet" -> quietScreen(); "setup" -> setupScreen(); else -> todayScreen()
        }.also { v -> v.tag = tab; if (keepY != null) v.post { (v as ScrollView).scrollTo(0, keepY) } })
        updateLive()
    }

    /** Live panel, mic button and timers. Cheap; runs twice a second. */
    private fun updateLive() {
        if (LiveMic.mode != LiveMic.Mode.IDLE && KannaService.instance == null) LiveMic.set(LiveMic.Mode.IDLE)
        val active = LiveMic.mode != LiveMic.Mode.IDLE
        val onTalk = tab == "talk"
        fab.visibility = if (onTalk) View.GONE else View.VISIBLE
        livePanel.visibility = if (active && !onTalk) View.VISIBLE else View.GONE
        liveText.text = LiveMic.label()
        val heard = LiveMic.heard
        liveTime.text = when {
            LiveMic.micOpen && LiveMic.what == "confirm" -> "say yes to save, no to drop, or say it again"
            LiveMic.micOpen && heard.isNotEmpty() -> "“…${heard.takeLast(70)}”\nsay “done” or tap the mic when finished"
            LiveMic.micOpen -> "${LiveMic.elapsed()} · tap the mic to stop"
            LiveMic.mode == LiveMic.Mode.SPEAKING -> "tap the mic to skip"
            else -> ""
        }
        talkStatus?.text = talkLine()
    }

    private fun micTap(selfTalk: Boolean = false) {
        if (LiveMic.mode != LiveMic.Mode.IDLE) { KannaService.start(this, KannaService.ACTION_TAP_STOP); return }
        if (!has(Manifest.permission.RECORD_AUDIO)) { askPermissions(); return }
        if (!selfTalk && prefs.voicePopup) { openVoiceBox(-1L); return }
        val ok = if (selfTalk) KannaService.start(this, KannaService.ACTION_SELFTALK, talkTitle, tags = talkTags.joinToString(","))
            .also { if (it) { talkTitle = ""; talkTags.clear() } }
        else KannaService.start(this, KannaService.ACTION_LISTEN)
        if (!ok) askPermissions()
    }

    /** Kanna asked for Google's voice box (its own listener failed, or Voice input is set to it). */
    private fun checkPopup() {
        if (!resumed) return
        val id = VoicePopup.take() ?: return
        openVoiceBox(id)
    }

    /** Google's voice box: you tap the mic, it listens, and the words go to Kanna as if heard directly. */
    private fun openVoiceBox(reminderId: Long) {
        popupReminder = reminderId
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.language)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, !prefs.onlineSpeech)
            putExtra(RecognizerIntent.EXTRA_PROMPT, if (reminderId > 0) "Your comment" else "Talk to Kanna")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        try {
            @Suppress("DEPRECATION") startActivityForResult(i, VOICE_BOX)
        } catch (e: Exception) {
            prefs.voicePopup = false
            Bus.log("Google's voice box isn't available on this phone (${e.javaClass.simpleName}). Install or update the Google app.")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != VOICE_BOX) return
        val text = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
        if (resultCode != RESULT_OK || text.isNullOrEmpty()) { Bus.log("Voice box: nothing heard"); return }
        KannaService.start(this, KannaService.ACTION_TEXT, title = text, reminderId = popupReminder.takeIf { it > 0 })
        popupReminder = -1L
    }

    // ---------------------------------------------------------------- Today

    private fun todayScreen(): View = screen {
        val db = Db.get(this@MainActivity)
        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis()
        val today = LocalDate.now(zone)
        val dayStart = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEnd = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val projects = db.projects().associateBy { it.id }
        val open = db.openEntries().filter { e -> projects[e.projectId]?.let { !it.parked && it.status != Status.DONE } ?: true }
        val quiet = QuietState.isQuiet(this@MainActivity)

        add(row().apply {
            val active = LiveMic.mode != LiveMic.Mode.IDLE
            add(pill((if (active) "● " else "") + LiveMic.label(), if (LiveMic.micOpen) RED else CARD, if (active) WHITE else MUTED).apply {
                setOnClickListener { micTap() }
            }, 1f)
            add(pill(if (quiet) "Quiet" else "Speaking", if (quiet) RED else CARD, WHITE).apply {
                setOnClickListener { prefs.quietManual = !prefs.quietManual; render() }
                contentDescription = "Quiet mode ${if (quiet) "on" else "off"}, tap to change"
            })
        })

        val hour = java.time.LocalTime.now().hour
        add(col(2).apply {
            add(tv(SimpleDateFormat("EEEE, d MMMM", Locale.ENGLISH).format(Date()), 14f, MUTED))
            add(h1(when { hour < 12 -> "Good morning"; hour < 17 -> "Good afternoon"; else -> "Good evening" } + ", ${prefs.userName}"))
        })

        // Plan: the PC brain's plan for today, else Kanna's own top three
        add(card(gap = 12).apply {
            val view = BrainClient(this@MainActivity).view()
            val fresh = view?.takeIf { it.planDate == today.toString() && it.planSpoken.isNotBlank() }
            add(row().apply { add(h2("Plan for today"), 1f); add(tv(if (fresh != null) "from your PC" else "by priority", 12f, MUTED)) })
            if (fresh != null) add(tv(fresh.planSpoken, 15f))
            else {
                val ranked = open.filter { it.kind in setOf(Kind.TASK, Kind.REMINDER, Kind.BLOCKER) }.sortedWith(
                    compareBy<Entry>({ if ((it.dueAt ?: Long.MAX_VALUE) < dayEnd) 0 else 1 },
                        { minOf(it.priority.ordinal, projects[it.projectId]?.priority?.ordinal ?: 1) },
                        { it.dueAt ?: Long.MAX_VALUE })).take(3)
                if (ranked.isEmpty()) add(tv("Nothing open. Tap the mic and say what you want to add.", 14f, MUTED))
                ranked.forEachIndexed { i, e ->
                    add(row(12).apply {
                        addView(tv("${i + 1}", 13f, WHITE, true).apply {
                            gravity = Gravity.CENTER; background = bg(if (i == 0) RED else LINE, 8)
                            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
                        })
                        add(col(2).apply {
                            add(tv(e.text, 15f, WHITE, true))
                            val (why, warn) = reason(e, dayStart, dayEnd)
                            add(tv(listOfNotNull(projects[e.projectId]?.name, why).joinToString(" · "), 13f, if (warn) RED_TEXT else MUTED))
                        }, 1f)
                    })
                }
            }
        })

        val missed = open.filter { it.kind == Kind.REMINDER && it.dueAt != null && it.dueAt < dayEnd && (!it.hasTime || it.dueAt <= now) && (it.dueAt < dayStart || it.missedCount > 0 || hour >= 20) }
        if (missed.isNotEmpty()) add(card(Color.parseColor("#2A0A0C"), 18, 14, 4, Color.parseColor("#7A1219")).apply {
            add(tv("Missed: " + missed.joinToString(", ") { it.text }, 15f, WHITE, true))
            add(tv(if (prefs.slapOn) "Slap Me will play your own voice" else "Say “done” or “remind me again in an hour”", 13f, Color.parseColor("#FFB3B3")))
        })

        add(row().apply {
            val rem = open.filter { it.kind == Kind.REMINDER && it.dueAt != null && it.dueAt in dayStart until dayEnd }
            val blocked = open.filter { it.kind == Kind.BLOCKER }
            add(card(radius = 16, pad = 12, gap = 2).apply {
                add(tv("Reminders today", 12f, MUTED))
                add(tv(rem.firstOrNull()?.text ?: "None", 15f, WHITE, true))
                add(tv(rem.firstOrNull()?.let { r -> if (r.hasTime) SimpleDateFormat("h:mm a", Locale.ENGLISH).format(Date(r.dueAt!!)) else "in the brief" }
                    ?.let { if (rem.size > 1) "$it · +${rem.size - 1} more" else it } ?: "", 13f, MUTED))
            }, 1f)
            add(card(radius = 16, pad = 12, gap = 2).apply {
                add(tv("Blocked", 12f, MUTED))
                add(tv(blocked.firstOrNull()?.let { projects[it.projectId]?.name ?: "Inbox" } ?: "Nothing", 15f, WHITE, true))
                add(tv(blocked.firstOrNull()?.text ?: "", 13f, MUTED))
            }, 1f)
        })

        add(col(8).apply {
            add(h2("Projects"))
            val ps = db.projects().filter { it.status != Status.DONE }.sortedWith(compareBy({ it.parked }, { it.priority.ordinal }, { it.name }))
            if (ps.isEmpty()) add(tv("Tap the mic and say “create project Malari under Work”.", 14f, MUTED))
            for (p in ps) add(row().apply {
                background = bg(CARD, 14); setPadding(dp(14), dp(10), dp(14), dp(10))
                val (label, fill, fg) = when (p.priority) {
                    Priority.HIGH -> Triple("HIGH", RED, WHITE); Priority.MEDIUM -> Triple("MED", LINE, Color.parseColor("#E5E5E5")); Priority.LOW -> Triple("LOW", Color.parseColor("#1F1F1F"), MUTED)
                }
                add(tv(label, 11f, fg, true).apply { background = bg(fill, 6); setPadding(dp(7), dp(3), dp(7), dp(3)) })
                add(tv(p.name, 15f), 1f)
                val st = if (p.parked) "Parked" else when (p.status) { Status.ON_TRACK -> "On track"; Status.AT_RISK -> "At risk"; Status.BLOCKED -> "Blocked"; Status.DONE -> "Done" }
                add(tv(st, 13f, if (p.status == Status.AT_RISK || p.status == Status.BLOCKED) RED_TEXT else MUTED))
            })
        })

        add(button("Read brief") { tab = "quiet"; render() })
    }

    private fun reason(e: Entry, dayStart: Long, dayEnd: Long): Pair<String?, Boolean> {
        val due = e.dueAt
        return when {
            e.missedCount >= 2 -> "slipped ${e.missedCount} times" to true
            e.kind == Kind.BLOCKER -> "blocking, ${((System.currentTimeMillis() - e.created) / 86_400_000L)} days" to false
            due != null && due < dayStart -> "overdue ${((dayStart - due) / 86_400_000L) + 1} days" to true
            due != null && due < dayEnd -> "due today" to false
            e.priority == Priority.HIGH -> "high priority" to false
            else -> null to false
        }
    }

    // ---------------------------------------------------------------- Slap Me

    private fun slapScreen(): View = screen {
        val db = Db.get(this@MainActivity)
        val projects = db.projects().associateBy { it.id }
        add(card(RED, 20, 16, 8).apply {
            add(row().apply { add(h1("Slap Me mode"), 1f); addView(switch(prefs.slapOn) { prefs.slapOn = !prefs.slapOn; render() }) })
            add(tv("When you keep letting something slide, Kanna stops talking and plays your own voice instead.", 14f))
        })
        add(col(8).apply {
            val clips = db.clips("SLAP")
            add(row().apply { add(h2("Your slap clips"), 1f); add(tv("${clips.size} recorded", 12f, MUTED)) })
            for (c in clips.reversed()) add(clipRow(c, when {
                c.projectId != null -> "${projects[c.projectId]?.name ?: "A project"} only"
                c.stream != null -> "${c.stream} stream"
                else -> "for anything that slips"
            }))
            add(row().apply {
                background = bg(BG, 14, Color.parseColor("#525252")); setPadding(dp(12), dp(12), dp(12), dp(12))
                add(tv("Tap the mic and say “record a slap for Malari” (or for Personal, or just “record a slap”)", 13f, Color.parseColor("#E5E5E5")), 1f)
            })
        })
        add(col(0).apply {
            add(h2("Slap me when"))
            for (t in listOf("A task slips 2 times", "A reminder is missed", "High priority goes overdue", "I ignore the same nudge 3 times"))
                add(row().apply { setPadding(dp(2), dp(8), dp(2), dp(8)); add(tv(t, 14f), 1f); add(tv(if (prefs.slapOn) "On" else "Off", 14f, if (prefs.slapOn) RED_TEXT else MUTED, true)) })
            add(tv("At most 2 slaps a brief, once per item a day.", 12f, MUTED))
        })
        add(col(8).apply {
            add(h2("How hard"))
            add(row(8).apply {
                for ((id, label) in listOf("gentle" to "Gentle", "firm" to "Firm", "slap" to "Slap")) {
                    val sel = prefs.slapLevel == id
                    add(Button(this@MainActivity).apply {
                        text = label; isAllCaps = false; textSize = 14f; minHeight = dp(44); stateListAnimator = null
                        setTextColor(if (sel) BG else MUTED); background = bg(if (sel) WHITE else CARD, 12, if (sel) null else Color.parseColor("#333333"))
                        setOnClickListener { prefs.slapLevel = id; render() }
                    }, 1f)
                }
            })
            add(tv("Gentle: normal volume. Firm: at least 70%. Slap: full volume, played twice. Never on calls or in Quiet mode.", 12f, MUTED))
        })
    }

    private fun chip(text: String, on: Boolean, onClick: () -> Unit) = tv(text, 13f, if (on) BG else WHITE, on).apply {
        background = bg(if (on) WHITE else CARD, 999, if (on) null else Color.parseColor("#333333"))
        setPadding(dp(14), dp(8), dp(14), dp(8)); setOnClickListener { onClick() }
        contentDescription = "$text, ${if (on) "selected" else "not selected"}"
    }

    /** A single scrolling line of chips. */
    private fun chipStrip(chips: List<View>) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        addView(row(8).apply { chips.forEach { addView(it) } })
    }

    private fun clipRow(c: Clip, sub: String, name: String = c.title.substringAfter("· ", c.title), onRename: (() -> Unit)? = null) = row(12).apply {
        background = bg(CARD, 14); setPadding(dp(12), dp(8), dp(12), dp(8))
        addView(tv("▶", 15f, BG, true).apply {
            gravity = Gravity.CENTER; background = bg(WHITE, 999); layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            contentDescription = "Play ${c.title}"; setOnClickListener { playClip(c.path) }
        })
        add(col(2).apply {
            add(tv(name, 15f, WHITE, true)); add(tv(sub, 12f, if (sub.contains("Future me, plays")) RED_TEXT else MUTED))
            if (c.tags.isNotEmpty()) add(row(6).apply {
                c.tags.forEach { addView(tv(it, 11f, RED_TEXT, true).apply { background = bg(BG, 999, RED); setPadding(dp(8), dp(2), dp(8), dp(2)) }) }
            })
            if (onRename != null) { setOnClickListener { onRename() }; contentDescription = "Rename $name" }
        }, 1f)
        add(tv("✕", 15f, MUTED).apply {
            setPadding(dp(10), dp(10), dp(4), dp(10)); contentDescription = "Delete ${c.title}"
            setOnClickListener { Db.get(this@MainActivity).deleteClip(c.id); Scheduler.rescheduleTalks(this@MainActivity); render() }
        })
    }

    private fun playClip(path: String) {
        stopClip()
        if (!QuietState.canSpeak(this)) { Bus.log("Quiet mode: connect earphones to play"); }
        player = runCatching { MediaPlayer().apply { setDataSource(path); setOnCompletionListener { stopClip() }; prepare(); start() } }.getOrNull()
    }

    private fun stopClip() { player?.let { runCatching { it.release() } }; player = null }

    // ---------------------------------------------------------------- Self talk

    private fun talkScreen(): View = screen {
        add(col(4).apply { add(h1("Self talk")); add(tv("Talk to yourself. Hear yourself back.", 14f, MUTED)) })
        val recording = LiveMic.mode == LiveMic.Mode.RECORDING && LiveMic.what == "talk"
        add(card(gap = 14).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            if (!recording) add(EditText(this@MainActivity).apply {
                hint = "Title for this talk (optional)"; setHintTextColor(MUTED); setTextColor(WHITE); textSize = 16f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES; isSingleLine = true
                background = bg(BG, 12, Color.parseColor("#333333")); setPadding(dp(14), dp(12), dp(14), dp(12))
                setText(talkTitle); setSelection(talkTitle.length)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(e: Editable?) { talkTitle = e?.toString() ?: "" }
                })
            })
            if (!recording) {
                val all = (prefs.talkTags + talkTags).distinctBy { it.lowercase() }
                add(chipStrip(all.map { t -> chip(t, t in talkTags) { if (!talkTags.remove(t)) talkTags.add(t); render() } } +
                    chip("+ Tag", false) { askTag { t -> talkTags.add(t); render() } }))
            }
            addView(MicView(this@MainActivity).apply {
                contentDescription = if (recording) "Stop recording" else "Start self talk"
                setOnClickListener { currentFocus?.clearFocus(); micTap(selfTalk = true) }
            }, LinearLayout.LayoutParams(dp(190), dp(190)).apply { gravity = Gravity.CENTER_HORIZONTAL })
            talkStatus = tv(talkLine(), 14f, if (recording) WHITE else MUTED, recording).apply { gravity = Gravity.CENTER }
            add(talkStatus!!)
            addView(WaveView(this@MainActivity), LinearLayout.LayoutParams(MATCH_PARENT, dp(56)))
        })
        add(col(6).apply {
            add(h2("Play it back"))
            add(tv("Mirror: plays straight back when you stop", 14f))
            add(tv("Journal: every talk is kept below", 14f))
            add(tv("Future me: tap the mic on Today and say “talk to me tomorrow at 7”", 14f))
        })
        add(col(8).apply {
            add(row().apply { add(h2("Your talks"), 1f); add(tv("tap a name to edit", 12f, MUTED)) })
            val everything = Db.get(this@MainActivity).clips("TALK").reversed()
            val used = everything.flatMap { it.tags }.distinctBy { it.lowercase() }
            if (talkFilter != null && used.none { it.equals(talkFilter, true) }) talkFilter = null
            if (used.isNotEmpty()) add(chipStrip(listOf(chip("All", talkFilter == null) { talkFilter = null; render() }) +
                used.map { t -> chip(t, t.equals(talkFilter, true)) { talkFilter = t; render() } }))
            val talks = talkFilter?.let { f -> everything.filter { c -> c.tags.any { it.equals(f, true) } } } ?: everything
            if (talks.isEmpty()) add(tv("No talks yet.", 14f, MUTED))
            val f = SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH)
            for (c in talks) {
                val kind = when {
                    c.playAt != null && !c.played -> "Future me, plays ${f.format(Date(c.playAt))}"
                    c.playAt != null -> "Future me · played"
                    else -> "Journal"
                }
                val custom = !c.title.startsWith("Talk · ")
                add(clipRow(c, if (custom) "${f.format(Date(c.created))} · $kind" else kind,
                    name = if (custom) c.title else c.title.removePrefix("Talk · ")) { editTalk(c) })
            }
        })
        add(tv("Stays on your phone; never sent to the PC brain.", 12f, MUTED))
    }

    private fun talkLine(): String = when {
        LiveMic.mode == LiveMic.Mode.RECORDING && LiveMic.what == "talk" -> "Recording · ${LiveMic.elapsed()}\nPause a few seconds, or tap to stop"
        LiveMic.mode == LiveMic.Mode.SPEAKING -> "Playing it back · tap to skip"
        LiveMic.mode != LiveMic.Mode.IDLE -> LiveMic.label()
        else -> "Tap the mic and start talking. Kanna stays silent."
    }

    /** Edit a talk's title and tags. */
    private fun editTalk(c: Clip) {
        val title = EditText(this).apply {
            setText(if (c.title.startsWith("Talk · ")) "" else c.title); hint = "Title"; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val chosen = linkedSetOf<String>().apply { addAll(c.tags) }
        val strip = FrameLayout(this)
        fun drawChips() {
            strip.removeAllViews()
            val all = (prefs.talkTags + chosen).distinctBy { it.lowercase() }
            strip.addView(chipStrip(all.map { t -> chip(t, t in chosen) { if (!chosen.remove(t)) chosen.add(t); drawChips() } } +
                chip("+ Tag", false) { askTag { t -> chosen.add(t); drawChips() } }))
        }
        drawChips()
        AlertDialog.Builder(this)
            .setTitle("Edit talk")
            .setView(col(12).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(title); addView(strip) })
            .setPositiveButton("Save") { _, _ ->
                val t = title.text.toString().trim()
                val name = t.ifBlank { "Talk · " + SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH).format(Date(c.created)) }
                Db.get(this).saveClip(c.copy(title = name, tags = chosen.toList())); render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Ask for a new tag name; it's kept for next time. */
    private fun askTag(done: (String) -> Unit) {
        val input = EditText(this).apply { hint = "New tag, e.g. Malari"; isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS }
        AlertDialog.Builder(this)
            .setTitle("Add tag")
            .setView(FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input) })
            .setPositiveButton("Add") { _, _ ->
                val t = input.text.toString().trim().replace(",", " ").take(24)
                if (t.isNotEmpty()) { prefs.talkTags = prefs.talkTags + t; done(t) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------------------------------------------------------------- Quiet

    private fun quietScreen(): View = screen {
        if (reader == null) reader = Speaker(this@MainActivity)  // warm up the voice so the first tap speaks
        val quiet = QuietState.isQuiet(this@MainActivity)
        add(row().apply {
            add(col(4).apply { add(h1("Quiet mode")); add(tv(if (quiet) "On: Kanna shows instead of speaking" else "Off: Kanna speaks", 14f, MUTED)) }, 1f)
            addView(switch(prefs.quietManual) { prefs.quietManual = !prefs.quietManual; render() })
        })
        add(card(WHITE, 20, 16, 8).apply {
            val kind = when (prefs.lastBriefKind) { "MORNING" -> "Morning brief"; "EVENING" -> "Evening wrap"; else -> "Latest brief" }
            add(row().apply {
                add(tv(kind, 16f, BG, true), 1f)
                if (prefs.lastBriefAt > 0) add(tv(SimpleDateFormat("EEE h:mm a", Locale.ENGLISH).format(Date(prefs.lastBriefAt)), 12f, Color.parseColor("#525252")))
            })
            val lines = prefs.lastBrief.lines().filter { it.isNotBlank() }
            if (lines.isEmpty()) add(tv("No brief yet today. It appears here at 8:30 am and 9 pm.", 14f, Color.parseColor("#525252")))
            for (l in lines) add(tv(l, 14f, if (l.startsWith("Missed") || l.contains("slipped") || l.contains("was missed")) Color.parseColor("#B91C1C") else BG))
        })
        add(row().apply {
            add(button("Play in earphones") {
                if (!QuietState.earphones(this@MainActivity)) Bus.log("Connect earphones first")
                else reader?.speak(prefs.lastBrief.replace("\n", " "))
            }, 1f)
            add(button("Morning brief") { BriefService.brief(this@MainActivity, BriefKind.MORNING, 0) }, 1f)
        })
        add(col(0).apply {
            add(h2("Go quiet automatically"))
            add(toggleRow("Phone on Silent or Do not disturb", prefs.quietOnSilent) { prefs.quietOnSilent = !prefs.quietOnSilent; render() })
            add(toggleRow("Speak only through earphones when quiet", prefs.earphonesOnly) { prefs.earphonesOnly = !prefs.earphonesOnly; render() })
            add(toggleRow("Quiet hours ${prefs.quietStart} – ${prefs.quietEnd}", prefs.quietHours) { prefs.quietHours = !prefs.quietHours; render() })
        })
        add(tv("You can still tap the mic and whisper. Answers appear as silent notifications.", 13f, MUTED))
    }

    // ---------------------------------------------------------------- Setup

    @SuppressLint("SetTextI18n")
    private fun setupScreen(): View = screen {
        fun field(label: String, value: String): EditText {
            add(tv(label, 13f, MUTED))
            return EditText(this@MainActivity).apply { setText(value); inputType = InputType.TYPE_CLASS_TEXT; textSize = 16f; setTextColor(WHITE) }.also { add(it) }
        }
        add(h1("Setup"))
        add(tv(if (has(Manifest.permission.RECORD_AUDIO)) "Ready. Open Kanna and tap the mic to talk." else "Microphone permission needed.", 14f, MUTED))
        add(button("1. Allow microphone and notifications") { askPermissions() })
        add(button("2. Let briefs and reminders play on time") { batteryExemption() })
        add(tv("On Realme, also set Battery to No restrictions in the phone's app settings, so the 8:30 brief isn't blocked.", 13f, MUTED))
        add(button("3. Check offline speech packs") {
            runCatching { startActivity(Intent("com.google.android.settings.VOICE_INPUT_SETTINGS")) }
                .onFailure { runCatching { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) } }
        })
        add(h2("Voice input"))
        add(toggleRow("Confirm before saving", prefs.confirmSaves) { prefs.confirmSaves = !prefs.confirmSaves; render() })
        add(tv(if (prefs.confirmSaves) "Kanna reads back what it understood (project, task or note, date) and saves only when you say yes. Say no to drop it, or just say it again to replace it."
            else "Kanna saves straight away; say “undo” to take it back.", 13f, MUTED))
        add(toggleRow("Accurate speech (online)", prefs.onlineSpeech) { prefs.onlineSpeech = !prefs.onlineSpeech; render() })
        add(tv(if (prefs.onlineSpeech) "Uses Google's online speech-to-text when you have internet, offline when you don't. Only the audio of what you say to Kanna goes to Google; your projects and notes stay on the phone and PC."
            else "Offline only: audio never leaves the phone, but recognition is weaker.", 13f, MUTED))
        add(toggleRow("Use Google's voice box", prefs.voicePopup) { prefs.voicePopup = !prefs.voicePopup; render() })
        add(tv(if (prefs.voicePopup) "Tap the mic → Google's box opens → speak → Kanna acts on it. Turn off to try Kanna's own listener again."
            else "Kanna's own listener: tap the mic and speak; it waits up to 8 seconds for you to start. If it fails, Kanna tells you why and you can just tap again.", 13f, MUTED))

        add(h2("Settings"))
        val name = field("Your name", prefs.userName)
        val morning = field("Morning brief time (24h)", prefs.morning)
        val evening = field("Evening wrap time (24h)", prefs.evening)
        val qs = field("Quiet hours start (24h)", prefs.quietStart)
        val qe = field("Quiet hours end (24h)", prefs.quietEnd)
        val lang = field("Speech language: en-IN or ta-IN", prefs.language)
        val brainAddr = field("PC brain address (e.g. 192.168.1.10:8765)", prefs.brainAddress)
        val brainKey = field("Brain key", prefs.brainKey)
        add(button("Save settings", primary = true) {
            prefs.userName = name.text.toString().trim().ifBlank { "Kamal" }
            prefs.morning = morning.text.toString().trim(); prefs.evening = evening.text.toString().trim()
            prefs.quietStart = qs.text.toString().trim(); prefs.quietEnd = qe.text.toString().trim()
            prefs.language = lang.text.toString().trim().ifBlank { "en-IN" }
            prefs.brainAddress = brainAddr.text.toString().trim(); prefs.brainKey = brainKey.text.toString().trim().uppercase()
            Scheduler.scheduleDaily(this@MainActivity)
            Bus.log("Settings saved")
        })

        add(h2("PC brain"))
        val client = BrainClient(this@MainActivity)
        add(tv(if (!client.configured()) "Not set up yet." else buildString {
            append(if (prefs.lastSync > 0) "Last sync: ${SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH).format(Date(prefs.lastSync))}" else "Not synced yet.")
            client.profileSummary()?.let { append("\n\nWhat Kanna has learned: $it") }
        }, 14f, MUTED))
        add(row().apply {
            add(button("Test connection") { if (!client.configured()) Bus.log("Enter the PC brain address and key, then Save.") else client.health { Bus.log(it ?: "Can't reach the PC brain. Same Wi-Fi? Is the Kanna Brain window open?") } }, 1f)
            add(button("Sync now") { client.syncAsync { ok -> Bus.log(if (ok) "Sync done" else "Sync failed: PC brain not reachable") } }, 1f)
        })

        Crash.last()?.let { report ->
            add(h2("Last problem"))
            add(tv(report.lineSequence().take(12).joinToString("\n"), 11f, RED_TEXT).apply { typeface = Typeface.MONOSPACE })
            add(row().apply {
                add(button("Copy for Claude") {
                    sys<android.content.ClipboardManager>().setPrimaryClip(android.content.ClipData.newPlainText("Kanna crash", report))
                    Bus.log("Problem report copied")
                }, 1f)
                add(button("Clear") { Crash.clear(); render() }, 1f)
            })
        }
        add(h2("What Kanna heard and said"))
        add(tv(Bus.logs().take(40).joinToString("\n"), 12f, MUTED).apply { typeface = Typeface.MONOSPACE })
    }

    // ---------------------------------------------------------------- actions

    private fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun askPermissions() {
        val need = buildList {
            if (!has(Manifest.permission.RECORD_AUDIO)) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1) else Bus.log("Permissions already granted")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        render()
    }

    @SuppressLint("BatteryLife")
    private fun batteryExemption() {
        val pm = sys<PowerManager>()
        if (pm.isIgnoringBatteryOptimizations(packageName)) { Bus.log("Already allowed to run in the background"); return }
        runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
    }
}
