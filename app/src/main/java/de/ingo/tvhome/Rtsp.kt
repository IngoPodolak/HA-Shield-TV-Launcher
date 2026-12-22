package de.ingo.tvhome

import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Ein H.264-Bild: die NAL-Einheiten ohne Startcode. */
class Frame(val nals: List<ByteArray>, val ptsUs: Long, val key: Boolean)

/** Ein laufender Videostrom, an dem beliebig viele Zuschauer hängen. */
class Track(val name: String, @Volatile var fps: () -> Int, @Volatile var needKey: () -> Unit) {
    @Volatile var sps: ByteArray? = null
    @Volatile var pps: ByteArray? = null
    val sinks = CopyOnWriteArrayList<(Frame) -> Unit>()
    @Volatile var frames = 0L

    fun push(annexB: ByteArray, ptsUs: Long) {
        val nals = split(annexB); if (nals.isEmpty()) return
        val pic = ArrayList<ByteArray>(); var key = false
        for (n in nals) when (n[0].toInt() and 31) { 7 -> sps = n; 8 -> pps = n; 9 -> {}; 5 -> { key = true; pic.add(n) }; else -> pic.add(n) }
        if (pic.isEmpty()) return
        frames++
        val f = Frame(if (key) listOfNotNull(sps, pps) + pic else pic, ptsUs, key)
        sinks.forEach { it(f) }
    }

    companion object {
        fun split(b: ByteArray): List<ByteArray> {
            val out = ArrayList<ByteArray>(); var start = -1; var i = 0
            while (i + 2 < b.size) {
                if (b[i + 2] > 1) { i += 3; continue }
                if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                    if (start >= 0) { var e = i; while (e > start && b[e - 1].toInt() == 0) e--; if (e > start) out.add(b.copyOfRange(start, e)) }
                    start = i + 3; i += 3
                } else i++
            }
            if (start in 0 until b.size) out.add(b.copyOfRange(start, b.size))
            return out
        }
    }
}

/** Kleiner RTSP-Server (H.264, über TCP und UDP, mit Anmeldung). Reines Kotlin, ohne Android. */
class RtspServer(private val port: Int, private val login: Login, private val open: (String) -> Track?, private val close: (String) -> Unit, private val log: (String) -> Unit = {}) {
    @Volatile private var run = true
    private var server: ServerSocket? = null
    private val conns = CopyOnWriteArrayList<Conn>()
    val viewers get() = conns.filter { it.playing }.map { it.peer }

    fun start() = OnvifServer.thread("rtsp") {
        while (run) {
            try {
                ServerSocket().use { s -> server = s; s.reuseAddress = true; s.bind(InetSocketAddress(port)); while (run) { val c = s.accept(); OnvifServer.thread("rtsp-c") { Conn(c).serve() } } }
            } catch (e: Exception) { if (run) log("rtsp: ${e.message}") }
            if (run) Thread.sleep(3000)
        }
    }

    fun stop() { run = false; try { server?.close() } catch (_: Exception) {}; kick() }
    /** Alle Zuschauer trennen (z. B. wenn die Kamera gesperrt wird). */
    fun kick() = conns.forEach { it.end() }

