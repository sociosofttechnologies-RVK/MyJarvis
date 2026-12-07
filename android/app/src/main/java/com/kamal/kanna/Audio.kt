package com.kamal.kanna

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.sqrt

private val mainHandler = Handler(Looper.getMainLooper())

/**
 * One spoken command → text, using the phone's speech engine (offline where it can).
 *
 * Waits up to [windowMs] for you to start talking: some engines (Realme / Google app) give up
 * instantly with "no match" before you've said anything, so those early give-ups are retried quietly.
 * If the engine can't work at all (no engine, no permission, language missing) it tries the next
 * setup, and finally reports [fatal] so Kanna can use Google's voice popup instead.
 */
class CommandListener(private val ctx: Context, private val prefs: Prefs) {
    private var sr: SpeechRecognizer? = null
    /** 0 = on-device engine, 1 = standard engine + your language, 2 = standard engine + phone's default language. Remembered once one works. */
    private var stage = -1
    /** Last recogniser error code (3 audio, 5 client, 6 timeout, 7 no match, 8 busy, 9 no permission, 12/13 language). */
    var lastError = 0
        private set
    /** True when the speech engine can't be used on this phone; [reason] says why. */
    var fatal = false
        private set
    var reason = ""
        private set
    private var userStopped = false
    private var session = 0

    private fun firstStage(): Int {
        if (stage >= 0) return stage
        return if (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) 0 else 1
    }

    fun listen(windowMs: Long = 8_000L, onText: (String?) -> Unit) {
        destroy()
        lastError = 0; fatal = false; reason = ""; userStopped = false
        val id = ++session
        var delivered = false
        val deadline = System.currentTimeMillis() + windowMs
        fun deliver(t: String?) { if (!delivered && id == session) { delivered = true; destroy(); onText(t) } }
        if (!SpeechRecognizer.isRecognitionAvailable(ctx) && !(Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx))) {
            fatal = true; reason = "no speech engine on this phone"
            Bus.log("No speech engine found (install or enable the Google app)")
            mainHandler.post { deliver(null) }; return
        }
        var busyRetries = 0; var audioRetries = 0; var quickFails = 0
        fun fail(why: String) { fatal = true; reason = why; deliver(null) }

        fun attempt(st: Int) {
            if (id != session || delivered) return
            destroy()
            val onDevice = st == 0
            val r = try {
                if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx) else SpeechRecognizer.createSpeechRecognizer(ctx)
            } catch (e: Exception) { null }
            if (r == null) { nextStage(st, "could not start the speech engine"); return }
            sr = r
            var heard = false
            var started = 0L
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                if (st != 2) putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.language)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2000L)
            }
            var partial: String? = null
            r.setRecognitionListener(object : android.speech.RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { if (stage != st) { stage = st; Bus.log("Speech engine ready (${stageName(st)})") } }
                override fun onBeginningOfSpeech() { heard = true }
                override fun onRmsChanged(rmsdB: Float) { LiveMic.fromDb(rmsdB) }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(b: Bundle?) {
                    b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { heard = true; partial = it }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onResults(results: Bundle?) {
                    val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() } ?: partial
                    if (t.isNullOrBlank() && !heard && !userStopped && System.currentTimeMillis() < deadline) { mainHandler.postDelayed({ attempt(st) }, 250); return }
                    deliver(t)
                }
                override fun onError(error: Int) {
                    if (id != session || delivered) return
                    lastError = error
                    val now = System.currentTimeMillis()
                    val quick = now - started < 700
                    Bus.log("Speech engine said ${errorName(error)} (${stageName(st)}${if (quick) ", instantly" else ""})")
                    when (error) {
                        // Gave up before you spoke: keep waiting until the window ends (unless you tapped Stop).
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> when {
                            partial != null -> deliver(partial)
                            userStopped || heard || now >= deadline -> deliver(null)
                            quick && ++quickFails >= 6 -> nextStage(st, "the speech engine stops instantly")
                            else -> mainHandler.postDelayed({ attempt(st) }, if (quick) 400 else 150)
                        }
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                            if (++busyRetries <= 3) mainHandler.postDelayed({ attempt(st) }, 600) else nextStage(st, "the speech engine is busy")
                        SpeechRecognizer.ERROR_AUDIO ->
                            if (++audioRetries <= 2) mainHandler.postDelayed({ attempt(st) }, 600) else fail("the microphone is in use by another app")
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                            fail("the Google app needs microphone permission (Settings → Apps → Google → Permissions → Microphone)")
                        else -> nextStage(st, errorName(error))   // client, network, server, language missing…
                    }
                }
            })
            started = System.currentTimeMillis()
            try { r.startListening(intent) } catch (e: Exception) { nextStage(st, "could not start listening") }
        }

        fun nextStageImpl(st: Int, why: String) {
            if (st < 2) {
                Bus.log("Trying another speech setup: ${stageName(st + 1)}")
                stage = -1; quickFails = 0; busyRetries = 0
                mainHandler.postDelayed({ attempt(st + 1) }, 300)
            } else { stage = -1; fail(why) }
        }
        nextStageRef = ::nextStageImpl
        attempt(firstStage())
    }

    private var nextStageRef: ((Int, String) -> Unit)? = null
    private fun nextStage(st: Int, why: String) { nextStageRef?.invoke(st, why) }

    private fun stageName(st: Int) = when (st) { 0 -> "on-device"; 1 -> "standard, ${prefs.language}"; else -> "standard, phone language" }

    private fun errorName(e: Int) = when (e) {
        1 -> "network timeout"; 2 -> "network needed"; 3 -> "audio error"; 4 -> "server error"; 5 -> "client error"
        6 -> "no speech"; 7 -> "no match"; 8 -> "busy"; 9 -> "no microphone permission"; 10 -> "too many requests"
        11 -> "server disconnected"; 12 -> "language not supported"; 13 -> "offline language pack missing"; else -> "error $e"
    }

    /** Stop listening now and use what was heard so far (tap on the mic). */
    fun finish() { userStopped = true; runCatching { sr?.stopListening() } }
    fun cancel() { session++; runCatching { sr?.cancel() } }
    fun destroy() { runCatching { sr?.destroy() }; sr = null }
}

