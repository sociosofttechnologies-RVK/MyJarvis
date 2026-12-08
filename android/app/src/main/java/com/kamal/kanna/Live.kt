package com.kamal.kanna

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.sin

/** What Kanna is doing right now, and how loud you are. Drives the live mic effects on screen. */
object LiveMic {
    enum class Mode { IDLE, LISTENING, RECORDING, THINKING, SPEAKING }

    @Volatile var mode = Mode.IDLE
        private set
    /** What is being recorded or heard: "talk", "slap", "voice", "command". */
    @Volatile var what = ""
        private set
    @Volatile var since = 0L
        private set
    /** Your voice level, 0..1, updated about 10 times a second while the mic is open. */
    @Volatile var level = 0f
    /** What Kanna has heard so far while you're still talking (shown on screen). */
    @Volatile var heard = ""
    /** Set by the screen when you tap Stop during a recording. */
    @Volatile var stopRequested = false

    private const val HISTORY = 48
    private val history = FloatArray(HISTORY)
    private var head = 0

    fun set(m: Mode, what: String = "") {
        if (m == mode && what == this.what) return
        mode = m; this.what = what; since = System.currentTimeMillis()
        if (m != Mode.RECORDING) stopRequested = false
        if (m != Mode.LISTENING && m != Mode.RECORDING) { level = 0f; history.fill(0f) }
        if (m == Mode.IDLE) heard = ""
        Bus.changed()
    }

    val micOpen get() = mode == Mode.LISTENING || mode == Mode.RECORDING

    /** From raw 16-bit RMS (VoiceRecorder). */
    fun fromRms(rms: Double) = push(((ln(maxOf(rms, 1.0)) - ln(250.0)) / (ln(9000.0) - ln(250.0))).toFloat())

    /** From Android recogniser dB (roughly -2..10). */
    fun fromDb(db: Float) = push((db + 2f) / 12f)

    private fun push(v: Float) {
        val c = v.coerceIn(0f, 1f)
        level = c
        synchronized(history) { history[head] = c; head = (head + 1) % HISTORY }
    }

    fun recent(): FloatArray = synchronized(history) { FloatArray(HISTORY) { history[(head + it) % HISTORY] } }

    fun elapsed(): String {
        val s = ((System.currentTimeMillis() - since) / 1000).coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }

    fun label(): String = when (mode) {
        Mode.LISTENING -> when (what) { "confirm" -> Ask.question?.let { if (Ask.choices.size > 2) "Which one?" else "Yes or no?" } ?: "Yes or no?"; else -> if (heard.isEmpty()) "Listening…" else "Go on… pause to finish" }
        Mode.RECORDING -> when (what) { "talk" -> "Recording your talk"; "slap" -> "Recording your slap"; "journal" -> "Listening to your entry"; else -> "Recording your voice" }
        Mode.THINKING -> "Thinking…"
        Mode.SPEAKING -> "Kanna is speaking"
        Mode.IDLE -> "Tap the mic to talk"
    }
}

/** A question Kanna is waiting on, shown on screen with buttons (Yes / No, or a short list to pick from). */
object Ask {
    @Volatile var question: String? = null
        private set
    @Volatile var choices: List<String> = emptyList()
        private set
    @Volatile var version = 0
        private set
    fun show(q: String, c: List<String>) { question = q; choices = c; version++; Bus.changed() }
    fun clear() { if (question != null) { question = null; choices = emptyList(); version++; Bus.changed() } }
}

/** Journal entries found by voice ("find Project Impress yesterday"), shown on the Journal screen too. */
object Found {
    @Volatile var ids: List<Long> = emptyList()
    @Volatile var hint: String = ""
    fun set(h: String, list: List<Long>) { hint = h; ids = list; Bus.changed() }
}

/**
 * Round mic button with live effects: ripples and a glow that follow your voice while the mic is open,
 * a spinning arc while thinking, soft rings while Kanna speaks. Shows a stop square while active.
 */
