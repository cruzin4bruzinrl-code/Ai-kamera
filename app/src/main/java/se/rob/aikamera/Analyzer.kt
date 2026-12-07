package se.rob.aikamera

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min

/**
 * Scene analysis that drives the engine. Reads a tiny thumbnail of the untouched camera frame
 * and derives natural white balance, levels, midtone gamma, night amount and detail settings.
 * Every value glides toward its target so the picture never jumps.
 */
class Analyzer {
    // Live (smoothed) values read by the renderer.
    val gain = floatArrayOf(1f, 1f, 1f)
    var black = 0f; private set
    var white = 1f; private set
    var gamma = 1f; private set
    var vib = 0.14f; private set
    var night = 0f; private set
    var shadow = 0.25f; private set
    var clarity = 0.45f; private set
    var high = 0.5f; private set

    private val tGain = floatArrayOf(1f, 1f, 1f)
    private var tBlack = 0f
    private var tWhite = 1f
    private var tGamma = 1f
    private var tNight = 0f
    private val hist = IntArray(128)
    private var lastNs = 0L
    private var primed = false

    fun update(px: ByteBuffer, count: Int) {
        hist.fill(0)
        var sr = 0.0; var sg = 0.0; var sb = 0.0; var sw = 0.0
        var lumSum = 0.0
        px.position(0)
        for (i in 0 until count) {
            val r = (px.get().toInt() and 255) / 255f
            val g = (px.get().toInt() and 255) / 255f
            val b = (px.get().toInt() and 255) / 255f
            px.get()
            val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
            lumSum += l
            hist[min(127, (l * 127f).toInt())]++
            val mx = max(r, max(g, b))
            if (l > 0.06f && l < 0.94f && mx < 0.97f) {
                val w = 1f - abs(l - 0.5f) * 1.4f
                sr += r * w; sg += g * w; sb += b * w; sw += w
            }
        }
        if (count == 0) return
        val mean = (lumSum / count).toFloat()

        // Gray-world white balance, applied at half strength and limited, so the camera's own AWB stays in charge.
        if (sw > count * 0.05) {
            val ar = (sr / sw).toFloat(); val ag = (sg / sw).toFloat(); val ab = (sb / sw).toFloat()
            val avg = (ar + ag + ab) / 3f
            for ((i, a) in floatArrayOf(ar, ag, ab).withIndex()) {
                tGain[i] = (1f + 0.5f * (avg / max(a, 1e-3f) - 1f)).coerceIn(0.9f, 1.1f)
            }
            val norm = 0.2126f * tGain[0] + 0.7152f * tGain[1] + 0.0722f * tGain[2]
            for (i in 0..2) tGain[i] /= norm
        }

        val p01 = pct(0.005f, count)
        val p50 = pct(0.5f, count)
        val p99 = pct(0.995f, count)
        tBlack = (p01 - 0.01f).coerceIn(0f, 0.05f)
        tWhite = (p99 + 0.03f).coerceIn(0.82f, 1f)
        val mid = ((p50 - tBlack) / (tWhite - tBlack)).coerceIn(0.05f, 0.95f)
        val g = (ln(0.44f) / ln(mid)).coerceIn(0.78f, 1.22f)
        tGamma = 1f + (g - 1f) * 0.8f
        tNight = smooth(0.2f, 0.05f, mean)

        val now = System.nanoTime()
        val dt = if (lastNs == 0L) 0.1f else ((now - lastNs) / 1e9f).coerceIn(0f, 0.5f)
        lastNs = now
        val k = if (!primed) 1f else (1f - kotlin.math.exp(-dt / 0.6f))
        primed = true
        for (i in 0..2) gain[i] += (tGain[i] - gain[i]) * k
        black += (tBlack - black) * k
        white += (tWhite - white) * k
        gamma += (tGamma - gamma) * k
        night += (tNight - night) * k
        shadow = 0.55f + 0.35f * night
        clarity = 0.45f - 0.18f * night
        vib = 0.30f - 0.10f * night
        high = 0.5f
    }

    fun sharpFor(totalZoom: Float): Float {
        val z = log2(max(totalZoom, 1f))
        return ((0.8f + 0.25f * z) * (1f - 0.4f * night)).coerceIn(0f, 1.6f)
    }

    fun denoiseFor(totalZoom: Float): Float {
        val z = (log2(max(totalZoom, 1f)) / 3f).coerceIn(0f, 1f)
        return (0.18f + 0.6f * night + 0.15f * z).coerceIn(0f, 0.9f)
    }

    private fun pct(p: Float, count: Int): Float {
        val target = (p * count).toInt()
        var acc = 0
        for (i in hist.indices) {
            acc += hist[i]
            if (acc > target) return i / 127f
        }
        return 1f
    }

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
