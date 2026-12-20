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
        } catch (e: Exception) { lastError = "Dienst: ${e.message}" }
        pending = false
        if (!wanted) stopSelf() else record(applicationContext)
        return START_NOT_STICKY
    }

    companion object {
        const val RATE = 16000
        private const val CHUNK = 1024
        @Volatile private var wanted = false
        @Volatile private var run = 0
        /** Dienst angefordert, aber noch nicht da: vorher beenden würde die App abstürzen lassen. */
        @Volatile private var pending = false
        @Volatile private var sink: ((ByteArray) -> Unit)? = null
        /** Zuletzt benutztes Mikrofon und lautester Wert, für die Einstellungen. */
        @Volatile var used = ""
        @Volatile var peak = 0
        @Volatile var lastError = ""

        fun start(ctx: Context, to: (ByteArray) -> Unit) {
            sink = to; wanted = true; peak = 0; lastError = ""
            val i = Intent(ctx, MicService::class.java)
            try { pending = true; ctx.startForegroundService(i) } catch (e: Exception) {
                pending = false
                // Dienst nicht erlaubt: trotzdem versuchen, solange die App sichtbar ist
                lastError = "Dienst: ${e.message}"; record(ctx.applicationContext)
            }
        }

        fun stop(ctx: Context) {
            wanted = false; sink = null; run++
            if (!pending) ctx.stopService(Intent(ctx, MicService::class.java))
        }

        private class Way(val name: String, val source: Int, val device: AudioDeviceInfo?)

        private fun ways(ctx: Context): List<Way> {
            val list = arrayListOf(
                Way("Standard", MediaRecorder.AudioSource.VOICE_RECOGNITION, null),
                Way("Mikrofon", MediaRecorder.AudioSource.MIC, null)
            )
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            for (d in am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                if (d.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX || d.type == AudioDeviceInfo.TYPE_HDMI || d.type == AudioDeviceInfo.TYPE_FM_TUNER || d.type == AudioDeviceInfo.TYPE_TELEPHONY) continue
                list.add(Way("${d.productName} (${d.type})", MediaRecorder.AudioSource.VOICE_RECOGNITION, d))
            }
            // was zuletzt funktioniert hat, zuerst
            val good = ctx.getSharedPreferences("mic", Context.MODE_PRIVATE).getString("good", "")
            return list.sortedBy { if (it.name == good) 0 else 1 }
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
                    } catch (e: Exception) { lastError = e.message ?: "Aufnahme"; null }
                    var alive = false
                    try {
                        if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                            rec.startRecording()
                            used = w.name
                            val buf = ShortArray(CHUNK); val out = ByteArray(CHUNK * 2)
                            var zeros = 0
                            while (id == run && wanted) {
                                val n = rec.read(buf, 0, CHUNK)
                                if (n <= 0) break
                                var top = 0
                                for (k in 0 until n) { val v = buf[k].toInt(); if (abs(v) > top) top = abs(v); out[2 * k] = v.toByte(); out[2 * k + 1] = (v shr 8).toByte() }
                                if (top > peak) peak = top
                                if (top > 0 && !alive) {
                                    alive = true
                                    ctx.getSharedPreferences("mic", Context.MODE_PRIVATE).edit().putString("good", w.name).apply()
                                }
                                sink?.invoke(if (n == CHUNK) out else out.copyOf(2 * n))
                                if (!alive && ++zeros > 24) break // gut 1,5 s nur Nullen
                            }
                        }
                    } catch (e: Exception) { lastError = e.message ?: "Aufnahme" }
                    try { rec?.stop() } catch (_: Exception) {}
                    rec?.release()
                    if (id == run && wanted) { i++; Thread.sleep(if (i % all.size == 0) 400 else 60) }
                }
            }.apply { isDaemon = true; priority = Thread.MAX_PRIORITY }.start()
        }

        fun base64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)
    }
}
