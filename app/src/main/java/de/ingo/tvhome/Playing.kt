package de.ingo.tvhome

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * Merkt, ob auf dem Shield gerade etwas läuft (Film, Musik, egal in welcher App), und sagt es der Integration
 * „Avatar“: Solange überhört ein Sprachlautsprecher im selben Raum das Aktivierungswort, denn es kommt
 * dann oft aus dem Fernseher.
 */
object Playing {
    private const val ON_MS = 1500L
    private const val OFF_MS = 5000L // Spulen, Laden und die Pause vor der nächsten Folge überbrücken
    private val main = Handler(Looper.getMainLooper())
    private var started = false
    private var since = 0L
    @Volatile var now = false
        private set
    /** Bekommt jede Änderung. */
    @Volatile var changed: ((Boolean) -> Unit)? = null

    fun start(ctx: Context) {
        if (started) return
        started = true
        val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        main.post(object : Runnable {
            override fun run() {
                try { tick(am.isMusicActive) } catch (_: Exception) {}
                main.postDelayed(this, 500)
            }
        })
    }

    private fun tick(sound: Boolean) {
        val t = android.os.SystemClock.elapsedRealtime()
        // Spricht der Avatar selbst, sagt der Ton nichts über den Film: Zustand behalten
        if (sound == now || AvatarOverlay.speaksHere()) { since = 0; return }
        if (since == 0L) since = t
        if (t - since < (if (sound) ON_MS else OFF_MS)) return
        since = 0; now = sound
        Diag.add("Wiedergabe: " + (if (sound) "läuft" else "aus"))
        changed?.invoke(sound)
    }
}