/** Records your own voice to a WAV file, stopping after a pause or a tap on Stop. Feeds the live level to the screen. */
object VoiceRecorder {
    @SuppressLint("MissingPermission")
    fun record(file: File, maxMs: Long = 20_000, silenceMs: Long = 1_800, noSpeechMs: Long = 6_000, onDone: (Boolean) -> Unit) {
        thread(name = "voice-rec") {
            val rate = 16000
            var ok = false
            try {
                val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate))
                val pcm = ByteArrayOutputStream()
                val buf = ShortArray(1600) // 100 ms
                val bb = ByteBuffer.allocate(buf.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                rec.startRecording()
                val start = System.currentTimeMillis()
                var noise = 0.0; var frames = 0
                var heard = false; var lastLoud = start
                while (true) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) break
                    bb.clear(); for (i in 0 until n) bb.putShort(buf[i]); pcm.write(bb.array(), 0, n * 2)
                    var sum = 0.0; for (i in 0 until n) sum += buf[i].toDouble() * buf[i]
                    val rms = sqrt(sum / n)
                    LiveMic.fromRms(rms)
                    val now = System.currentTimeMillis()
                    if (frames < 3) { noise += rms / 3; frames++; continue }
                    if (rms > maxOf(500.0, noise * 2.5)) { heard = true; lastLoud = now }
                    if (LiveMic.stopRequested) { LiveMic.stopRequested = false; break }
                    if (now - start > maxMs) break
                    if (heard && now - lastLoud > silenceMs) break
                    if (!heard && now - start > noSpeechMs) break
                }
                rec.stop(); rec.release()
                if (heard) { writeWav(file, pcm.toByteArray(), rate); ok = true }
            } catch (e: Exception) {
                Bus.log("Recording failed: ${e.message}")
            }
            mainHandler.post { onDone(ok) }
        }
    }

    private fun writeWav(f: File, pcm: ByteArray, rate: Int) {
        f.parentFile?.mkdirs()
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + pcm.size); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1); h.putInt(rate); h.putInt(rate * 2)
        h.putShort(2); h.putShort(16); h.put("data".toByteArray()); h.putInt(pcm.size)
        FileOutputStream(f).use { it.write(h.array()); it.write(pcm) }
    }
}
