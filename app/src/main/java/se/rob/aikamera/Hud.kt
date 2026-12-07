package se.rob.aikamera

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.PathInterpolator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The viewfinder controls. Everything is drawn here; the glass behind each panel is rendered
 * live by the GL pipeline from the panel rectangles this view publishes.
 */
class Hud(ctx: Context) : View(ctx) {

    interface Actions {
        fun shutter()
        fun mode(video: Boolean)
        fun flip()
        fun zoom(z: Float)
        fun aiToggle()
        fun compare(x: Float)
        fun focus(nx: Float, ny: Float)
        fun thumb()
        fun update()
    }

    var actions: Actions? = null
    var onGlass: ((FloatArray) -> Unit)? = null

    // ---- state -------------------------------------------------------------------------------
    var video = false
        private set
    private var recording = false
    private var recStart = 0L
    var aiLevel = 1          // 0 av, 1 normal, 2 max
        private set
    val aiOn get() = aiLevel > 0
    private var compareX = 0f
    private var comparing = false
    var zoom = 1f
        private set
    private var zoomMin = 1f
    private var zoomMax = 30f
    private var updateAvailable = false
    private var thumb: Bitmap? = null
    private var message: String? = null
    private var insetTop = 0f
    private var insetBottom = 0f
    private val frame = RectF()

    // ---- metrics & paint --------------------------------------------------------------------
    private val dp = resources.displayMetrics.density
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
    private val med = resources.getFont(R.font.gsf_medium)
    private val reg = resources.getFont(R.font.gsf_regular)

    private val ink = Color.rgb(244, 246, 248)
    private val red = Color.rgb(255, 69, 58)
    private val mint = Color.rgb(127, 211, 200)

    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = med; color = ink; textAlign = Paint.Align.CENTER
        setShadowLayer(6 * dp, 0f, 1 * dp, Color.argb(90, 0, 0, 0))
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val path = Path()

    // ---- layout ------------------------------------------------------------------------------
    private val deck = RectF()
    private val zoomBar = RectF()
    private val pill = RectF()
    private val upd = RectF()
    private var modeY = 0f
    private var photoX = 0f
    private var videoX = 0f
    private var shutterX = 0f
    private var shutterY = 0f
    private var thumbX = 0f
    private var flipX = 0f
    private val chipX = FloatArray(4)
    private var chips = floatArrayOf(1f, 3f, 10f)

    // ---- animation ---------------------------------------------------------------------------
    private class Anim(var v: Float) {
        private var from = v; private var to = v; private var t0 = 0L; private var dur = 1L
        private var interp = PathInterpolator(0.2f, 0f, 0f, 1f)
        fun go(target: Float, ms: Long, ip: PathInterpolator = STD) {
            if (target == to && running()) return
            from = v; to = target; t0 = SystemClock.uptimeMillis(); dur = ms; interp = ip
        }
        fun snap(target: Float) { v = target; from = target; to = target; dur = 1L; t0 = 0L }
        fun running() = SystemClock.uptimeMillis() - t0 < dur
        fun tick(): Boolean {
            val t = ((SystemClock.uptimeMillis() - t0).toFloat() / dur).coerceIn(0f, 1f)
            v = from + (to - from) * interp.getInterpolation(t)
            return t < 1f
        }
        val target get() = to
    }

    private val modeT = Anim(0f)
    private val recT = Anim(0f)
    private val press = Anim(1f)
    private val rot = Anim(0f)
    private val flipSpin = Anim(0f)
    private val pillW = Anim(0f)
    private val updA = Anim(0f)
    private val thumbPop = Anim(1f)
    private val focusA = Anim(0f)
    private val compareA = Anim(0f)
    private val anims = listOf(modeT, recT, press, rot, flipSpin, pillW, updA, thumbPop, focusA, compareA)
    private var focusX = 0f
    private var focusY = 0f
    private var focusT0 = 0L
    private var zoomAnim: ValueAnimator? = null

    // ---- public setters ---------------------------------------------------------------------
    fun setInsets(top: Int, bottom: Int) { insetTop = top.toFloat(); insetBottom = bottom.toFloat(); layoutAll(); invalidate() }

    fun setFrame(l: Float, t: Float, r: Float, b: Float) { frame.set(l, t, r, b); invalidate() }

