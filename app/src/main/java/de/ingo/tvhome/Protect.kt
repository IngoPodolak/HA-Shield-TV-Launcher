package de.ingo.tvhome

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Direkter Zugriff auf UniFi Protect (Dream Machine) – für den Zeitstrahl:
 * Kameraliste, Ereignisse, Vorschaubilder zu jedem Zeitpunkt und Video-Ausschnitte aus der Daueraufnahme.
 * Anmeldung mit einem lokalen UniFi-Benutzer (nur Leserechte für Protect genügen).
 * Wege wie in der Bibliothek „uiprotect“: /api/auth/login, /proxy/protect/api/...
 */
object Protect {
    private const val PREFS = "protect"
    @Volatile var lastError = ""
    @Volatile private var cookie: String? = null
    @Volatile private var csrf: String? = null
    private val lock = Object()

    private val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
        override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    /** Die Dream Machine hat ein selbst ausgestelltes Zertifikat – nur für diese Adresse wird es akzeptiert. */
    private val http: OkHttpClient by lazy {
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), SecureRandom()) }
        OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun host(ctx: Context): String {
        var h = prefs(ctx).getString("host", "") ?: ""
        if (h.isBlank()) return ""
        if (!h.contains("://")) h = "https://$h"
        return h.trimEnd('/')
    }
    fun user(ctx: Context) = prefs(ctx).getString("user", "") ?: ""
    fun configured(ctx: Context) = host(ctx).isNotEmpty() && user(ctx).isNotEmpty() && (prefs(ctx).getString("pass", "") ?: "").isNotEmpty()

    /** Zugangsdaten speichern (vom Handy). Leeres Passwort = altes behalten. */
    fun save(ctx: Context, host: String, user: String, pass: String) {
        val e = prefs(ctx).edit().putString("host", host.trim()).putString("user", user.trim())
        if (pass.isNotEmpty()) e.putString("pass", pass)
        e.apply()
        synchronized(lock) { cookie = null; csrf = null }
    }

    private fun login(ctx: Context): Boolean {
        val body = JSONObject().put("username", user(ctx)).put("password", prefs(ctx).getString("pass", "") ?: "").put("rememberMe", true)
        val req = Request.Builder().url(host(ctx) + "/api/auth/login")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        return try {
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) {
                    lastError = if (r.code == 401 || r.code == 403) "Benutzername oder Passwort falsch" else "Anmeldung fehlgeschlagen (${r.code})"
                    return false
                }
                val ck = r.headers("set-cookie").mapNotNull { it.substringBefore(';').takeIf { c -> c.startsWith("TOKEN=") || c.startsWith("UOS_TOKEN=") } }
                cookie = ck.firstOrNull()
                csrf = r.header("x-csrf-token")
                lastError = ""
                cookie != null
            }
        } catch (e: Exception) {
            lastError = "Dream Machine nicht erreichbar (${e.javaClass.simpleName})"
            false
        }
    }

    /** GET auf /proxy/protect/api/[path]; meldet sich bei Bedarf (neu) an. */
    private fun get(ctx: Context, path: String, params: List<Pair<String, String>>): okhttp3.Response? {
        if (!configured(ctx)) { lastError = "UniFi Protect ist nicht eingerichtet"; return null }
        for (attempt in 0..1) {
            synchronized(lock) { if (cookie == null && !login(ctx)) return null }
            val ub = (host(ctx) + "/proxy/protect/api/" + path).toHttpUrlOrNull()?.newBuilder() ?: run { lastError = "Adresse ungültig"; return null }
            params.forEach { ub.addQueryParameter(it.first, it.second) }
            val rb = Request.Builder().url(ub.build()).header("Cookie", cookie ?: "")
            csrf?.let { rb.header("x-csrf-token", it) }
            val r = try { http.newCall(rb.build()).execute() } catch (e: Exception) {
                lastError = "Dream Machine nicht erreichbar"; return null
            }
            if (r.code == 401 || r.code == 403) { r.close(); synchronized(lock) { cookie = null }; continue }
            if (!r.isSuccessful) { lastError = "Protect meldet Fehler ${r.code}"; r.close(); return null }
            lastError = ""
            return r
        }
        return null
    }

    private fun getBytes(ctx: Context, path: String, params: List<Pair<String, String>>): ByteArray? =
        get(ctx, path, params)?.use { it.body?.bytes() }

    /** Kameras: id, Name, MAC, IP, Fremdkamera?, verbunden?, Erkennungsarten. */
    fun cameras(ctx: Context): JSONArray? {
        val b = getBytes(ctx, "bootstrap", emptyList()) ?: return null
        val src = JSONObject(String(b)).optJSONArray("cameras") ?: return JSONArray()
        val out = JSONArray()
        for (i in 0 until src.length()) {
            val c = src.getJSONObject(i)
            val smart = c.optJSONObject("featureFlags")?.optJSONArray("smartDetectTypes") ?: JSONArray()
            out.put(JSONObject()
                .put("id", c.optString("id"))
                .put("name", c.optString("name", c.optString("displayName", "Kamera")))
                .put("mac", c.optString("mac"))
                .put("host", c.optString("host"))
                .put("thirdParty", c.optBoolean("isThirdPartyCamera", false))
                .put("connected", c.optString("state") == "CONNECTED" || c.optBoolean("isConnected", false))
                .put("recording", c.optBoolean("isRecording", false))
                .put("smart", smart))
        }
        return out
    }

    /** Ereignisse im Zeitraum (ms). Nur die Felder, die der Zeitstrahl braucht. */
    fun events(ctx: Context, start: Long, end: Long): JSONArray? {
        val p = mutableListOf("start" to start.toString(), "end" to end.toString(), "limit" to "2000", "orderDirection" to "DESC")
        listOf("motion", "smartDetectZone", "smartDetectLine", "smartAudioDetect", "ring").forEach { p.add("types" to it) }
        val b = getBytes(ctx, "events", p) ?: return null
        val src = JSONArray(String(b))
        val out = JSONArray()
        for (i in 0 until src.length()) {
            val e = src.getJSONObject(i)
            out.put(JSONObject()
                .put("id", e.optString("id"))
                .put("type", e.optString("type"))
                .put("camera", e.optString("camera"))
                .put("start", e.optLong("start"))
                .put("end", e.optLong("end", e.optLong("start")))
                .put("smart", e.optJSONArray("smartDetectTypes") ?: JSONArray())
                .put("score", e.optInt("score", 0))
                .put("crop", cropId(e)))
        }
        return out
    }

    /** Ausschnitt des erkannten Objekts (Person, Fahrzeug …), falls Protect einen liefert. */
    private fun cropId(e: JSONObject): String {
        val list = e.optJSONObject("metadata")?.optJSONArray("detectedThumbnails") ?: return ""
        var best = ""
        for (i in 0 until list.length()) {
            val t = list.optJSONObject(i) ?: continue
            val id = t.optString("croppedId", t.optString("cropped_id", ""))
            if (id.isEmpty()) continue
            if (best.isEmpty() || t.optString("type") in listOf("person", "vehicle", "animal", "package")) best = id
            if (t.optString("type") == "person") break
        }
        return best
    }

    fun cropThumb(ctx: Context, id: String, w: Int): ByteArray? {
        val p = listOf("w" to w.toString())
        return getBytes(ctx, "thumbnails/$id", p) ?: getBytes(ctx, "thumbnails/$id/thumbnail", p)
    }

    fun eventThumb(ctx: Context, id: String, w: Int): ByteArray? =
        getBytes(ctx, "events/${id.removePrefix("e-")}/thumbnail", listOf("w" to w.toString()))

    /** Standbild: ts = 0 → aktuell, sonst aus der Aufnahme zu diesem Zeitpunkt (ms). */
    fun snapshot(ctx: Context, cam: String, ts: Long, w: Int): ByteArray? =
        if (ts <= 0) getBytes(ctx, "cameras/$cam/snapshot", listOf("ts" to System.currentTimeMillis().toString(), "force" to "true", "w" to w.toString()))
        else getBytes(ctx, "cameras/$cam/recording-snapshot", listOf("ts" to ts.toString(), "w" to w.toString()))

    /**
     * Video-Ausschnitt als MP4 in den Zwischenspeicher laden (für flüssiges Abspielen und Springen).
     * Fertige Ausschnitte werden wiederverwendet; der Speicher bleibt unter ~600 MB.
     */
    fun clip(ctx: Context, cam: String, start: Long, end: Long, channel: Int): File? {
        val dir = File(ctx.cacheDir, "protect").apply { mkdirs() }
        val f = File(dir, "${cam}_${start}_${end}_$channel.mp4")
        synchronized(f.name.intern()) { return clipLocked(ctx, dir, f, cam, start, end, channel) }
    }

    private fun clipLocked(ctx: Context, dir: File, f: File, cam: String, start: Long, end: Long, channel: Int): File? {
        if (f.exists() && f.length() > 1000) { f.setLastModified(System.currentTimeMillis()); return f }
        val r = get(ctx, "video/export", listOf("camera" to cam, "start" to start.toString(), "end" to end.toString(), "channel" to channel.toString())) ?: return null
        val tmp = File(dir, f.name + ".part")
        try {
            r.use { resp -> resp.body?.byteStream()?.use { inp -> tmp.outputStream().use { inp.copyTo(it, 64 * 1024) } } }
            if (tmp.length() < 1000) { tmp.delete(); lastError = "Für diese Zeit gibt es keine Aufnahme"; return null }
            tmp.renameTo(f)
        } catch (e: Exception) {
            tmp.delete(); lastError = "Video konnte nicht geladen werden"; return null
        }
        trim(dir, 600L * 1024 * 1024)
        return f
    }

    private fun trim(dir: File, max: Long) {
        val files = dir.listFiles()?.filter { it.name.endsWith(".mp4") }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) { if (total <= max) break; total -= f.length(); f.delete() }
    }

    fun status(ctx: Context): JSONObject = JSONObject()
        .put("configured", configured(ctx))
        .put("host", prefs(ctx).getString("host", "") ?: "")
        .put("user", user(ctx))
        .put("error", lastError)
}
