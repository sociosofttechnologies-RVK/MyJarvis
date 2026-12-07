package com.kamal.kanna

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Offline text-to-speech (Android's own engine) with a "done" callback per sentence, plus clip playback. */
class Speaker(ctx: Context, private val onReady: (Boolean) -> Unit = {}) : TextToSpeech.OnInitListener {
    private val main = Handler(Looper.getMainLooper())
    private val callbacks = ConcurrentHashMap<String, () -> Unit>()
    private val tts = TextToSpeech(ctx.applicationContext, this)
    private var player: MediaPlayer? = null
    private var clipDone: (() -> Unit)? = null
    var ready = false
        private set

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val r = tts.setLanguage(Locale.forLanguageTag("en-IN"))
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) tts.language = Locale.UK
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) = fire(utteranceId)
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = fire(utteranceId)
                override fun onError(utteranceId: String?, errorCode: Int) = fire(utteranceId)
                override fun onStop(utteranceId: String?, interrupted: Boolean) = fire(utteranceId)
            })
            ready = true
        } else {
            Bus.log("Text-to-speech failed to start ($status)")
        }
        main.post { onReady(ready) }
    }

    fun speak(text: String, done: () -> Unit = {}) {
        if (!ready || text.isBlank()) { main.post(done); return }
        val id = UUID.randomUUID().toString()
        callbacks[id] = done
        val params = Bundle().apply { putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC) }
        val r = tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, id)
        if (r != TextToSpeech.SUCCESS) fire(id)
    }

    fun play(path: String, done: () -> Unit) {
        stopClip()
        clipDone = done
        try {
            player = MediaPlayer().apply {
                setDataSource(path)
                setOnCompletionListener { stopClip(); clipDone = null; done() }
                setOnErrorListener { _, _, _ -> stopClip(); clipDone = null; done(); true }
                prepare()
                start()
            }
        } catch (e: Exception) {
            Bus.log("Could not play clip: ${e.message}")
            stopClip(); clipDone = null; main.post(done)
        }
    }

    /** Skip what's playing now (speech or clip) and carry on with the next step. */
    fun skip() {
        tts.stop()
        val d = clipDone
        clipDone = null
        stopClip()
        d?.let { main.post(it) }
    }

    private fun stopClip() {
        player?.let { runCatching { it.release() } }
        player = null
    }

    fun stop() {
        tts.stop()
        clipDone = null
        stopClip()
    }

    fun shutdown() {
        stop()
        callbacks.clear()
        tts.shutdown()
    }

    private fun fire(id: String?) {
        if (id == null) return
        callbacks.remove(id)?.let { main.post(it) }
    }
}