    private inner class Conn(val s: Socket) {
        val peer: String = s.inetAddress.hostAddress ?: "?"
        @Volatile var playing = false
        private var name: String? = null; private var track: Track? = null
        private val q = ArrayBlockingQueue<Frame>(90); @Volatile private var skip = true
        private val session = "%08d".format(Random.nextInt(100_000_000)); private val ssrc = Random.nextInt(); private var seq = Random.nextInt(60000); private val t0 = Random.nextInt(1_000_000).toLong()
        private var tcp = true; private var ch = 0; private var udp: DatagramSocket? = null; private var udpC: DatagramSocket? = null; private var to: InetSocketAddress? = null; private var toC: InetSocketAddress? = null
        private lateinit var out: OutputStream; private var packets = 0L; private var bytes = 0L; private var lastSr = 0L; private var base = -1L
        private val sink: (Frame) -> Unit = { f -> if (skip && f.key) { skip = false; q.clear() }; if (!skip && !q.offer(f)) { skip = true; track?.needKey?.invoke() } }

        fun end() { try { s.close() } catch (_: Exception) {} }

        fun serve() {
            conns.add(this)
            try {
                s.tcpNoDelay = true; s.sendBufferSize = 1 shl 20; s.soTimeout = 30_000
                val inp = BufferedInputStream(s.getInputStream()); out = s.getOutputStream()
                while (run) {
                    inp.mark(1); val c = inp.read(); if (c < 0) break
                    if (c == 0x24) { inp.read(); var n = (inp.read() shl 8) or inp.read(); while (n > 0) { val k = inp.skip(n.toLong()).toInt(); if (k <= 0) { if (inp.read() < 0) return; n-- } else n -= k }; continue }
                    inp.reset()
                    val first = OnvifServer.line(inp) ?: break; if (first.isEmpty()) continue
                    val h = HashMap<String, String>()
                    while (true) { val l = OnvifServer.line(inp) ?: return; if (l.isEmpty()) break; val i = l.indexOf(':'); if (i > 0) h[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim() }
                    h["content-length"]?.toIntOrNull()?.let { n -> for (i in 0 until minOf(n, 65536)) inp.read() }
                    val p = first.split(" "); if (p.size < 2) break
                    if (!request(p[0], p[1], h)) break
                }
            } catch (_: Exception) {} finally {
                playing = false; conns.remove(this); track?.sinks?.remove(sink); name?.let { close(it); log("rtsp: $peer hat /$it beendet") }
                udp?.close(); udpC?.close(); end()
            }
        }

        private fun reply(h: Map<String, String>, code: Int, extra: String = "", body: String = "") {
            val t = when (code) { 200 -> "OK"; 401 -> "Unauthorized"; 404 -> "Not Found"; 461 -> "Unsupported Transport"; 503 -> "Service Unavailable"; 454 -> "Session Not Found"; else -> "Method Not Allowed" }
            val b = "RTSP/1.0 $code $t\r\nCSeq: ${h["cseq"] ?: "0"}\r\n$extra" + (if (body.isNotEmpty()) "Content-Length: ${body.toByteArray().size}\r\n" else "") + "\r\n" + body
            synchronized(out) { out.write(b.toByteArray()); out.flush() }
        }

        private fun request(m: String, url: String, h: Map<String, String>): Boolean {
            if (m == "OPTIONS") { reply(h, 200, "Public: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER, SET_PARAMETER\r\n"); return true }
            if (!login.header(h["authorization"], m)) { reply(h, 401, "WWW-Authenticate: ${login.challenge(false)}\r\n"); return true }
            val path = url.substringAfter("://").substringAfter('/', "").substringBefore('?').trim('/')
            when (m) {
                "DESCRIBE" -> {
                    val t = take(path.substringBefore('/')); val sps = t?.sps; val pps = t?.pps
                    if (t == null || sps == null || pps == null) { reply(h, if (path.substringBefore('/') in listOf("main", "sub")) 503 else 404); return false }
                    val b64 = Base64.getEncoder(); val prof = "%02X%02X%02X".format(sps[1], sps[2], sps[3])
                    reply(h, 200, "Content-Base: ${url.trimEnd('/')}/\r\nContent-Type: application/sdp\r\n",
                        "v=0\r\no=- ${System.currentTimeMillis()} 1 IN IP4 ${s.localAddress.hostAddress}\r\ns=TV-Kamera\r\nc=IN IP4 0.0.0.0\r\nt=0 0\r\na=control:*\r\na=range:npt=0-\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=framerate:${t.fps()}\r\n" +
                            "a=fmtp:96 packetization-mode=1;profile-level-id=$prof;sprop-parameter-sets=${b64.encodeToString(sps)},${b64.encodeToString(pps)}\r\na=control:trackID=0\r\n")
                }
                "SETUP" -> {
                    if (take(path.substringBefore('/')) == null) { reply(h, 503); return false }
                    val tr = (h["transport"] ?: "").split(',').map { it.trim() }
                    val t = tr.firstOrNull { it.contains("/TCP", true) } ?: tr.firstOrNull { it.contains("client_port") && !it.contains("multicast", true) }
                    if (t == null) { reply(h, 461); return true }
                    if (t.contains("/TCP", true)) {
                        tcp = true; ch = Regex("interleaved=(\\d+)").find(t)?.groupValues?.get(1)?.toInt() ?: 0
                        reply(h, 200, "Transport: RTP/AVP/TCP;unicast;interleaved=$ch-${ch + 1};ssrc=${"%08X".format(ssrc)}\r\nSession: $session;timeout=60\r\n")
                    } else {
                        val cp = Regex("client_port=(\\d+)(?:-(\\d+))?").find(t)!!; val a = cp.groupValues[1].toInt(); val b = cp.groupValues[2].toIntOrNull() ?: (a + 1)
                        tcp = false; udp = DatagramSocket().apply { sendBufferSize = 1 shl 20 }; udpC = DatagramSocket(); to = InetSocketAddress(s.inetAddress, a); toC = InetSocketAddress(s.inetAddress, b)
                        reply(h, 200, "Transport: RTP/AVP;unicast;client_port=$a-$b;server_port=${udp!!.localPort}-${udpC!!.localPort};ssrc=${"%08X".format(ssrc)}\r\nSession: $session;timeout=60\r\n")
                    }
                }
                "PLAY" -> {
                    val t = track ?: run { reply(h, 454); return false }
                    reply(h, 200, "Session: $session;timeout=60\r\nRange: npt=0.000-\r\nRTP-Info: url=${url.trimEnd('/')}/trackID=0;seq=${seq and 65535}\r\n")
                    if (!playing) { playing = true; s.soTimeout = if (tcp) 0 else 120_000; log("rtsp: $peer schaut /$name (${if (tcp) "TCP" else "UDP"})"); OnvifServer.thread("rtsp-w") { write() }; t.sinks.add(sink); t.needKey() }
                }
                "PAUSE", "GET_PARAMETER", "SET_PARAMETER" -> reply(h, 200, "Session: $session\r\n")
                "TEARDOWN" -> { reply(h, 200, "Session: $session\r\n"); return false }
                else -> reply(h, 405)
            }
            return true
        }

        private fun take(n: String): Track? { track?.let { return it }; val t = open(n) ?: return null; name = n; track = t; return t }

        private fun write() {
            try { while (playing) { val f = q.poll(2, TimeUnit.SECONDS) ?: continue; send(f) } } catch (_: Exception) { end() }
        }

        private fun send(f: Frame) {
            if (base < 0) base = f.ptsUs
            val ts = (t0 + (f.ptsUs - base) * 9 / 100)
            val now = System.currentTimeMillis()
            if (now - lastSr > 5000) { lastSr = now; report(now, ts) }
            val buf = java.io.ByteArrayOutputStream(1 shl 16)
            f.nals.forEachIndexed { i, n ->
                val last = i == f.nals.size - 1
                if (n.size <= MTU) rtp(buf, ts, last, n, 0, n.size, null)
                else {
                    val ind = ((n[0].toInt() and 0x60) or 28).toByte(); val type = n[0].toInt() and 31; var o = 1
                    while (o < n.size) { val k = minOf(MTU - 2, n.size - o); val fu = byteArrayOf(ind, (type or (if (o == 1) 0x80 else 0) or (if (o + k == n.size) 0x40 else 0)).toByte()); rtp(buf, ts, last && o + k == n.size, n, o, k, fu); o += k }
                }
            }
            if (tcp) synchronized(out) { buf.writeTo(out); out.flush() }
        }

        private fun rtp(buf: java.io.ByteArrayOutputStream, ts: Long, mark: Boolean, d: ByteArray, off: Int, len: Int, pre: ByteArray?) {
            val n = 12 + (pre?.size ?: 0) + len; val p = ByteArray(n); seq = (seq + 1) and 65535
            p[0] = 0x80.toByte(); p[1] = (96 or if (mark) 128 else 0).toByte(); p[2] = (seq shr 8).toByte(); p[3] = seq.toByte(); int(p, 4, ts.toInt()); int(p, 8, ssrc)
            var o = 12; pre?.let { System.arraycopy(it, 0, p, o, it.size); o += it.size }; System.arraycopy(d, off, p, o, len)
            packets++; bytes += n - 12
            if (tcp) { buf.write(0x24); buf.write(ch); buf.write(n shr 8); buf.write(n and 255); buf.write(p) }
            else { udp!!.send(DatagramPacket(p, n, to)); if (packets % 24 == 0L) Thread.sleep(0, 400_000) }
        }

        /** Sender Report: verbindet die Videozeit mit der Uhrzeit */
        private fun report(now: Long, ts: Long) {
            val p = ByteArray(28); p[0] = 0x80.toByte(); p[1] = 200.toByte(); p[3] = 6; int(p, 4, ssrc); int(p, 8, (now / 1000 + 2208988800L).toInt()); int(p, 12, ((now % 1000) * 4294967L).toInt()); int(p, 16, ts.toInt()); int(p, 20, packets.toInt()); int(p, 24, bytes.toInt())
            if (tcp) synchronized(out) { out.write(byteArrayOf(0x24, (ch + 1).toByte(), 0, 28)); out.write(p) } else udpC!!.send(DatagramPacket(p, 28, toC))
        }
        private fun int(p: ByteArray, o: Int, v: Int) { for (i in 0..3) p[o + i] = (v ushr (24 - 8 * i)).toByte() }
    }
    companion object { private const val MTU = 1388 }
}
