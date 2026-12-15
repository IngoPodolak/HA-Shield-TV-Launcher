package de.ingo.tvhome

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/**
 * Kleiner Server nur auf diesem Gerät (127.0.0.1:8766) für die Kamera-Ansicht.
 * Reicht Anfragen an UniFi Protect weiter (mit Anmeldung) und liefert Video-Ausschnitte
 * mit „Range“-Unterstützung, damit der Player springen kann.
 */
object CamServer {
    const val PORT = 8766
    @Volatile private var started = false

    fun start(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        Thread {
            while (true) {
                try {
                    ServerSocket().use { server ->
                        server.reuseAddress = true
                        server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT))
                        while (true) {
                            val s = server.accept()
                            Thread { handle(app, s) }.start()
                        }
                    }
                } catch (_: Exception) {}
                try { Thread.sleep(5000) } catch (_: InterruptedException) {}
            }
        }.apply { isDaemon = true }.start()
    }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 8000) return null
        }
    }

    private fun head(out: OutputStream, code: Int, type: String, len: Long, extra: String = "") {
        val status = when (code) { 200 -> "OK"; 206 -> "Partial Content"; 404 -> "Not Found"; 416 -> "Range Not Satisfiable"; else -> "Error" }
        out.write(("HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: $len\r\n" +
            "Access-Control-Allow-Origin: *\r\nCache-Control: no-store\r\nConnection: close\r\n$extra\r\n").toByteArray())
    }

    private fun send(out: OutputStream, code: Int, type: String, body: ByteArray) {
        head(out, code, type, body.size.toLong()); out.write(body); out.flush()
    }

    private fun json(out: OutputStream, code: Int, s: String) = send(out, code, "application/json; charset=utf-8", s.toByteArray())
    private fun err(out: OutputStream) = json(out, 502, JSONObject().put("error", Protect.lastError.ifEmpty { "Fehler" }).toString())

    private fun handle(ctx: Context, sock: Socket) {
        sock.use { s ->
            try {
                s.soTimeout = 180_000
                val inp = BufferedInputStream(s.getInputStream())
                val first = readLine(inp) ?: return
                val headers = HashMap<String, String>()
                while (true) {
                    val l = readLine(inp) ?: break
                    if (l.isEmpty()) break
                    val i = l.indexOf(':')
                    if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
                }
                val parts = first.split(" ")
                if (parts.size < 2) return
                val full = parts[1]
                val path = full.substringBefore('?')
                val q = HashMap<String, String>()
                full.substringAfter('?', "").split('&').filter { it.contains('=') }.forEach {
                    q[URLDecoder.decode(it.substringBefore('='), "UTF-8")] = URLDecoder.decode(it.substringAfter('='), "UTF-8")
                }
                val out = s.getOutputStream()
                fun num(k: String) = q[k]?.toLongOrNull() ?: 0L
                when (path) {
                    "/p/status" -> json(out, 200, Protect.status(ctx).toString())
                    "/p/cameras" -> Protect.cameras(ctx)?.let { json(out, 200, it.toString()) } ?: err(out)
                    "/p/events" -> Protect.events(ctx, num("start"), num("end"))?.let { json(out, 200, it.toString()) } ?: err(out)
                    "/p/thumb" -> Protect.eventThumb(ctx, q["id"] ?: "", (q["w"] ?: "360").toIntOrNull() ?: 360)
                        ?.let { send(out, 200, "image/jpeg", it) } ?: send(out, 404, "text/plain", ByteArray(0))
                    "/p/crop" -> Protect.cropThumb(ctx, q["id"] ?: "", (q["w"] ?: "480").toIntOrNull() ?: 480)
                        ?.let { send(out, 200, "image/jpeg", it) } ?: send(out, 404, "text/plain", ByteArray(0))
                    "/p/snap" -> Protect.snapshot(ctx, q["cam"] ?: "", num("ts"), (q["w"] ?: "640").toIntOrNull() ?: 640)
                        ?.let { send(out, 200, "image/jpeg", it) } ?: send(out, 404, "text/plain", ByteArray(0))
                    "/p/video" -> {
                        val f = Protect.clip(ctx, q["cam"] ?: "", num("start"), num("end"), (q["ch"] ?: "0").toIntOrNull() ?: 0)
                        if (f == null) err(out) else serveFile(out, f, headers["range"])
                    }
                    "/h/img" -> {
                        // Bild aus Home Assistant mit Anmeldung holen (z. B. Reolink-Vorschaubilder der Aufnahmen)
                        val p = q["path"] ?: ""
                        val bytes = if (!p.startsWith("/api/")) null else try {
                            val req = okhttp3.Request.Builder().url(Config.haUrl(ctx).trimEnd('/') + p)
                                .header("Authorization", "Bearer " + Config.haToken(ctx)).build()
                            TvHomeApp.http.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.bytes() else null }
                        } catch (_: Exception) { null }
                        if (bytes != null) send(out, 200, "image/jpeg", bytes) else send(out, 404, "text/plain", ByteArray(0))
                    }
                    else -> send(out, 404, "text/plain", "nicht gefunden".toByteArray())
                }
            } catch (_: Exception) {}
        }
    }

    private fun serveFile(out: OutputStream, f: File, range: String?) {
        val len = f.length()
        var from = 0L
        var to = len - 1
        var partial = false
        if (range != null && range.startsWith("bytes=")) {
            val r = range.removePrefix("bytes=").substringBefore(',')
            val a = r.substringBefore('-').toLongOrNull()
            val b = r.substringAfter('-', "").toLongOrNull()
            if (a != null) { from = a; if (b != null) to = minOf(b, len - 1) }
            else if (b != null) { from = maxOf(0, len - b) }
            partial = true
        }
        if (from > to || from >= len) { head(out, 416, "video/mp4", 0, "Content-Range: bytes */$len\r\n"); out.flush(); return }
        val n = to - from + 1
        head(out, if (partial) 206 else 200, "video/mp4", n,
            "Accept-Ranges: bytes\r\n" + (if (partial) "Content-Range: bytes $from-$to/$len\r\n" else ""))
        RandomAccessFile(f, "r").use { raf ->
            raf.seek(from)
            val buf = ByteArray(64 * 1024)
            var left = n
            while (left > 0) {
                val k = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (k < 0) break
                out.write(buf, 0, k); left -= k
            }
        }
        out.flush()
    }
}
