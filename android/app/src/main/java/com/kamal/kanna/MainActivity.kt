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
import com.kamal.kanna.core.Edits
import com.kamal.kanna.core.Entry
import com.kamal.kanna.core.Flag
import com.kamal.kanna.core.Journal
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
    private lateinit var askPanel: LinearLayout
    private var askShown = -1
    // Journal screen state
    private var jCat: String? = null
    private var jSub: Long? = null
    private var jDay: LocalDate = LocalDate.now()
    private var jQuery = ""
    private var jTalks = false
    private var showOpen = false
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

        // Yes / No (or pick-one) buttons while Kanna waits for your answer, on every screen
        askPanel = col(10).apply {
            background = bg(CARD, 18, RED); setPadding(dp(16), dp(14), dp(16), dp(14)); visibility = View.GONE
        }
        stage.addView(askPanel, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(dp(12), 0, dp(12), dp(112)) })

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
        for ((id, label) in listOf("today" to "Today", "slap" to "Slap Me", "journal" to "Journal", "quiet" to "Quiet", "setup" to "Setup")) {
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
            "slap" -> slapScreen(); "talk" -> talkScreen(); "journal" -> journalScreen(); "quiet" -> quietScreen(); "setup" -> setupScreen(); else -> todayScreen()
        }.also { v -> v.tag = tab; if (keepY != null) v.post { (v as ScrollView).scrollTo(0, keepY) } })
        updateLive()
    }

    /** Live panel, mic button and timers. Cheap; runs twice a second. */
    private fun updateLive() {
        if (LiveMic.mode != LiveMic.Mode.IDLE && KannaService.instance == null) LiveMic.set(LiveMic.Mode.IDLE)
        val active = LiveMic.mode != LiveMic.Mode.IDLE
        val onTalk = tab == "talk"
        updateAsk()
        fab.visibility = if (onTalk) View.GONE else View.VISIBLE
        livePanel.visibility = if (active && !onTalk) View.VISIBLE else View.GONE
        liveText.text = LiveMic.label()
        val heard = LiveMic.heard
        liveTime.text = when {
            LiveMic.micOpen && LiveMic.what == "confirm" -> "say yes to save, no to drop, or say it again"
            LiveMic.micOpen && heard.isNotEmpty() -> "“…${heard.takeLast(70)}”\npause ${prefs.pauseSec} s or tap the mic when finished"
            LiveMic.micOpen && LiveMic.what == "journal" -> "${LiveMic.elapsed()} · pause ${prefs.pauseSec} s or tap the mic to finish"
            LiveMic.micOpen -> "${LiveMic.elapsed()} · tap the mic to stop"
            LiveMic.mode == LiveMic.Mode.SPEAKING -> "tap the mic to skip"
            else -> ""
        }
        talkStatus?.text = talkLine()
    }

    private fun micTap(selfTalk: Boolean = false) {
        if (LiveMic.mode != LiveMic.Mode.IDLE) { KannaService.start(this, KannaService.ACTION_TAP_STOP); return }
        if (!has(Manifest.permission.RECORD_AUDIO)) { askPermissions(); return }
        if (!selfTalk && tab == "journal") {
            if (!KannaService.start(this, KannaService.ACTION_JOURNAL, sub = jSub)) askPermissions()
            return
        }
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
                        setOnClickListener { entryMenu(e) }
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
            setOnClickListener { pickEntry("Missed", missed) }
            add(tv("Missed: " + missed.joinToString(", ") { it.text }, 15f, WHITE, true))
            add(tv(if (prefs.slapOn) "Slap Me will play your own voice" else "Say “done” or “remind me again in an hour”", 13f, Color.parseColor("#FFB3B3")))
        })

        add(row().apply {
            val rem = open.filter { it.kind == Kind.REMINDER && it.dueAt != null && it.dueAt in dayStart until dayEnd }
            val blocked = open.filter { it.kind == Kind.BLOCKER }
            add(card(radius = 16, pad = 12, gap = 2).apply {
                setOnClickListener { pickEntry("Reminders today", rem) }
                add(tv("Reminders today", 12f, MUTED))
                add(tv(rem.firstOrNull()?.text ?: "None", 15f, WHITE, true))
                add(tv(rem.firstOrNull()?.let { r -> if (r.hasTime) SimpleDateFormat("h:mm a", Locale.ENGLISH).format(Date(r.dueAt!!)) else "in the brief" }
                    ?.let { if (rem.size > 1) "$it · +${rem.size - 1} more" else it } ?: "", 13f, MUTED))
            }, 1f)
            add(card(radius = 16, pad = 12, gap = 2).apply {
                setOnClickListener { pickEntry("Blocked", blocked) }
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
                setOnClickListener { projectMenu(p) }; contentDescription = "${p.name}, tap to edit or delete"
                val (label, fill, fg) = when (p.priority) {
                    Priority.HIGH -> Triple("HIGH", RED, WHITE); Priority.MEDIUM -> Triple("MED", LINE, Color.parseColor("#E5E5E5")); Priority.LOW -> Triple("LOW", Color.parseColor("#1F1F1F"), MUTED)
                }
                add(tv(label, 11f, fg, true).apply { background = bg(fill, 6); setPadding(dp(7), dp(3), dp(7), dp(3)) })
                add(tv(p.name, 15f), 1f)
                val st = if (p.parked) "Parked" else when (p.status) { Status.ON_TRACK -> "On track"; Status.AT_RISK -> "At risk"; Status.BLOCKED -> "Blocked"; Status.DONE -> "Done" }
                add(tv(st, 13f, if (p.status == Status.AT_RISK || p.status == Status.BLOCKED) RED_TEXT else MUTED))
            })
        })

        // Every open task, reminder and blocker: tap to edit, finish or delete
        val items = open.filter { it.kind in setOf(Kind.TASK, Kind.REMINDER, Kind.BLOCKER) }
            .sortedWith(compareBy({ it.dueAt ?: Long.MAX_VALUE }, { it.priority.ordinal }))
        add(col(8).apply {
            add(row().apply {
                add(h2("Open items (${items.size})"), 1f)
                add(tv(if (showOpen) "Hide" else "Show", 13f, RED_TEXT, true).apply { setPadding(dp(8), dp(6), dp(4), dp(6)); setOnClickListener { showOpen = !showOpen; render() } })
            })
            if (showOpen) {
                if (items.isEmpty()) add(tv("Nothing open.", 14f, MUTED))
                val f = SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH); val fd = SimpleDateFormat("EEE d MMM", Locale.ENGLISH)
                for (e in items) add(row(10).apply {
                    background = bg(CARD, 14, if (e.flag == Flag.ESCALATED) RED else null); setPadding(dp(14), dp(10), dp(14), dp(10))
                    add(col(2).apply {
                        add(tv(e.text.ifBlank { "Voice entry" }, 15f, WHITE, true))
                        add(tv(listOfNotNull(e.kind.name.lowercase(), projects[e.projectId]?.name ?: "Unsorted",
                            e.dueAt?.let { if (e.hasTime) f.format(Date(it)) else fd.format(Date(it)) },
                            if (e.priority == Priority.HIGH) "high" else null).joinToString(" · "), 12f, MUTED))
                    }, 1f)
                    add(tv("⋯", 20f, MUTED, true))
                    setOnClickListener { entryMenu(e) }
                })
            }
            add(tv("Tap any item, card or project to edit or delete it.", 12f, MUTED))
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
            add(row().apply { add(h2("Your slap clips"), 1f); add(tv("${clips.size} recorded · tap a name to edit", 12f, MUTED)) })
            for (c in clips.reversed()) add(clipRow(c, when {
                c.projectId != null -> "${projects[c.projectId]?.name ?: "A project"} only"
                c.stream != null -> "${c.stream} stream"
                else -> "for anything that slips"
            }) { editSlap(c) })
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
            if (onRename != null) { setOnClickListener { onRename() }; contentDescription = "Edit $name" }
        }, 1f)
        add(tv("✕", 15f, MUTED).apply {
            setPadding(dp(10), dp(10), dp(4), dp(10)); contentDescription = "Delete ${c.title}"
            setOnClickListener { deleteClip(c) }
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
                add(chipStrip(all.map { t -> chip(t, t in talkTags) { if (!talkTags.remove(t)) talkTags.add(t); render() }.apply { setOnLongClickListener { tagMenu(t); true } } } +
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
            add(row().apply { add(h2("Your talks"), 1f); add(tv("tap a name to edit · hold a tag to rename", 12f, MUTED)) })
            val everything = Db.get(this@MainActivity).clips("TALK").reversed()
            val used = everything.flatMap { it.tags }.distinctBy { it.lowercase() }
            if (talkFilter != null && used.none { it.equals(talkFilter, true) }) talkFilter = null
            if (used.isNotEmpty()) add(chipStrip(listOf(chip("All", talkFilter == null) { talkFilter = null; render() }) +
                used.map { t -> chip(t, t.equals(talkFilter, true)) { talkFilter = t; render() }.apply { setOnLongClickListener { tagMenu(t); true } } }))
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
        var playAt = c.playAt; var played = c.played
        val when_ = FrameLayout(this)
        fun drawWhen() {
            when_.removeAllViews()
            when_.addView(chipStrip(listOfNotNull(
                tv(when { playAt == null -> "Future me: off"; played -> "Future me: played"; else -> "Future me: ${whenFmt.format(Date(playAt!!))}" }, 13f, MUTED).apply { setPadding(0, dp(8), dp(6), dp(8)) },
                chip(if (playAt == null || played) "Set time" else "Change", false) { pickWhen(playAt, true) { t, _ -> playAt = t; played = false; drawWhen() } },
                if (playAt != null) chip("Off", false) { playAt = null; played = false; drawWhen() } else null)))
        }
        drawWhen()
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
            .setView(col(12).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(title); addView(strip); addView(when_) })
            .setPositiveButton("Save") { _, _ ->
                val t = title.text.toString().trim()
                val name = t.ifBlank { "Talk · " + SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH).format(Date(c.created)) }
                Db.get(this).saveClip(c.copy(title = name, tags = chosen.toList(), playAt = playAt, played = played)); changed()
            }
            .setNeutralButton("Delete") { _, _ -> deleteClip(c) }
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

    // ---------------------------------------------------------------- Ask (Yes / No buttons)

    private fun updateAsk() {
        val q = Ask.question
        if (q == null) { if (askPanel.visibility != View.GONE) askPanel.visibility = View.GONE; askShown = Ask.version; return }
        if (askShown == Ask.version && askPanel.visibility == View.VISIBLE) return
        askShown = Ask.version
        askPanel.removeAllViews()
        askPanel.add(tv(q, 15f, WHITE, true))
        val choices = Ask.choices
        fun send(c: String) { if (!KannaService.start(this, KannaService.ACTION_ANSWER, title = c)) askPermissions() }
        if (choices.size <= 2) askPanel.add(row(10).apply {
            choices.forEachIndexed { i, c -> add(button(c, primary = i == 0) { send(c) }, 1f) }
        }) else {
            val list = col(8)
            choices.forEach { c -> list.add(button(c) { send(c) }.apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), 0) }) }
            askPanel.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(MATCH_PARENT, if (choices.size > 5) dp(300) else WRAP_CONTENT))
        }
        askPanel.add(tv("or just say it", 12f, MUTED))
        askPanel.visibility = View.VISIBLE
    }

    // ---------------------------------------------------------------- Journal

    private fun journalScreen(): View = screen {
        val db = Db.get(this@MainActivity)
        val j = Journal(db)
        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis()
        val projects = db.projects()
        val cats = (prefs.categories + projects.map { it.stream }).distinctBy { it.lowercase() }
        if (jSub != null && projects.none { it.id == jSub }) jSub = null
        if (jCat != null && cats.none { it.equals(jCat, true) }) jCat = null

        add(row().apply {
            add(col(2).apply { add(h1("Journal")); add(tv("Tap the mic and talk. Pause ${prefs.pauseSec} s to finish.", 14f, MUTED)) }, 1f)
        })

        // where the next entry goes
        val target = projects.firstOrNull { it.id == jSub }
        add(row(10).apply {
            background = bg(if (target != null) Color.parseColor("#2A0A0C") else CARD, 14, if (target != null) RED else Color.parseColor("#333333"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            add(tv(if (target != null) "Mic saves to ${target.stream} › ${target.name}" else "Start with the name: “Project Impress, met the client…”", 14f, WHITE, target != null), 1f)
            if (target != null) add(tv("✕", 16f, MUTED).apply { setPadding(dp(8), 0, dp(4), 0); contentDescription = "Clear"; setOnClickListener { jSub = null; render() } })
        })

        // search
        add(EditText(this@MainActivity).apply {
            hint = "Find: name, tag, “yesterday”, “escalated”…"; setHintTextColor(MUTED); setTextColor(WHITE); textSize = 15f
            isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT
            background = bg(BG, 12, Color.parseColor("#333333")); setPadding(dp(14), dp(12), dp(14), dp(12))
            setText(jQuery); setSelection(jQuery.length)
            setOnEditorActionListener { v, _, _ -> jQuery = v.text.toString(); Found.set("", emptyList()); render(); true }
        })
        val found: List<Entry>? = when {
            jQuery.isNotBlank() -> j.find(jQuery, now, 20)
            Found.ids.isNotEmpty() -> Found.ids.mapNotNull { db.entry(it) }
            else -> null
        }
        if (found != null) add(col(8).apply {
            add(row().apply {
                add(h2("Found ${found.size}" + (jQuery.ifBlank { Found.hint }.takeIf { it.isNotBlank() }?.let { " for “$it”" } ?: "")), 1f)
                add(tv("Clear", 13f, RED_TEXT, true).apply { setPadding(dp(8), dp(6), dp(4), dp(6)); setOnClickListener { jQuery = ""; Found.set("", emptyList()); render() } })
            })
            if (found.isEmpty()) add(tv("Nothing matches.", 14f, MUTED))
            found.forEachIndexed { i, e -> add(entryRow(e, j, showSub = true, number = i + 1)) }
        })

        // categories
        add(chipStrip(listOf(chip("All", jCat == null) { jCat = null; jSub = null; render() }) +
            cats.map { c -> chip(c, c.equals(jCat, true)) { jCat = c; jSub = null; render() }.apply { setOnLongClickListener { categoryMenu(c); true } } } +
            chip("+ Category", false) { askText("New category", "e.g. Friends") { n -> prefs.categories = prefs.categories + n; jCat = n; render() } }))

        // sub-categories
        val dayStart = jDay.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEnd = jDay.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEntries = db.entriesBetween(dayStart, dayEnd)
        val subs = projects.filter { jCat == null || it.stream.equals(jCat, true) }
            .sortedWith(compareBy({ it.status == Status.DONE }, { it.stream.lowercase() }, { it.name.lowercase() }))
        add(col(8).apply {
            add(row().apply {
                add(h2(if (jCat == null) "Sub-categories" else "$jCat"), 1f)
                jCat?.let { c -> add(tv("Edit", 14f, MUTED, true).apply { setPadding(dp(8), dp(6), dp(8), dp(6)); contentDescription = "Rename or delete $c"; setOnClickListener { categoryMenu(c) } }) }
                add(tv("+ Add", 14f, RED_TEXT, true).apply { setPadding(dp(8), dp(6), dp(4), dp(6)); setOnClickListener { addSubDialog(cats) } })
            })
            if (subs.isEmpty()) add(tv("None yet. Tap + Add, or tap the mic and say “add Project Impress under Work”.", 14f, MUTED))
            for (p in subs) {
                val sel = p.id == jSub
                val n = dayEntries.count { it.projectId == p.id }
                val last = db.lastEntryFor(p.id)
                add(row(10).apply {
                    background = bg(if (sel) Color.parseColor("#2A0A0C") else CARD, 14, if (sel) RED else null)
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    add(col(2).apply {
                        add(tv(p.name, 15f, if (p.status == Status.DONE) MUTED else WHITE, true))
                        add(tv(listOfNotNull(if (jCat == null) p.stream else null, if (p.status == Status.DONE) "done" else if (p.parked) "parked" else null, if (n > 0) "$n on this day" else null,
                            last?.let { "last: " + j.ago(it.created, now) }).joinToString(" · ").ifBlank { "no entries yet" }, 12f, MUTED))
                    }, 1f)
                    val flagged = db.allEntries().count { it.projectId == p.id && it.flag != null }
                    if (flagged > 0) add(tv("⚑ $flagged", 13f, RED_TEXT, true))
                    add(tv("⋯", 20f, MUTED, true).apply { setPadding(dp(10), 0, dp(2), 0); contentDescription = "Edit or delete ${p.name}"; setOnClickListener { projectMenu(p) } })
                    setOnClickListener { jSub = if (sel) null else p.id; render() }
                    setOnLongClickListener { projectMenu(p); true }
                    contentDescription = "${p.name}${if (sel) ", selected" else ""}"
                })
            }
        })

        // the day's entries
        add(row(8).apply {
            add(tv("‹", 22f, WHITE, true).apply { setPadding(dp(12), dp(4), dp(12), dp(4)); contentDescription = "Previous day"; setOnClickListener { jDay = jDay.minusDays(1); render() } })
            val today = LocalDate.now(zone)
            add(tv(when (jDay) { today -> "Today"; today.minusDays(1) -> "Yesterday"; else -> jDay.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)) }, 16f, WHITE, true).apply { gravity = Gravity.CENTER }, 1f)
            add(tv("›", 22f, if (jDay.isBefore(today)) WHITE else LINE, true).apply { setPadding(dp(12), dp(4), dp(12), dp(4)); contentDescription = "Next day"; setOnClickListener { if (jDay.isBefore(today)) { jDay = jDay.plusDays(1); render() } } })
        })
        val subIds = subs.map { it.id }.toSet()
        val shown = dayEntries.filter { e ->
            when {
                jSub != null -> e.projectId == jSub
                jCat != null -> e.projectId in subIds
                else -> true
            }
        }
        if (shown.isEmpty()) add(tv("Nothing on this day${target?.let { " for ${it.name}" } ?: ""}.", 14f, MUTED))
        for (e in shown) add(entryRow(e, j, showSub = jSub == null))

        // self talks (older recordings) and voice examples
        add(col(8).apply {
            val talks = db.clips("TALK").reversed()
            add(row().apply {
                add(h2("Self talks (${talks.size})"), 1f)
                add(tv(if (jTalks) "Hide" else "Show", 13f, RED_TEXT, true).apply { setPadding(dp(8), dp(6), dp(4), dp(6)); setOnClickListener { jTalks = !jTalks; render() } })
            })
            if (jTalks) {
                val f = SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH)
                for (c in talks.take(30)) add(clipRow(c, f.format(Date(c.created)), name = c.title.removePrefix("Talk · ")) { editTalk(c) })
                add(button("Record a self talk") { tab = "talk"; render() })
            }
        })
        add(card(BG, 14, 12, 4, Color.parseColor("#525252")).apply {
            add(tv("Say it", 13f, WHITE, true))
            for (l in listOf("“Add category Friends”", "“Add Project Impress under Work”",
                "“Project Impress, client wants the logo bigger. Escalate this. Tag design.”",
                "“Find Project Impress yesterday” · “What did I say about the logo” · “Read back escalated”",
                "“Journal brief”", "“List my projects” → “two” · “Go through Project Impress” → next / repeat / play all"))
                add(tv(l, 13f, Color.parseColor("#E5E5E5")))
            add(tv("Edit or delete: tap an entry · tap ⋯ on a sub-category · hold a category chip", 12f, MUTED))
        })
    }

    private fun entryRow(e: Entry, j: Journal, showSub: Boolean, number: Int? = null): View = row(12).apply {
        background = bg(CARD, 14, if (e.flag == Flag.ESCALATED) RED else null); setPadding(dp(12), dp(10), dp(12), dp(10))
        val audio = e.audioPath?.takeIf { java.io.File(it).exists() }
        addView(tv(if (audio != null) "▶" else (number?.toString() ?: "•"), 15f, if (audio != null) BG else WHITE, true).apply {
            gravity = Gravity.CENTER; background = bg(if (audio != null) WHITE else LINE, 999); layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            if (audio != null) { contentDescription = "Play"; setOnClickListener { playClip(audio) } }
        })
        add(col(3).apply {
            val secs = audio?.let { (java.io.File(it).length() - 44) / 32000 } ?: 0
            add(tv(e.text.ifBlank { "Voice entry · ${secs / 60}:%02d".format(secs % 60) }, 15f, WHITE, false))
            val time = SimpleDateFormat(if (number != null) "EEE d MMM, h:mm a" else "h:mm a", Locale.ENGLISH).format(Date(e.created))
            add(tv(listOfNotNull(if (showSub) j.path(e.projectId).replace(", ", " › ") else null, time,
                if (e.kind != com.kamal.kanna.core.Kind.NOTE) e.kind.name.lowercase() else null).joinToString(" · "), 12f, MUTED))
            if (e.tags.isNotEmpty() || e.flag != null) add(row(6).apply {
                e.flag?.let { f -> addView(tv(if (f == Flag.ESCALATED) "ESCALATED" else "MARKED", 11f, WHITE, true).apply { background = bg(if (f == Flag.ESCALATED) RED else LINE, 999); setPadding(dp(8), dp(2), dp(8), dp(2)) }) }
                e.tags.forEach { addView(tv(it, 11f, RED_TEXT, true).apply { background = bg(BG, 999, RED); setPadding(dp(8), dp(2), dp(8), dp(2)) }) }
            })
        }, 1f)
        setOnClickListener { entryMenu(e) }
    }

    // ---------------------------------------------------------------- Manual edit and delete (v0.8.1)
    // Every item can be changed or removed by hand: entries (tasks, reminders, notes, updates, blockers,
    // journal entries), sub-categories/projects, categories, slap clips, self talks and talk tags.

    private val edits get() = Edits(Db.get(this))
    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()

    /** After any manual change: alarms follow the data, screens redraw, the PC brain gets it on next sync. */
    private fun changed(goneReminder: Long? = null) {
        goneReminder?.let { runCatching { sys<android.app.NotificationManager>().cancel(Notifs.reminderId(it)) } }
        Scheduler.rescheduleReminders(this); Scheduler.rescheduleTalks(this)
        render()
    }

    private fun confirmDelete(title: String, message: String, onYes: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton("Delete") { _, _ -> onYes() }.setNegativeButton("Cancel", null).show()
    }

    private fun dialogBox(gap: Int = 12) = col(gap).apply { setPadding(dp(20), dp(8), dp(20), dp(4)) }
    private fun label(t: String) = tv(t, 12f, MUTED, true)
    private val whenFmt get() = SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH)
    private val dayFmt get() = SimpleDateFormat("EEE d MMM", Locale.ENGLISH)

    /** Pick a date, then (optionally) a time. */
    private fun pickWhen(start: Long?, withTime: Boolean, done: (Long, Boolean) -> Unit) {
        val zone = ZoneId.systemDefault()
        val base = java.time.Instant.ofEpochMilli(start ?: System.currentTimeMillis()).atZone(zone)
        android.app.DatePickerDialog(this, { _, y, m, d ->
            val day = LocalDate.of(y, m + 1, d)
            if (!withTime) done(day.atTime(9, 0).atZone(zone).toInstant().toEpochMilli(), false)
            else android.app.TimePickerDialog(this, { _, h, min ->
                done(day.atTime(h, min).atZone(zone).toInstant().toEpochMilli(), true)
            }, base.hour, base.minute, false).show()
        }, base.year, base.monthValue - 1, base.dayOfMonth).show()
    }

    /** Several items behind one card: pick one, then its menu. */
    private fun pickEntry(title: String, list: List<Entry>) {
        when (list.size) {
            0 -> return
            1 -> entryMenu(list[0])
            else -> AlertDialog.Builder(this).setTitle(title)
                .setItems(list.map { it.text.ifBlank { "Voice entry" }.take(70) }.toTypedArray()) { _, i -> entryMenu(list[i]) }.show()
        }
    }

    // ---------- entries ----------

    /** Tap any entry: edit, done/reopen, mark, escalate, move, delete. */
    private fun entryMenu(e0: Entry) {
        val db = Db.get(this)
        val e = db.entry(e0.id) ?: return render()
        val closable = e.kind in setOf(Kind.TASK, Kind.REMINDER, Kind.BLOCKER)
        val items = listOfNotNull(
            "Edit…",
            if (closable && e.open) "Mark done" else null,
            if (closable && !e.open) "Reopen" else null,
            if (e.flag != Flag.MARKED) "Mark" else null,
            if (e.flag != Flag.ESCALATED) "Escalate" else null,
            if (e.flag != null) "Clear mark" else null,
            "Move to…", "Delete")
        AlertDialog.Builder(this).setTitle(e.text.ifBlank { "Voice entry" }.take(80)).setItems(items.toTypedArray()) { _, i ->
            when (items[i]) {
                "Edit…" -> editEntry(e)
                "Mark done" -> { edits.saveEntry(e, e.copy(open = false)); changed(e.id) }
                "Reopen" -> { edits.saveEntry(e, e.copy(open = true)); changed() }
                "Mark" -> { edits.saveEntry(e, e.copy(flag = Flag.MARKED)); changed() }
                "Escalate" -> { edits.saveEntry(e, e.copy(flag = Flag.ESCALATED, priority = Priority.HIGH)); changed() }
                "Clear mark" -> { edits.saveEntry(e, e.copy(flag = null)); changed() }
                "Move to…" -> moveEntry(e)
                "Delete" -> confirmDelete("Delete this ${e.kind.name.lowercase()}?",
                    (if (e.audioPath?.contains("/journal/") == true) "Its recording is deleted too. " else "") + "This can't be undone.") {
                    edits.deleteEntry(e); changed(e.id)
                }
            }
        }.show()
    }

    private fun moveEntry(e: Entry) {
        val ps = Db.get(this).projects().sortedWith(compareBy({ it.stream.lowercase() }, { it.name.lowercase() }))
        val names = listOf("Unsorted (no sub-category)") + ps.map { "${it.stream} › ${it.name}" }
        AlertDialog.Builder(this).setTitle("Move to").setItems(names.toTypedArray()) { _, k ->
            edits.saveEntry(e, e.copy(projectId = if (k == 0) null else ps[k - 1].id)); changed()
        }.show()
    }

    /** Full edit form: words, kind, priority, due date/time, tags, open/done. */
    private fun editEntry(e: Entry) {
        var kind = e.kind; var pri = e.priority; var due = e.dueAt; var hasTime = e.hasTime; var open = e.open
        val text = EditText(this).apply {
            setText(e.text); hint = "What it says"; minLines = 2; maxLines = 6
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val tags = EditText(this).apply { setText(e.tags.joinToString(", ")); hint = "Tags, comma separated"; isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT }
        val kinds = FrameLayout(this); val pris = FrameLayout(this); val dueBox = FrameLayout(this); val openBox = FrameLayout(this)
        fun draw() {
            kinds.removeAllViews(); kinds.addView(chipStrip(listOf(Kind.TASK, Kind.REMINDER, Kind.NOTE, Kind.UPDATE, Kind.BLOCKER).map { k ->
                chip(k.name.lowercase().replaceFirstChar { it.uppercase() }, kind == k) { kind = k; draw() } }))
            pris.removeAllViews(); pris.addView(chipStrip(Priority.values().map { p ->
                chip(p.name.lowercase().replaceFirstChar { it.uppercase() }, pri == p) { pri = p; draw() } }))
            dueBox.removeAllViews(); dueBox.addView(chipStrip(listOfNotNull(
                tv(due?.let { if (hasTime) whenFmt.format(Date(it)) else dayFmt.format(Date(it)) + " · in the brief" } ?: "No date", 14f, WHITE, true).apply { setPadding(0, dp(8), dp(6), dp(8)) },
                chip("Date", false) { pickWhen(due, false) { t, _ -> due = t; hasTime = false; draw() } },
                chip("Date + time", false) { pickWhen(due, true) { t, h -> due = t; hasTime = h; draw() } },
                if (due != null) chip("Clear", false) { due = null; hasTime = false; draw() } else null)))
            openBox.removeAllViews(); openBox.addView(chipStrip(listOf(chip("Open", open) { open = true; draw() }, chip("Done", !open) { open = false; draw() })))
        }
        draw()
        AlertDialog.Builder(this).setTitle("Edit")
            .setView(ScrollView(this).apply {
                addView(dialogBox(8).apply {
                    addView(text); addView(label("KIND")); addView(kinds); addView(label("PRIORITY")); addView(pris)
                    addView(label("DUE")); addView(dueBox); addView(label("TAGS")); addView(tags); addView(label("STATUS")); addView(openBox)
                })
            })
            .setPositiveButton("Save") { _, _ ->
                val words = text.text.toString().trim()
                if (words.isEmpty() && e.audioPath == null) { toast("Text can't be empty"); return@setPositiveButton }
                edits.saveEntry(e, e.copy(text = words, kind = kind, priority = pri, dueAt = due, hasTime = due != null && hasTime, open = open,
                    tags = tags.text.toString().split(',').map { it.trim() }.filter { it.isNotEmpty() }))
                changed(if (!open || kind != Kind.REMINDER) e.id else null)
            }
            .setNegativeButton("Cancel", null).show()
    }

    // ---------- sub-categories / projects ----------

    private fun projectMenu(p: com.kamal.kanna.core.Project) {
        AlertDialog.Builder(this).setTitle("${p.stream} › ${p.name}").setItems(arrayOf("Edit…", "Delete…")) { _, i ->
            if (i == 0) editProject(p) else deleteProject(p)
        }.show()
    }

    private fun editProject(p: com.kamal.kanna.core.Project) {
        val cats = (prefs.categories + Db.get(this).projects().map { it.stream }).distinctBy { it.lowercase() }
        var cat = p.stream; var pri = p.priority; var st = p.status; var parked = p.parked
        val name = EditText(this).apply { setText(p.name); hint = "Name"; isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS }
        val catBox = FrameLayout(this); val priBox = FrameLayout(this); val stBox = FrameLayout(this)
        fun draw() {
            catBox.removeAllViews(); catBox.addView(chipStrip(cats.map { c -> chip(c, c.equals(cat, true)) { cat = c; draw() } }))
            priBox.removeAllViews(); priBox.addView(chipStrip(Priority.values().map { x -> chip(x.name.lowercase().replaceFirstChar { it.uppercase() }, pri == x) { pri = x; draw() } }))
            stBox.removeAllViews(); stBox.addView(chipStrip(listOf(Status.ON_TRACK to "On track", Status.AT_RISK to "At risk", Status.BLOCKED to "Blocked", Status.DONE to "Done")
                .map { (s, l) -> chip(l, st == s) { st = s; draw() } } + chip("Parked", parked) { parked = !parked; draw() }))
        }
        draw()
        AlertDialog.Builder(this).setTitle("Edit sub-category")
            .setView(ScrollView(this).apply { addView(dialogBox(8).apply {
                addView(name); addView(label("CATEGORY")); addView(catBox); addView(label("PRIORITY")); addView(priBox); addView(label("STATUS")); addView(stBox)
            }) })
            .setPositiveButton("Save") { _, _ ->
                val n = name.text.toString()
                edits.projectNameProblem(n, p.id)?.let { toast(it); return@setPositiveButton }
                val saved = edits.saveProject(p, p.copy(name = n, stream = cat, priority = pri, status = st, parked = parked))
                if (jSub == p.id) jCat = saved.stream
                changed()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun deleteProject(p: com.kamal.kanna.core.Project) {
        val n = edits.entriesOf(p.id).size
        val db = Db.get(this)
        fun finish(keep: Boolean) {
            val gone = edits.deleteProject(p, keep)
            // slap clips recorded for this sub-category: keep them for its category, or delete them with it
            db.clips("SLAP").filter { it.projectId == p.id }.forEach { c ->
                if (keep) db.saveClip(c.copy(projectId = null, stream = p.stream)) else db.deleteClip(c.id)
            }
            if (jSub == p.id) jSub = null
            gone.forEach { runCatching { sys<android.app.NotificationManager>().cancel(Notifs.reminderId(it.id)) } }
            changed()
        }
        val b = AlertDialog.Builder(this).setTitle("Delete ${p.name}?").setNegativeButton("Cancel", null)
        if (n == 0) b.setMessage("It has no entries.").setPositiveButton("Delete") { _, _ -> finish(false) }.show()
        else b.setMessage("It has $n ${if (n == 1) "entry" else "entries"}. Keep them (they move to Unsorted) or delete them with it? Deleted entries can't be brought back.")
            .setPositiveButton("Delete all") { _, _ -> finish(false) }
            .setNeutralButton("Keep entries") { _, _ -> finish(true) }.show()
    }

    // ---------- categories ----------

    private fun categoryMenu(c: String) {
        AlertDialog.Builder(this).setTitle(c).setItems(arrayOf("Rename…", "Delete…")) { _, i ->
            if (i == 0) askText("Rename category", "New name", c) { n ->
                if (n.isBlank() || n == c) return@askText
                val db = Db.get(this)
                prefs.categories = edits.renameCategory(c, n, prefs.categories)
                db.clips("SLAP").filter { it.stream.equals(c, true) }.forEach { db.saveClip(it.copy(stream = n)) }
                jCat = n; changed()
            } else {
                val subs = edits.projectsIn(c)
                val n = subs.sumOf { edits.entriesOf(it.id).size }
                confirmDelete("Delete $c?", if (subs.isEmpty()) "It has no sub-categories." else
                    "Its ${subs.size} sub-categor${if (subs.size == 1) "y" else "ies"} (${subs.joinToString(", ") { it.name }}) and $n ${if (n == 1) "entry" else "entries"} are deleted too. " +
                        "To keep any, move them first (tap ⋯ on a sub-category → Edit → Category). This can't be undone.") {
                    val db = Db.get(this)
                    val ids = subs.map { it.id }.toSet()
                    val (out, gone) = edits.deleteCategory(c, prefs.categories)
                    prefs.categories = out
                    db.clips("SLAP").filter { it.projectId in ids || it.stream.equals(c, true) }.forEach { db.deleteClip(it.id) }
                    gone.forEach { runCatching { sys<android.app.NotificationManager>().cancel(Notifs.reminderId(it.id)) } }
                    jCat = null; jSub = null; changed()
                }
            }
        }.show()
    }

    // ---------- slap clips, self talks, talk tags ----------

    private fun deleteClip(c: Clip) = confirmDelete("Delete this recording?", "“${c.title.removePrefix("Talk · ")}” is deleted from the phone. This can't be undone.") {
        Db.get(this).deleteClip(c.id); changed()
    }

    /** Rename a slap clip and choose what it's for: anything, a category, or one sub-category. */
    private fun editSlap(c: Clip) {
        val db = Db.get(this)
        val projects = db.projects().sortedWith(compareBy({ it.stream.lowercase() }, { it.name.lowercase() }))
        val cats = (prefs.categories + projects.map { it.stream }).distinctBy { it.lowercase() }
        var pid = c.projectId; var stream = c.stream
        val title = EditText(this).apply { setText(c.title.substringAfter("· ", c.title)); hint = "Name"; isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES }
        val box = FrameLayout(this)
        fun draw() {
            box.removeAllViews()
            box.addView(col(8).apply {
                addView(chipStrip(listOf(chip("Anything", pid == null && stream == null) { pid = null; stream = null; draw() }) +
                    cats.map { s -> chip(s, pid == null && s.equals(stream, true)) { pid = null; stream = s; draw() } }))
                addView(chipStrip(projects.map { p -> chip(p.name, pid == p.id) { pid = p.id; stream = null; draw() } }))
            })
        }
        draw()
        AlertDialog.Builder(this).setTitle("Edit slap clip")
            .setView(dialogBox(8).apply { addView(title); addView(label("PLAYS FOR")); addView(box) })
            .setPositiveButton("Save") { _, _ ->
                val prefix = c.title.substringBefore("· ", "").let { if (it.isNotEmpty() && c.title.contains("· ")) "$it· " else "" }
                val t = title.text.toString().trim().ifBlank { c.title.substringAfter("· ", c.title) }
                db.saveClip(c.copy(title = prefix + t, projectId = pid, stream = stream)); changed()
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** Long-press a talk tag: rename or delete it (also on every talk that uses it). */
    private fun tagMenu(t: String) {
        val db = Db.get(this)
        fun retag(to: String?) {
            prefs.talkTags = prefs.talkTags.flatMap { if (it.equals(t, true)) listOfNotNull(to) else listOf(it) }
            db.clips("TALK").filter { c -> c.tags.any { it.equals(t, true) } }.forEach { c ->
                db.saveClip(c.copy(tags = c.tags.flatMap { if (it.equals(t, true)) listOfNotNull(to) else listOf(it) }.distinctBy { it.lowercase() }))
            }
            if (talkTags.removeIf { it.equals(t, true) } && to != null) talkTags.add(to)
            if (talkFilter.equals(t, true)) talkFilter = to
            changed()
        }
        AlertDialog.Builder(this).setTitle("Tag: $t").setItems(arrayOf("Rename…", "Delete")) { _, i ->
            if (i == 0) askText("Rename tag", "New name", t) { n -> if (n.isNotBlank() && n != t) retag(n.replace(",", " ").take(24)) }
            else confirmDelete("Delete tag $t?", "It's removed from your talks too; the talks stay.") { retag(null) }
        }.show()
    }

    private fun addSubDialog(cats: List<String>) {
        var cat = jCat ?: cats.firstOrNull() ?: "Work"
        val name = EditText(this).apply { hint = "Name, e.g. Project Impress"; isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS }
        val strip = FrameLayout(this)
        fun draw() { strip.removeAllViews(); strip.addView(chipStrip(cats.map { c -> chip(c, c == cat) { cat = c; draw() } })) }
        draw()
        AlertDialog.Builder(this).setTitle("Add sub-category")
            .setView(col(12).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(name); addView(strip) })
            .setPositiveButton("Add") { _, _ ->
                val n = name.text.toString().trim()
                if (n.isNotEmpty()) {
                    val db = Db.get(this)
                    if (db.projects().none { it.name.equals(n, true) }) {
                        val p = db.addProject(n, cat, Priority.MEDIUM, System.currentTimeMillis())
                        jSub = p.id; jCat = cat
                    } else Bus.log("$n already exists")
                    render()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun askText(title: String, hintText: String, value: String = "", done: (String) -> Unit) {
        val input = EditText(this).apply { hint = hintText; isSingleLine = true; setText(value); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS }
        AlertDialog.Builder(this).setTitle(title)
            .setView(FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input) })
            .setPositiveButton("Save") { _, _ -> val t = input.text.toString().trim().replace(Regex("\\s+"), " "); if (t.isNotEmpty() || value.isNotEmpty()) done(t.take(60)) }
            .setNegativeButton("Cancel", null).show()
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
        add(col(6).apply {
            add(tv("Stop listening after a pause of", 15f))
            add(row(8).apply {
                for (n in 3..5) {
                    val sel = prefs.pauseSec == n
                    add(Button(this@MainActivity).apply {
                        text = "$n seconds"; isAllCaps = false; textSize = 14f; minHeight = dp(44); stateListAnimator = null
                        setTextColor(if (sel) BG else MUTED); background = bg(if (sel) WHITE else CARD, 12, if (sel) null else Color.parseColor("#333333"))
                        setOnClickListener { prefs.pauseSec = n; render() }
                    }, 1f)
                }
            })
            add(tv("No need to say “done”: stay quiet this long and Kanna takes what you said. Tapping the mic also finishes.", 13f, MUTED))
        })
        add(toggleRow("Journal: keep my voice with each entry", prefs.keepVoice) { prefs.keepVoice = !prefs.keepVoice; render() })
        add(tv(if (!prefs.keepVoice) "Journal entries are saved as words only."
            else if (Build.VERSION.SDK_INT < 33) "Needs Android 13 or newer; on this phone entries are saved as words only."
            else "Your recording is kept and its words are written from it. If the words can't be written, the entry is still saved with your voice.", 13f, MUTED))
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
