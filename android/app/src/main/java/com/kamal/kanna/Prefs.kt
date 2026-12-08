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
    /** Self-talk categories offered as chips. Custom ones you add are kept here too. */
    var talkTags: List<String>
        get() = sp.getString("talkTags", "Work,Personal,Ideas,Plans,Learning,Gratitude")!!.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        set(v) = sp.edit().putString("talkTags", v.distinctBy { it.lowercase() }.joinToString(",")).apply()
    /** Speech recognizer language, e.g. en-IN or ta-IN. */
    var language: String
        get() = sp.getString("lang", "en-IN")!!
        set(v) = sp.edit().putString("lang", v).apply()
    /** Use Google's voice box (popup) instead of the built-in listener. Only ever set by you in Setup. */
    var voicePopup: Boolean
        get() {
            // v0.6 switched this on by itself after one failure and never switched back: undo that once.
            if (!sp.getBoolean("popupReset7", false)) sp.edit().putBoolean("popupReset7", true).putBoolean("voicePopup", false).apply()
            return sp.getBoolean("voicePopup", false)
        }
        set(v) = sp.edit().putBoolean("popupReset7", true).putBoolean("voicePopup", v).apply()
    /** Read back what Kanna understood and save only after you say yes. */
    var confirmSaves: Boolean
        get() = sp.getBoolean("confirmSaves", true)
        set(v) = sp.edit().putBoolean("confirmSaves", v).apply()
    /** Online speech recognition when there's internet (more accurate); offline otherwise. Audio goes to Google only for speech-to-text. */
    var onlineSpeech: Boolean
        get() = sp.getBoolean("onlineSpeech", true)
        set(v) = sp.edit().putBoolean("onlineSpeech", v).apply()
    /** Journal categories (each holds sub-categories, stored as projects with this stream). */
    var categories: List<String>
        get() = sp.getString("cats", "Work,Personal,Friends,Household")!!.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        set(v) = sp.edit().putString("cats", v.distinctBy { it.lowercase() }.joinToString(",")).apply()
    /** Seconds of silence that end what you're saying (3–5). */
    var pauseSec: Int
        get() = sp.getInt("pauseSec", 4).coerceIn(3, 5)
        set(v) = sp.edit().putInt("pauseSec", v.coerceIn(3, 5)).apply()
    /** Journal: keep your recorded voice with each entry (the words are written from the recording). */
    var keepVoice: Boolean
        get() = sp.getBoolean("keepVoice", true)
        set(v) = sp.edit().putBoolean("keepVoice", v).apply()
    /** Which way of writing words from a recording last worked: "", "default" or "ondevice". Tried first next time; never the only one. */
    var transcriber: String
        get() = sp.getString("transcriber", "")!!
        set(v) = sp.edit().putString("transcriber", v).apply()
    var userName: String
        get() = sp.getString("name", "Kamal")!!
        set(v) = sp.edit().putString("name", v).apply()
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

    // ---------- Slap Me / Quiet ----------
    var slapOn: Boolean
        get() = sp.getBoolean("slapOn", true)
        set(v) = sp.edit().putBoolean("slapOn", v).apply()
    /** gentle | firm | slap */
    var slapLevel: String
        get() = sp.getString("slapLevel", "firm")!!
        set(v) = sp.edit().putString("slapLevel", v).apply()
    var quietManual: Boolean
        get() = sp.getBoolean("quiet", false)
        set(v) = sp.edit().putBoolean("quiet", v).apply()
    var quietOnSilent: Boolean
        get() = sp.getBoolean("quietSilent", true)
        set(v) = sp.edit().putBoolean("quietSilent", v).apply()
    var earphonesOnly: Boolean
        get() = sp.getBoolean("earOnly", true)
        set(v) = sp.edit().putBoolean("earOnly", v).apply()
    var quietHours: Boolean
        get() = sp.getBoolean("quietHours", true)
        set(v) = sp.edit().putBoolean("quietHours", v).apply()
    var quietStart: String
        get() = sp.getString("quietStart", "22:30")!!
        set(v) = sp.edit().putString("quietStart", v).apply()
    var quietEnd: String
        get() = sp.getString("quietEnd", "07:00")!!
        set(v) = sp.edit().putString("quietEnd", v).apply()
    /** The last brief as text, for the Today and Quiet screens. */
    var lastBrief: String
        get() = sp.getString("lastBrief", "")!!
        set(v) = sp.edit().putString("lastBrief", v).apply()
    var lastBriefAt: Long
        get() = sp.getLong("lastBriefAt", 0L)
        set(v) = sp.edit().putLong("lastBriefAt", v).apply()
    var lastBriefKind: String
        get() = sp.getString("lastBriefKind", "")!!
        set(v) = sp.edit().putString("lastBriefKind", v).apply()
    var scheduledTalkIds: Set<String>
        get() = sp.getStringSet("schedTalk", emptySet())!!.toSet()
        set(v) = sp.edit().putStringSet("schedTalk", v).apply()

    var scheduledReminderIds: Set<String>
        get() = sp.getStringSet("sched", emptySet())!!.toSet()
        set(v) = sp.edit().putStringSet("sched", v).apply()


    /** "HH:mm" -> (hour, minute), falling back to the given default if badly typed. */
    fun hm(v: String, dh: Int, dm: Int): Pair<Int, Int> {
        val p = v.trim().split(':', '.')
        val h = p.getOrNull(0)?.toIntOrNull()
        val m = p.getOrNull(1)?.toIntOrNull() ?: 0
        return if (h != null && h in 0..23 && m in 0..59) h to m else dh to dm
    }

    override fun lastShown(key: String) = sp.getLong("nudge_$key", 0L)
    override fun mark(key: String, at: Long) {
        sp.edit().putLong("nudge_$key", at).putInt("nudgec_$key", sp.getInt("nudgec_$key", 0) + 1).apply()
    }
    override fun count(key: String) = sp.getInt("nudgec_$key", 0)
}