class MicView(ctx: Context) : View(ctx) {
    private val red = Color.parseColor("#E11D2E")
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val iconFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rect = RectF()
    private var shown = 0f
    private val ticker = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1000; repeatCount = ValueAnimator.INFINITE
        addUpdateListener { invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); ticker.start() }
    override fun onDetachedFromWindow() { ticker.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val maxR = minOf(width, height) / 2f
        val base = maxR * 0.58f
        val t = (System.currentTimeMillis() % 100_000L) / 1000f
        val mode = LiveMic.mode
        shown += (LiveMic.level - shown) * 0.25f   // smooth the level

        when (mode) {
            LiveMic.Mode.LISTENING, LiveMic.Mode.RECORDING -> {
                // three ripples moving outwards, brighter when you're louder
                for (i in 0 until 3) {
                    val p = ((t * 0.8f) + i / 3f) % 1f
                    ring.color = red; ring.strokeWidth = maxR * 0.03f
                    ring.alpha = ((1f - p) * (90 + 165 * shown)).toInt().coerceIn(0, 255)
                    c.drawCircle(cx, cy, base + (maxR - base) * p, ring)
                }
                fill.color = red; fill.alpha = (70 + 120 * shown).toInt()
                c.drawCircle(cx, cy, base * (1.05f + 0.55f * shown), fill)
            }
            LiveMic.Mode.THINKING -> {
                ring.color = Color.WHITE; ring.strokeWidth = maxR * 0.05f; ring.alpha = 230
                val r = base * 1.25f
                rect.set(cx - r, cy - r, cx + r, cy + r)
                c.drawArc(rect, (t * 360f) % 360f, 100f, false, ring)
            }
            LiveMic.Mode.SPEAKING -> {
                for (i in 0 until 2) {
                    val s = 0.5f + 0.5f * sin((t * 2f * PI.toFloat()) + i * 1.6f)
                    ring.color = Color.WHITE; ring.strokeWidth = maxR * 0.025f; ring.alpha = (60 + 120 * s).toInt()
                    c.drawCircle(cx, cy, base * (1.15f + 0.25f * s + i * 0.25f), ring)
                }
            }
            LiveMic.Mode.IDLE -> {
                ring.color = red; ring.strokeWidth = maxR * 0.025f; ring.alpha = 255
                c.drawCircle(cx, cy, base * 1.22f, ring)
            }
        }

        fill.color = red; fill.alpha = 255
        c.drawCircle(cx, cy, base, fill)

        if (mode == LiveMic.Mode.IDLE) drawMic(c, cx, cy, base)
        else { val s = base * 0.32f; rect.set(cx - s, cy - s, cx + s, cy + s); c.drawRoundRect(rect, s * 0.25f, s * 0.25f, iconFill) }
    }

    private fun drawMic(c: Canvas, cx: Float, cy: Float, r: Float) {
        val w = r * 0.30f; val h = r * 0.62f
        icon.strokeWidth = r * 0.09f
        rect.set(cx - w / 2, cy - h * 0.62f, cx + w / 2, cy + h * 0.25f)
        c.drawRoundRect(rect, w / 2, w / 2, iconFill)
        val a = r * 0.40f
        rect.set(cx - a, cy - h * 0.55f, cx + a, cy + h * 0.38f)
        c.drawArc(rect, 20f, 140f, false, icon)
        c.drawLine(cx, cy + h * 0.38f, cx, cy + h * 0.62f, icon)
        c.drawLine(cx - w * 0.7f, cy + h * 0.62f, cx + w * 0.7f, cy + h * 0.62f, icon)
    }
}

/** Live voice bars that scroll as you speak. */
class WaveView(ctx: Context) : View(ctx) {
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val ticker = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1000; repeatCount = ValueAnimator.INFINITE
        addUpdateListener { if (LiveMic.mode != LiveMic.Mode.IDLE) invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); ticker.start() }
    override fun onDetachedFromWindow() { ticker.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        val v = LiveMic.recent()
        val n = v.size
        val step = width / n.toFloat()
        val mid = height / 2f
        bar.strokeWidth = step * 0.55f
        val t = System.currentTimeMillis() / 1000f
        for (i in 0 until n) {
            val level = when (LiveMic.mode) {
                LiveMic.Mode.LISTENING, LiveMic.Mode.RECORDING -> v[i]
                LiveMic.Mode.SPEAKING, LiveMic.Mode.THINKING -> 0.15f + 0.15f * sin(t * 6f + i * 0.45f)
                LiveMic.Mode.IDLE -> 0f
            }
            val h = maxOf(step * 0.3f, level * height * 0.48f)
            bar.color = if (LiveMic.micOpen) Color.parseColor("#E11D2E") else Color.WHITE
            bar.alpha = (90 + 165 * (i / n.toFloat())).toInt()
            val x = step * i + step / 2
            c.drawLine(x, mid - h, x, mid + h, bar)
        }
    }
}
