package de.ingo.tvhome

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent

/**
 * Führt Steuerbefehle vom Avatar/Home Assistant auf dem Fernseher aus:
 * App starten, Inhalt per Deep-Link öffnen, YouTube suchen/abspielen, Wiedergabe steuern, Zurück/Home.
 *
 * Das „Wo läuft Film XY?“-Denken passiert in Home Assistant/Gemini. Hier wird nur ausgeführt.
 * Jede Funktion gibt einen kurzen Text zurück, den Home Assistant als Ergebnis sieht.
 */
object Control {

    // Bekannte Paketnamen als Rückfall, falls kein installierter App-Name passt. Mehrere pro Dienst,
    // es wird der erste genommen, der wirklich installiert ist.
    private val KNOWN = linkedMapOf(
        "plex" to listOf("com.plexapp.android"),
        "netflix" to listOf("com.netflix.ninja", "com.netflix.mediaclient"),
        "youtube" to listOf("com.amazon.firetv.youtube", "com.google.android.youtube.tv", "com.google.android.youtube"),
        "disney" to listOf("com.disney.disneyplus"),
        "disney+" to listOf("com.disney.disneyplus"),
        "paramount" to listOf("com.cbs.ca", "com.paramount.android.pplus"),
        "paramount+" to listOf("com.cbs.ca", "com.paramount.android.pplus"),
        "youtube music" to listOf("com.google.android.youtube.tvmusic", "com.google.android.apps.youtube.music"),
        "prime" to listOf("com.amazon.avod", "com.amazon.amazonvideo.livingroom"),
        "prime video" to listOf("com.amazon.avod", "com.amazon.amazonvideo.livingroom"),
        "amazon" to listOf("com.amazon.avod", "com.amazon.amazonvideo.livingroom"),
        "spotify" to listOf("com.spotify.tv.android", "com.spotify.music"),
        "apple tv" to listOf("com.apple.atve.amazon.appletv", "com.apple.atve.androidtv.appletv"),
        "magenta" to listOf("de.telekom.magentatv.firetv", "de.telekom.magentatv.atv"),
        "magenta tv" to listOf("de.telekom.magentatv.firetv", "de.telekom.magentatv.atv"),
        "joyn" to listOf("de.prosiebensat1digital.seventv.firetv", "com.prosiebensat1digital.seventv"),
        "waipu" to listOf("de.exaring.waipu.firetv", "de.exaring.waipu"),
        "dazn" to listOf("com.dazn"),
        "wow" to listOf("de.sky.online"),
        "sky" to listOf("de.sky.online"),
        "ard" to listOf("de.swr.ard.avp.android.ard_fire_tv", "de.daserste.mediathek"),
        "ard mediathek" to listOf("de.swr.ard.avp.android.ard_fire_tv", "de.daserste.mediathek"),
        "zdf" to listOf("com.zdf.android.mediathek")
    )

    private fun installed(ctx: Context, pkg: String): Boolean =
        try { ctx.packageManager.getLaunchIntentForPackage(pkg) != null || ctx.packageManager.getLeanbackLaunchIntentForPackage(pkg) != null } catch (_: Exception) { false }

    /** Name oder Paket → installiertes Paket. Erst installierte App-Namen, dann die bekannte Liste. */
    fun resolveApp(ctx: Context, q0: String): String? {
        val q = q0.trim()
        if (q.isEmpty()) return null
        if (q.contains('.') && installed(ctx, q)) return q
        val ql = q.lowercase()
        val apps = Apps.list(ctx)
        apps.firstOrNull { it.label.lowercase() == ql }?.let { return it.pkg }
        apps.firstOrNull { it.label.lowercase().startsWith(ql) }?.let { return it.pkg }
        apps.firstOrNull { it.label.lowercase().contains(ql) }?.let { return it.pkg }
        KNOWN[ql]?.firstOrNull { installed(ctx, it) }?.let { return it }
        // auch Teiltreffer in der bekannten Liste (z. B. „prime“ in „prime video“)
        KNOWN.entries.firstOrNull { ql.contains(it.key) || it.key.contains(ql) }?.value?.firstOrNull { installed(ctx, it) }?.let { return it }
        return null
    }

