package com.kamal.kanna

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.kamal.kanna.core.BrainView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Talks to Kanna Brain on the home PC over home Wi-Fi. Every call has a short timeout;
 * when the PC can't be reached Kanna keeps working with its own rules and the last saved plan.
 */
class BrainClient(ctx: Context) {
    private val app = ctx.applicationContext
    private val prefs = Prefs(app)
    private val main = Handler(Looper.getMainLooper())
    private val cacheFile = File(app.filesDir, "brain.json")

    fun configured() = prefs.brainAddress.isNotBlank() && prefs.brainKey.isNotBlank()

    /** Blocking HTTP call. Returns null on any failure. Never call on the main thread. */
    fun call(path: String, body: JSONObject?, timeoutMs: Int): JSONObject? {
        if (!configured()) return null
        val addr = prefs.brainAddress.trim().removePrefix("http://").trimEnd('/')
        return try {
            val c = URL("http://$addr$path").openConnection() as HttpURLConnection
            c.connectTimeout = minOf(timeoutMs, 3000); c.readTimeout = timeoutMs
            c.setRequestProperty("X-Kanna-Key", prefs.brainKey.trim())
            if (body != null) {
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            c.disconnect()
            if (code == 401) Bus.log("PC brain refused the key. Check the Brain key in Settings.")
            if (code in 200..299) JSONObject(text) else null
        } catch (e: Exception) {
            null
        }
    }

    private fun async(work: () -> String?, cb: (String?) -> Unit) {
        thread(name = "brain") { val r = runCatching(work).getOrNull(); main.post { cb(r) } }
    }

    fun understand(text: String, timeoutMs: Int = 8000, cb: (String?) -> Unit) = async({
        val r = call("/understand", JSONObject().put("text", text), timeoutMs)
        r?.takeIf { it.optBoolean("ok") && it.optDouble("confidence", 0.0) >= 0.4 }?.optString("command")?.takeIf { it.isNotBlank() }
    }, cb)

    fun ask(kind: String, text: String, cb: (String?) -> Unit) = async({
        call("/ask", JSONObject().put("kind", kind).put("text", text), 45_000)?.optString("say")?.takeIf { it.isNotBlank() }
    }, cb)

    fun health(cb: (String?) -> Unit) = async({
        val h = call("/health", null, 4000) ?: return@async null
        val ollama = if (h.optBoolean("ollama")) "AI model ready (${h.optString("fast_model")} / ${h.optString("deep_model")})" else "Ollama not running on the PC"
        "Connected to PC brain. $ollama."
    }, cb)

    fun syncAsync(cb: ((Boolean) -> Unit)? = null) = thread(name = "brain-sync") {
        val ok = syncBlocking(30_000)
        cb?.let { main.post { it(ok) } }
    }

    /** Sends the phone's data, saves the reply (plan, priorities, profile). Returns true on success. */
    fun syncBlocking(timeoutMs: Int): Boolean {
        if (!configured()) return false
        val db = Db.get(app)
        val since = System.currentTimeMillis() - 120L * 24 * 3600 * 1000
        val body = JSONObject()
        body.put("projects", JSONArray().apply {
            for (p in db.projects()) put(JSONObject().put("id", p.id).put("name", p.name).put("stream", p.stream)
                .put("priority", p.priority.name).put("status", p.status.name).put("parked", p.parked).put("created", p.created))
        })
        val entries = (db.entriesSince(since) + db.openEntries()).distinctBy { it.id }
        body.put("entries", JSONArray().apply {
            for (e in entries) put(JSONObject().put("id", e.id).put("projectId", e.projectId ?: JSONObject.NULL)
                .put("kind", e.kind.name).put("text", e.text).put("priority", e.priority.name)
                .put("dueAt", e.dueAt ?: JSONObject.NULL).put("hasTime", e.hasTime).put("open", e.open)
                .put("created", e.created).put("doneAt", e.doneAt ?: JSONObject.NULL).put("missedCount", e.missedCount))
        })
        body.put("events", JSONArray().apply {
            for (v in db.events(since)) put(JSONObject().put("id", v.id).put("type", v.type)
                .put("entryId", v.entryId ?: JSONObject.NULL).put("projectId", v.projectId ?: JSONObject.NULL)
                .put("at", v.at).put("info", v.info))
        })
        val teach = runCatching { JSONArray(prefs.pendingTeachings) }.getOrDefault(JSONArray())
        body.put("teachings", teach)
        val r = call("/sync", body, timeoutMs) ?: return false
        if (!r.optBoolean("ok")) return false
        runCatching { cacheFile.writeText(r.toString()) }
        prefs.pendingTeachings = "[]"
        prefs.lastSync = System.currentTimeMillis()
        Bus.log("Synced with PC brain")
        Bus.changed()
        return true
    }

    fun teachLater(text: String) {
        val arr = runCatching { JSONArray(prefs.pendingTeachings) }.getOrDefault(JSONArray())
        arr.put(JSONObject().put("text", text).put("at", System.currentTimeMillis()))
        prefs.pendingTeachings = arr.toString()
    }

    // ---------- last reply, used when the PC isn't reachable ----------

    fun cache(): JSONObject? = runCatching { JSONObject(cacheFile.readText()) }.getOrNull()

    fun view(): BrainView? {
        val plan = cache()?.optJSONObject("plan") ?: return null
        val nudges = plan.optJSONArray("nudges")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
        return BrainView(plan.optString("date"), plan.optString("plan_spoken"), nudges)
    }

    fun profileSummary(): String? = cache()?.optJSONObject("profile")?.optString("summary")?.takeIf { it.isNotBlank() }

    fun topReason(): String? = cache()?.optJSONArray("priorities")?.optJSONObject(0)?.optString("reason")?.takeIf { it.isNotBlank() }
}
