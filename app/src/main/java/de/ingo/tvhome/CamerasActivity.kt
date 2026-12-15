package de.ingo.tvhome

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

/**
 * Kamera-Ansicht im Stil von UniFi Protect: Übersicht (bis 8 Kameras) und Einzelansicht mit Zeitstrahl.
 * Live-Bild über Home Assistant, Daueraufnahme und Spulen über UniFi Protect, Ereignisse von Protect und Reolink.
 */
class CamerasActivity : Activity() {
    private lateinit var web: WebView

    companion object {
        /** Kamera-Ansicht öffnen; optional direkt eine Kamera (HA-Entität) und einen Zeitpunkt (ms). */
        fun open(ctx: Context, entity: String? = null, time: Long = 0) {
            val i = Intent(ctx, CamerasActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (entity != null) i.putExtra("entity", entity)
            if (time > 0) i.putExtra("time", time)
            try { ctx.startActivity(i) } catch (_: Exception) {}
        }
    }

    inner class Host {
        @JavascriptInterface fun getConfig(): String = Config.get(applicationContext).toString()
        @JavascriptInterface fun saveConfig(patch: String) { try { Config.merge(applicationContext, JSONObject(patch)) } catch (_: Exception) {} }
        @JavascriptInterface fun camPort(): Int = CamServer.PORT
        @JavascriptInterface fun protectReady(): Boolean = Protect.configured(applicationContext)
        @JavascriptInterface fun close() { runOnUiThread { finish() } }
        @JavascriptInterface fun version(): String = BuildConfig.VERSION_NAME
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CamServer.start(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0e1013"))
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            allowFileAccess = true
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = true
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = true
            textZoom = 100
        }
        web.addJavascriptInterface(Host(), "Android")
        web.webChromeClient = object : WebChromeClient() {
            // Kein graues Play-Symbol, solange das Video lädt
            override fun getDefaultVideoPoster(): android.graphics.Bitmap =
                android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
        }
        web.webViewClient = WebViewClient()
        setContentView(web)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        web.loadUrl(pageUrl(intent))
        web.requestFocus()
    }

    private fun pageUrl(i: Intent): String {
        var u = "file:///android_asset/web/cameras.html"
        val e = i.getStringExtra("entity")
        val t = i.getLongExtra("time", 0)
        if (e != null) u += "?entity=" + Uri.encode(e) + (if (t > 0) "&t=$t" else "")
        return u
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        web.loadUrl(pageUrl(intent))
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) {
                web.evaluateJavascript("(window.camBack && window.camBack()) ? 1 : 0") { r ->
                    if (r == null || r.trim('"') != "1") finish()
                }
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        super.onPause()
        web.evaluateJavascript("window.camPause && window.camPause()", null)
    }

    override fun onResume() {
        super.onResume()
        web.evaluateJavascript("window.camResume && window.camResume()", null)
    }

    override fun onDestroy() { web.destroy(); super.onDestroy() }
}
