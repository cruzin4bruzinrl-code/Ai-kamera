package se.rob.aikamera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLUtils
import android.opengl.Matrix as GlMatrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The always-on engine. Runs on its own GL thread:
 * camera -> enhance (colour, zoom, upscale) -> detail (denoise, sharpen, local tone)
 *        -> display (with live glass) and -> video encoder.
 * Photos go through the exact same passes at full resolution.
 */
class Pipeline(private val onReady: (SurfaceTexture) -> Unit, private val onFrameRect: (Float, Float, Float, Float) -> Unit) {
    private val thread = HandlerThread("ai-gl").apply { start() }
    val handler = Handler(thread.looper)
    private val egl = Egl()

    private lateinit var enhOes: Prog
    private lateinit var enh2d: Prog
    private lateinit var down: Prog
    private lateinit var detail: Prog
    private lateinit var disp: Prog
    private lateinit var enc: Prog
    private lateinit var accum: Prog
    private lateinit var norm: Prog

    private var oesTex = 0
    private var st: SurfaceTexture? = null
    private val stM = FloatArray(16)

    private var displaySurface: EGLSurface? = null
    private var dispW = 0
    private var dispH = 0

    private var srcW = 0      // buffer size
    private var srcH = 0
    private var upW = 0       // upright size
    private var upH = 0
    private var rotFallback = 0
    private var sensorOrientation = 90
    @Volatile private var streamReady = false
    private var framesSinceStream = 0

    private var fA: Fbo? = null
    private var fB: Fbo? = null
    private var fQ: Fbo? = null
    private var fE: Fbo? = null
    private var fS: Fbo? = null
    private var fR: Fbo? = null
    private val small = ByteBuffer.allocateDirect(SMALL_W * SMALL_H * 4).order(ByteOrder.nativeOrder())
    private var frameNo = 0

    val analyzer = Analyzer()

    // Controls (written from the UI thread).
    @Volatile var aiTarget = 1f
    @Volatile var digitalZoom = 1f
    @Volatile var totalZoom = 1f
    @Volatile var mirror = false
    @Volatile var glass = FloatArray(0)    // per panel: l, t, r, b, radius, opacity
    @Volatile var veilTarget = 0f
    @Volatile var flashTarget = 0f
    @Volatile var amount = 1f          // AI strength: 1 normal, 1.6 max
    @Volatile var splitX = -1f         // split compare divider (display px)
    private var amt = 1f
    private var ai = 1f
    private var veil = 1f
    private var flash = 0f

    private var recorder: Recorder? = null
    private var encSurface: EGLSurface? = null

