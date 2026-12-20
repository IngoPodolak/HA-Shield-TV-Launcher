package de.ingo.tvhome

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File
import java.util.concurrent.Executors

/**
 * Fernbedienung vom Handy aus.
 * Steuerkreuz, Zurück, Home usw. funktionieren in allen Apps über das Netzwerk-Debugging des Shield
 * (HA Shield TV Launcher verbindet sich mit sich selbst; beim ersten Mal fragt der Fernseher einmal nach Erlaubnis).
 * Wiedergabe-Tasten gehen direkt und ohne Verzögerung.
 */
object Remote {
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var dadb: Dadb? = null
    @Volatile var lastError: String = ""
    /** null = noch nicht geprüft; false = kein Debugging (z. B. Google TV) -> Android-TV-Fernbedienung nutzen */
    @Volatile var adbWorks: Boolean? = null
    const val NEED_PAIR = "Bitte einmal mit dem Fernseher koppeln (Knopf unten)."

    private val KEYS = mapOf(
        "up" to KeyEvent.KEYCODE_DPAD_UP, "down" to KeyEvent.KEYCODE_DPAD_DOWN,
        "left" to KeyEvent.KEYCODE_DPAD_LEFT, "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
        "ok" to KeyEvent.KEYCODE_DPAD_CENTER, "back" to KeyEvent.KEYCODE_BACK,
        "home" to KeyEvent.KEYCODE_HOME, "menu" to KeyEvent.KEYCODE_MENU,
        "volup" to KeyEvent.KEYCODE_VOLUME_UP, "voldown" to KeyEvent.KEYCODE_VOLUME_DOWN,
        "mute" to KeyEvent.KEYCODE_VOLUME_MUTE, "settings" to KeyEvent.KEYCODE_SETTINGS,
        "search" to KeyEvent.KEYCODE_SEARCH, "power" to KeyEvent.KEYCODE_SLEEP
    )
    private val MEDIA = mapOf(
        "playpause" to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        "rewind" to KeyEvent.KEYCODE_MEDIA_REWIND, "forward" to KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
        "next" to KeyEvent.KEYCODE_MEDIA_NEXT, "prev" to KeyEvent.KEYCODE_MEDIA_PREVIOUS
    )

    private fun conn(ctx: Context): Dadb {
        dadb?.let { return it }
        val dir = File(ctx.filesDir, "adb").apply { mkdirs() }
        val priv = File(dir, "adbkey"); val pub = File(dir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
        val d = Dadb.create("127.0.0.1", 5555, AdbKeyPair.read(priv, pub))
        dadb = d
        return d
    }

    private fun shell(ctx: Context, cmd: String): Boolean {
        for (attempt in 0..1) {
            try {
                conn(ctx).shell(cmd)
                lastError = ""
                return true
            } catch (e: Throwable) {
                try { dadb?.close() } catch (_: Throwable) {}
                dadb = null
                lastError = "Keine Verbindung. Ist am Shield „Netzwerk-Debugging“ an und wurde „Zulassen“ bestätigt?"
            }
        }
        return false
    }

    /** Befehl abwarten (nicht im Hauptfaden aufrufen). */
    fun run(ctx: Context, cmd: String): Boolean = try { io.submit<Boolean> { shell(ctx, cmd) }.get(40, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) { false }

    /** Gibt true zurück, wenn der Befehl verstanden wurde (die Ausführung läuft im Hintergrund). */
    fun key(ctx: Context, name: String): Boolean {
        MEDIA[name]?.let { code ->
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val t = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
            return true
        }
        val code = KEYS[name] ?: return false
        if (adbWorks == false && Atv.isPaired(ctx)) {
            io.execute { if (!Atv.key(ctx, code)) lastError = Atv.lastError }
            return true
        }
        io.execute {
            if (shell(ctx, "input keyevent $code")) adbWorks = true
            else {
                adbWorks = false
                lastError = if (!Atv.isPaired(ctx)) NEED_PAIR else if (Atv.key(ctx, code)) "" else Atv.lastError
            }
        }
        return true
    }

    /** Text in das aktuell aktive Eingabefeld schreiben (z. B. Suche in Netflix). */
    fun text(ctx: Context, text: String): Boolean {
        val clean = text.take(200).replace("\n", " ")
        if (clean.isEmpty()) return false
        val escaped = clean.map { c ->
            when {
                c == ' ' -> "%s"
                c.isLetterOrDigit() && c.code < 128 -> c.toString()
                c in ".,-_@:/+" -> c.toString()
                else -> "\\" + c
            }
        }.joinToString("")
        if (adbWorks == false && Atv.isPaired(ctx)) { io.execute { Atv.text(ctx, clean) }; return true }
        io.execute { if (!shell(ctx, "input text '$escaped'") && Atv.isPaired(ctx)) Atv.text(ctx, clean) }
        return true
    }

    /**
     * Update ohne Rückfrage installieren: APK auf den Shield kopieren und per Paketmanager installieren.
     * Der Befehl läuft im Hintergrund weiter, auch wenn HA Shield TV Launcher dabei beendet wird, und startet die App danach neu.
     */
    fun installApk(ctx: Context, apk: File): Boolean {
        return try {
            val d = conn(ctx)
            d.push(apk, "/data/local/tmp/tvhome-update.apk")
            d.shell("nohup sh -c 'sleep 1; pm install -r /data/local/tmp/tvhome-update.apk && am start -n ${ctx.packageName}/.MainActivity; rm -f /data/local/tmp/tvhome-update.apk' >/dev/null 2>&1 &")
            true
        } catch (e: Throwable) {
            try { dadb?.close() } catch (_: Throwable) {}
            dadb = null
            lastError = "Keine Debugging-Verbindung"
            false
        }
    }

    /** Verbindung prüfen (löst beim ersten Mal die Abfrage am Fernseher aus). */
    fun test(ctx: Context): Boolean {
        if (shell(ctx, "echo ok")) { adbWorks = true; return true }
        adbWorks = false
        if (Atv.isPaired(ctx)) { lastError = ""; return true }
        lastError = NEED_PAIR
        return false
    }
}
