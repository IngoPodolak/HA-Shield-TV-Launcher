package de.ingo.tvhome

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraDevice
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import org.tensorflow.lite.Interpreter
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Weg des Kamerabilds: Kamera → Grafikchip → zwei Hardware-Encoder (volle Größe und klein)
 * und wenige Male pro Sekunde ein kleines Bild an die Erkennung.
 */
class CamPipe(private val ctx: Context, val key: String, val full: Boolean, val size: Size, val fps: Int, val kbps: Int, private val seen: (Boolean, Boolean, Boolean) -> Unit) {
    var device: CameraDevice? = null
    @Volatile var dead = false; private set
    @Volatile var measured = 0; private set
    @Volatile var detectMs = 0L; private set
    /** beste Trefferquote für „Person“ im letzten Bild (Prozent) */
    @Volatile var score = 0; private set
    lateinit var input: SurfaceTexture; private set

    private val th = HandlerThread("webcam-gl").apply { start() }
    private val h = Handler(th.looper)
    private val dt = HandlerThread("webcam-ki", android.os.Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    private val dh = Handler(dt.looper)
    private var told = false
    private val main: Enc
    private val sub: Enc
    val mainTrack get() = main.track
    val subTrack get() = sub.track

    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ec: EGLContext = EGL14.EGL_NO_CONTEXT
    private var conf: EGLConfig? = null
    private var off: EGLSurface = EGL14.EGL_NO_SURFACE
    private var prog = 0; private var tex = 0
    private val m = FloatArray(16)
    private var count = 0; private var since = 0L; private var lastSub = 0L; private var lastSmall = 0L; private var zero = -1L; private var lastFrame = System.currentTimeMillis()
    private val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    init {
        fun quit() { th.quitSafely(); dt.quitSafely() }
        main = try { Enc("main", size.width, size.height, fps, kbps) } catch (e: Exception) { quit(); throw e }
        sub = try { Enc("sub", SUB_W, subH(size), minOf(15, fps), SUB_KBPS) } catch (e: Exception) { main.release(); quit(); throw e }
        val ready = CountDownLatch(1); var err: Exception? = null
        h.post { try { gl() } catch (e: Exception) { err = e } finally { ready.countDown() } }
        ready.await(8, TimeUnit.SECONDS)
        err?.let { release(); throw it }
        h.postDelayed(::watchdog, 10_000)
    }

    /** Kommt 10 s lang kein Bild, gilt die Kamera als hängengeblieben und wird neu geöffnet. */
    private fun watchdog() {
        if (dead) return
        if (System.currentTimeMillis() - lastFrame > 10_000) { Diag.add("webcam: seit 10 s kein Bild"); dead = true; Webcam.tick(ctx); return }
        h.postDelayed(::watchdog, 5000)
    }

    // ------------------------------------------------------------------ Encoder
    private inner class Enc(name: String, val w: Int, val hh: Int, f: Int, kb: Int) {
        val codec: MediaCodec = MediaCodec.createEncoderByType("video/avc")
        val surface: Surface
        var egl: EGLSurface = EGL14.EGL_NO_SURFACE
        /** Gehört der Kamera, nicht dem Encoder: Zuschauer bleiben dran, wenn die Kamera neu geöffnet wird */
        val track = Webcam.track(name).also { it.sps = null; it.pps = null; it.fps = { f }; it.needKey = { key() } }
        private val t = HandlerThread("webcam-$name").apply { start() }

        init {
            fun format(high: Boolean) = MediaFormat.createVideoFormat("video/avc", w, hh).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, kb * 1000); setInteger(MediaFormat.KEY_FRAME_RATE, f); setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                if (high) { setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain); setInteger(MediaFormat.KEY_LEVEL, if (w > 1920) MediaCodecInfo.CodecProfileLevel.AVCLevel51 else MediaCodecInfo.CodecProfileLevel.AVCLevel41)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) }
            }
            codec.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(c: MediaCodec, i: Int) {}
                override fun onOutputBufferAvailable(c: MediaCodec, i: Int, info: MediaCodec.BufferInfo) {
                    try { val b = c.getOutputBuffer(i); if (b != null && info.size > 0) { val a = ByteArray(info.size); b.position(info.offset); b.get(a); track.push(a, info.presentationTimeUs) }; c.releaseOutputBuffer(i, false) } catch (_: Exception) {}
                }
                override fun onError(c: MediaCodec, e: MediaCodec.CodecException) { Diag.add("webcam: Encoder $name ${e.diagnosticInfo}"); dead = true; Webcam.tick(ctx) }
                override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {
                    fun nal(k: String) = f.getByteBuffer(k)?.let { val a = ByteArray(it.remaining()); it.get(a); Track.split(a).firstOrNull() }
                    nal("csd-0")?.let { track.sps = it }; nal("csd-1")?.let { track.pps = it }
                }
            }, Handler(t.looper))
            try { codec.configure(format(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
            catch (e: Exception) { Diag.add("webcam: Encoder $name einfach (${e.message})"); try { codec.configure(format(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) } catch (x: Exception) { codec.release(); t.quitSafely(); throw IllegalStateException("${w}x$hh geht nicht: ${x.message}") } }
            surface = codec.createInputSurface(); codec.start()
            Diag.add("webcam: Encoder $name ${codec.name} ${w}x$hh")
        }
        fun key() { try { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Exception) {} }
        /** Ohne Zuschauer nur so lange füttern, bis die Kopfdaten da sind. */
        fun wanted() = track.sinks.isNotEmpty() || track.sps == null
        fun release() { try { codec.stop() } catch (_: Exception) {}; try { codec.release() } catch (_: Exception) {}; surface.release(); t.quitSafely() }
    }

    // ------------------------------------------------------------------ Grafikchip
    private fun gl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY); val v = IntArray(2); check(EGL14.eglInitialize(dpy, v, 0, v, 1)) { "EGL" }
        val cs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT, 0x3142 /* EGL_RECORDABLE_ANDROID */, 1, EGL14.EGL_NONE), 0, cs, 0, 1, n, 0)
        conf = checkNotNull(cs[0]) { "EGL-Einstellung" }
        ec = EGL14.eglCreateContext(dpy, conf, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        off = EGL14.eglCreatePbufferSurface(dpy, conf, intArrayOf(EGL14.EGL_WIDTH, SNAP_W, EGL14.EGL_HEIGHT, snapH(), EGL14.EGL_NONE), 0)
        for (e in listOf(main, sub)) e.egl = EGL14.eglCreateWindowSurface(dpy, conf, e.surface, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(dpy, off, off, ec)) { "EGL-Fläche" }
        fun sh(t: Int, s: String) = GLES20.glCreateShader(t).also { GLES20.glShaderSource(it, s); GLES20.glCompileShader(it); val ok = IntArray(1); GLES20.glGetShaderiv(it, GLES20.GL_COMPILE_STATUS, ok, 0); check(ok[0] == 1) { GLES20.glGetShaderInfoLog(it) } }
        prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, sh(GLES20.GL_VERTEX_SHADER, "attribute vec2 p;uniform mat4 m;uniform float f;varying vec2 t;void main(){gl_Position=vec4(p.x,p.y*f,0.,1.);t=(m*vec4(p*.5+.5,0.,1.)).xy;}"))
        GLES20.glAttachShader(prog, sh(GLES20.GL_FRAGMENT_SHADER, "#extension GL_OES_EGL_image_external : require\nprecision mediump float;varying vec2 t;uniform samplerExternalOES s;void main(){gl_FragColor=vec4(texture2D(s,t).rgb,1.);}"))
        GLES20.glBindAttribLocation(prog, 0, "p"); GLES20.glLinkProgram(prog); GLES20.glUseProgram(prog)
        val x = IntArray(1); GLES20.glGenTextures(1, x, 0); tex = x[0]; GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        for ((k, w) in listOf(GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_LINEAR, GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_LINEAR, GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE, GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE)) GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, k, w)
        GLES20.glEnableVertexAttribArray(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
        input = SurfaceTexture(tex); input.setDefaultBufferSize(size.width, size.height)
        input.setOnFrameAvailableListener({ frame() }, h)
    }

    private fun draw(w: Int, hh: Int, flip: Boolean) {
        GLES20.glViewport(0, 0, w, hh)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "m"), 1, false, m, 0); GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "f"), if (flip) -1f else 1f)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun frame() {
        if (dead) return
        try {
            input.updateTexImage(); input.getTransformMatrix(m); lastFrame = System.currentTimeMillis()
            val now = System.nanoTime(); if (zero < 0) zero = now
            val pts = now - Webcam.BASE // eigene Uhr: manche USB-Kameras liefern unbrauchbare Zeitstempel
            if (zero == now) Diag.add("webcam: Bildlage " + listOf(0, 1, 4, 5, 12, 13).joinToString(" ") { "%.2f".format(m[it]) })
            count++; if (since == 0L) since = now else if (now - since > 2_000_000_000L) { measured = (count * 1_000_000_000L / (now - since)).toInt(); count = 0; since = now; if (!told && now - zero > 8_000_000_000L) { told = true; Diag.add("webcam: ${size.width}x${size.height} schafft $measured Bilder/s") } }
            if (main.wanted()) encode(main, pts)
            if (sub.wanted() && now - lastSub > 1_000_000_000L / 16) { lastSub = now; encode(sub, pts) }
            if (now - lastSmall > 300_000_000L && !looking) { lastSmall = now; small() }
        } catch (e: Exception) { if (!dead) { Diag.add("webcam: Bild ${e.message}"); dead = true; Webcam.tick(ctx) } }
    }

    private fun encode(e: Enc, pts: Long) {
        if (!EGL14.eglMakeCurrent(dpy, e.egl, e.egl, ec)) return
        draw(e.w, e.hh, false); EGLExt.eglPresentationTimeANDROID(dpy, e.egl, pts); EGL14.eglSwapBuffers(dpy, e.egl)
    }

    private fun read(w: Int, hh: Int): ByteBuffer {
        EGL14.eglMakeCurrent(dpy, off, off, ec); draw(w, hh, true)
        val b = ByteBuffer.allocateDirect(w * hh * 4).order(ByteOrder.nativeOrder()); GLES20.glReadPixels(0, 0, w, hh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, b); b.rewind(); return b
    }

    private fun snapH() = (SNAP_W * size.height / size.width) and 1.inv()

    /** Standbild als JPEG (1280 Punkte breit) */
    fun jpeg(): ByteArray? {
        var r: ByteArray? = null; val done = CountDownLatch(1)
        h.post { try { if (!dead && zero >= 0) { val b = read(SNAP_W, snapH()); val bmp = Bitmap.createBitmap(SNAP_W, snapH(), Bitmap.Config.ARGB_8888); bmp.copyPixelsFromBuffer(b); r = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }.toByteArray(); bmp.recycle() } } catch (_: Exception) {} finally { done.countDown() } }
        done.await(3, TimeUnit.SECONDS); return r
    }

    // ------------------------------------------------------------------ Bewegung, Personen, Haustiere
    @Volatile private var looking = false
    private var ai: Interpreter? = null
    private var grid: IntArray? = null
    private var motionAt = 0L; private var personAt = if (Webcam.person) System.currentTimeMillis() else 0L; private var petAt = if (Webcam.pet) System.currentTimeMillis() else 0L; private var lookedAt = 0L; private var hits = 0; private var petHits = 0

    private fun small() {
        looking = true
        val b = read(AI, AI)
        dh.post { try { look(b) } catch (e: Throwable) { if (!dead) Diag.add("webcam: Erkennung ${e.message}") } finally { looking = false } }
    }

    private fun look(b: ByteBuffer) {
        val now = System.currentTimeMillis()
        // Bewegung: mittlere Helligkeit in 32×32 Feldern gegen das vorige Bild, allgemeine Helligkeitsänderung herausgerechnet
        val g = IntArray(1024); val step = AI / 32
        for (y in 0 until AI step 2) for (x in 0 until AI step 2) { val o = (y * AI + x) * 4; g[(y / step) * 32 + x / step] += (b.get(o).toInt() and 255) + 2 * (b.get(o + 1).toInt() and 255) + (b.get(o + 2).toInt() and 255) }
        val n = step * step / 4 * 4; for (i in g.indices) g[i] = g[i] * 4 / n
        grid?.let { old -> val shift = g.sum() / 1024 - old.sum() / 1024; val c = g.indices.count { Math.abs(g[it] - old[it] - shift) > 28 }; if (c in 6..900) motionAt = now }
        grid = g
        // Erkennung nur, wenn sich etwas tut oder gerade jemand da ist, sonst alle 3 Sekunden
        val gap = if (now - personAt < 12_000 || now - petAt < 12_000) 2000 else if (now - motionAt < 4000) 900 else 4000
        if (now - lookedAt >= gap) {
            lookedAt = now
            val t = ai ?: Interpreter(model(), Interpreter.Options().setNumThreads(1).setUseXNNPACK(true)).also { ai = it }
            val inp = ByteBuffer.allocateDirect(AI * AI * 3); for (i in 0 until AI * AI) { inp.put(b.get(i * 4)); inp.put(b.get(i * 4 + 1)); inp.put(b.get(i * 4 + 2)) }; inp.rewind()
            val box = Array(1) { Array(100) { FloatArray(4) } }; val cls = Array(1) { FloatArray(100) }; val score = Array(1) { FloatArray(100) }; val num = FloatArray(1)
            t.runForMultipleInputsOutputs(arrayOf<Any>(inp), mapOf(0 to box, 1 to cls, 2 to score, 3 to num))
            detectMs = System.currentTimeMillis() - now
            var p = 0f; var a = 0f
            for (i in 0 until 100) { val s = score[0][i]; when (cls[0][i].toInt()) { 0 -> p = maxOf(p, s); 16, 17 -> a = maxOf(a, s) } }
            this.score = (p * 100).toInt()
            hits = if (p > .55f) minOf(3, hits + 1) else maxOf(0, hits - 1); petHits = if (a > .55f) minOf(3, petHits + 1) else maxOf(0, petHits - 1)
            if (hits >= 2 || (p > .4f && now - personAt < 8000)) personAt = now
            if (petHits >= 2 || (a > .4f && now - petAt < 8000)) petAt = now
        }
        if (!dead) seen(now - motionAt < 5000, now - personAt < 8000, now - petAt < 8000)
    }

    private fun model(): ByteBuffer { val a = ctx.assets.open("models/objekte.tflite").use { it.readBytes() }; return ByteBuffer.allocateDirect(a.size).order(ByteOrder.nativeOrder()).put(a).apply { rewind() } }

    fun release() {
        dead = true
        try { device?.close() } catch (_: Exception) {}
        val done = CountDownLatch(1)
        h.post {
            try {
                if (::input.isInitialized) { input.setOnFrameAvailableListener(null); input.release() }
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                listOf(main.egl, sub.egl, off).forEach { if (it != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, it) }
                EGL14.eglDestroyContext(dpy, ec); EGL14.eglReleaseThread(); EGL14.eglTerminate(dpy)
            } catch (_: Exception) {} finally { done.countDown() }
        }
        done.await(3, TimeUnit.SECONDS); th.quitSafely(); main.release(); sub.release()
        dh.post { try { ai?.close() } catch (_: Exception) {}; ai = null }; dt.quitSafely()
    }

    companion object {
        const val SUB_W = 640; const val SUB_KBPS = 800; private const val AI = 320; private const val SNAP_W = 1280
        fun subH(s: Size) = (SUB_W * s.height / s.width) and 1.inv()
    }
}
