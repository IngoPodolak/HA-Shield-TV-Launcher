package de.ingo.tvhome

import android.content.Context
import android.os.Handler
import android.os.Looper
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

/**
 * Hört über ein USB-Mikrofon dauerhaft auf das Aktivierungswort (z. B. „Argus“) und startet dann den Avatar.
 * Erkannt wird in Home Assistant (openWakeWord): der Ton geht an eine Assist-Pipeline, in der ein
 * Aktivierungswort eingestellt ist. Während eines Gesprächs bekommt der Avatar das Mikrofon.
 */
object Wake {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    @Volatile private var ws: WebSocket? = null
    @Volatile private var handler = -1
    @Volatile private var running = false
    @Volatile var status = "aus"

    fun wanted(ctx: Context) = Config.get(ctx).optBoolean("avatarWake", true) && AvatarOverlay.enabled(ctx) && MicService.hasUsb(ctx)

    /** Regelmäßig prüfen: an, wenn gewünscht und der Avatar zu ist. */
    fun tick(ctx: Context) {
        app = ctx.applicationContext
        val want = wanted(app)
        val on = want && !AvatarOverlay.busy()
        if (on && !running) start() else if (!on && running) stop("pausiert")
        // Aufnahme nur ganz beenden, wenn das Aktivierungswort aus ist oder kein USB-Mikrofon steckt
        // (ein Neustart der Aufnahme aus dem Hintergrund bekäme vom System kein Mikrofon)
        if (!want) main.post { MicService.idle(app, null) }
        main.removeCallbacksAndMessages(TICK)
        main.postAtTime({ tick(app) }, TICK, android.os.SystemClock.uptimeMillis() + 3000)
    }
    private val TICK = Any()

    private fun start() {
        val url = Config.haUrl(app); val token = Config.haToken(app)
        if (url.isEmpty() || token.isEmpty()) return
        running = true; handler = -1; status = "verbinde"
        val wsUrl = url.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/api/websocket"
        ws = TvHomeApp.http.newWebSocket(Request.Builder().url(wsUrl).build(), object : okhttp3.WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket != ws) return
                val m = try { JSONObject(text) } catch (e: Exception) { return }
                when (m.optString("type")) {
                    "auth_required" -> webSocket.send(JSONObject().put("type", "auth").put("access_token", token).toString())
                    "auth_ok" -> webSocket.send(JSONObject().put("id", 1).put("type", "assist_pipeline/pipeline/list").toString())
                    "result" -> if (m.optInt("id") == 1) {
                        val list = m.optJSONObject("result")?.optJSONArray("pipelines")
                        var id = ""
                        for (i in 0 until (list?.length() ?: 0)) { val p = list!!.getJSONObject(i); if (p.optString("wake_word_entity").isNotEmpty() && p.optString("wake_word_id").isNotEmpty()) { id = p.optString("id"); break } }
                        if (id.isEmpty()) { fail("In Home Assistant hat keine Assist-Pipeline ein Aktivierungswort"); return }
                        webSocket.send(JSONObject().put("id", 2).put("type", "assist_pipeline/run").put("pipeline", id)
                            .put("start_stage", "wake_word").put("end_stage", "wake_word").put("timeout", 3600)
                            .put("input", JSONObject().put("sample_rate", MicService.RATE).put("timeout", 0)).toString())
                    } else if (m.optInt("id") == 2 && !m.optBoolean("success")) fail("Pipeline: " + m.optJSONObject("error")?.optString("message"))
                    "event" -> {
                        val e = m.optJSONObject("event") ?: return
                        val d = e.optJSONObject("data")
                        when (e.optString("type")) {
                            "run-start" -> {
                                handler = d?.optJSONObject("runner_data")?.optInt("stt_binary_handler_id", -1) ?: -1
                                if (!quiet) Diag.add("wake: hört zu"); quiet = true
                                status = "hört zu"
                                main.post { MicService.idle(app) { b -> feed(b) } }
                            }
                            "wake_word-end" -> {
                                val w = d?.optJSONObject("wake_word_output")
                                if (w != null && w.length() > 0) {
                                    Diag.add("wake: erkannt ${w.optString("wake_word_id")}")
                                    stop("erkannt")
                                    main.post { AvatarOverlay.talk(app) }
                                }
                            }
                            // Abgelaufen ist kein Fehler: sofort weiterhören statt 30 s Pause
                            "error" -> if (d?.optString("code")?.contains("timeout") == true) restart()
                            // Ein anderes Gerät im Raum hat dasselbe Wort gehört und antwortet
                            else if (d?.optString("code") == "duplicate_wake_up_detected") { Diag.add("wake: ein anderes Gerät antwortet"); restart() }
                            else fail(d?.optString("code") + " " + d?.optString("message"))
                            "run-end" -> if (running && webSocket == ws) restart()
                        }
                    }
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) { if (webSocket == ws) fail("Verbindung: ${t.message}") }
        })
    }

    private fun feed(b: ByteArray) {
        val h = handler; val w = ws ?: return
        if (h < 0) return
        val out = ByteArray(b.size + 1); out[0] = h.toByte(); System.arraycopy(b, 0, out, 1, b.size)
        w.send(out.toByteString())
    }

    private fun restart() { stop("neu"); main.postDelayed({ tick(app) }, 500) }

    /** „hört zu“ nur einmal ins Protokoll, sonst verdrängt es alles andere */
    @Volatile private var quiet = false

    private fun fail(why: String) {
        quiet = false
        Diag.add("wake: $why"); status = why
        stop(why)
        main.removeCallbacksAndMessages(TICK)
        main.postAtTime({ tick(app) }, TICK, android.os.SystemClock.uptimeMillis() + 30_000)
    }

    fun stop(why: String) {
        val w = ws; ws = null; running = false; handler = -1
        if (why != "erkannt") status = why
        try { w?.close(1000, null) } catch (_: Exception) {}
    }
}
