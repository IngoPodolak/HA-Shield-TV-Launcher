package de.ingo.tvhome

import android.content.Context
import android.content.Intent
import android.media.tv.TvContract
import android.media.tv.TvInputInfo
import android.media.tv.TvInputManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

/** Fire-TV-/Fernseher-Funktionen: Erkennung, Eingänge (HDMI/Antenne), Bild/Ton, Rückweg. */
object Tv {

    /** Läuft die App auf einem Amazon Fire TV (auch Fire-TV-Fernseher wie Grundig)? */
    fun isFireTv(ctx: Context): Boolean {
        val pm = ctx.packageManager
        if (pm.hasSystemFeature("amazon.hardware.fire_tv")) return true
        if ((Build.MODEL ?: "").startsWith("AFT")) return true
        return try { pm.getLaunchIntentForPackage("com.amazon.tv.launcher") != null } catch (_: Exception) { false }
    }

    /** Eingänge des Fernsehers als App-ähnliche Einträge: HDMI 1–3, Antenne/Live-TV. */
    fun inputsJson(ctx: Context): String {
        val out = JSONArray()
        val tim = ctx.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager ?: return "[]"
        val list = try { tim.tvInputList } catch (_: Exception) { emptyList<TvInputInfo>() }
        for (info in list) {
            try {
                val label = (info.loadCustomLabel(ctx) ?: info.loadLabel(ctx))?.toString()?.trim().orEmpty()
                val kind: String
                val name: String
                if (info.isPassthroughInput) {
                    kind = "hdmi"
                    name = if (label.isNotEmpty()) label else "Eingang"
                } else if (info.type == TvInputInfo.TYPE_TUNER) {
                    kind = "tv"
                    name = if (label.isNotEmpty()) label else "Live-TV"
                } else continue
                out.put(
                    JSONObject()
                        .put("pkg", "__input__" + info.id)
                        .put("id", info.id)
                        .put("label", name)
                        .put("kind", kind)
                        .put("virtual", true)
                        .put("input", true)
                )
            } catch (_: Exception) { /* diesen Eingang überspringen */ }
        }
        return out.toString()
    }

    /** Auf einen Eingang umschalten. id ist die TvInput-ID (ohne das „__input__“ davor). */
    fun launchInput(ctx: Context, id: String): Boolean {
        val tim = ctx.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager
        val info = try { tim?.getTvInputInfo(id) } catch (_: Exception) { null }
        val tries = ArrayList<Intent>()
        if (info?.isPassthroughInput == true) {
            tries.add(Intent(Intent.ACTION_VIEW, TvContract.buildChannelUriForPassthroughInput(id)))
        } else {
            tries.add(Intent(Intent.ACTION_VIEW, TvContract.Channels.CONTENT_URI))
        }
        for (i in tries) {
            try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return true } catch (_: Exception) {}
        }
        return false
    }

    private fun startFirst(ctx: Context, vararg intents: Intent): Boolean {
        for (i in intents) {
            try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return true } catch (_: Exception) {}
        }
        return false
    }

    fun openPicture(ctx: Context): Boolean = startFirst(
        ctx,
        Intent("android.settings.DISPLAY_SETTINGS"),
        Intent(Settings.ACTION_DISPLAY_SETTINGS),
        Intent(Settings.ACTION_SETTINGS)
    )

    fun openSound(ctx: Context): Boolean = startFirst(
        ctx,
        Intent("android.settings.SOUND_SETTINGS"),
        Intent(Settings.ACTION_SOUND_SETTINGS),
        Intent(Settings.ACTION_SETTINGS)
    )

    /** Zurück zur Fire-TV-Startseite von Amazon. */
    fun fireTvHome(ctx: Context): Boolean {
        val pm = ctx.packageManager
        val i = try { pm.getLaunchIntentForPackage("com.amazon.tv.launcher") } catch (_: Exception) { null }
        if (i != null) { return try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (_: Exception) { false } }
        // Fallback: normale Home-Auswahl des Systems
        return startFirst(ctx, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
    }
}
