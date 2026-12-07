package com.kamal.kanna

import android.content.Context
import android.media.AudioManager
import com.kamal.kanna.core.BriefItem
import com.kamal.kanna.core.SlapPicker

/** Plays one of your own slap clips at the strength you chose. */
object SlapPlayer {
    private var lastNoClipHint = 0L

    fun play(ctx: Context, speaker: Speaker, item: BriefItem.Slap, done: () -> Unit) {
        if (!QuietState.canSlap(ctx)) { done(); return }
        val prefs = Prefs(ctx)
        val clip = SlapPicker.pick(Db.get(ctx).clips("SLAP"), item.projectId, item.stream)
        if (clip == null || !java.io.File(clip.path).exists()) {
            val now = System.currentTimeMillis()
            if (now - lastNoClipHint > 6 * 3600_000L) {
                lastNoClipHint = now
                speaker.speak("Slap Me mode wants your voice. Open Kanna, tap the mic and say: record a slap.", done)
            } else done()
            return
        }
        val am = ctx.sys<AudioManager>()
        val before = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = when (prefs.slapLevel) { "slap" -> max; "firm" -> maxOf(before, (max * 0.7).toInt()); else -> before }
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
        val restore = { runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, before, 0) }; Unit }
        Bus.log("Slap: ${clip.title}")
        speaker.play(clip.path) {
            if (prefs.slapLevel == "slap") speaker.play(clip.path) { restore(); done() }
            else { restore(); done() }
        }
    }
}

/** Keeps the latest brief as text, for the Today and Quiet screens and for quiet notifications. */
object BriefText {
    fun save(ctx: Context, kind: String, items: List<BriefItem>): String {
        val text = items.filterIsInstance<BriefItem.Say>().joinToString("\n") { it.text }
        val p = Prefs(ctx)
        p.lastBrief = text; p.lastBriefAt = System.currentTimeMillis(); p.lastBriefKind = kind
        Bus.changed()
        return text
    }
}
