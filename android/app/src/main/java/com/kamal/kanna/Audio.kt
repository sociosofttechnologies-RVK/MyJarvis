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
            override fun onRmsChanged(rmsdB: Float) { LiveMic.fromDb(rmsdB) }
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

    /** Stop listening now and use what was heard so far (tap on the mic). */
    fun finish() { runCatching { sr?.stopListening() } }
    fun cancel() { runCatching { sr?.cancel() } }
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
