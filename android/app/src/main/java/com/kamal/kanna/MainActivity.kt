package com.kamal.kanna

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.kamal.kanna.core.BriefKind
import com.kamal.kanna.core.Kind
import com.kamal.kanna.core.Status
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Setup and a read-only view of your data. Day-to-day use needs no screen:
 * everything is done by voice through KannaService.
 */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var modelBtn: Button
    private lateinit var runBtn: Button
    private lateinit var data: TextView
    private lateinit var log: TextView
    private lateinit var brainStatus: TextView
    private val refresh: () -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        Notifs.channels(this)
        setContentView(buildUi())
        if (intent?.getBooleanExtra("autostart", false) == true) startKanna()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("autostart", false)) startKanna()
    }

    override fun onResume() { super.onResume(); Bus.listen(refresh); render() }
    override fun onPause() { Bus.unlisten(refresh); super.onPause() }

    // ---------- UI ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @SuppressLint("SetTextI18n")
    private fun buildUi(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(24), dp(20), dp(40)) }
        fun h(text: String) = TextView(this).apply {
            this.text = text; textSize = 18f; setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(20), 0, dp(6))
        }.also { col.addView(it) }
        fun p(text: String) = TextView(this).apply { this.text = text; textSize = 14f; setPadding(0, 0, 0, dp(6)) }.also { col.addView(it) }
        fun b(text: String, onClick: () -> Unit) = Button(this).apply { this.text = text; isAllCaps = false; setOnClickListener { onClick() } }
            .also { col.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
        fun field(label: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT): EditText {
            p(label)
            return EditText(this).apply { setText(value); inputType = type; textSize = 16f }.also { col.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
        }

        TextView(this).apply { text = "Kanna"; textSize = 32f; setTypeface(typeface, Typeface.BOLD) }.also { col.addView(it) }
        status = p("")

        h("Setup (one time)")
        b("1. Allow microphone and notifications") { askPermissions() }
        modelBtn = b("2. Download offline wake model (about 36 MB, use Wi-Fi)") { downloadModel() }
        b("3. Let Kanna run in the background") { batteryExemption() }
        p("On Xiaomi, Oppo, Vivo, Realme or Samsung, also turn on Autostart for Kanna and set Battery to “No restrictions” in the phone's app settings.")
        b("4. Check offline speech packs") {
            runCatching { startActivity(Intent("com.google.android.settings.VOICE_INPUT_SETTINGS")) }
                .onFailure { runCatching { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) } }
        }
        p("In Google voice settings → Offline speech recognition, download English (India) and Tamil. In Text-to-speech settings, install the English (India) voice.")

        h("Kanna")
        runBtn = b("Start Kanna") { if (KannaService.instance != null) stopKanna() else startKanna() }
        b("Talk now (no wake word)") { if (!KannaService.start(this, KannaService.ACTION_LISTEN)) askPermissions() }
        b("Play morning brief") { BriefService.brief(this, BriefKind.MORNING, 0) }
        b("Play evening wrap") { BriefService.brief(this, BriefKind.EVENING, 0) }

        h("Settings")
        val name = field("Your name", prefs.userName)
        val morning = field("Morning brief time (24h, e.g. 08:30)", prefs.morning)
        val evening = field("Evening wrap time (24h, e.g. 21:00)", prefs.evening)
        val wakeF = field("Wake phrases, comma separated", prefs.wakePhrases)
        val open = CheckBox(this).apply { text = "Open listening for wake word (try this if “Hey Kanna” never wakes it)"; isChecked = prefs.openWake }
            .also { col.addView(it) }
        val lang = field("Speech language: en-IN (English, India) or ta-IN (Tamil)", prefs.language)
        val brainAddr = field("PC brain address (shown in the Kanna Brain window, e.g. 192.168.1.10:8765)", prefs.brainAddress)
        val brainKey = field("Brain key (shown in the Kanna Brain window)", prefs.brainKey)
        b("Save settings") {
            prefs.brainAddress = brainAddr.text.toString().trim()
            prefs.brainKey = brainKey.text.toString().trim().uppercase()
            prefs.userName = name.text.toString().trim().ifBlank { "Kamal" }
            prefs.morning = morning.text.toString().trim()
            prefs.evening = evening.text.toString().trim()
            prefs.wakePhrases = wakeF.text.toString()
            prefs.openWake = open.isChecked
            prefs.language = lang.text.toString().trim().ifBlank { "en-IN" }
            Scheduler.scheduleDaily(this)
            if (KannaService.instance != null) { stopKanna(); startKanna() }
            Bus.log("Settings saved")
        }

        h("PC brain")
        p("At home, your PC thinks for Kanna: understands mixed speech, links related items, plans tomorrow overnight and learns how you work. Away from home Kanna uses the last plan.")
        brainStatus = p("")
        b("Test connection") { val c = BrainClient(this); if (!c.configured()) Bus.log("Enter the PC brain address and key, then Save.") else c.health { Bus.log(it ?: "Can't reach the PC brain. Same Wi-Fi? Is the Kanna Brain window open?") } }
        b("Sync now") { BrainClient(this).syncAsync { ok -> Bus.log(if (ok) "Sync done" else "Sync failed: PC brain not reachable") } }

        h("Your projects")
        data = p("")
        h("What Kanna heard and said")
        p("Use this to tune the wake phrases: say “Hey Kanna” and see what the wake model wrote down.")
        log = TextView(this).apply { textSize = 12f; typeface = Typeface.MONOSPACE; setTextColor(Color.DKGRAY) }.also { col.addView(it) }

        return ScrollView(this).apply { addView(col) }
    }

    @SuppressLint("SetTextI18n")
    private fun render() {
        val mic = has(Manifest.permission.RECORD_AUDIO)
        val running = KannaService.instance != null
        val model = ModelManager.ready(this)
        status.text = buildString {
            append(if (running) "● Running. Say “Hey Kanna”." else "○ Not running.")
            if (!mic) append("\nMicrophone permission needed.")
            if (!model) append("\nWake model not downloaded yet. You can still use Talk now.")
        }
        runBtn.text = if (running) "Stop Kanna" else "Start Kanna"
        if (model) modelBtn.text = "2. Wake model downloaded ✓"

        val client = BrainClient(this)
        val fmtS = SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH)
        brainStatus.text = if (!client.configured()) "Not set up yet." else buildString {
            append(if (prefs.lastSync > 0) "Last sync: ${fmtS.format(Date(prefs.lastSync))}" else "Not synced yet.")
            client.view()?.let { v -> if (v.planSpoken.isNotBlank()) append("\n\nPlan for ${v.planDate}: ${v.planSpoken}") }
            client.profileSummary()?.let { append("\n\nWhat Kanna has learned: $it") }
        }

        val db = Db.get(this)
        val projects = db.projects()
        val open = db.openEntries()
        val fmt = SimpleDateFormat("EEE d MMM, h:mm a", Locale.ENGLISH)
        data.text = if (projects.isEmpty() && open.isEmpty()) "No projects yet. Say: “Hey Kanna… create project Malari under Work”." else buildString {
            for ((stream, ps) in projects.groupBy { it.stream }.toSortedMap()) {
                append("\n$stream\n")
                for (pj in ps.sortedBy { it.priority.ordinal }) {
                    val items = open.filter { it.projectId == pj.id && it.kind != Kind.UPDATE && it.kind != Kind.NOTE }
                    val st = when (pj.status) { Status.ON_TRACK -> "on track"; Status.AT_RISK -> "at risk"; Status.BLOCKED -> "blocked"; Status.DONE -> "done" }
                    append("  • ${pj.name} — ${pj.priority.name.lowercase()}, $st${if (pj.parked) ", parked" else ""}\n")
                    for (e in items) append("      – ${e.kind.name.lowercase()}: ${e.text}${e.dueAt?.let { " (" + fmt.format(Date(it)) + ")" } ?: ""}${if (e.audioPath != null) " 🎙" else ""}\n")
                }
            }
            val inbox = open.filter { it.projectId == null && it.kind != Kind.NOTE }
            if (inbox.isNotEmpty()) {
                append("\nInbox\n")
                for (e in inbox) append("  – ${e.kind.name.lowercase()}: ${e.text}${e.dueAt?.let { " (" + fmt.format(Date(it)) + ")" } ?: ""}\n")
            }
            append("\nRecent\n")
            for (e in db.recent(10)) append("  ${fmt.format(Date(e.created))}  ${e.text}\n")
        }
        log.text = Bus.logs().joinToString("\n")
    }

    // ---------- actions ----------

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

    private fun downloadModel() {
        if (ModelManager.ready(this)) { Bus.log("Wake model already downloaded"); return }
        modelBtn.isEnabled = false
        ModelManager.download(this, progress = { modelBtn.text = "Downloading… $it%" }) { ok, err ->
            modelBtn.isEnabled = true
            Bus.log(if (ok) "Wake model ready" else "Download failed: $err")
            if (ok && KannaService.instance != null) { stopKanna(); startKanna() }
            render()
        }
    }

    @SuppressLint("BatteryLife")
    private fun batteryExemption() {
        val pm = sys<PowerManager>()
        if (pm.isIgnoringBatteryOptimizations(packageName)) { Bus.log("Already allowed to run in the background"); return }
        runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
    }

    private fun startKanna() {
        if (!has(Manifest.permission.RECORD_AUDIO)) { askPermissions(); return }
        prefs.enabled = true
        KannaService.start(this)
        status.postDelayed({ render() }, 800)
    }

    private fun stopKanna() {
        prefs.enabled = false
        stopService(Intent(this, KannaService::class.java))
        status.postDelayed({ render() }, 500)
    }
}
