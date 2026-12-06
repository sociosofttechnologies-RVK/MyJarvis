package com.kamal.kanna

import android.content.Context
import com.kamal.kanna.core.NudgeMemory

class Prefs(ctx: Context) : NudgeMemory {
    private val sp = ctx.applicationContext.getSharedPreferences("kanna", Context.MODE_PRIVATE)

    var morning: String
        get() = sp.getString("morning", "08:30")!!
        set(v) = sp.edit().putString("morning", v).apply()
    var evening: String
        get() = sp.getString("evening", "21:00")!!
        set(v) = sp.edit().putString("evening", v).apply()
    var wakePhrases: String
        get() = sp.getString("wake", "hey kanna, hey kana, hey canna, hey kannan, okay kanna")!!
        set(v) = sp.edit().putString("wake", v).apply()
    /** Open listening: Vosk transcribes everything and we look for the phrase. Use if grammar mode never wakes. */
    var openWake: Boolean
        get() = sp.getBoolean("openWake", false)
        set(v) = sp.edit().putBoolean("openWake", v).apply()
    /** Speech recognizer language, e.g. en-IN or ta-IN. */
    var language: String
        get() = sp.getString("lang", "en-IN")!!
        set(v) = sp.edit().putString("lang", v).apply()
    var userName: String
        get() = sp.getString("name", "Kamal")!!
        set(v) = sp.edit().putString("name", v).apply()
    /** The user wants Kanna running (used after reboot). */
    var enabled: Boolean
        get() = sp.getBoolean("enabled", false)
        set(v) = sp.edit().putBoolean("enabled", v).apply()

    /** Home PC running Kanna Brain, e.g. 192.168.1.10:8765 (empty = not set up). */
    var brainAddress: String
        get() = sp.getString("brainAddr", "")!!
        set(v) = sp.edit().putString("brainAddr", v).apply()
    var brainKey: String
        get() = sp.getString("brainKey", "")!!
        set(v) = sp.edit().putString("brainKey", v).apply()
    /** Things you taught Kanna while away from home, sent at the next sync. JSON array of {text, at}. */
    var pendingTeachings: String
        get() = sp.getString("teach", "[]")!!
        set(v) = sp.edit().putString("teach", v).apply()
    var lastSync: Long
        get() = sp.getLong("lastSync", 0L)
        set(v) = sp.edit().putLong("lastSync", v).apply()

    var scheduledReminderIds: Set<String>
        get() = sp.getStringSet("sched", emptySet())!!.toSet()
        set(v) = sp.edit().putStringSet("sched", v).apply()

    fun phrases(): List<String> =
        wakePhrases.split(',').map { it.trim().lowercase() }.filter { it.isNotBlank() }

    /** "HH:mm" -> (hour, minute), falling back to the given default if badly typed. */
    fun hm(v: String, dh: Int, dm: Int): Pair<Int, Int> {
        val p = v.trim().split(':', '.')
        val h = p.getOrNull(0)?.toIntOrNull()
        val m = p.getOrNull(1)?.toIntOrNull() ?: 0
        return if (h != null && h in 0..23 && m in 0..59) h to m else dh to dm
    }

    override fun lastShown(key: String) = sp.getLong("nudge_$key", 0L)
    override fun mark(key: String, at: Long) { sp.edit().putLong("nudge_$key", at).apply() }
}
