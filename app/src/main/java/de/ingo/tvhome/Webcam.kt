package de.ingo.tvhome

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Range
import android.util.Size
import android.view.Surface
import android.widget.Toast
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * USB-Webcam am Fernseher als ONVIF-Kamera im Heimnetz (Home Assistant, UniFi Protect …).
 *
 * Betriebsarten (Einstellung „webcam“):
 *  off    – nichts läuft, die Kamera ist im Netz nicht zu sehen
 *  demand – im Netz sichtbar; die Kamera läuft nur, solange jemand zuschaut
 *  always – Kamera läuft immer, damit Personen auch ohne Zuschauer erkannt werden
 * „webcamPause“ sperrt die Kamera sofort (Schalter in Home Assistant oder in den Einstellungen).
 */
object Webcam {
    const val ONVIF = 8000
    const val RTSP = 8554
    const val USER = "tv"
    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val thread by lazy { HandlerThread("webcam").apply { start() } }
    val h by lazy { Handler(thread.looper) }

    /** Gemeinsamer Nullpunkt der Bildzeiten, auch wenn die Kamera zwischendurch neu geöffnet wird */
    val BASE = System.nanoTime()
    private val tracks = listOf("main", "sub").associateWith { Track(it, { 30 }) {} }
    fun track(name: String) = tracks.getValue(name)

    private var rtsp: RtspServer? = null
    private var onvif: OnvifServer? = null
    private var multicast: WifiManager.MulticastLock? = null
    private val users = HashMap<String, Int>()
    @Volatile var pipe: CamPipe? = null
        private set
    @Volatile private var opening = false
    @Volatile var error = ""
    @Volatile var person = false
        private set
    @Volatile var pet = false
        private set
    @Volatile private var fails = 0
    private var watching = false

    private fun cfg() = Config.get(app)
    fun mode(ctx: Context): String = Config.get(ctx).optString("webcam", "off")
    fun paused(ctx: Context) = Config.get(ctx).optBoolean("webcamPause", false)
    fun allowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** Eigenes Passwort dieser Kamera; wird beim ersten Mal zufällig erzeugt und nur am Fernseher angezeigt. */
    @Synchronized fun password(ctx: Context): String {
        val p = ctx.getSharedPreferences("webcam", Context.MODE_PRIVATE)
        return p.getString("pass", null) ?: run {
            val r = java.security.SecureRandom(); val a = "abcdefghjkmnpqrstuvwxyz23456789"
            (1..12).map { a[r.nextInt(a.length)] }.joinToString("").also { p.edit().putString("pass", it).apply() }
        }
    }

    private fun serial(ctx: Context): String {
        val p = ctx.getSharedPreferences("webcam", Context.MODE_PRIVATE)
        return p.getString("serial", null) ?: Login.hex(kotlin.random.Random.nextBytes(5)).also { p.edit().putString("serial", it).apply() }
    }

    /** Nach jeder Änderung der Einstellungen und regelmäßig aufrufen. */
    fun tick(ctx: Context) {
        app = ctx.applicationContext
        h.post { try { apply() } catch (e: Exception) { error = "$e"; Diag.add("webcam: $e") } }
    }

    /** Vom sichtbaren Launcher aus: nur dann darf der Dienst die Kamera auch im Hintergrund behalten (Android 11). */
    fun visible(ctx: Context) {
        if (mode(ctx) != "off" && allowed(ctx) && !CamService.active) CamService.start(ctx)
        tick(ctx)
    }

    private fun apply() {
        val mode = mode(app)
        if (mode == "off") { if (onvif != null) { servers(false); Diag.add("webcam: aus") }; close("aus"); if (CamService.active) CamService.stop(app); return }
        if (!allowed(app)) { error = "Kamera-Berechtigung fehlt"; return }
        servers(true); watch()
        val busy = synchronized(users) { users.values.sum() > 0 }
        val want = !paused(app) && (mode == "always" || busy)
        if (paused(app)) rtsp?.kick()
        val key = wantKey()
        if (pipe != null && (!want || pipe!!.key != key || pipe!!.dead)) close(if (!want) (if (paused(app)) "gesperrt" else "niemand schaut zu") else "neu starten")
        if (want && pipe == null && !opening) open(key)
        pace()
    }