    fun setZoomRange(min: Float, hwMax: Float) {
        zoomMin = min
        zoomMax = max(hwMax, 1f) * 3f
        zoomMax = zoomMax.coerceIn(10f, 30f)
        chips = if (min < 0.95f) floatArrayOf(min, 1f, 3f, 10f) else floatArrayOf(1f, 3f, 10f)
        layoutAll(); invalidate()
    }

    fun setZoomValue(z: Float) { zoom = z; invalidate() }

    fun setVideo(v: Boolean) { video = v; modeT.go(if (v) 1f else 0f, 360, EMPH); invalidate() }

    fun setRecording(r: Boolean) {
        recording = r
        if (r) recStart = SystemClock.uptimeMillis()
        recT.go(if (r) 1f else 0f, 320, EMPH)
        invalidate()
    }

    fun setAiLevel(l: Int) { aiLevel = l; invalidate() }

    fun setUpdate(available: Boolean) { updateAvailable = available; updA.go(if (available) 1f else 0f, 420, EMPH); invalidate() }

    fun setThumb(b: Bitmap?) { thumb = b; thumbPop.snap(0.6f); thumbPop.go(1f, 420, EMPH); invalidate() }

    fun setMessage(m: String?) { message = m; invalidate() }

    private var busy = false
    private var busyT0 = 0L
    fun setBusy(b: Boolean) { busy = b; busyT0 = SystemClock.uptimeMillis(); invalidate() }

    fun flash() { press.snap(0.9f); press.go(1f, 260, EMPH); invalidate() }

    /** Device orientation in degrees (OrientationEventListener convention), rounded to 90. */
    fun setDeviceRotation(deg: Int) {
        val want = -deg.toFloat()
        var delta = (want - rot.target) % 360f
        if (delta > 180f) delta -= 360f
        if (delta < -180f) delta += 360f
        rot.go(rot.target + delta, 420, EMPH)
        invalidate()
    }

    // ---- layout ------------------------------------------------------------------------------
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { layoutAll() }

    private fun layoutAll() {
        val w = width.toFloat(); val h = height.toFloat()
        if (w == 0f) return
        val side = 12 * dp
        deck.set(side, h - insetBottom - 12 * dp - 168 * dp, w - side, h - insetBottom - 12 * dp)
        modeY = deck.top + 32 * dp
        photoX = w / 2 - 50 * dp
        videoX = w / 2 + 50 * dp
        shutterX = w / 2
        shutterY = deck.bottom - 66 * dp
        thumbX = deck.left + 58 * dp
        flipX = deck.right - 58 * dp
        val n = chips.size
        val cw = 52 * dp
        val zw = n * cw + 8 * dp
        zoomBar.set(w / 2 - zw / 2, deck.top - 16 * dp - 48 * dp, w / 2 + zw / 2, deck.top - 16 * dp)
        for (i in 0 until n) chipX[i] = zoomBar.left + 4 * dp + cw * (i + 0.5f)
        val pt = insetTop + 10 * dp
        pill.set(0f, pt, 0f, pt + 36 * dp)
        upd.set(w - side - 40 * dp, pt - 2 * dp, w - side, pt + 38 * dp)
    }

    // ---- drawing -----------------------------------------------------------------------------
    override fun onDraw(c: Canvas) {
        var animating = false
        for (a in anims) if (a.tick()) animating = true

        drawPill(c)
        drawZoom(c)
        drawDeck(c)
        drawFocus(c)
        if (comparing) drawSplit(c)
        if (updA.v > 0.01f) drawUpdate(c)
        message?.let { drawMessage(c, it) }

        publishGlass()
        if (animating || focusA.v > 0f || busy) postInvalidateOnAnimation()
        else if (recording) postInvalidateDelayed(250)
    }

    private fun publishGlass() {
        val g = FloatArray(24)
        var i = 0
        fun put(r: RectF, rad: Float, a: Float) {
            g[i] = r.left; g[i + 1] = r.top; g[i + 2] = r.right; g[i + 3] = r.bottom; g[i + 4] = rad; g[i + 5] = a; i += 6
        }
        put(deck, 34 * dp, 1f)
        put(zoomBar, zoomBar.height() / 2, 1f - 0.0f * recT.v)
        put(pill, pill.height() / 2, 1f)
        put(upd, upd.height() / 2, updA.v)
        onGlass?.invoke(g)
    }

