package de.ingo.tvhome

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Kurzes Protokoll für die Fehlersuche; wird mit dem Sensor an Home Assistant gemeldet. */
object Diag {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.GERMANY)

    @Synchronized fun add(s: String) {
        android.util.Log.i("tvhome", s.take(300))
        lines.addLast(fmt.format(Date()) + " " + s.take(300))
        while (lines.size > 60) lines.removeFirst()
    }

    @Synchronized fun all(): List<String> = lines.toList()
}