    private fun res() = cfg().optString("webcamRes", "2160").toIntOrNull() ?: 1080
    private fun viewing(name: String) = synchronized(users) { (users[name] ?: 0) > 0 }

    /**
     * Die volle Auflösung läuft nur, solange jemand den großen Stream ansieht: Der Prozessor muss jedes Bild der
     * USB-Kamera entpacken, bei 4K bremst das den ganzen Fernseher. Für Erkennung und kleines Bild genügt 720p.
     */
    private fun wantKey(): String {
        val full = viewing("main")
        return listOf(if (full) res() else minOf(res(), 720), cfg().optInt("webcamFps", 30), cfg().optInt("webcamMbit", 0), if (full) 1 else 0).joinToString("/")
    }

    // Schaut niemand zu, holt die App nur etwa drei Bilder pro Sekunde für die Erkennung
    private var session: CameraCaptureSession? = null
    private var request: CaptureRequest? = null
    private var idle: Boolean? = null
    private val shot = object : Runnable {
        override fun run() {
            val s = session ?: return; val r = request ?: return
            if (idle != true) return
            try { s.capture(r, null, h) } catch (_: Exception) {}
            h.postDelayed(this, 330)
        }
    }
    private fun pace() {
        val s = session ?: return; val r = request ?: return
        val want = !viewing("main") && !viewing("sub") && pipe?.subTrack?.sps != null && pipe?.mainTrack?.sps != null
        if (want == idle) return
        idle = want; h.removeCallbacks(shot)
        try { if (want) { s.stopRepeating(); h.postDelayed(shot, 330) } else s.setRepeatingRequest(r, null, h) } catch (e: Exception) { Diag.add("webcam: Takt ${e.message}") }
    }

    private fun servers(on: Boolean) {
        if (on == (onvif != null)) return
        if (!on) { onvif?.stop(); rtsp?.stop(); onvif = null; rtsp = null; synchronized(users) { users.clear() }; try { multicast?.release() } catch (_: Exception) {}; multicast = null; return }
        val login = Login(USER) { password(app) }
        multicast = try { (app.getSystemService(Context.WIFI_SERVICE) as WifiManager).createMulticastLock("onvif").apply { setReferenceCounted(false); acquire() } } catch (_: Exception) { null }
        rtsp = RtspServer(RTSP, login, ::take, ::give, Diag::add).also { it.start() }
        password(app); val sn = serial(app)
        onvif = OnvifServer(ONVIF, RTSP, login, "TV-Kamera", Build.MODEL.replace(Regex("[<&>]"), ""), "TVCAM" + sn.uppercase(), "02:" + sn.chunked(2).joinToString(":"), "1.0.${BuildConfig.VERSION_CODE}", ::streams, ::snapshot, Diag::add).also { it.start() }
        Diag.add("webcam: im Netz sichtbar (ONVIF $ONVIF, RTSP $RTSP)")
    }

