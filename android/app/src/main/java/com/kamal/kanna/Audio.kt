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
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.SpeechService
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread
import kotlin.math.sqrt

private val mainHandler = Handler(Looper.getMainLooper())

/**
 * Wake word: Vosk runs fully offline and listens only for the configured phrases.
 * Grammar mode (default) only recognises the phrases; open mode transcribes and searches.
 */
class WakeEngine(private val onWake: () -> Unit) : org.vosk.android.RecognitionListener {
    private var model: Model? = null
    private var service: SpeechService? = null
    private var recognizer: Recognizer? = null
    private var phrases: List<String> = emptyList()
    private var open = false
    private val loose = Regex("\\b(hey|hi|okay|ok|a)\\s+(k|c)a+n+(a|an|ah|u)?\\b")

    val loaded get() = model != null
    val running get() = service != null

    fun load(path: String, done: (Boolean) -> Unit) {
        thread(name = "vosk-load") {
            val ok = try { model = Model(path); true } catch (e: Exception) { Bus.log("Wake model failed to load: ${e.message}"); false }
            mainHandler.post { done(ok) }
        }
    }

    fun start(phrases: List<String>, open: Boolean) {
        val m = model ?: return
        if (service != null) return
        this.phrases = phrases
        this.open = open
        try {
            val rec = if (open) Recognizer(m, 16000f)
            else Recognizer(m, 16000f, JSONArray(phrases + "[unk]").toString())
            recognizer = rec
            service = SpeechService(rec, 16000f).also { it.startListening(this) }
        } catch (e: Exception) {
            Bus.log("Wake listening failed: ${e.message}")
            stop()
        }
    }

    fun stop() {
        service?.let { runCatching { it.cancel() }; runCatching { it.shutdown() } }
        service = null
        recognizer?.let { runCatching { it.close() } }
        recognizer = null
    }

    fun release() { stop(); model?.close(); model = null }

    /** Fallback when Android's recogniser can't use the mic: transcribe one command with Vosk (English only). */
    fun transcribeOnce(onText: (String?) -> Unit) {
        val m = model ?: run { onText(null); return }
        stop()
        var done = false
        fun finish(t: String?) { if (done) return; done = true; stop(); onText(t?.takeIf { it.isNotBlank() }) }
        try {
            val rec = Recognizer(m, 16000f)
            recognizer = rec
            service = SpeechService(rec, 16000f).also { svc ->
                svc.startListening(object : org.vosk.android.RecognitionListener {
                    override fun onPartialResult(hypothesis: String?) {}
                    override fun onResult(hypothesis: String?) {
                        val t = hypothesis?.let { runCatching { JSONObject(it).optString("text") }.getOrNull() }
                        if (!t.isNullOrBlank()) finish(t)
                    }
                    override fun onFinalResult(hypothesis: String?) = onResult(hypothesis)
                    override fun onError(exception: Exception?) = finish(null)
                    override fun onTimeout() = finish(null)
                }, 9000)
            }
        } catch (e: Exception) {
            Bus.log("Fallback transcription failed: ${e.message}"); finish(null)
        }
    }

    private fun check(text: String) {
        if (text.isBlank() || text == "[unk]") return
        val t = text.lowercase()
        Bus.log("Wake heard: $t")
        val hit = phrases.any { t.contains(it) } || (open && loose.containsMatchIn(t))
        if (hit) {
            stop()
            onWake()
        }
    }

    override fun onPartialResult(hypothesis: String?) {
        hypothesis ?: return
        val p = runCatching { JSONObject(hypothesis).optString("partial") }.getOrDefault("")
        if (!open) check(p) // grammar mode partials are reliable enough and faster
    }

    override fun onResult(hypothesis: String?) {
        hypothesis ?: return
        check(runCatching { JSONObject(hypothesis).optString("text") }.getOrDefault(""))
    }

    override fun onFinalResult(hypothesis: String?) = onResult(hypothesis)

    override fun onError(exception: Exception?) {
        Bus.log("Wake error: ${exception?.message}")
        val p = phrases; val o = open
        stop()
        mainHandler.postDelayed({ start(p, o) }, 2000)
    }

    override fun onTimeout() {
        val p = phrases; val o = open
        stop(); start(p, o)
    }
}

