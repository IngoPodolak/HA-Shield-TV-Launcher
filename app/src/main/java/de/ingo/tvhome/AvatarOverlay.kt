package de.ingo.tvhome

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import android.webkit.ConsoleMessage
import android.widget.FrameLayout
import org.json.JSONObject

/**
 * Der Avatar aus Home Assistant (Integration „Avatar“) über jeder App: Meldungen und Gespräche.
 * Figur und Ansichten kommen als Seite von Home Assistant (/avatar/screen). Geladen wird sie erst bei
 * der ersten Meldung und nach einer Weile wieder freigegeben. Die Meldungen empfängt der [HaService].
 */
object AvatarOverlay {
    private const val UNLOAD_MS = 10 * 60_000L
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private var root: FrameLayout? = null
    private var web: WebView? = null
    private var base = ""
    private var attached = false
    private var ready = false
    private var open = false
    private var keys = false
    private var lp: WindowManager.LayoutParams? = null
    private val queue = ArrayList<Pair<String, String>>()
    private var ears: SpeechRecognizer? = null
    private var focus: AudioFocusRequest? = null

    /** Letzte Einstellungen (Regeln, Figuren) aus Home Assistant, damit die Seite sofort Bescheid weiß. */
    @Volatile private var config: String? = null
    /** "" = verbunden, sonst ein Hinweis für die Einstellungen. */
    @Volatile var status = "Nicht verbunden"

    /** Zeigt gerade das Gespräch eines Sprachlautsprechers. */
    private var mirroring = false
    private var hold: ArrayList<Pair<String, String>>? = null
    fun mirrors(ctx: Context) = Config.get(ctx).optBoolean("avatarMirror", true)

    private val unload = Runnable { if (!attached && !keep()) drop() }
    private val giveUp = Runnable { if (!open) detach() }

    @Volatile private var lastSeen = 0L
    /** Zustand der Seite: idle, listen, think, talk */
    @Volatile private var st = "idle"
    /** true, solange der Avatar zu sehen ist und 6 s danach. */
    /** Fenster offen (dann gehört das Mikrofon dem Avatar). */
    fun busy() = attached
    /** Eigenes Gespräch oder Meldung mit Ton aus dem Fernseher (nicht das Bild zu einem Lautsprecher). */
    fun speaksHere() = attached && !mirroring || !attached && System.currentTimeMillis() - lastSeen < 2000
    fun shownAt(now: Long) = attached || now - lastSeen < 6000

    fun enabled(ctx: Context) = Config.get(ctx).optBoolean("avatarEnabled", false)
    fun display(ctx: Context) = Config.get(ctx).optString("avatarDisplay", "tv").ifBlank { "tv" }

    // ------------------------------------------------------------ von außen

