package de.ingo.tvhome

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** Einfache REST-Aufrufe an Home Assistant. */
object Ha {
    /** Die zuletzt funktionierende Adresse (lokal oder über die Domain). */
    @Volatile var activeUrl: String? = null

    fun get(ctx: Context, path: String): String? {
        val token = Config.haToken(ctx)
        val urls = Config.haUrls(ctx)
        if (urls.isEmpty() || token.isEmpty()) return null
        val ordered = (listOfNotNull(activeUrl?.takeIf { it in urls }) + urls).distinct()
        for (url in ordered) {
            try {
                val req = Request.Builder().url(url + path).header("Authorization", "Bearer $token").build()
                val body = TvHomeApp.http.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
                if (body != null) { activeUrl = url; return body }
            } catch (_: Exception) {
            }
        }
        return null
    }

    /** Dienst für mehrere Entitäten aufrufen, z. B. turn_off für Lampen und Schalter (nach Bereich gruppiert). */
    fun callService(ctx: Context, service: String, ids: List<String>) {
        val token = Config.haToken(ctx)
        if (token.isEmpty()) return
        val urls = Config.haUrls(ctx)
        val ordered = (listOfNotNull(activeUrl?.takeIf { it in urls }) + urls).distinct()
        for ((domain, group) in ids.groupBy { it.substringBefore('.') }) {
            val body = JSONObject().put("entity_id", JSONArray(group)).toString()
                .toRequestBody("application/json".toMediaType())
            for (url in ordered) {
                try {
                    val req = Request.Builder().url("$url/api/services/$domain/$service")
                        .header("Authorization", "Bearer $token").post(body).build()
                    val ok = TvHomeApp.http.newCall(req).execute().use { it.isSuccessful }
                    if (ok) { activeUrl = url; break }
                } catch (_: Exception) {
                }
            }
        }
    }

    /** JSON an Home Assistant schicken; true, wenn es angenommen wurde. */
    fun post(ctx: Context, path: String, data: JSONObject): Boolean {
        val token = Config.haToken(ctx)
        val url = Config.haUrl(ctx)
        if (url.isEmpty() || token.isEmpty()) return false
        return try {
            val req = Request.Builder().url(url + path).header("Authorization", "Bearer $token")
                .post(data.toString().toRequestBody("application/json".toMediaType())).build()
            TvHomeApp.http.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) { false }
    }

    fun state(ctx: Context, entityId: String): JSONObject? =
        get(ctx, "/api/states/$entityId")?.let { try { JSONObject(it) } catch (e: Exception) { null } }

    /** Kurzliste aller Entitäten für die Auswahl auf der Handy-Seite. */
    fun entitiesJson(ctx: Context): String? {
        val raw = get(ctx, "/api/states") ?: return null
        return try {
            val arr = JSONArray(raw)
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val s = arr.getJSONObject(i)
                val id = s.getString("entity_id")
                val attr = s.optJSONObject("attributes") ?: JSONObject()
                out.put(
                    JSONObject().put("id", id)
                        .put("name", attr.optString("friendly_name", id))
                        .put("domain", id.substringBefore('.'))
                        .put("dc", attr.optString("device_class", ""))
                        .put("unit", attr.optString("unit_of_measurement", ""))
                        .put("state", s.optString("state"))
                )
            }
            out.toString()
        } catch (e: Exception) { null }
    }

    /** Gleiche Kamera in besserer Auflösung (Reolink „Klar“, Protect „High“), falls vorhanden und aktiv. */
    fun bestCamera(ctx: Context, id: String): String {
        val rules = listOf(
            Regex("_(fliessend|flüssig|fluessig|fluent|sub|ausgewogen|balanced)$") to listOf("_klar", "_clear", "_main"),
            Regex("_(low|medium)_resolution_channel$") to listOf("_high_resolution_channel"),
            Regex("profile001_substream$") to listOf("profile000_mainstream")
        )
        for ((re, reps) in rules) {
            if (!re.containsMatchIn(id)) continue
            for (r in reps) {
                val c = re.replace(id, r)
                val st = state(ctx, c)
                if (st != null && st.optString("state") != "unavailable") return c
            }
        }
        return id
    }

    /** Live-Video (HLS) über die Home-Assistant-Verbindung anfordern; null, wenn es nicht klappt. */
    fun streamUrl(ctx: Context, entityId: String): String? {
        val urls = Config.haUrls(ctx); val token = Config.haToken(ctx)
        if (urls.isEmpty() || token.isEmpty()) return null
        val base = (activeUrl?.takeIf { it in urls }) ?: urls.first()
        val wsUrl = base.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/api/websocket"
        val latch = java.util.concurrent.CountDownLatch(1)
        var result: String? = null
        val ws = try {
            TvHomeApp.http.newWebSocket(Request.Builder().url(wsUrl).build(), object : okhttp3.WebSocketListener() {
                override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                    val m = try { JSONObject(text) } catch (e: Exception) { return }
                    when (m.optString("type")) {
                        "auth_required" -> webSocket.send(JSONObject().put("type", "auth").put("access_token", token).toString())
                        "auth_ok" -> webSocket.send(JSONObject().put("id", 1).put("type", "camera/stream").put("entity_id", entityId).toString())
                        "auth_invalid" -> latch.countDown()
                        "result" -> {
                            val u = m.optJSONObject("result")?.optString("url", "") ?: ""
                            if (m.optBoolean("success") && u.isNotEmpty()) result = if (u.startsWith("http")) u else base + u
                            latch.countDown()
                        }
                    }
                }
                override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) { latch.countDown() }
            })
        } catch (e: Exception) { return null }
        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        ws.close(1000, null)
        return result
    }

    /** Adresse des Live-Bilds einer Kamera (ohne Anmeldung nutzbar, Zugangscode wechselt alle paar Minuten). */
    fun cameraUrl(ctx: Context, entityId0: String, live: Boolean): String? {
        val entityId = bestCamera(ctx, entityId0)
        val s = state(ctx, entityId) ?: return null
        val token = s.optJSONObject("attributes")?.optString("access_token") ?: return null
        if (token.isEmpty()) return null
        val path = if (live) "camera_proxy_stream" else "camera_proxy"
        return (activeUrl ?: Config.haUrl(ctx)) + "/api/$path/$entityId?token=$token"
    }
}