/** One spoken command → text, using Android's offline recogniser (on-device where the phone supports it). */
class CommandListener(private val ctx: Context, private val prefs: Prefs) {
    private var sr: SpeechRecognizer? = null
    private var tryOnDevice = true
    /** Last recogniser error code (3 = audio, 9 = no mic permission for the recogniser). */
    var lastError = 0
        private set

    fun listen(onText: (String?) -> Unit) {
        destroy()
        lastError = 0
        val onDevice = tryOnDevice && Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
        val r = try {
            if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx) else SpeechRecognizer.createSpeechRecognizer(ctx)
        } catch (e: Exception) {
            Bus.log("No speech recogniser: ${e.message}"); mainHandler.post { onText(null) }; return
        }
        sr = r
        var delivered = false
        fun deliver(t: String?) { if (!delivered) { delivered = true; onText(t) } }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.language)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        }
        r.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onResults(results: Bundle?) {
                deliver(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
            }
            override fun onError(error: Int) {
                // 5 client, 11 server disconnected, 12 language not supported, 13 language unavailable
                if (onDevice && error in setOf(5, 11, 12, 13) && !delivered) {
                    Bus.log("On-device recogniser can't do ${prefs.language} (error $error); using the standard offline recogniser")
                    tryOnDevice = false
                    delivered = true
                    mainHandler.post { listen(onText) }
                    return
                }
                Bus.log("Recogniser error $error")
                lastError = error
                deliver(null)
            }
        })
        r.startListening(intent)
    }

    fun cancel() { runCatching { sr?.cancel() } }
    fun destroy() { runCatching { sr?.destroy() }; sr = null }
}

/** Records your own voice to a WAV file, stopping after a pause. Used for "remind me in my voice". */
object VoiceRecorder {
    @SuppressLint("MissingPermission")
    fun record(file: File, maxMs: Long = 20_000, silenceMs: Long = 1_800, onDone: (Boolean) -> Unit) {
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
                    val now = System.currentTimeMillis()
                    if (frames < 3) { noise += rms / 3; frames++; continue }
                    if (rms > maxOf(500.0, noise * 2.5)) { heard = true; lastLoud = now }
                    if (now - start > maxMs) break
                    if (heard && now - lastLoud > silenceMs) break
                    if (!heard && now - start > 6_000) break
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

/** One-time download of the offline wake-word model (Indian English, small). After this no internet is needed. */
object ModelManager {
    const val URL_STR = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"

    fun dir(ctx: Context) = File(ctx.filesDir, "vosk-model")
    fun ready(ctx: Context) = File(dir(ctx), "am/final.mdl").exists()

    fun download(ctx: Context, progress: (Int) -> Unit, done: (Boolean, String?) -> Unit) {
        thread(name = "model-dl") {
            val target = dir(ctx)
            val tmp = File(ctx.filesDir, "vosk-tmp")
            try {
                tmp.deleteRecursively(); tmp.mkdirs()
                val conn = URL(URL_STR).openConnection() as HttpURLConnection
                conn.connectTimeout = 20_000; conn.readTimeout = 30_000
                val total = conn.contentLengthLong.takeIf { it > 0 } ?: 36_000_000L
                var read = 0L; var lastPct = -1
                val counting = object : java.io.FilterInputStream(conn.inputStream) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        if (n > 0) { read += n; val pct = (read * 100 / total).toInt(); if (pct != lastPct) { lastPct = pct; mainHandler.post { progress(pct) } } }
                        return n
                    }
                }
                ZipInputStream(counting.buffered()).use { zip ->
                    var e = zip.nextEntry
                    while (e != null) {
                        val name = e.name.substringAfter('/', "")  // strip top folder
                        if (name.isNotEmpty() && !name.contains("..")) {
                            val out = File(tmp, name)
                            if (e.isDirectory) out.mkdirs() else { out.parentFile?.mkdirs(); FileOutputStream(out).use { zip.copyTo(it) } }
                        }
                        e = zip.nextEntry
                    }
                }
                conn.disconnect()
                if (!File(tmp, "am/final.mdl").exists()) throw IllegalStateException("model files missing in download")
                target.deleteRecursively()
                if (!tmp.renameTo(target)) throw IllegalStateException("could not move model into place")
                mainHandler.post { done(true, null) }
            } catch (e: Exception) {
                tmp.deleteRecursively()
                mainHandler.post { done(false, e.message) }
            }
        }
    }
}