    /** Nachricht der Integration: config, show oder hide. */
    fun message(ctx: Context, m: JSONObject) {
        app = ctx.applicationContext
        val text = m.toString()
        when (m.optString("type")) {
            "config" -> { config = text; main.post { if (web != null) send("message", text) else if (keep() && enabled(app)) page() } }
            "hide" -> main.post { if (web != null) send("message", text) }
            // Ein Sprachlautsprecher im selben Raum führt ein Gespräch: hier nur zeigen, der Ton kommt von dort
            "mirror" -> main.post {
                if (m.optJSONObject("event")?.optString("type") != "open") { if (mirroring) send("message", text) }
                else if (mirrors(app) && (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive && !(attached && open && !mirroring)) {
                    val was = attached
                    mirroring = begin()
                    Diag.add("mirror: $mirroring")
                    // Reihenfolge behalten: was gleich danach kommt, wartet hinter dieser Nachricht
                    if (mirroring) { if (was) send("message", text) else { hold = ArrayList(); send("message", text); main.postDelayed({ val h = hold; hold = null; h?.forEach { send(it.first, it.second) } }, 350) } }
                }
            }
            "show" -> main.post { val was = attached; if (begin()) main.postDelayed({ send("message", text) }, if (was) 0 else 350) }
        }
    }

    /** Gespräch beginnen; läuft schon eins, wird es geschlossen. Gibt einen Hinweis zurück, falls es nicht geht. */
    fun talk(ctx: Context): String {
        app = ctx.applicationContext
        Diag.add("talk: status='$status' web=${web != null} ready=$ready attached=$attached")
        if (!enabled(app)) return "Der Avatar ist ausgeschaltet (Einstellungen → Avatar)."
        if (status.isNotEmpty()) return status
        if (!Overlay.canShow(app)) return "Die Popup-Berechtigung fehlt (Einstellungen → Klingel-Popup)."
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            try { app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("askMic", true)) } catch (_: Exception) {}
            return "Bitte einmal das Mikrofon erlauben."
        }
        if (mirroring && attached) return ""
        if (google() && !SpeechRecognizer.isRecognitionAvailable(app)) return "Auf diesem Gerät gibt es keine Google-Spracherkennung."
        // Gespräch läuft schon: Die Fernbedienung schickt nur nach einem Tastendruck eine Weile Ton.
        // Die Taste heißt hier also „ich will etwas sagen“ statt „schließen“ (schließen: Zurück oder Verabschieden).
        if (attached && open) {
            main.post {
                when (st) {
                    "listen" -> MicService.kick(app)
                    "think" -> {}
                    else -> send("talk", "")
                }
            }
            return ""
        }
        // Erst wenn das Fenster am Bildschirm ist, öffnen: sonst ist die Anfangsanimation vorbei, bevor man sie sieht
        main.post { val was = attached; if (begin()) main.postDelayed({ send("toggle", "") }, if (was) 0 else 350) }
        return ""
    }

    /** Einstellungen geändert: ausschalten oder übernehmen. */
    fun refresh(ctx: Context) {
        app = ctx.applicationContext
        main.post {
            if (!enabled(app) || (web != null && Config.haUrl(app) != base && !attached)) { detach(); drop() }
            else if (web != null) send("config", pageConfig())
        }
    }

    private fun google() = Config.get(app).optString("avatarEars", "ha") == "google"

    /** Mit Mikrofontaste soll es schnell gehen: Seite vorab laden und behalten. */
    private fun keep() = Config.get(app).optBoolean("avatarKey", false) &&
        !(app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).isLowRamDevice

    /** Mikrofon fünf Sekunden probieren; Ergebnis als Satz. Nicht im Hauptfaden aufrufen. */
    fun micTest(ctx: Context): String {
        app = ctx.applicationContext
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return "Das Mikrofon ist noch nicht erlaubt."
        MicService.start(app) {}
        Thread.sleep(6000)
        val p = MicService.peak; val u = MicService.used; val e = MicService.lastError
        MicService.end(app)
        return when {
            p < 40 -> "Kein Ton" + (if (u.isNotEmpty()) " über „$u“" else "") + (if (e.isNotEmpty()) " – $e" else ". Android liefert nur Stille.")
            p < 600 -> "Sehr leise (Pegel ${p * 100 / 32768} %) über „$u“. Bitte näher an die Fernbedienung sprechen."
            else -> "Mikrofon funktioniert: Pegel ${p * 100 / 32768} % über „$u“."
        }
    }

    // ------------------------------------------------------------ Seite

    private fun pageConfig(): String {
        val c = Config.get(app)
        return JSONObject()
            .put("device", "tv").put("relay", true).put("display", display(app))
            .put("layout", c.optString("avatarLayout", "auto"))
            .put("zoom", c.optInt("avatarZoom", 100))
            .put("volume", c.optInt("avatarVolume", 100))
            .put("voice", c.optString("avatarVoice", "avatar"))
            .put("voice_view", c.optString("avatarVoiceView", "avatar"))
            .put("ears", c.optString("avatarEars", "ha"))
            .put("talk", c.optString("avatarTalk", "normal"))
            .put("barge_in", c.optBoolean("avatarBarge", false))
            .toString()
    }

    class Host {
        @JavascriptInterface fun config(): String = pageConfig()
        @JavascriptInterface fun token(): String = Config.haToken(app)
        @JavascriptInterface fun state(text: String) { main.post { onState(JSONObject(text)) } }
        /** Aufnahme beginnen; Rückgabe: Hinweis oder leer. */
        @JavascriptInterface fun micStart(): String {
            Diag.add("micStart")
            if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return "Das Mikrofon ist noch nicht erlaubt. Öffnen Sie auf der Startseite die Kachel Avatar."
            main.post { MicService.start(app) { b -> val s = MicService.base64(b); main.post { web?.evaluateJavascript("window.avatarPcm&&avatarPcm('$s')", null) } } }
            return ""
        }
        @JavascriptInterface fun micStop() { Diag.add("micStop peak=${MicService.peak} used=${MicService.used} err=${MicService.lastError}"); main.post { MicService.stop(app) } }
        @JavascriptInterface fun listen() { Diag.add("listen (Google)"); main.post { hear() } }
        @JavascriptInterface fun unlisten() { main.post { deaf() } }
    }

    private fun onState(s: JSONObject) {
        Diag.add("state $s")
        if (s.optBoolean("ready")) {
            ready = true
            config?.let { js("message", it) }
            queue.forEach { js(it.first, it.second) }
            queue.clear()
        }
        if (s.has("refused")) detach()
        if (!s.has("open")) return
        val was = open
        open = s.optBoolean("open")
        st = s.optString("state", st)
        keys = s.optBoolean("keys")
        if (open) { main.removeCallbacks(giveUp); window() } else if (was) main.postDelayed({ if (!open) detach() }, 400)
        // Hört ein Lautsprecher im Raum zu, wird der Film das ganze Gespräch über leiser
        speaking(open && (mirroring || s.optString("state") == "talk"))
    }

    private fun send(cmd: String, arg: String) { val h = hold; if (h != null) h.add(cmd to arg) else if (ready) js(cmd, arg) else queue.add(cmd to arg) }
    private fun js(cmd: String, arg: String) {
        web?.evaluateJavascript("window.avatarCommand&&avatarCommand(${JSONObject.quote(cmd)},${JSONObject.quote(arg)})", null)
    }

    private fun begin(): Boolean {
        if (!enabled(app) || !Overlay.canShow(app)) return false
        main.removeCallbacks(unload)
        if (!page()) return false
        return attach()
    }

    /** Seite laden, noch ohne Fenster. */
    @SuppressLint("SetJavaScriptEnabled")
    private fun page(): Boolean {
        val url = Config.haUrl(app)
        if (url.isEmpty()) return false
        if (web != null && base != url && !attached) drop()
        if (web == null) {
            base = url
            val wv = try { WebView(app) } catch (e: Exception) { return false }
            wv.setBackgroundColor(Color.TRANSPARENT)
            with(wv.settings) {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                textZoom = 100
                allowFileAccess = false
            }
            wv.isFocusable = false
            wv.isFocusableInTouchMode = false
            wv.addJavascriptInterface(Host(), "AvatarHost")
            wv.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                    if (m.messageLevel() != ConsoleMessage.MessageLevel.LOG && m.messageLevel() != ConsoleMessage.MessageLevel.DEBUG || m.message().startsWith("[avatar]"))
                        Diag.add("js ${m.messageLevel()}: ${m.message()} (${m.sourceId().substringAfterLast('/')}:${m.lineNumber()})")
                    return true
                }
            }
            Diag.add("page: laden")
            wv.webViewClient = object : WebViewClient() {
                // Das Zugriffstoken gibt es nur für die eigene Home-Assistant-Adresse
                override fun shouldOverrideUrlLoading(view: WebView, r: WebResourceRequest) = !r.url.toString().startsWith("$base/")
                override fun onReceivedError(view: WebView, r: WebResourceRequest, e: WebResourceError) { Diag.add("page error ${e.errorCode} ${r.url}"); if (r.isForMainFrame) fail() }
                override fun onReceivedHttpError(view: WebView, r: WebResourceRequest, e: WebResourceResponse) {
                    Diag.add("page http ${e.statusCode} ${r.url}")
                    if (r.isForMainFrame) fail() // beim nächsten Mal neu laden (z. B. nach einem Neustart von Home Assistant)
                }
                override fun onRenderProcessGone(view: WebView, d: RenderProcessGoneDetail): Boolean { fail(); return true }
            }
            val c = Catcher(app)
            c.addView(wv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            root = c; web = wv; ready = false
            wv.loadUrl("$base/avatar/screen")
        }
        return true
    }

    private fun attach(): Boolean {
        if (!attached) {
            open = false; keys = false
            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags(), PixelFormat.TRANSLUCENT
            )
            try { wm().addView(root, p) } catch (e: Exception) { drop(); return false }
            lp = p; attached = true
            web?.onResume()
        }
        main.removeCallbacks(giveUp)
        main.postDelayed(giveUp, 40_000)
        return true
    }

    const val MISSING = "In Home Assistant fehlt die Integration „Avatar“ ab Version 0.4.0."
    private fun wm() = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    /** Ohne Tasten und Gespräch bleibt die Fernbedienung beim Film. */
    private fun flags() = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
        (if (open && keys) 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)

    private fun window() {
        val p = lp ?: return
        val f = flags()
        if (!attached || p.flags == f) return
        p.flags = f
        try { wm().updateViewLayout(root, p) } catch (_: Exception) {}
        if (keys) root?.requestFocus()
    }

    private fun detach() {
        main.removeCallbacks(giveUp)
        if (attached) { Diag.add("detach"); main.postDelayed({ HaService.reporter?.invoke() }, 500) }
        deaf(); speaking(false); MicService.end(app)
        mirroring = false; hold = null
        open = false; keys = false
        if (!attached) return
        attached = false
        lastSeen = System.currentTimeMillis()
        try { wm().removeView(root) } catch (_: Exception) {}
        web?.onPause()
        main.removeCallbacks(unload)
        main.postDelayed(unload, UNLOAD_MS)
    }

    private fun fail() { detach(); drop() }

    private fun drop() {
        queue.clear(); ready = false
        root?.removeAllViews()
        web?.destroy()
        root = null; web = null
    }

    private class Catcher(ctx: Context) : FrameLayout(ctx) {
        init { isFocusable = true; isFocusableInTouchMode = true }
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            val k = when (event.keyCode) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> "back"
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A -> "ok"
                KeyEvent.KEYCODE_DPAD_LEFT -> "left"
                KeyEvent.KEYCODE_DPAD_RIGHT -> "right"
                KeyEvent.KEYCODE_DPAD_UP -> "up"
                KeyEvent.KEYCODE_DPAD_DOWN -> "down"
                else -> return false // Lautstärke usw. ans System
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) send("key", k)
            return true
        }
    }

    // ------------------------------------------------------------ Ton und Sprache

    /** Während der Avatar spricht, wird ein laufender Film leiser statt angehalten. */
    private fun speaking(on: Boolean) {
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (on && focus == null) {
            val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .build()
            try { am.requestAudioFocus(r); focus = r } catch (_: Exception) {}
        } else if (!on) focus?.let { am.abandonAudioFocusRequest(it); focus = null }
    }

    private fun heard(text: String, error: String = "") {
        Diag.add("heard '$text' $error")
        send("heard", JSONObject().put("text", text).put("error", error).toString())
    }

    /** Spracherkennung von Android; nutzt am Fernseher das Mikrofon der Fernbedienung. */
    private fun hear() {
        deaf()
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return heard("", "Das Mikrofon ist noch nicht erlaubt. Öffnen Sie auf der Startseite die Kachel Avatar.")
        val r = try { SpeechRecognizer.createSpeechRecognizer(app) } catch (e: Exception) { return heard("", "Die Spracherkennung startet nicht.") }
        ears = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(b: Bundle?) { if (ears == r) { deaf(); heard(b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: "") } }
            override fun onError(code: Int) {
                if (ears != r) return
                deaf()
                heard("", when (code) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ""
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Die Spracherkennung darf das Mikrofon nicht benutzen."
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Die Spracherkennung ist gerade nicht erreichbar."
                    else -> "Die Spracherkennung meldet Fehler $code."
                })
            }
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(b: Bundle?) {}
            override fun onEvent(t: Int, b: Bundle?) {}
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, java.util.Locale.getDefault().toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName))
    }

    private fun deaf() { val r = ears ?: return; ears = null; try { r.cancel(); r.destroy() } catch (_: Exception) {} }
}
