package de.ingo.tvhome

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Base64
import androidx.core.app.NotificationCompat
import kotlin.math.abs

/**
 * Nimmt während eines Gesprächs mit dem Avatar das Mikrofon auf (am Fernseher: das der Fernbedienung).
 * Als eigener Vordergrunddienst mit Typ „Mikrofon“, denn seit Android 11 hören Apps im Hintergrund sonst nur Stille.
 * Er muss gestartet werden, solange ein Fenster der App sichtbar ist.
 */
class MicService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel("mic", "Gespräch mit dem Avatar", NotificationManager.IMPORTANCE_MIN))
            val n: Notification = NotificationCompat.Builder(this, "mic").setContentTitle("Avatar hört zu")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now).setPriority(NotificationCompat.PRIORITY_MIN).build()
            if (Build.VERSION.SDK_INT >= 30) startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(2, n)
            Diag.add("mic: Dienst im Vordergrund")
        } catch (e: Exception) { lastError = "Dienst: ${e.message}"; Diag.add("mic: $lastError") }
        pending = false
        if (!keep) { active = false; stopSelf(); return START_NOT_STICKY }
        active = true
        if (wanted) record(applicationContext)
        return START_NOT_STICKY
    }

    override fun onDestroy() { active = false; run++; super.onDestroy() }

    companion object {
        const val RATE = 16000
        private const val CHUNK = 1024
        /** Ab diesem Pegel ist es echter Ton; darunter nur Rauschen eines stummen Eingangs (die Shield liefert z. B. Werte um 3). */
        private const val LOUD = 40
        private const val GOOD = "good2"
        @Volatile private var wanted = false
        @Volatile private var run = 0
        /** Dienst angefordert, aber noch nicht da: vorher beenden würde die App abstürzen lassen. */
        @Volatile private var pending = false
        /** Dienst läuft. Er bleibt das ganze Gespräch über an; nur die Aufnahme wird pausiert. */
        @Volatile private var active = false
        @Volatile private var keep = false
        @Volatile private var sink: ((ByteArray) -> Unit)? = null
        /** Zuletzt benutztes Mikrofon und lautester Wert, für die Einstellungen. */
        @Volatile var used = ""
        @Volatile var peak = 0
        @Volatile var lastError = ""
        /** Wie oft das Mikrofon nach Stille neu geöffnet wurde. */
        @Volatile var reopened = 0

        /** Hört zwischen den Gesprächen auf das Aktivierungswort (null: aus). */
        @Volatile private var idleSink: ((ByteArray) -> Unit)? = null

        fun idle(ctx: Context, to: ((ByteArray) -> Unit)?) {
            val wasIdle = idleSink != null && sink == idleSink
            idleSink = to
            if (to != null) { if (!wanted || wasIdle) start(ctx, to) }
            else if (wasIdle) end(ctx)
        }

        fun start(ctx: Context, to: (ByteArray) -> Unit) {
            val was = wanted
            sink = to; wanted = true; keep = true; peak = 0; lastError = ""
            Diag.add("mic start active=$active pending=$pending")
            // Läuft der Dienst schon, nur die Aufnahme wieder aufnehmen: ein neuer Start aus dem Hintergrund bekäme kein Mikrofon.
            // Nimmt er schon auf (Aktivierungswort), bekommt der Avatar einfach den Ton.
            if (active) { if (!was) record(ctx.applicationContext); return }
            if (pending) return
            val i = Intent(ctx, MicService::class.java)
            try { pending = true; ctx.startForegroundService(i) } catch (e: Exception) {
                pending = false
                // Dienst nicht erlaubt: trotzdem versuchen, solange die App sichtbar ist
                lastError = "Dienst: ${e.message}"; record(ctx.applicationContext)
            }
        }

        /** Mikrofontaste erneut gedrückt: die Fernbedienung sendet wieder Ton, also Aufnahme frisch öffnen. */
        fun kick(ctx: Context) { if (wanted && active) { Diag.add("mic: neu öffnen (Taste)"); record(ctx.applicationContext) } }

        /** Aufnahme pausieren, Dienst behalten (zwischen zwei Runden eines Gesprächs). */
        fun stop(ctx: Context) {
            // Mit Aktivierungswort läuft die Aufnahme weiter und geht wieder an die Erkennung
            idleSink?.let { if (active || pending) { sink = it; return } }
            wanted = false; sink = null; run++
        }

        /** Gespräch vorbei: Aufnahme und Dienst beenden. */
        fun end(ctx: Context) {
            if (idleSink != null && (active || pending)) { stop(ctx); return }
            wanted = false; sink = null; run++; keep = false
            if (!pending) { active = false; ctx.stopService(Intent(ctx, MicService::class.java)) }
        }

        private fun usb(w: Way) = w.device?.type.let { it == AudioDeviceInfo.TYPE_USB_DEVICE || it == AudioDeviceInfo.TYPE_USB_HEADSET || it == AudioDeviceInfo.TYPE_USB_ACCESSORY }

        /** Ist ein USB-Mikrofon eingesteckt? Dann kann der Avatar dauerhaft zuhören (z. B. auf ein Aktivierungswort). */
        fun hasUsb(ctx: Context): Boolean = (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
            .getDevices(AudioManager.GET_DEVICES_INPUTS).any { it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY }

        private class Way(val name: String, val source: Int, val device: AudioDeviceInfo?)

        private fun ways(ctx: Context): List<Way> {
            // Eingebaute Mikrofone zuerst: über diesen Weg kommt an der Shield der Ton der Fernbedienung
            val list = arrayListOf<Way>()
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            for (d in am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                // BUS (21): interner Audioeingang der Shield ohne Mikrofon dahinter
                if (d.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX || d.type == AudioDeviceInfo.TYPE_HDMI || d.type == AudioDeviceInfo.TYPE_FM_TUNER ||
                    d.type == AudioDeviceInfo.TYPE_TELEPHONY || d.type == AudioDeviceInfo.TYPE_BUS) continue
                list.add(Way("${d.productName} (${d.type})", MediaRecorder.AudioSource.VOICE_RECOGNITION, d))
            }
            // USB-Mikrofon vor allem anderen (hört dauerhaft, nicht nur nach Tastendruck), dann die Fernbedienung
            list.sortBy { when (it.device?.type) {
                AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> 0
                AudioDeviceInfo.TYPE_BUILTIN_MIC -> 1
                else -> 2 } }
            list.add(Way("Standard", MediaRecorder.AudioSource.VOICE_RECOGNITION, null))
            list.add(Way("Mikrofon", MediaRecorder.AudioSource.MIC, null))
            val good = ctx.getSharedPreferences("mic", Context.MODE_PRIVATE).getString(GOOD, "")
            // was zuletzt funktioniert hat, zuerst – ein eingestecktes USB-Mikrofon aber immer vorn
            return list.sortedBy { if (usb(it)) 0 else if (it.name == good) 1 else 2 }
        }

        /** Nimmt auf; liefert ein Weg nur völlige Stille (lauter Nullen), kommt der nächste dran. */
        @SuppressLint("MissingPermission")
        private fun record(ctx: Context) {
            val id = ++run
            Thread {
                val all = ways(ctx)
                var i = 0
                while (id == run && wanted) {
                    val w = all[i % all.size]
                    val rec = try {
                        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                        AudioRecord.Builder().setAudioSource(w.source)
                            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                            .setBufferSizeInBytes(maxOf(min, CHUNK * 8)).build().also { r -> w.device?.let { r.preferredDevice = it } }
                    } catch (e: Exception) { lastError = e.message ?: "Aufnahme"; Diag.add("mic ${w.name}: $lastError"); null }
                    var alive = false
                    try {
                        if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                            rec.startRecording()
                            used = w.name
                            Diag.add("mic ${w.name}: offen, state=${rec.recordingState}")
                            val buf = ShortArray(CHUNK); val out = ByteArray(CHUNK * 2)
                            // Ein USB-Mikrofon ist auch in einem stillen Raum das richtige; nur bei völliger Stille weitersuchen
                            val loud = if (usb(w)) 2 else LOUD
                            var zeros = 0; var quiet = 0; var wayPeak = 0
                            while (id == run && wanted) {
                                val n = rec.read(buf, 0, CHUNK)
                                if (n <= 0) break
                                var top = 0
                                for (k in 0 until n) { val v = buf[k].toInt(); if (abs(v) > top) top = abs(v); out[2 * k] = v.toByte(); out[2 * k + 1] = (v shr 8).toByte() }
                                if (top > peak) peak = top
                                if (top > wayPeak) wayPeak = top
                                if (top >= loud && !alive) {
                                    alive = true; Diag.add("mic ${w.name}: Ton kommt (Pegel $top)")
                                    ctx.getSharedPreferences("mic", Context.MODE_PRIVATE).edit().putString(GOOD, w.name).apply()
                                }
                                sink?.invoke(if (n == CHUNK) out else out.copyOf(2 * n))
                                // gut 1,5 s nur Nullen: Weg taugt nicht, oder die Fernbedienung hat ihr Mikrofon abgeschaltet (neu öffnen)
                                if (top == 0) { if (++zeros > (if (alive) 24 else 48)) { if (alive) reopened++; Diag.add("mic ${w.name}: nur Nullen (alive=$alive)"); break } } else zeros = 0
                                // noch kein echter Ton: nach gut 1,5 s den nächsten Eingang probieren
                                if (!alive) { if (top < loud) { if (++quiet > 48) { Diag.add("mic ${w.name}: zu leise (Pegel $wayPeak), nächster"); break } } else quiet = 0 }
                            }
                        }
                    } catch (e: Exception) { lastError = e.message ?: "Aufnahme"; Diag.add("mic ${w.name}: $lastError") }
                    if (rec != null && rec.state != AudioRecord.STATE_INITIALIZED) Diag.add("mic ${w.name}: nicht initialisiert")
                    try { rec?.stop() } catch (_: Exception) {}
                    rec?.release()
                    if (id == run && wanted) { if (!alive) i++; Thread.sleep(if (alive) 120 else if (i % all.size == 0) 400 else 60) }
                }
            }.apply { isDaemon = true; priority = Thread.MAX_PRIORITY }.start()
        }

        fun base64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)
    }
}