    private fun youtubePkg(ctx: Context): String? = KNOWN["youtube"]!!.firstOrNull { installed(ctx, it) }

    fun launch(ctx: Context, app: String): String {
        val pkg = resolveApp(ctx, app) ?: return "App nicht gefunden: $app"
        return if (Apps.launch(ctx, pkg)) "gestartet: $pkg" else "Start fehlgeschlagen: $pkg"
    }

    /** Einen Link/Deep-Link öffnen, möglichst in der passenden App. */
    fun open(ctx: Context, url: String, appHint: String = ""): String {
        if (url.isBlank()) return "kein Link"
        val uri = try { Uri.parse(url) } catch (e: Exception) { return "ungültiger Link" }
        val i = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val hint = appHint.ifBlank {
            val h = (uri.host ?: "")
            when {
                h.contains("youtube") || h.contains("youtu.be") -> "youtube"
                h.contains("plex") -> "plex"
                h.contains("netflix") -> "netflix"
                h.contains("disney") -> "disney"
                else -> ""
            }
        }
        if (hint.isNotEmpty()) resolveApp(ctx, hint)?.let { i.setPackage(it) }
        return try { ctx.startActivity(i); "geöffnet" } catch (e: Exception) {
            // Falls die gezielte App den Link nicht nimmt: ohne App-Bindung erneut versuchen
            try { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "geöffnet" }
            catch (e2: Exception) { "Link ließ sich nicht öffnen" }
        }
    }

    fun youtube(ctx: Context, query: String, videoId: String): String {
        val pkg = youtubePkg(ctx)
        if (videoId.isNotBlank()) {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$videoId")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pkg != null) i.setPackage(pkg)
            return try { ctx.startActivity(i); "YouTube: Video" } catch (e: Exception) { "YouTube-Video ließ sich nicht öffnen" }
        }
        if (query.isNotBlank()) {
            if (pkg != null) {
                val s = Intent(Intent.ACTION_SEARCH).setPackage(pkg).putExtra(SearchManager.QUERY, query).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try { ctx.startActivity(s); return "YouTube-Suche: $query" } catch (_: Exception) {}
            }
            val i = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pkg != null) i.setPackage(pkg)
            return try { ctx.startActivity(i); "YouTube-Suche: $query" } catch (e: Exception) { "YouTube-Suche ließ sich nicht öffnen" }
        }
        return launch(ctx, "youtube")
    }

    /** Wiedergabe steuern (funktioniert app-übergreifend über die Medientasten). */
    fun media(ctx: Context, action: String): String {
        val code = when (action.lowercase()) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "playpause", "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "forward", "ff" -> KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
            "rewind", "rw" -> KeyEvent.KEYCODE_MEDIA_REWIND
            else -> return "unbekannt: $action"
        }
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val t = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
            "ok: $action"
        } catch (e: Exception) { "Medientaste fehlgeschlagen" }
    }

    /** Zurück/Home/Übersicht – nur möglich, wenn der Barrierefreiheits-Dienst läuft. */
    fun nav(ctx: Context, action: String): String {
        if (action.lowercase() == "home") { return if (Tv.fireTvHome(ctx)) "home" else "home fehlgeschlagen" }
        val svc = KeyService.instance ?: return "Navigation braucht den Barrierefreiheits-Dienst (in den Einstellungen aktivieren)"
        val a = when (action.lowercase()) {
            "back" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
            "recents", "overview" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> return "unbekannt: $action"
        }
        return if (svc.performGlobalAction(a)) "ok: $action" else "fehlgeschlagen: $action"
    }
}