    // ------------------------------------------------------------------ Kamera suchen, öffnen, schließen
    private fun mgr() = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private fun watch() {
        if (watching) return
        watching = true
        mgr().registerAvailabilityCallback(object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(id: String) { fails = 0; h.postDelayed({ tick(app) }, 1000) }
            override fun onCameraUnavailable(id: String) {}
        }, h)
    }

    private fun find(): String? = try {
        val m = mgr(); val all = m.cameraIdList
        all.firstOrNull { m.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL } ?: all.firstOrNull()
    } catch (e: Exception) { null }

    fun present(ctx: Context): Boolean { app = ctx.applicationContext; return find() != null }

    /** Alles, was die Kamera an diesem Gerät kann (für das Protokoll). */
    fun abilities(ctx: Context): JSONObject {
        app = ctx.applicationContext
        val o = JSONObject()
        try {
            val m = mgr()
            for (id in m.cameraIdList) {
                val c = m.getCameraCharacteristics(id); val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.sortedByDescending { it.width * it.height }?.take(14) ?: emptyList()
                o.put("cam$id", "facing=${c.get(CameraCharacteristics.LENS_FACING)} level=${c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)} " +
                    sizes.joinToString(" ") { s -> "${s.width}x${s.height}@" + (map?.getOutputMinFrameDuration(SurfaceTexture::class.java, s)?.let { if (it > 0) 1_000_000_000 / it else 0 }) } +
                    " fps=" + c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString(","))
            }
            val usb = ctx.getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
            o.put("usb", JSONArray(usb.deviceList.values.map { "${it.productName} ${"%04x:%04x".format(it.vendorId, it.productId)}" }))
        } catch (e: Exception) { o.put("fehler", "$e") }
        return o
    }

    @SuppressLint("MissingPermission")
    private fun open(key: String) {
        val id = find() ?: run { error = "Keine Kamera gefunden"; return }
        if (fails > 0 && System.currentTimeMillis() < retryAt) return
        opening = true
        val (res, fps, mbit, full) = key.split("/")
        val c = mgr().getCameraCharacteristics(id)
        val sizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
        // schafft der Encoder die Größe nicht, beim nächsten Versuch eine Stufe kleiner
        val size = best(sizes, minOf(res.toInt(), limit)) ?: run { opening = false; error = "Die Kamera meldet keine Bildgrößen"; return }
        val ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
        val range: Range<Int>? = ranges.filter { it.upper <= fps.toInt() }.maxByOrNull { it.upper * 100 + it.lower } ?: ranges.minByOrNull { it.upper }
        val f = minOf(fps.toInt(), range?.upper ?: fps.toInt()).coerceAtLeast(5)
        val p = try { CamPipe(app, key, full == "1", size, f, if (mbit.toInt() > 0) mbit.toInt() * 1000 else auto(size, f), ::seen) } catch (e: Exception) { opening = false; if (size.height > 720) limit = if (size.height > 1440) 1440 else if (size.height > 1080) 1080 else 720; failed("Encoder: ${e.message}"); return }
        try {
            mgr().openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    p.device = d
                    val s = Surface(p.input)
                    try {
                        @Suppress("DEPRECATION")
                        d.createCaptureSession(listOf(s), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(cs: CameraCaptureSession) {
                                try {
                                    val r = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD); r.addTarget(s)
                                    range?.let { r.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                                    session = cs; request = r.build(); idle = false
                                    cs.setRepeatingRequest(request!!, null, h)
                                    pipe = p; h.postDelayed({ pace() }, 4000); opening = false; fails = 0; error = ""
                                    Diag.add("webcam: läuft ${size.width}x${size.height} mit bis zu $f Bildern/s, ${p.kbps} kbit/s")
                                    if (!lately()) notice()
                                } catch (e: Exception) { opening = false; p.release(); failed("Start: ${e.message}") }
                            }
                            override fun onConfigureFailed(cs: CameraCaptureSession) { opening = false; p.release(); failed("Die Kamera lehnt ${size.width}x${size.height} ab") }
                        }, h)
                    } catch (e: Exception) { opening = false; p.release(); failed("Sitzung: ${e.message}") }
                }
                override fun onDisconnected(d: CameraDevice) { opening = false; if (pipe === p) close("abgezogen oder von einer anderen App benutzt") else p.release(); fails++; retryAt = System.currentTimeMillis() + 5000 }
                override fun onError(d: CameraDevice, e: Int) { opening = false; if (pipe === p) close("Fehler $e") else p.release(); failed("Kamerafehler $e") }
            }, h)
        } catch (e: Exception) { opening = false; p.release(); failed("Öffnen: ${e.message}") }
    }

    @Volatile private var retryAt = 0L
    private var limit = 9999
    private fun failed(why: String) { fails++; error = why; retryAt = System.currentTimeMillis() + minOf(60_000L, 4000L * fails); Diag.add("webcam: $why") }

    /** Größte Auflösung bis zur gewünschten Höhe, möglichst 16:9 */
    private fun best(all: List<Size>, height: Int): Size? {
        val ok = all.filter { it.height <= height && it.width % 2 == 0 && it.height % 2 == 0 }.ifEmpty { all }
        val wide = ok.filter { Math.abs(it.width * 9 - it.height * 16) <= it.height }
        return (wide.ifEmpty { ok }).maxByOrNull { it.width * it.height }
    }

    private fun auto(s: Size, fps: Int): Int { val px = s.width * s.height; return ((when { px > 6_000_000 -> 20000; px > 3_000_000 -> 12000; px > 1_500_000 -> 6000; else -> 3000 }) * (if (fps > 20) 100 else 65) / 100) }

    private fun close(why: String) {
        val p = pipe ?: return
        session = null; request = null; idle = null; h.removeCallbacks(shot)
        pipe = null; p.release(); Diag.add("webcam: Kamera aus ($why)")
        if (why == "neu starten") closedAt = System.currentTimeMillis() else seen(false, false, false)
        HaService.reporter?.invoke()
    }

    /** Umschalten zwischen klein und groß soll nicht jedes Mal einen Hinweis zeigen. */
    private var closedAt = 0L
    private fun lately() = System.currentTimeMillis() - closedAt < 15_000

    /** Wer im Raum ist, soll merken, dass die Kamera angeht. */
    private fun notice() {
        HaService.reporter?.invoke()
        if (cfg().optBoolean("webcamNotice", true)) main.post { try { Toast.makeText(app, "Kamera ist an" + (rtsp?.viewers?.firstOrNull()?.let { " · $it schaut zu" } ?: ""), Toast.LENGTH_LONG).show() } catch (_: Exception) {} }
    }

    // ------------------------------------------------------------------ Zuschauer
    private fun streams(): List<StreamInfo> {
        val p = pipe
        val s = (if (p?.full == true) p.size else mainSize()) ?: Size(res() * 16 / 9, res())
        val f = cfg().optInt("webcamFps", 30); val mbit = cfg().optInt("webcamMbit", 0)
        return listOf(StreamInfo("main", s.width, s.height, f, if (mbit > 0) mbit * 1000 else auto(s, f)), StreamInfo("sub", CamPipe.SUB_W, CamPipe.subH(s), minOf(15, f), CamPipe.SUB_KBPS))
    }
    private fun mainSize(): Size? = try {
        find()?.let { best(mgr().getCameraCharacteristics(it).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList(), minOf(res(), limit)) }
    } catch (_: Exception) { null }

    /** Ein Zuschauer kommt: Kamera einschalten und warten, bis das Bild da ist. */
    private fun take(name: String): Track? {
        if ((name != "main" && name != "sub") || paused(app)) return null
        synchronized(users) { users[name] = (users[name] ?: 0) + 1 }
        h.post { apply() }
        val end = System.currentTimeMillis() + 9000
        while (System.currentTimeMillis() < end) {
            val t = pipe?.let { if (name == "sub") it.subTrack else if (it.full) it.mainTrack else null }
            if (t?.sps != null && t.pps != null) return t
            Thread.sleep(50)
        }
        Diag.add("webcam: kein Bild für /$name ($error)"); give(name)
        return null
    }

    private fun give(name: String) {
        synchronized(users) { val n = (users[name] ?: 0) - 1; if (n > 0) users[name] = n else users.remove(name) }
        h.postDelayed({ try { apply() } catch (_: Exception) {} }, 8000) // kurz nachlaufen lassen, falls gleich wieder jemand kommt
    }

    private fun snapshot(): ByteArray = (if (paused(app)) null else pipe?.jpeg()) ?: placeholder(if (paused(app)) "Kamera gesperrt" else "Kamera aus")

    private fun placeholder(t: String): ByteArray {
        val b = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888); val c = Canvas(b); c.drawColor(Color.rgb(16, 20, 26))
        c.drawText(t, 640f, 375f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(150, 160, 172); textSize = 52f; textAlign = Paint.Align.CENTER })
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }

    /** Ergebnis der Bilderkennung */
    private fun seen(motion: Boolean, p: Boolean, a: Boolean) {
        val changed = p != person || a != pet
        if (changed) Diag.add("webcam: Person $p (${pipe?.score}%, ${pipe?.detectMs} ms), Haustier $a")
        person = p; pet = a
        onvif?.let { it.event("motion", motion); it.event("person", p); it.event("pet", a) }
        if (changed) HaService.reporter?.invoke()
    }

    // ------------------------------------------------------------------ Auskunft
    fun status(ctx: Context): String {
        val m = mode(ctx); val p = pipe
        return when {
            m == "off" -> "Ausgeschaltet"
            !allowed(ctx) -> "Berechtigung fehlt"
            paused(ctx) -> "Gesperrt"
            p != null -> "Läuft · ${p.size.width}×${p.size.height} · ${p.measured} Bilder/s" + (rtsp?.viewers?.size?.takeIf { it > 0 }?.let { " · $it Zuschauer" } ?: "")
            !present(ctx) -> "Keine Kamera angeschlossen"
            error.isNotEmpty() -> error
            else -> "Bereit"
        }
    }

    fun info(ctx: Context): JSONObject {
        val p = pipe
        return JSONObject().put("mode", mode(ctx)).put("paused", paused(ctx)).put("running", p != null).put("status", status(ctx)).put("person", person).put("pet", pet)
            .put("viewers", rtsp?.viewers?.size ?: 0).put("event_listeners", onvif?.listeners ?: 0).put("size", p?.let { "${it.size.width}x${it.size.height}" } ?: "").put("fps", p?.measured ?: 0).put("saving", idle == true)
            .put("detect_ms", p?.detectMs ?: 0).put("person_score", p?.score ?: 0).put("abilities", abilities(ctx))
    }

    /**
     * Trägt die Kamera als ONVIF-Gerät in Home Assistant ein (wie „Integration hinzufügen“ von Hand).
     * Ist sie schon eingetragen, werden Adresse und Passwort dort aufgefrischt.
     */
    fun join(ctx: Context): String {
        if (mode(ctx) == "off") return "Bitte zuerst die Kamera einschalten."
        val base = Config.haUrl(ctx); val token = Config.haToken(ctx); val ip = Net.localIp() ?: return "Kein Netzwerk"
        if (base.isEmpty() || token.isEmpty()) return "Home Assistant ist noch nicht verbunden."
        val http = TvHomeApp.http.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
        var code = 0
        fun send(path: String, d: JSONObject): JSONObject = http.newCall(okhttp3.Request.Builder().url("$base/api/config/config_entries/flow$path").header("Authorization", "Bearer $token")
            .post(okhttp3.RequestBody.create(null, d.toString().toByteArray())).header("Content-Type", "application/json").build()).execute().use { r -> code = r.code; try { JSONObject(r.body?.string() ?: "{}") } catch (_: Exception) { JSONObject() } }
        return try {
            var f = send("", JSONObject().put("handler", "onvif"))
            if (code == 401 || code == 403) return "Das Home-Assistant-Konto des Launchers darf keine Geräte hinzufügen (Administrator nötig)."
            val id = f.optString("flow_id"); if (id.isEmpty()) return "Home Assistant antwortet nicht wie erwartet ($code)."
            if (f.optString("step_id") == "user") f = send("/$id", JSONObject().put("auto", false))
            if (f.optString("step_id") == "configure") f = send("/$id", JSONObject().put("host", ip).put("port", ONVIF).put("username", USER).put("password", password(ctx)))
            when (f.optString("type")) {
                "create_entry" -> "Die Kamera ist jetzt in Home Assistant."
                "abort" -> if (f.optString("reason") == "already_configured") "Die Kamera war schon in Home Assistant." else "Nicht möglich: ${f.optString("reason")}"
                else -> "Nicht geklappt: " + (f.optJSONObject("errors")?.toString() ?: "$code")
            }
        } catch (e: Exception) { "Nicht geklappt: ${e.message}" }.also { Diag.add("webcam: einbinden – $it") }
    }

    fun address(): String = (Net.localIp() ?: "?") + ":$ONVIF"
}

/** Hält die Kamera auch dann am Laufen, wenn eine andere App im Vordergrund ist. */
class CamService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(NotificationChannel("cam", "TV-Kamera", NotificationManager.IMPORTANCE_MIN))
            val n = NotificationCompat.Builder(this, "cam").setContentTitle("TV-Kamera ist bereit").setSmallIcon(android.R.drawable.ic_menu_camera).setPriority(NotificationCompat.PRIORITY_MIN).build()
            if (Build.VERSION.SDK_INT >= 30) startForeground(3, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) else startForeground(3, n)
            active = true; Diag.add("webcam: Dienst bereit")
        } catch (e: Exception) { Diag.add("webcam: Dienst ${e.message}"); stopSelf() }
        Webcam.tick(this)
        return START_NOT_STICKY
    }
    override fun onDestroy() { active = false; super.onDestroy() }
    companion object {
        @Volatile var active = false
        fun start(ctx: Context) { try { ctx.startForegroundService(Intent(ctx, CamService::class.java)) } catch (e: Exception) { Diag.add("webcam: Dienst ${e.message}") } }
        fun stop(ctx: Context) { try { ctx.stopService(Intent(ctx, CamService::class.java)) } catch (_: Exception) {} }
    }
}