    init {
        handler.post {
            egl.init()
            enhOes = Prog(Shaders.VS, Shaders.enhance(true))
            enh2d = Prog(Shaders.VS, Shaders.enhance(false))
            down = Prog(Shaders.VS, Shaders.DOWN)
            detail = Prog(Shaders.VS, Shaders.DETAIL)
            disp = Prog(Shaders.VS, Shaders.DISPLAY)
            enc = Prog(Shaders.VS, Shaders.ENCODE)
            accum = Prog(Shaders.VS, Shaders.ACCUM)
            norm = Prog(Shaders.VS, Shaders.NORM)
            val t = IntArray(1)
            GLES30.glGenTextures(1, t, 0)
            oesTex = t[0]
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
            Fbo.linearClamp(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
            val s = SurfaceTexture(oesTex)
            s.setOnFrameAvailableListener({ onFrame() }, handler)
            st = s
            onReady(s)
        }
    }

    fun setDisplay(surface: Surface?, w: Int, h: Int) {
        handler.post {
            displaySurface?.let { egl.makeIdle(); egl.destroy(it) }
            displaySurface = null
            if (surface != null) {
                displaySurface = egl.windowSurface(surface)
                dispW = w; dispH = h
                publishFrameRect()
                redraw()
            }
        }
    }

    /** New camera stream: buffer size and sensor orientation. */
    fun setStream(w: Int, h: Int, sensorOri: Int, front: Boolean) {
        handler.post {
            srcW = w; srcH = h
            sensorOrientation = sensorOri
            mirror = front
            upW = 0; upH = 0       // resolved from the first frame's transform
            streamReady = true
            framesSinceStream = 0
        }
    }

    fun streamChanging() {
        streamReady = false
        veilTarget = 1f
        // Animate the veil in over the last frame while the camera reconfigures.
        for (i in 1..12) handler.postDelayed({ redraw() }, i * 16L)
    }

    private fun onFrame() {
        val s = st ?: return
        try { s.updateTexImage() } catch (_: Exception) { return }
        if (!streamReady || srcW == 0) return
        s.getTransformMatrix(stM)
        if (upW == 0) resolveOrientation()
        ensureTargets()
        framesSinceStream++
        if (framesSinceStream == 4) veilTarget = 0f

        amt += (amount - amt) * 0.2f
        ai += (aiTarget - ai) * 0.22f
        if (abs(aiTarget - ai) < 0.003f) ai = aiTarget

        // Analysis on the untouched frame, every other frame.
        if (frameNo++ % 2 == 0) analyse()

        val zoomD = digitalZoom
        runEnhance(enhOes, oesTex, true, stM, rotFallback, upW, upH, zoomD, fA!!)
        runDown(fA!!, fQ!!)
        runDown(fQ!!, fE!!)
        runDetail(fA!!, fQ!!, fB!!, totalZoom, flip = false)
        if (splitX >= 0f) {
            if (fR == null) fR = Fbo(upW, upH)
            val keep = ai; ai = 0f
            runEnhance(enhOes, oesTex, true, stM, rotFallback, upW, upH, zoomD, fR!!)
            ai = keep
        }
        drawDisplay()
        drawEncoder()
    }

    /** Find out whether the buffer transform already rotates the image upright. */
    private fun resolveOrientation() {
        val rotates = abs(stM[1]) > abs(stM[0])     // x axis maps mostly onto t
        val sideways = sensorOrientation % 180 != 0
        if (rotates || !sideways) {
            rotFallback = 0
            if (rotates) { upW = srcH; upH = srcW } else { upW = srcW; upH = srcH }
        } else {
            rotFallback = sensorOrientation
            upW = srcH; upH = srcW
        }
        publishFrameRect()
    }

    private fun ensureTargets() {
        val a = fA
        if (a != null && a.w == upW && a.h == upH) return
        listOf(fA, fB, fQ, fE, fR).forEach { it?.release() }
        fR = null
        fA = Fbo(upW, upH)
        fB = Fbo(upW, upH)
        fQ = Fbo(max(1, upW / 4), max(1, upH / 4))
        fE = Fbo(max(1, upW / 16), max(1, upH / 16))
        if (fS == null) fS = Fbo(SMALL_W, SMALL_H)
    }

    private fun analyse() {
        val sTarget = fS ?: return
        enhOes.use()
        sTarget.bind()
        enhOes.tex("uTex", 0, oesTex, true)
        GLES30.glUniformMatrix4fv(enhOes.u("uM"), 1, false, stM, 0)
        enhOes.i("uRot", rotFallback)
        enhOes.f2("uSize", upW.toFloat(), upH.toFloat())
        enhOes.f("uZoom", digitalZoom)
        enhOes.i("uCubic", 0)
        enhOes.f("uOn", 0f)
        enhOes.f3("uGain", 1f, 1f, 1f)
        enhOes.f3("uLevels", 0f, 1f, 1f)
        enhOes.f("uVib", 0f)
        drawTriangle()
        small.position(0)
        GLES30.glReadPixels(0, 0, SMALL_W, SMALL_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, small)
        analyzer.update(small, SMALL_W * SMALL_H)
    }

    private fun runEnhance(p: Prog, tex: Int, oes: Boolean, m: FloatArray, rot: Int, w: Int, h: Int, zoom: Float, out: Fbo) {
        val a = analyzer
        p.use()
        out.bind()
        p.tex("uTex", 0, tex, oes)
        GLES30.glUniformMatrix4fv(p.u("uM"), 1, false, m, 0)
        p.i("uRot", rot)
        p.f2("uSize", w.toFloat(), h.toFloat())
        p.f("uZoom", zoom)
        p.i("uCubic", if (zoom > 1.01f) 1 else 0)
        p.f("uOn", ai)
        p.f3("uGain", a.gain[0], a.gain[1], a.gain[2])
        p.f3("uLevels", a.black, a.white, a.gamma)
        p.f("uVib", a.vib * amt)
        drawTriangle()
    }

    private fun runDown(src: Fbo, dst: Fbo) {
        down.use()
        dst.bind()
        down.tex("uTex", 0, src.tex)
        down.f2("uTexel", 1f / src.w, 1f / src.h)
        drawTriangle()
    }

    private fun runDetail(src: Fbo, blur: Fbo, out: Fbo, zoom: Float, flip: Boolean, sharp: Float = -1f, denoise: Float = -1f) {
        val a = analyzer
        detail.use()
        out.bind()
        detail.tex("uTex", 0, src.tex)
        detail.tex("uBlur", 1, blur.tex)
        detail.f2("uTexel", 1f / src.w, 1f / src.h)
        detail.f2("uBlurTexel", 1f / blur.w, 1f / blur.h)
        detail.f("uOn", ai)
        detail.f("uSharp", (if (sharp >= 0f) sharp else a.sharpFor(zoom)) * amt)
        detail.f("uDenoise", if (denoise >= 0f) denoise else a.denoiseFor(zoom))
        detail.f("uClarity", a.clarity * amt)
        detail.f("uShadow", a.shadow * amt)
        detail.f("uHigh", a.high * amt)
        detail.i("uFlip", if (flip) 1 else 0)
        drawTriangle()
    }

    private fun frameRect(): FloatArray {
        if (dispW == 0 || upW == 0) return floatArrayOf(0f, 0f, dispW.toFloat(), dispH.toFloat())
        val fw = dispW.toFloat()
        val fh = fw * upH / upW
        val top = max(0f, (dispH - fh) * 0.34f)
        return floatArrayOf(0f, top, fw, top + fh)
    }

    private fun publishFrameRect() {
        val r = frameRect()
        onFrameRect(r[0], r[1], r[2], r[3])
    }

    /** Re-draw the display from the last processed frame (used for animations between camera frames). */
    fun redraw() {
        handler.post { if (fB != null) drawDisplay() }
    }

    private fun drawDisplay() {
        val surf = displaySurface ?: return
        val b = fB ?: return
        val e = fE ?: return
        egl.makeCurrent(surf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, dispW, dispH)
        veil += (veilTarget - veil) * 0.2f
        flash += (flashTarget - flash) * 0.35f
        if (flashTarget > 0f && flash > 0.9f) flashTarget = 0f
        disp.use()
        disp.tex("uFrame", 0, b.tex)
        disp.tex("uBlur", 1, e.tex)
        disp.f2("uBlurTexel", 1f / e.w, 1f / e.h)
        disp.f2("uRes", dispW.toFloat(), dispH.toFloat())
        val r = frameRect()
        disp.f4("uFrameRect", r[0], r[1], r[2], r[3])
        disp.i("uMirror", if (mirror) 1 else 0)
        disp.f("uVeil", veil)
        disp.f("uFlash", flash)
        val split = splitX
        val raw = fR
        if (split >= 0f && raw != null) {
            disp.tex("uRaw", 2, raw.tex)
            disp.f("uSplit", split)
        } else {
            disp.tex("uRaw", 2, b.tex)
            disp.f("uSplit", -1f)
        }
        val g = glass
        val n = min(4, g.size / 6)
        disp.i("uCount", n)
        if (n > 0) {
            val rects = FloatArray(16)
            val ra = FloatArray(8)
            for (i in 0 until n) {
                for (k in 0..3) rects[i * 4 + k] = g[i * 6 + k]
                ra[i * 2] = g[i * 6 + 4]
                ra[i * 2 + 1] = g[i * 6 + 5]
            }
            GLES30.glUniform4fv(disp.u("uRect"), n, rects, 0)
            GLES30.glUniform2fv(disp.u("uRA"), n, ra, 0)
        }
        drawTriangle()
        egl.swap(surf)
        egl.makeIdle()
        if (abs(veilTarget - veil) > 0.01f || abs(flash - flashTarget) > 0.01f) {
            if (!streamReady) handler.postDelayed({ drawDisplay() }, 16)
        }
    }

    private fun drawEncoder() {
        val rec = recorder ?: return
        val es = encSurface ?: return
        val b = fB ?: return
        egl.makeCurrent(es)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, rec.width, rec.height)
        enc.use()
        enc.tex("uTex", 0, b.tex)
        drawTriangle()
        egl.presentationTime(es, System.nanoTime())
        egl.swap(es)
        egl.makeIdle()
        try { rec.drainVideo(false) } catch (_: Exception) {}
    }

