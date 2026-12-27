package de.ingo.tvhome

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Fängt nur die Mikrofontaste der Fernbedienung ab und startet damit ein Gespräch mit dem Avatar.
 * Android erlaubt das in jeder App nur einem Dienst für Bedienungshilfen. Bildschirminhalte liest er nicht.
 */
class KeyService : AccessibilityService() {
    override fun onServiceConnected() { running = true; instance = this }
    override fun onDestroy() { running = false; if (instance === this) instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_DOWN) lastKey = KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
        if (learning) {
            if (code in NEVER) return false
            if (event.action == KeyEvent.ACTION_UP) {
                learning = false
                Config.merge(this, org.json.JSONObject().put("avatarKeyCode", code))
                Overlay.showMessage(this, "Taste gespeichert", "Diese Taste (${KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")}) startet jetzt den Avatar.", null, 6)
            }
            return true
        }
        val own = Config.get(this).optInt("avatarKeyCode", 0)
        if (!AvatarOverlay.enabled(this) || !Config.get(this).optBoolean("avatarKey", false)) return false
        if (if (own != 0) code != own else code !in MIC) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            HaService.invite?.invoke()
            val no = AvatarOverlay.talk(this)
            if (no.isNotEmpty()) Overlay.showMessage(this, "Avatar", no, null, 8)
        }
        return true
    }

    companion object {
        private val MIC = setOf(KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_ASSIST, KeyEvent.KEYCODE_VOICE_ASSIST)
        private val NEVER = setOf(
            KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_SLEEP
        )
        @Volatile var running = false
        /** Der laufende Dienst, für app-übergreifende Aktionen wie Zurück/Übersicht. */
        @Volatile var instance: KeyService? = null
        @Volatile var learning = false
        /** Zuletzt gesehene Taste, hilft beim Einrichten. */
        @Volatile var lastKey = ""

        private fun name(ctx: Context) = ComponentName(ctx, KeyService::class.java).flattenToString()

        private const val ROLE = "android.app.role.ASSISTANT"

        /**
         * Launcher als Sprachassistent eintragen (oder den vorigen zurückholen). Manche Fernbedienungen (Shield)
         * schicken die Mikrofontaste nicht als Taste, sondern rufen direkt den Assistenten.
         */
        fun assistant(ctx: Context, on: Boolean): Boolean {
            val me = ctx.packageName
            val p = ctx.getSharedPreferences("mic", Context.MODE_PRIVATE)
            if (on) {
                val now = (Settings.Secure.getString(ctx.contentResolver, "assistant") ?: "").substringBefore('/')
                if (now.isNotEmpty() && now != me) p.edit().putString("assistant", now).apply()
                return Remote.run(ctx, "cmd role add-role-holder --user 0 $ROLE $me 0; settings put secure assistant $me/.AssistActivity")
            }
            val old = p.getString("assistant", "") ?: ""
            return Remote.run(ctx, "cmd role remove-role-holder --user 0 $ROLE $me 0" +
                (if (old.isNotEmpty()) "; cmd role add-role-holder --user 0 $ROLE $old 0" else "; settings delete secure assistant"))
        }

        fun isAssistant(ctx: Context) = (Settings.Secure.getString(ctx.contentResolver, "assistant") ?: "").startsWith(ctx.packageName + "/")

        /** Dienst ein- oder ausschalten. Das Recht dazu holt sich die App einmal über das Netzwerk-Debugging. */
        fun set(ctx: Context, on: Boolean): String {
            if (on == running && on && isAssistant(ctx)) return ""
            val may = { ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED }
            if (!may()) {
                if (!on && !running) return ""
                Remote.run(ctx, "pm grant ${ctx.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS}")
                if (!may()) return "Dafür braucht der Launcher einmal das Netzwerk-Debugging: am Shield in den Entwickleroptionen einschalten und die Frage „Debugging zulassen?“ bestätigen."
            }
            val asOk = assistant(ctx, on) || !on
            return try {
                val r = ctx.contentResolver; val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                val list = (Settings.Secure.getString(r, key) ?: "").split(':').filter { it.isNotBlank() && ComponentName.unflattenFromString(it)?.let { c -> c.packageName == ctx.packageName && c.className == KeyService::class.java.name } != true }
                val next = if (on) list + name(ctx) else list
                Settings.Secure.putString(r, key, next.joinToString(":"))
                if (on) Settings.Secure.putInt(r, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                else if (next.isEmpty()) Settings.Secure.putInt(r, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
                if (asOk) "" else "Die Bedienungshilfe ist an, aber als Sprachassistent konnte sich der Launcher nicht eintragen. Ist das Netzwerk-Debugging an?"
            } catch (e: Exception) { "Die Taste ließ sich nicht einrichten: ${e.message}" }
        }
    }
}