    private fun pillLabel(): String = when {
        recording -> {
            val s = ((SystemClock.uptimeMillis() - recStart) / 1000).toInt()
            String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60)
        }
        comparing -> "Dra för att jämföra"
        aiOn -> (if (aiLevel == 2) "AI Max" else "AI") + "  ·  Färg  ·  Skärpa" + if (zoom > 1.05f) "  ·  Zoom" else ""
        else -> "AI av"
    }

    private fun drawPill(c: Canvas) {
        val label = pillLabel()
        text.typeface = med
        text.textSize = sp(13f)
        text.letterSpacing = if (recording) 0.04f else 0.02f
        val tw = text.measureText(label)
        val want = tw + 46 * dp
        if (pillW.v == 0f) pillW.snap(want) else if (abs(pillW.target - want) > 0.5f) pillW.go(want, 300, EMPH)
        val cx = width / 2f
        pill.left = cx - pillW.v / 2
        pill.right = cx + pillW.v / 2
        val cy = pill.centerY()
        // status dot
        val dotX = pill.left + 18 * dp
        when {
            recording -> {
                val on = ((SystemClock.uptimeMillis() - recStart) / 500) % 2 == 0L
                fill.color = red; fill.alpha = if (on) 255 else 110
                c.drawCircle(dotX, cy, 4 * dp, fill)
            }
            comparing -> {
                stroke.color = ink; stroke.strokeWidth = 1.5f * dp; stroke.alpha = 200
                c.drawCircle(dotX, cy, 3.5f * dp, stroke)
            }
            aiOn -> {
                fill.color = mint; fill.alpha = 70
                c.drawCircle(dotX, cy, 7 * dp, fill)
                fill.alpha = 255
                c.drawCircle(dotX, cy, 3.5f * dp, fill)
            }
            else -> {
                stroke.color = ink; stroke.strokeWidth = 1.5f * dp; stroke.alpha = 150
                c.drawCircle(dotX, cy, 3.5f * dp, stroke)
            }
        }
        text.alpha = if (!aiOn && !recording && !comparing) 190 else 255
        c.save()
        c.clipRect(pill.left + 28 * dp, pill.top, pill.right - 8 * dp, pill.bottom)
        c.drawText(label, pill.left + 28 * dp + (pill.width() - 36 * dp) / 2, cy + text.textSize * 0.35f, text)
        c.restore()
        text.alpha = 255
        text.letterSpacing = 0f
    }

    private fun activeChip(): Int {
        var idx = 0
        for (i in chips.indices) if (zoom >= chips[i] * 0.98f) idx = i
        return idx
    }

    private fun fmtZoom(z: Float): String {
        val r = (z * 10f).roundToInt() / 10f
        return if (abs(r - r.roundToInt()) < 0.05f) "${r.roundToInt()}" else String.format(Locale("sv", "SE"), "%.1f", r)
    }

    private fun drawZoom(c: Canvas) {
        val act = activeChip()
        val cy = zoomBar.centerY()
        for (i in chips.indices) {
            val x = chipX[i]
            c.save()
            c.rotate(rot.v, x, cy)
            if (i == act) {
                fill.color = ink; fill.alpha = 235
                c.drawCircle(x, cy, 18 * dp, fill)
                text.color = Color.rgb(16, 20, 24)
                text.clearShadowLayer()
                text.textSize = sp(13f)
                c.drawText(fmtZoom(zoom) + "×", x, cy + text.textSize * 0.35f, text)
                text.color = ink
                text.setShadowLayer(6 * dp, 0f, 1 * dp, Color.argb(90, 0, 0, 0))
            } else {
                text.textSize = sp(12f)
                text.alpha = 215
                c.drawText(fmtZoom(chips[i]), x, cy + text.textSize * 0.35f, text)
                text.alpha = 255
            }
            c.restore()
        }
    }

    private fun drawDeck(c: Canvas) {
        // mode switch
        val hx = photoX + (videoX - photoX) * modeT.v
        fill.color = Color.WHITE; fill.alpha = 38
        val hw = 44 * dp
        c.drawRoundRect(hx - hw, modeY - 16 * dp, hx + hw, modeY + 16 * dp, 16 * dp, 16 * dp, fill)
        text.textSize = sp(13f)
        text.letterSpacing = 0.1f
        text.alpha = (255 * (1f - 0.42f * modeT.v)).toInt()
        c.drawText("FOTO", photoX, modeY + text.textSize * 0.35f, text)
        text.alpha = (255 * (0.58f + 0.42f * modeT.v)).toInt()
        c.drawText("VIDEO", videoX, modeY + text.textSize * 0.35f, text)
        text.alpha = 255
        text.letterSpacing = 0f
        // modes fade while recording
        // shutter
        val s = press.v
        c.save()
        c.scale(s, s, shutterX, shutterY)
        stroke.color = ink; stroke.alpha = 255; stroke.strokeWidth = 3 * dp
        c.drawCircle(shutterX, shutterY, 36 * dp, stroke)
        fill.color = blend(ink, red, modeT.v); fill.alpha = 255
        val r = 29 * dp + (11 * dp - 29 * dp) * recT.v
        val corner = r * (1f - 0.62f * recT.v)
        c.drawRoundRect(shutterX - r, shutterY - r, shutterX + r, shutterY + r, corner, corner, fill)
        c.restore()
        // thumbnail
        val tp = thumbPop.v
        c.save()
        c.rotate(rot.v, thumbX, shutterY)
        c.scale(tp, tp, thumbX, shutterY)
        val th = 24 * dp
        val tr = RectF(thumbX - th, shutterY - th, thumbX + th, shutterY + th)
        val b = thumb
        if (b != null) {
            val sh = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val sc = max(tr.width() / b.width, tr.height() / b.height)
            val m = Matrix()
            m.setScale(sc, sc)
            m.postTranslate(tr.centerX() - b.width * sc / 2, tr.centerY() - b.height * sc / 2)
            sh.setLocalMatrix(m)
            fill.shader = sh; fill.alpha = 255
            c.drawRoundRect(tr, 14 * dp, 14 * dp, fill)
            fill.shader = null
        } else {
            fill.color = Color.WHITE; fill.alpha = 30
            c.drawRoundRect(tr, 14 * dp, 14 * dp, fill)
        }
        stroke.color = ink; stroke.alpha = 90; stroke.strokeWidth = 1 * dp
        c.drawRoundRect(tr, 14 * dp, 14 * dp, stroke)
        c.restore()
        if (busy) {
            val t = (SystemClock.uptimeMillis() - busyT0) / 1000f
            stroke.color = mint; stroke.alpha = 255; stroke.strokeWidth = 2.5f * dp
            val rr = 30 * dp
            c.drawArc(thumbX - rr, shutterY - rr, thumbX + rr, shutterY + rr, t * 300f % 360f, 100f, false, stroke)
        }
        // flip
        c.save()
        c.rotate(rot.v + flipSpin.v, flipX, shutterY)
        fill.color = Color.WHITE; fill.alpha = 34
        c.drawCircle(flipX, shutterY, 24 * dp, fill)
        drawFlipIcon(c, flipX, shutterY)
        c.restore()
    }

    private fun drawFlipIcon(c: Canvas, x: Float, y: Float) {
        stroke.color = ink; stroke.alpha = 255; stroke.strokeWidth = 2 * dp
        val r = 8.5f * dp
        val o = RectF(x - r, y - r, x + r, y + r)
        c.drawArc(o, 200f, 130f, false, stroke)
        c.drawArc(o, 20f, 130f, false, stroke)
        // arrow heads
        path.reset()
        val a1x = x + r * cos(330f); val a1y = y + r * sin(330f)
        path.moveTo(a1x - 3.5f * dp, a1y - 1.5f * dp); path.lineTo(a1x, a1y); path.lineTo(a1x + 0.5f * dp, a1y - 4f * dp)
        val a2x = x + r * cos(150f); val a2y = y + r * sin(150f)
        path.moveTo(a2x + 3.5f * dp, a2y + 1.5f * dp); path.lineTo(a2x, a2y); path.lineTo(a2x - 0.5f * dp, a2y + 4f * dp)
        c.drawPath(path, stroke)
    }

    private fun drawUpdate(c: Canvas) {
        val a = (255 * updA.v).toInt()
        val x = upd.centerX(); val y = upd.centerY()
        stroke.color = ink; stroke.alpha = a; stroke.strokeWidth = 2 * dp
        c.drawLine(x, y - 7 * dp, x, y + 5 * dp, stroke)
        path.reset()
        path.moveTo(x - 5 * dp, y); path.lineTo(x, y + 5 * dp); path.lineTo(x + 5 * dp, y)
        c.drawPath(path, stroke)
        c.drawLine(x - 7 * dp, y + 9 * dp, x + 7 * dp, y + 9 * dp, stroke)
        fill.color = mint; fill.alpha = a
        c.drawCircle(upd.right - 9 * dp, upd.top + 9 * dp, 3.5f * dp, fill)
    }

    private fun drawFocus(c: Canvas) {
        if (focusT0 == 0L) return
        val t = (SystemClock.uptimeMillis() - focusT0) / 1000f
        if (t > 1.4f) { focusT0 = 0L; focusA.snap(0f); return }
        val grow = PathInterpolator(0.05f, 0.7f, 0.1f, 1f).getInterpolation((t / 0.35f).coerceIn(0f, 1f))
        val r = 40 * dp - 10 * dp * grow
        val alpha = if (t < 1f) 1f else 1f - (t - 1f) / 0.4f
        stroke.color = ink; stroke.alpha = (230 * alpha).toInt(); stroke.strokeWidth = 1.5f * dp
        c.drawCircle(focusX, focusY, r, stroke)
        fill.color = ink; fill.alpha = (230 * alpha).toInt()
        c.drawCircle(focusX, focusY, 2 * dp, fill)
        focusA.snap(1f)
    }

    private fun drawSplit(c: Canvas) {
        val x = compareX
        val top = max(frame.top, pill.bottom + 8 * dp)
        val bottom = min(frame.bottom, zoomBar.top - 8 * dp)
        stroke.color = ink; stroke.alpha = 235; stroke.strokeWidth = 2 * dp
        stroke.setShadowLayer(6 * dp, 0f, 0f, Color.argb(110, 0, 0, 0))
        c.drawLine(x, top, x, bottom, stroke)
        stroke.clearShadowLayer()
        val cy = (top + bottom) / 2
        fill.color = ink; fill.alpha = 245
        c.drawCircle(x, cy, 18 * dp, fill)
        stroke.color = Color.rgb(16, 20, 24); stroke.alpha = 255; stroke.strokeWidth = 2 * dp
        path.reset()
        path.moveTo(x - 4 * dp, cy - 5 * dp); path.lineTo(x - 9 * dp, cy); path.lineTo(x - 4 * dp, cy + 5 * dp)
        path.moveTo(x + 4 * dp, cy - 5 * dp); path.lineTo(x + 9 * dp, cy); path.lineTo(x + 4 * dp, cy + 5 * dp)
        c.drawPath(path, stroke)
        text.textSize = sp(12f)
        text.letterSpacing = 0.08f
        val ly = top + 22 * dp
        if (x - frame.left > 80 * dp) c.drawText("ORIGINAL", x - 48 * dp, ly, text)
        if (frame.right - x > 60 * dp) c.drawText("AI", x + 30 * dp, ly, text)
        text.letterSpacing = 0f
    }

    private fun drawMessage(c: Canvas, m: String) {
        text.textSize = sp(15f)
        text.typeface = reg
        val cy = if (frame.height() > 0) frame.centerY() else height / 2f
        c.drawText(m, width / 2f, cy, text)
        text.typeface = med
    }

    // ---- touch -------------------------------------------------------------------------------
    private enum class Hit { NONE, SHUTTER, THUMB, FLIP, PHOTO, VIDEO, CHIP, PILL, UPDATE }

    private var hit = Hit.NONE
    private var hitChip = -1
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var scaling = false
    private var swiped = false
    private val longPress = Runnable {
        if (hit == Hit.NONE && !moved && !scaling) {
            comparing = true
            compareX = downX.coerceIn(frame.left, frame.right)
            actions?.compare(compareX)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            invalidate()
        }
    }

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            scaling = true; removeCallbacks(longPress); zoomAnim?.cancel(); return true
        }
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val z = (zoom * d.scaleFactor).coerceIn(zoomMin, zoomMax)
            val before = activeChip()
            zoom = z
            if (activeChip() != before) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            actions?.zoom(z)
            invalidate()
            return true
        }
    })

    private fun hitTest(x: Float, y: Float): Hit {
        val r = 30 * dp
        if (hypot(x - shutterX, y - shutterY) < 44 * dp) return Hit.SHUTTER
        if (hypot(x - thumbX, y - shutterY) < r) return Hit.THUMB
        if (hypot(x - flipX, y - shutterY) < r) return Hit.FLIP
        if (abs(y - modeY) < 24 * dp) {
            if (abs(x - photoX) < 48 * dp) return Hit.PHOTO
            if (abs(x - videoX) < 48 * dp) return Hit.VIDEO
        }
        if (y > zoomBar.top - 4 * dp && y < zoomBar.bottom + 4 * dp && x > zoomBar.left && x < zoomBar.right) {
            hitChip = chips.indices.minByOrNull { abs(chipX[it] - x) } ?: 0
            return Hit.CHIP
        }
        if (updA.v > 0.5f && x > upd.left - 8 * dp && y < upd.bottom + 8 * dp && y > upd.top - 8 * dp) return Hit.UPDATE
        if (y > pill.top - 8 * dp && y < pill.bottom + 8 * dp && x > pill.left && x < pill.right) return Hit.PILL
        if (deck.contains(x, y)) return Hit.NONE.also { hitChip = -2 }
        return Hit.NONE
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y
                moved = false; scaling = false; swiped = false; hitChip = -1
                hit = hitTest(e.x, e.y)
                if (hit == Hit.SHUTTER) { press.go(0.9f, 120); invalidate() }
                if (hit == Hit.NONE && hitChip != -2) postDelayed(longPress, 380)
            }
            MotionEvent.ACTION_POINTER_DOWN -> { removeCallbacks(longPress); moved = true }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX; val dy = e.y - downY
                if (comparing) {
                    compareX = e.x.coerceIn(frame.left, frame.right)
                    actions?.compare(compareX); invalidate()
                    return true
                }
                if (!moved && hypot(dx, dy) > 12 * dp) { moved = true; removeCallbacks(longPress) }
                if (hit == Hit.NONE && hitChip != -2 && !scaling && !comparing && !swiped && !recording &&
                    abs(dx) > 72 * dp && abs(dx) > abs(dy) * 1.5f) {
                    swiped = true
                    switchMode(dx < 0)
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                if (hit == Hit.SHUTTER) { press.go(1f, 260, EMPH); invalidate() }
                if (comparing) {
                    comparing = false; actions?.compare(-1f); invalidate()
                } else if (!scaling && !swiped) {
                    val still = hitTest(e.x, e.y) == hit
                    if (hit != Hit.NONE && still) perform(hit)
                    else if (hit == Hit.NONE && hitChip != -2 && !moved && frame.contains(e.x, e.y)) tapFocus(e.x, e.y)
                }
                hit = Hit.NONE
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                if (comparing) { comparing = false; actions?.compare(-1f) }
                press.go(1f, 200); hit = Hit.NONE; invalidate()
            }
        }
        return true
    }

    private fun perform(h: Hit) {
        when (h) {
            Hit.SHUTTER -> { performHapticFeedback(HapticFeedbackConstants.CONFIRM); actions?.shutter() }
            Hit.THUMB -> actions?.thumb()
            Hit.FLIP -> {
                if (recording) return
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                flipSpin.go(flipSpin.target + 180f, 420, EMPH); invalidate()
                actions?.flip()
            }
            Hit.PHOTO -> if (video && !recording) switchMode(false)
            Hit.VIDEO -> if (!video && !recording) switchMode(true)
            Hit.CHIP -> if (hitChip >= 0) animateZoom(chips[hitChip])
            Hit.PILL -> { if (!recording) { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); actions?.aiToggle() } }
            Hit.UPDATE -> actions?.update()
            Hit.NONE -> {}
        }
    }

    private fun switchMode(toVideo: Boolean) {
        if (toVideo == video || recording) return
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        setVideo(toVideo)
        actions?.mode(toVideo)
    }

    private fun animateZoom(target: Float) {
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        zoomAnim?.cancel()
        zoomAnim = ValueAnimator.ofFloat(zoom, target).apply {
            duration = 320
            interpolator = STD
            addUpdateListener {
                zoom = it.animatedValue as Float
                actions?.zoom(zoom)
                invalidate()
            }
            start()
        }
    }

    private fun tapFocus(x: Float, y: Float) {
        focusX = x; focusY = y
        focusT0 = SystemClock.uptimeMillis()
        focusA.snap(1f)
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        actions?.focus((x - frame.left) / frame.width(), (y - frame.top) / frame.height())
        invalidate()
    }

    private fun blend(a: Int, b: Int, t: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt(),
    )

    private fun cos(deg: Float) = kotlin.math.cos(Math.toRadians(deg.toDouble())).toFloat()
    private fun sin(deg: Float) = kotlin.math.sin(Math.toRadians(deg.toDouble())).toFloat()

    companion object {
        val STD = PathInterpolator(0.2f, 0f, 0f, 1f)
        val EMPH = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    }
}
