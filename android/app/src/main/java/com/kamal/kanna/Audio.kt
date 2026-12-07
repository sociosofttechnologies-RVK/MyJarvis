package com.kamal.kanna

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
 * One spoken command → text, using the phone's Google speech service.
 *
 * Online when the phone has internet (much better for Indian English and Tamil–English), offline otherwise.
 * One recogniser is kept and reused, and retries are few and spaced out: restarting it rapidly makes Google
 * throttle the app ("too many requests", "Voice search isn't available"), which is what broke v0.6 after a while.
 * A failure never switches Kanna to another mode by itself; [reason] says what went wrong this time.
 */
class CommandListener(private val ctx: Context, private val prefs: Prefs) {
    private var sr: SpeechRecognizer? = null
    /** Last recogniser error code (3 audio, 5 client, 6 timeout, 7 no match, 8 busy, 9 no permission, 10 too many requests, 13 offline pack). */
    var lastError = 0
        private set
    /** True when this attempt failed for a reason worth telling you; [reason] says why. Never sticky. */
    var fatal = false
        private set
    var reason = ""
        private set
    private var userStopped = false
    /** You tapped the mic to finish this stretch of speech. */
    val stoppedByUser get() = userStopped
    private var session = 0

    private fun online(): Boolean {
        if (!prefs.onlineSpeech) return false
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (e: Exception) {
            // Can't tell (e.g. no network-state permission): let Google decide; it falls back to offline itself.
            Bus.log("Network check failed: ${e.javaClass.simpleName}"); true
        }
    }

    private fun recogniser(): SpeechRecognizer? {
        sr?.let { return it }
        return try { SpeechRecognizer.createSpeechRecognizer(ctx).also { sr = it } } catch (e: Exception) { null }
    }

    fun listen(windowMs: Long = 8_000L, onText: (String?) -> Unit) {
        runCatching { sr?.cancel() }
        lastError = 0; fatal = false; reason = ""; userStopped = false
        val id = ++session
        var delivered = false
        val deadline = System.currentTimeMillis() + windowMs
        fun deliver(t: String?) { if (!delivered && id == session) { delivered = true; LiveMic.level = 0f; onText(t) } }
        fun fail(why: String) { fatal = true; reason = why; Bus.log("Couldn't listen: $why"); deliver(null) }
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) { mainHandler.post { fail("no speech service on this phone (install or update the Google app)") }; return }

        var retries = 0          // all retries in this listen, capped so we never hammer Google
        var forceOffline = false
        var forceOnline = false

        fun attempt() {
            if (id != session || delivered) return
            try {
            val r = recogniser() ?: return fail("couldn't start the speech service")
            val useOnline = forceOnline || (!forceOffline && online())
            var heard = false
            var partial: String? = null
            var started = System.currentTimeMillis()
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.language)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, prefs.language)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, !useOnline)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            }
            fun retry(delay: Long, why: String): Boolean {
                if (++retries > 3 || System.currentTimeMillis() + delay >= deadline && !why.startsWith("!")) return false
                mainHandler.postDelayed({ attempt() }, delay); return true
            }
            r.setRecognitionListener(object : android.speech.RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() { heard = true }
                override fun onRmsChanged(rmsdB: Float) { if (id == session) LiveMic.fromDb(rmsdB) }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(b: Bundle?) {
                    b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { heard = true; partial = it }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onResults(results: Bundle?) {
                    if (id != session || delivered) return
                    val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() } ?: partial
                    if (t.isNullOrBlank() && !heard && !userStopped && retry(500, "silence")) return
                    if (!t.isNullOrBlank()) Bus.log("Heard (${if (useOnline) "online" else "offline"}): $t")
                    deliver(t)
                }
                override fun onError(error: Int) {
                    if (id != session || delivered) return
                    lastError = error
                    val quick = System.currentTimeMillis() - started < 800
                    Bus.log("Speech: ${errorName(error)} (${if (useOnline) "online" else "offline"}${if (quick) ", instantly" else ""})")
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> when {
                            partial != null -> deliver(partial)
                            userStopped || heard -> deliver(null)
                            // Gave up before you spoke: wait a little and listen again, a few times at most.
                            retry(if (quick) 900 else 400, "silence") -> {}
                            else -> deliver(null)
                        }
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER,
                        11 /* server disconnected */, 10 /* too many requests */ ->
                            if (useOnline) { forceOffline = true; if (!retry(400, "!offline")) fail("the internet speech service didn't answer") }
                            else fail(errorName(error))
                        12, 13 /* language not supported / offline pack missing */ ->
                            if (!useOnline && online()) { forceOnline = true; if (!retry(300, "!online")) fail(errorName(error)) }
                            else fail("the offline ${prefs.language} speech pack is missing (Setup → Check offline speech packs)")
                        SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                            // Recogniser got into a bad state: make a fresh one, once.
                            destroy()
                            if (!retry(800, "!fresh")) fail("the speech service is busy; try again in a moment")
                        }
                        SpeechRecognizer.ERROR_AUDIO -> fail("the microphone is in use by another app")
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                            fail("the Google app needs microphone permission (Settings → Apps → Google → Permissions → Microphone)")
                        else -> fail(errorName(error))
                    }
                }
            })
            started = System.currentTimeMillis()
            try { r.startListening(intent) } catch (e: Exception) { destroy(); fail("couldn't start listening") }
            } catch (e: Exception) {
                // Any surprise while starting the mic becomes a spoken reason, never a crash.
                Crash.note(e); destroy(); fail("something went wrong starting the mic (${e.javaClass.simpleName})")
            }
        }
        attempt()
    }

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
