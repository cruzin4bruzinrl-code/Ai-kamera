package se.rob.aikamera

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * On-device neural super-resolution: Real-ESRGAN (general x4v3), a trained network that rebuilds
 * fine detail — edges, text, texture — instead of only sharpening what is there.
 * Runs tile by tile on the CPU cores via ONNX Runtime, off the camera thread.
 */
object SuperRes {
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private const val TILE = 128
    private const val PAD = 10
    private const val MAX_IN = 420_000      // input pixels; output is 16x that

    @Synchronized
    private fun load(ctx: Context): OrtSession {
        session?.let { return it }
        val e = OrtEnvironment.getEnvironment()
        val bytes = ctx.assets.open("sr.onnx").use { it.readBytes() }
        val opts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(max(2, Runtime.getRuntime().availableProcessors() - 2))
            try { addXnnpack(mapOf("intra_op_num_threads" to "6")) } catch (_: Throwable) {}
        }
        val s = e.createSession(bytes, opts)
        env = e; session = s
        return s
    }

    /** Warm up in the background so the first photo does not pay the load time. */
    fun preload(ctx: Context) {
        Thread { try { load(ctx) } catch (_: Throwable) {} }.start()
    }

    /** Returns an AI-upscaled image the same size as [src], or null if the model is unavailable. */
    @Synchronized
    fun enhance(ctx: Context, src: Bitmap, onProgress: (Float) -> Unit = {}): Bitmap? {
        val s = try { load(ctx) } catch (_: Throwable) { return null }
        val e = env ?: return null
        var iw = max(16, src.width / 4)
        var ih = max(16, src.height / 4)
        if (iw * ih > MAX_IN) {
            val k = sqrt(MAX_IN.toDouble() / (iw * ih))
            iw = (iw * k).toInt(); ih = (ih * k).toInt()
        }
        val small = Bitmap.createScaledBitmap(src, iw, ih, true)
        val inPx = IntArray(iw * ih)
        small.getPixels(inPx, 0, iw, 0, 0, iw, ih)
        if (small !== src) small.recycle()
        val ow = iw * 4; val oh = ih * 4
        val out = IntArray(ow * oh)
        val inputName = s.inputNames.first()
        val tilesX = (iw + TILE - 1) / TILE
        val tilesY = (ih + TILE - 1) / TILE
        var doneTiles = 0
        for (ty in 0 until tilesY) for (tx in 0 until tilesX) {
            val cx0 = tx * TILE; val cy0 = ty * TILE
            val cx1 = min(iw, cx0 + TILE); val cy1 = min(ih, cy0 + TILE)
            val x0 = max(0, cx0 - PAD); val y0 = max(0, cy0 - PAD)
            val x1 = min(iw, cx1 + PAD); val y1 = min(ih, cy1 + PAD)
            val tw = x1 - x0; val th = y1 - y0
            val plane = tw * th
            val fb = FloatBuffer.allocate(3 * plane)
            val arr = fb.array()
            for (y in 0 until th) for (x in 0 until tw) {
                val c = inPx[(y0 + y) * iw + x0 + x]
                val i = y * tw + x
                arr[i] = ((c shr 16) and 255) / 255f
                arr[plane + i] = ((c shr 8) and 255) / 255f
                arr[2 * plane + i] = (c and 255) / 255f
            }
            OnnxTensor.createTensor(e, fb, longArrayOf(1, 3, th.toLong(), tw.toLong())).use { t ->
                s.run(mapOf(inputName to t)).use { res ->
                    val o = (res[0] as OnnxTensor).floatBuffer
                    val w4 = tw * 4; val h4 = th * 4
                    val p4 = w4 * h4
                    // copy only the tile centre; the padding hides seams
                    for (y in (cy0 - y0) * 4 until (cy1 - y0) * 4) {
                        val oy = y0 * 4 + y
                        for (x in (cx0 - x0) * 4 until (cx1 - x0) * 4) {
                            val i = y * w4 + x
                            val r = (o.get(i) * 255f + 0.5f).toInt().coerceIn(0, 255)
                            val g = (o.get(p4 + i) * 255f + 0.5f).toInt().coerceIn(0, 255)
                            val b = (o.get(2 * p4 + i) * 255f + 0.5f).toInt().coerceIn(0, 255)
                            out[oy * ow + x0 * 4 + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }
                }
            }
            doneTiles++
            onProgress(doneTiles.toFloat() / (tilesX * tilesY))
        }
        val big = Bitmap.createBitmap(out, ow, oh, Bitmap.Config.ARGB_8888)
        if (ow == src.width && oh == src.height) return big
        return Bitmap.createScaledBitmap(big, src.width, src.height, true).also { if (it !== big) big.recycle() }
    }
}
