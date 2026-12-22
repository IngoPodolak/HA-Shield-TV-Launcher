package de.ingo.tvhome

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.webkit.JavascriptInterface
import okhttp3.Request
import org.json.JSONObject

/** Schnittstelle, über die die Oberfläche (JavaScript) mit Android spricht. Name im JS: Android */
class Bridge(private val activity: MainActivity) {
    private val ctx = activity.applicationContext

    @JavascriptInterface fun getConfig(): String = Config.get(ctx).toString()
    @JavascriptInterface fun saveConfig(patch: String) { try { Config.merge(ctx, JSONObject(patch)) } catch (_: Exception) {} }
    @JavascriptInterface fun getApps(): String = Apps.listJson(ctx)
    @JavascriptInterface fun getIcon(pkg: String, style: String): String = Apps.iconDataUrl(ctx, pkg, style)
    @JavascriptInterface fun getIconColor(pkg: String): String = Apps.iconDataUrl(ctx, pkg, "color")
    @JavascriptInterface fun getBanner(pkg: String): String = Apps.iconDataUrl(ctx, pkg, "banner")
    @JavascriptInterface fun launch(pkg: String): Boolean = Apps.launch(ctx, pkg)
    @JavascriptInterface fun version(): String = BuildConfig.VERSION_NAME

    @JavascriptInterface fun builtinBackgrounds(): String = Backgrounds.builtinJson(ctx)
    @JavascriptInterface fun customBackgrounds(): String = Backgrounds.customJson(ctx)
    @JavascriptInterface fun bingBackgrounds(): String = Backgrounds.bingJson()

    @JavascriptInterface fun setupUrl(): String = SetupServer.url(ctx)
    @JavascriptInterface fun qr(text: String): String = Net.qrDataUrl(text)

    @JavascriptInterface fun canOverlay(): Boolean = Overlay.canShow(ctx)
    @JavascriptInterface fun testPopup() = HaService.ringNow(ctx)
    @JavascriptInterface fun nfaReady(): Boolean = Notify.nfaReady
    @JavascriptInterface fun testMessage() = Notify.show(ctx, "Test-Nachricht", "So sehen Nachrichten vom Handy oder aus Home Assistant aus.", null, 0)

    @JavascriptInterface fun avatarStatus(): String = AvatarOverlay.status
    /** Gespräch mit dem Avatar; fragt beim ersten Mal nach dem Mikrofon. Rückgabe: Hinweis oder leer. */
    @JavascriptInterface fun avatarTalk(): String {
        if (AvatarOverlay.enabled(ctx) && ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            activity.runOnUiThread { activity.requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 7) }
            return ""
        }
        return AvatarOverlay.talk(ctx)
    }
    /** Mikrofontaste der Fernbedienung ein-/ausschalten. Rückgabe: Hinweis oder leer. */
    @JavascriptInterface fun avatarKey(on: Boolean): String {
        if (on && ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            activity.runOnUiThread { activity.requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 8) }
        return KeyService.set(ctx, on)
    }
    @JavascriptInterface fun avatarKeyState(): String = if (KeyService.running || KeyService.isAssistant(ctx)) (if (KeyService.isAssistant(ctx)) "Bereit (als Assistent)" else "Bereit") + (if (KeyService.lastKey.isEmpty()) "" else " · zuletzt: ${KeyService.lastKey}") else "Nicht eingerichtet"
    @JavascriptInterface fun avatarLearn(): Boolean { KeyService.learning = KeyService.running; return KeyService.running }
    @JavascriptInterface fun avatarMicTest() { Thread { val r = AvatarOverlay.micTest(ctx); activity.runOnUiThread { activity.toast(r) } }.start() }
    @JavascriptInterface fun avatarTest(): String = when {
        !Overlay.canShow(ctx) -> "Die Popup-Berechtigung fehlt."
        AvatarOverlay.status.isNotEmpty() -> AvatarOverlay.status
        else -> if (Ha.post(ctx, "/api/services/avatar/show", JSONObject().put("display", AvatarOverlay.display(ctx))
                .put("title", "Fernseher").put("message", "Guten Abend. Ich melde mich ab jetzt auch hier.").put("mood", "f"))) "" else "Home Assistant hat die Testmeldung abgelehnt."
    }

    @JavascriptInterface fun webcamJoin() = Thread {
        val r = Webcam.join(ctx)
        activity.runOnUiThread { android.widget.Toast.makeText(ctx, r, android.widget.Toast.LENGTH_LONG).show() }
        HaService.reporter?.invoke()
    }.start()
    @JavascriptInterface fun webcamStatus(): String = Webcam.status(ctx)
    /** Adresse und Zugangsdaten für UniFi Protect und Home Assistant */
    @JavascriptInterface fun webcamAccess(): String = JSONObject().put("address", Webcam.address()).put("user", Webcam.USER).put("password", Webcam.password(ctx)).toString()
    /** Einschalten: fragt beim ersten Mal nach der Kamera-Berechtigung. */
    @JavascriptInterface fun webcamSet() = activity.runOnUiThread {
        if (Webcam.mode(ctx) != "off" && !Webcam.allowed(ctx)) activity.requestPermissions(arrayOf(android.Manifest.permission.CAMERA), 9) else Webcam.visible(ctx)
    }

    @JavascriptInterface fun checkUpdate(): String = Updater.check()
    @JavascriptInterface fun installUpdate(url: String): String = Updater.updateNow(ctx)

    @JavascriptInterface fun isFireTv(): Boolean = Tv.isFireTv(ctx)
    @JavascriptInterface fun tvInputs(): String = Tv.inputsJson(ctx)
    @JavascriptInterface fun launchInput(id: String): Boolean = Tv.launchInput(ctx, id)
    @JavascriptInterface fun openPicture(): Boolean = Tv.openPicture(ctx)
    @JavascriptInterface fun openSound(): Boolean = Tv.openSound(ctx)
    @JavascriptInterface fun openFireTvHome(): Boolean = Tv.fireTvHome(ctx)

    @JavascriptInterface fun openAndroidSettings() = start(Intent(Settings.ACTION_SETTINGS))
    @JavascriptInterface fun openOverlaySettings() =
        start(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName)))

    @JavascriptInterface fun openCameras() = CamerasActivity.open(ctx)
    @JavascriptInterface fun protectReady(): Boolean = Protect.configured(ctx)
    @JavascriptInterface fun openDashboard() = start(Intent(ctx, DashboardActivity::class.java))
    @JavascriptInterface fun openBeatify() { if (!BeatifyOverlay.show(ctx)) start(Intent(ctx, BeatifyActivity::class.java)) }

    @JavascriptInterface fun login(haUrl: String) =
        start(Intent(ctx, LoginActivity::class.java).putExtra("haUrl", haUrl))

    @JavascriptInterface fun httpGet(url: String): String = try {
        TvHomeApp.http.newCall(Request.Builder().url(url).build()).execute().use { it.body?.string() ?: "" }
    } catch (e: Exception) { "" }

    private fun start(i: Intent) {
        try { activity.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
    }
}
