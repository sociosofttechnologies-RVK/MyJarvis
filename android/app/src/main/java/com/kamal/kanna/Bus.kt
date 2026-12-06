package com.kamal.kanna

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** In-process log + change notifications, so the screen can show what Kanna heard and said. */
object Bus {
    private val main = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    fun log(s: String) {
        synchronized(lines) {
            lines.addFirst("${fmt.format(Date())}  $s")
            while (lines.size > 80) lines.removeLast()
        }
        changed()
    }

    fun logs(): List<String> = synchronized(lines) { lines.toList() }

    fun changed() { main.post { listeners.forEach { it() } } }
    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }
}

/** Non-null system service lookup. */
inline fun <reified T : Any> android.content.Context.sys(): T = getSystemService(T::class.java)!!
