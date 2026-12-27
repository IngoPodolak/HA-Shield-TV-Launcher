package de.ingo.tvhome

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

/**
 * Läuft dauerhaft im Hintergrund, hält eine Verbindung zu Home Assistant
 * und zeigt beim Klingeln das Kamera-Popup über jeder App.
 */
class HaService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var ws: WebSocket? = null
    private var generation = 0
    private var retryDelay = 5_000L
    private var connectedKey = ""
    private val configListener: () -> Unit = { main.post { reconnectIfChanged(); AvatarOverlay.refresh(this); Webcam.tick(this) } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(1, buildNotification())
        Config.addListener(configListener)
        reporter = { Thread { report() }.start() }
        connect()
        Cinema.start(this)
        Playing.changed = { on -> tell(JSONObject().put("playing", on)) }
        invite = { if (Playing.now) { Diag.add("Taste: Lautsprecher darf 5 Minuten zuhören"); tell(JSONObject().put("invite", INVITE_S)) } }
        Playing.start(this)
        Wake.tick(this)
        Webcam.tick(this)
        main.postDelayed(object : Runnable { override fun run() { Webcam.tick(this@HaService); main.postDelayed(this, 10_000) } }, 10_000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        Config.removeListener(configListener)
        generation++
        ws?.close(1000, null)
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel("ha", "Home Assistant", NotificationManager.IMPORTANCE_MIN)
            )
        }
        return NotificationCompat.Builder(this, "ha")
            .setContentTitle("HA Shield TV Launcher")
            .setContentText("Verbunden mit Home Assistant")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }

    /** Nummern für Nachrichten nach dem Anmelden; 1 bis 4 vergibt connect(). */
    private val number = java.util.concurrent.atomic.AtomicInteger(10)
    @Volatile private var avatarOk = false

    /** Der Avatar-Integration sagen, ob etwas läuft; eine ältere Version kennt das nicht und lehnt es nur ab. */
    private fun tell(what: JSONObject) {
        if (avatarOk) ws?.send(what.put("id", number.incrementAndGet()).put("type", "avatar/playing").toString())
    }

    private fun currentKey(): String {
        val c = Config.get(this)
        return listOf(Config.haUrls(this).joinToString(","), c.optString("haToken"), c.optString("doorbellEntity"),
            if (AvatarOverlay.enabled(this)) AvatarOverlay.display(this) else "").joinToString("|")
    }

    private fun reconnectIfChanged() {
        if (currentKey() != connectedKey) {
            retryDelay = 5_000L
            connect()
        }
    }

    private fun connect() {
        val gen = ++generation
        ws?.close(1000, null)
        ws = null; avatarOk = false
        connectedKey = currentKey()
        val urls = Config.haUrls(this)
        val token = Config.haToken(this)
        val doorbell = Config.get(this).optString("doorbellEntity", "")
        val avatar = AvatarOverlay.enabled(this)
        AvatarOverlay.status = if (avatar) "Home Assistant ist noch nicht verbunden." else "Ausgeschaltet"
        if (urls.isEmpty() || token.isEmpty() || (doorbell.isEmpty() && !avatar)) return
        val url = urls[urlIndex % urls.size]
        var authed = false

        val wsUrl = url.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/api/websocket"
        val req = try { Request.Builder().url(wsUrl).build() } catch (e: Exception) { return }
        ws = TvHomeApp.http.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != generation) return
                val msg = try { JSONObject(text) } catch (e: Exception) { return }
                when (msg.optString("type")) {
                    "auth_required" -> webSocket.send(JSONObject().put("type", "auth").put("access_token", token).toString())
                    "auth_ok" -> {
                        retryDelay = 5_000L
                        authed = true
                        failedInRow = 0
                        Ha.activeUrl = url
                        val trigger = JSONObject().put("platform", "state").put("entity_id", JSONArray().put(doorbell))
                        if (doorbell.isNotEmpty()) webSocket.send(
                            JSONObject().put("id", 1).put("type", "subscribe_trigger").put("trigger", trigger).toString()
                        )
                        if (avatar) webSocket.send(
                            JSONObject().put("id", 2).put("type", "avatar/subscribe").put("display", AvatarOverlay.display(this@HaService))
                                .apply { if (AvatarOverlay.mirrors(this@HaService)) put("mirror", true) }.toString()
                        )
                        // Befehle aus Home Assistant (z. B. Update), Ereignis tv_launcher_command.
                        // Home Assistant verlangt steigende Nummern: daher nach 1 und 2.
                        webSocket.send(JSONObject().put("id", 3).put("type", "subscribe_events").put("event_type", "tv_launcher_command").toString())
                        Thread { report() }.start()
                    }
                    // Ältere Avatar-Integration kennt „mirror“ nicht: ohne noch einmal
                    "result" -> if (msg.optInt("id") == 2 && msg.optJSONObject("error")?.optString("code") == "invalid_format") {
                        webSocket.send(JSONObject().put("id", 4).put("type", "avatar/subscribe").put("display", AvatarOverlay.display(this@HaService)).toString())
                    } else if (msg.optInt("id") == 2 || msg.optInt("id") == 4) {
                        Diag.add("avatar/subscribe: " + (if (msg.optBoolean("success")) "ok" else msg.optJSONObject("error")?.toString()))
                        if (msg.optBoolean("success")) { AvatarOverlay.status = ""; avatarOk = true; tell(JSONObject().put("playing", Playing.now)) }
                        else {
                            // Kurz nach einem Neustart von Home Assistant ist die Integration evtl. noch nicht geladen: später neu verbinden
                            AvatarOverlay.status = AvatarOverlay.MISSING
                            main.postDelayed({ if (gen == generation) connect() }, 20_000)
                        }
                    }
                    "event" -> if (msg.optInt("id") == 3) command(msg.optJSONObject("event")?.optJSONObject("data"))
                        else if (msg.optInt("id") == 2 || msg.optInt("id") == 4) msg.optJSONObject("event")?.let { AvatarOverlay.message(this@HaService, it) }
                        else handleTrigger(msg.optJSONObject("event"))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = scheduleRetry(gen, authed, urls.size)
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = scheduleRetry(gen, authed, urls.size)
        })
    }

    /** Befehl aus Home Assistant: {"command":"update"|"check", "device":"<Name>" (optional)} */
    private fun command(d: JSONObject?) {
        d ?: return
        val dev = d.optString("device", "")
        if (dev.isNotEmpty() && dev != deviceId() && dev != "all") return
        when (d.optString("command")) {
            "update" -> Thread { report(Updater.updateNow(this).ifEmpty { "Update wird installiert" }) }.start()
            // TV-Kamera sperren und freigeben (z. B. als Schalter in Home Assistant)
            "camera_off", "camera_on" -> { Config.merge(this, JSONObject().put("webcamPause", d.optString("command") == "camera_off")); main.postDelayed({ Thread { report() }.start() }, 1500) }
            // Gesprächsart des Avatars: gleichzeitig (Gemini Live) oder nacheinander
            "talk_live", "talk_normal" -> { Config.merge(this, JSONObject().put("avatarTalk", d.optString("command").removePrefix("talk_"))); main.postDelayed({ Thread { report() }.start() }, 500) }
            // Selbst auf das Aktivierungswort hören oder das einem Lautsprecher im Raum überlassen
            "wake_on", "wake_off" -> { Config.merge(this, JSONObject().put("avatarWake", d.optString("command") == "wake_on")); Wake.tick(this); main.postDelayed({ Thread { report() }.start() }, 1500) }
            "check", "log" -> Thread { report() }.start()
            // --- Steuerung durch den Avatar / Home Assistant: App starten, Inhalt öffnen, Wiedergabe ---
            "launch", "app" -> exec { Control.launch(this, d.optString("app", d.optString("arg"))) }
            "open", "url", "deeplink" -> exec { Control.open(this, d.optString("url", d.optString("arg")), d.optString("app")) }
            "youtube" -> exec { Control.youtube(this, d.optString("query", d.optString("arg")), d.optString("video", d.optString("video_id"))) }
            "media", "playback" -> exec { Control.media(this, d.optString("action", d.optString("arg"))) }
            "nav", "navigate" -> exec { Control.nav(this, d.optString("action", d.optString("arg"))) }
        }
    }

    /** Steuerbefehl im UI-Thread ausführen und das Ergebnis als last_result an Home Assistant zurückmelden. */
    private fun exec(block: () -> String) {
        main.post { val r = try { block() } catch (e: Exception) { "Fehler: ${e.message}" }; Thread { report(r) }.start() }
    }

    private fun deviceId() = android.os.Build.MODEL.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "tv" }

    /** Version als Sensor in Home Assistant melden: sensor.tv_launcher_<gerät> */
    private fun report(result: String = "") {
        val info = try { JSONObject(Updater.check()) } catch (e: Exception) { JSONObject() }
        val attr = JSONObject().put("friendly_name", "TV Launcher ${android.os.Build.MODEL}")
            .put("icon", "mdi:television").put("device", deviceId())
            .put("installed", BuildConfig.VERSION_CODE).put("latest", info.optInt("latest", 0))
            .put("update_available", info.optBoolean("available")).put("last_result", result)
            .put("command_event", "tv_launcher_command")
            .put("avatar_status", AvatarOverlay.status)
            .put("mic_used", MicService.used).put("mic_peak", MicService.peak)
            .put("mic_error", MicService.lastError).put("mic_reopened", MicService.reopened).put("mic_usb", MicService.hasUsb(this)).put("wake", Wake.status).put("playing", Playing.now)
            .put("avatar_talk", Config.get(this).optString("avatarTalk", "normal"))
            .put("webcam", Webcam.info(this)).put("load", load())
            .put("log", org.json.JSONArray(Diag.all()))
        Ha.post(this, "/api/states/sensor.tv_launcher_${deviceId()}", JSONObject().put("state", BuildConfig.VERSION_CODE.toString()).put("attributes", attr))
    }

    private var ticks = HashMap<String, Pair<String, Long>>()
    private fun threadTicks(): HashMap<String, Pair<String, Long>> {
        val out = HashMap<String, Pair<String, Long>>()
        java.io.File("/proc/self/task").listFiles()?.forEach { f ->
            try {
                val s = java.io.File(f, "stat").readText(); val a = s.indexOf('('); val b = s.lastIndexOf(')')
                val t = s.substring(b + 2).split(' ')
                out[f.name] = s.substring(a + 1, b) to (t[11].toLong() + t[12].toLong())
            } catch (_: Exception) {}
        }
        return out
    }
    private var cpuAt = 0L
    private var cpuMs = 0L
    /** Wie viel Rechenzeit diese App seit dem letzten Bericht gebraucht hat und wie viel Speicher frei ist */
    private fun load(): JSONObject {
        val now = android.os.SystemClock.elapsedRealtime(); val used = android.os.Process.getElapsedCpuTime()
        val pct = if (cpuAt > 0 && now > cpuAt) (used - cpuMs) * 100 / (now - cpuAt) else 0
        val threads = JSONObject(); val secs = (now - cpuAt) / 1000.0
        if (cpuAt > 0) {
            // Welche Teile der App rechnen: Prozent eines Kerns seit dem letzten Bericht
            val seen = threadTicks(); val byName = HashMap<String, Long>()
            for ((id, v) in seen) byName.merge(v.first, v.second - (ticks[id]?.second ?: 0L), Long::plus)
            byName.entries.sortedByDescending { it.value }.take(10).forEach { val p = Math.round(it.value / secs); if (p > 0) threads.put(it.key, p) }
            ticks = seen
        } else ticks = threadTicks()
        cpuAt = now; cpuMs = used
        val m = android.app.ActivityManager.MemoryInfo(); (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(m)
        return JSONObject().put("app_cpu_percent", pct).put("threads", threads).put("free_mb", m.availMem / 1048576).put("total_mb", m.totalMem / 1048576).put("low_memory", m.lowMemory)
    }

    private var urlIndex = 0
    private var failedInRow = 0

    /** Erst die anderen Adressen durchprobieren, danach immer länger warten. */
    private fun scheduleRetry(gen: Int, wasAuthed: Boolean, urlCount: Int) {
        if (gen != generation) return
        if (AvatarOverlay.enabled(this)) AvatarOverlay.status = "Home Assistant ist gerade nicht erreichbar."
        if (!wasAuthed) { urlIndex++; failedInRow++ }
        val delay = if (!wasAuthed && failedInRow < urlCount) 1_000L else retryDelay
        if (failedInRow >= urlCount) { failedInRow = 0; retryDelay = (retryDelay * 2).coerceAtMost(120_000L) }
        main.postDelayed({ if (gen == generation) connect() }, delay)
    }

    private fun handleTrigger(event: JSONObject?) {
        val trig = event?.optJSONObject("variables")?.optJSONObject("trigger") ?: return
        val to = trig.optJSONObject("to_state") ?: return
        val from = trig.optJSONObject("from_state")
        val entity = to.optString("entity_id")
        val newS = to.optString("state")
        val oldS = from?.optString("state") ?: ""
        if (newS == "unavailable" || newS == "unknown" || newS == oldS) return
        val domain = entity.substringBefore('.')
        val ringing = when (domain) {
            "binary_sensor", "input_boolean", "switch" -> newS == "on"
            else -> from != null
        }
        if (!ringing) return
        ring()
    }

    /** Wird auch vom „Popup testen“-Knopf aufgerufen. */
    fun ring() = ringNow(this)

    companion object {
        private const val INVITE_S = 300
        /** Mikrofontaste gedrückt: Läuft ein Film, darf der Lautsprecher im Raum eine Weile wieder zuhören. */
        @Volatile var invite: (() -> Unit)? = null

        /** Sensor neu melden (z. B. nach einem Gespräch mit dem Avatar). */
        @Volatile var reporter: (() -> Unit)? = null

        fun ringNow(ctx: android.content.Context) {
            val cfg = Config.get(ctx)
            if (!cfg.optBoolean("popupEnabled", true)) return
            val cam = cfg.optString("cameraEntity", "")
            Media.pauseIfPlaying(ctx)
            Thread {
                val live = cfg.optString("popupCam", "live") == "live"
                val camUrl = if (cam.isNotEmpty()) Ha.cameraUrl(ctx, cam, live) else null
                // Flüssiges Live-Video in voller Auflösung; der Bild-Stream dient nur als Platzhalter/Notlösung.
                val hls = if (cam.isNotEmpty() && live) Ha.streamUrl(ctx, Ha.bestCamera(ctx, cam)) else null
                Overlay.show(ctx, camUrl, cfg.optString("popupTitle", "Es klingelt an der Haustür"), hls)
            }.start()
        }
    }
}