    /** Encoder size for the current stream: landscape, sensor-native. */
    fun encoderSize(): Pair<Int, Int> {
        val w = max(upW, upH); val h = min(upW, upH)
        return Pair(if (w == 0) 1920 else w, if (h == 0) 1080 else h)
    }

    fun startRecording(rec: Recorder) {
        handler.post {
            encSurface = egl.windowSurface(rec.surface)
            recorder = rec
        }
    }

    fun stopRecording(done: (android.net.Uri?) -> Unit) {
        handler.post {
            val rec = recorder
            recorder = null
            encSurface?.let { egl.makeIdle(); egl.destroy(it) }
            encSurface = null
            done(rec?.finish())
        }
    }

    /** Full-resolution photo through the same engine. Calls back on the GL thread. */
    fun processPhoto(jpeg: ByteArray, zoom: Float, done: (Bitmap?) -> Unit) {
        handler.post {
            var bmp: Bitmap? = null
            val tex = IntArray(1)
            var a: Fbo? = null; var b: Fbo? = null; var q: Fbo? = null
            try {
                val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: throw IllegalStateException()
                val exif = ExifInterface(ByteArrayInputStream(jpeg))
                val deg = exif.rotationDegrees
                var upright = if (deg != 0) {
                    val m = Matrix().apply { postRotate(deg.toFloat()) }
                    Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true).also { if (it !== src) src.recycle() }
                } else src
                val maxTex = IntArray(1)
                GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTex, 0)
                val lim = min(maxTex[0], 8192)
                if (upright.width > lim || upright.height > lim) {
                    val s = lim.toFloat() / max(upright.width, upright.height)
                    val scaled = Bitmap.createScaledBitmap(upright, (upright.width * s).toInt(), (upright.height * s).toInt(), true)
                    upright.recycle(); upright = scaled
                }
                val w = upright.width; val h = upright.height
                GLES30.glGenTextures(1, tex, 0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
                Fbo.linearClamp(GLES30.GL_TEXTURE_2D)
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, upright, 0)
                upright.recycle()

                val flipM = FloatArray(16)
                GlMatrix.setIdentityM(flipM, 0)
                flipM[5] = -1f; flipM[13] = 1f       // bitmap rows are top-down
                a = Fbo(w, h); b = Fbo(w, h); q = Fbo(max(1, w / 4), max(1, h / 4))
                val keepAi = ai
                ai = 1f
                runEnhance(enh2d, tex[0], false, flipM, 0, w, h, zoom, a)
                runDown(a, q)
                runDetail(a, q, b, totalZoom, flip = true)
                ai = keepAi
                val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
                GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
                buf.position(0)
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                out.copyPixelsFromBuffer(buf)
                bmp = out
            } catch (e: Throwable) {
                bmp = null
            } finally {
                if (tex[0] != 0) GLES30.glDeleteTextures(1, tex, 0)
                a?.release(); b?.release(); q?.release()
            }
            done(bmp)
        }
    }

    // ---- multi-frame photo ---------------------------------------------------------------------

    private fun decodeUpright(jpeg: ByteArray): Bitmap? {
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        val deg = try { ExifInterface(ByteArrayInputStream(jpeg)).rotationDegrees } catch (_: Exception) { 0 }
        var bmp = if (deg != 0) {
            val m = Matrix().apply { postRotate(deg.toFloat()) }
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true).also { if (it !== src) src.recycle() }
        } else src
        val maxTex = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTex, 0)
        val lim = min(maxTex[0], 4096)
        if (bmp.width > lim || bmp.height > lim) {
            val sc = lim.toFloat() / max(bmp.width, bmp.height)
            val scaled = Bitmap.createScaledBitmap(bmp, (bmp.width * sc).toInt(), (bmp.height * sc).toInt(), true)
            bmp.recycle(); bmp = scaled
        }
        return bmp
    }

    private fun upload(b: Bitmap): Int {
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        Fbo.linearClamp(GLES30.GL_TEXTURE_2D)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, b, 0)
        return t[0]
    }

    private class Gray(val w: Int, val h: Int, val v: FloatArray) {
        fun half(): Gray {
            val hw = w / 2; val hh = h / 2
            val o = FloatArray(hw * hh)
            for (y in 0 until hh) for (x in 0 until hw) {
                val i = 2 * y * w + 2 * x
                o[y * hw + x] = 0.25f * (v[i] + v[i + 1] + v[i + w] + v[i + w + 1])
            }
            return Gray(hw, hh, o)
        }
        fun sharpness(): Float {
            var s = 0f
            for (y in 1 until h) for (x in 1 until w) {
                val i = y * w + x
                s += abs(v[i] - v[i - 1]) + abs(v[i] - v[i - w])
            }
            return s / (w * h)
        }
    }

    private fun sad(a: Gray, b: Gray, dx: Int, dy: Int, m: Int): Float {
        var s = 0f; var n = 0
        var y = m
        while (y < a.h - m) {
            var x = m
            val ra = y * a.w
            val rb = (y + dy) * b.w + dx
            while (x < a.w - m) { s += abs(a.v[ra + x] - b.v[rb + x]); x += 2; n++ }
            y += 2
        }
        return if (n == 0) Float.MAX_VALUE else s / n
    }

    /** Coarse-to-fine translation search with sub-pixel refinement. Returns dx, dy (in level-0 px), error. */
    private fun align(ref: Gray, cur: Gray): FloatArray {
        val r1 = ref.half(); val c1 = cur.half()
        val r2 = r1.half(); val c2 = c1.half()
        var bx = 0; var by = 0; var best = Float.MAX_VALUE
        val R = 16
        for (dy in -R..R) for (dx in -R..R) {
            val e = sad(r2, c2, dx, dy, R + 1)
            if (e < best) { best = e; bx = dx; by = dy }
        }
        for ((rg, cg) in listOf(Pair(r1, c1), Pair(ref, cur))) {
            val cx = bx * 2; val cy = by * 2
            val m = max(abs(cx), abs(cy)) + 3
            best = Float.MAX_VALUE
            for (dy in cy - 2..cy + 2) for (dx in cx - 2..cx + 2) {
                val e = sad(rg, cg, dx, dy, m)
                if (e < best) { best = e; bx = dx; by = dy }
            }
        }
        val m = max(abs(bx), abs(by)) + 2
        fun para(em: Float, e0: Float, ep: Float): Float {
            val d = em - 2 * e0 + ep
            return if (d > 1e-6f) (0.5f * (em - ep) / d).coerceIn(-0.5f, 0.5f) else 0f
        }
        val e0 = sad(ref, cur, bx, by, m)
        val fx = para(sad(ref, cur, bx - 1, by, m), e0, sad(ref, cur, bx + 1, by, m))
        val fy = para(sad(ref, cur, bx, by - 1, m), e0, sad(ref, cur, bx, by + 1, m))
        return floatArrayOf(bx + fx, by + fy, e0)
    }

    /**
     * Multi-frame photo: aligns a handheld burst with sub-pixel precision and merges it into one frame.
     * Noise averages out and real detail adds up (the small hand shake samples the scene at new positions),
     * so zoomed shots get genuinely sharper instead of just more contrasty.
     */
    fun processBurst(jpegs: List<ByteArray>, zoom: Float, done: (Bitmap?) -> Unit) {
        if (jpegs.size < 2) { if (jpegs.isEmpty()) done(null) else processPhoto(jpegs[0], zoom, done); return }
        handler.post {
            var out: Bitmap? = null
            val fbos = ArrayList<Fbo>()
            try {
                // Pass 1: small grey crops for alignment + sharpness.
                val grays = ArrayList<Gray>()
                val sharp = ArrayList<Float>()
                var w = 0; var h = 0
                var cw = 0; var ch = 0; var cx = 0; var cy = 0
                var r = 1f
                for (j in jpegs) {
                    val b = decodeUpright(j) ?: continue
                    if (w == 0) {
                        w = b.width; h = b.height
                        cw = (w / zoom).toInt(); ch = (h / zoom).toInt()
                        cx = (w - cw) / 2; cy = (h - ch) / 2
                        r = max(1f, max(cw, ch) / 384f)
                    }
                    if (b.width != w || b.height != h) { b.recycle(); continue }
                    val sub = Bitmap.createBitmap(b, cx, cy, cw, ch)
                    val gw = (cw / r).toInt() and 3.inv(); val gh = (ch / r).toInt() and 3.inv()
                    val sc = Bitmap.createScaledBitmap(sub, gw, gh, true)
                    val px = IntArray(gw * gh)
                    sc.getPixels(px, 0, gw, 0, 0, gw, gh)
                    val v = FloatArray(px.size) {
                        val c = px[it]
                        (0.2126f * ((c shr 16) and 255) + 0.7152f * ((c shr 8) and 255) + 0.0722f * (c and 255)) / 255f
                    }
                    if (sc !== sub) sc.recycle()
                    if (sub !== b) sub.recycle()
                    b.recycle()
                    val g = Gray(gw, gh, v)
                    grays.add(g); sharp.add(g.sharpness())
                }
                if (grays.size < 2) throw IllegalStateException("för få bilder")
                val ref = sharp.indices.maxByOrNull { sharp[it] }!!
                val maxSharp = sharp[ref]
                val shifts = arrayOfNulls<FloatArray>(grays.size)
                shifts[ref] = floatArrayOf(0f, 0f, 0f)
                val errs = ArrayList<Float>()
                for (i in grays.indices) if (i != ref) {
                    val a = align(grays[ref], grays[i])
                    shifts[i] = a; errs.add(a[2])
                }
                val medErr = errs.sorted()[errs.size / 2]
                val use = grays.indices.filter { i ->
                    i == ref || (shifts[i]!![2] < medErr * 2.2f + 1e-3f && sharp[i] > maxSharp * 0.6f)
                }

                // Pass 2: merge on the GPU at full resolution.
                val acc = Fbo(w, h, half = true).also { fbos.add(it) }
                if (!acc.complete) throw IllegalStateException("ingen float-buffert")
                val refBmp = decodeUpright(jpegs[ref])!!
                val refTex = upload(refBmp); refBmp.recycle()
                acc.bind()
                GLES30.glClearColor(0f, 0f, 0f, 0f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
                accum.use()
                for (i in use) {
                    val tex = if (i == ref) refTex else {
                        val b = decodeUpright(jpegs[i]) ?: continue
                        upload(b).also { b.recycle() }
                    }
                    acc.bind()
                    accum.tex("uTex", 0, tex)
                    accum.tex("uRef", 1, refTex)
                    accum.f2("uSrc", w.toFloat(), h.toFloat())
                    accum.f4("uCrop", cx.toFloat(), cy.toFloat(), cw.toFloat(), ch.toFloat())
                    val sh = shifts[i]!!
                    accum.f2("uShift", sh[0] * r, sh[1] * r)
                    accum.f("uRobust", if (i == ref) 0f else 40f)
                    drawTriangle()
                    if (tex != refTex) GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
                }
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glDeleteTextures(1, intArrayOf(refTex), 0)

                val merged = Fbo(w, h).also { fbos.add(it) }
                norm.use(); merged.bind()
                norm.tex("uTex", 0, acc.tex)
                drawTriangle()
                acc.release(); fbos.remove(acc)

                // Colour + gentle detail, same engine as the viewfinder.
                val ident = FloatArray(16).also { GlMatrix.setIdentityM(it, 0) }
                val col = Fbo(w, h).also { fbos.add(it) }
                val keepAi = ai
                ai = 1f
                runEnhance(enh2d, merged.tex, false, ident, 0, w, h, 1f, col)
                merged.release(); fbos.remove(merged)
                val q = Fbo(max(1, w / 4), max(1, h / 4)).also { fbos.add(it) }
                runDown(col, q)
                val fin = Fbo(w, h).also { fbos.add(it) }
                val frames = use.size
                runDetail(col, q, fin, totalZoom, flip = true,
                    sharp = (0.35f + 0.08f * frames).coerceAtMost(0.9f), denoise = 0.05f)
                ai = keepAi
                val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
                GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
                buf.position(0)
                out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(buf) }
            } catch (e: Throwable) {
                out = null
            } finally {
                GLES30.glDisable(GLES30.GL_BLEND)
                fbos.forEach { it.release() }
            }
            if (out != null) done(out) else processPhoto(jpegs[0], zoom, done)
        }
    }

    fun release() {
        handler.post {
            recorder?.let { it.finish() }
            recorder = null
            listOf(fA, fB, fQ, fE, fS, fR).forEach { it?.release() }
            displaySurface?.let { egl.makeIdle(); egl.destroy(it) }
            st?.release()
            egl.release()
            thread.quitSafely()
        }
    }

    companion object {
        const val SMALL_W = 48
        const val SMALL_H = 64
    }
}
