package se.rob.aikamera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executor
import kotlin.math.abs

/** Camera2 controller: one repeating stream into the GL pipeline, plus a JPEG stream in photo mode. */
class Cam(ctx: Context) {
    data class Info(
        val streamW: Int, val streamH: Int,
        val sensorOrientation: Int, val front: Boolean,
        val zoomMin: Float, val zoomMax: Float,
    )

    private val mgr = ctx.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("cam").apply { start() }
    private val handler = Handler(thread.looper)
    private val exec = Executor { handler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var builder: CaptureRequest.Builder? = null
    private var chars: CameraCharacteristics? = null
    private var video = false
    private var zoom = 1f
    private var openToken = 0
    var info: Info? = null
        private set

    private fun cameraId(front: Boolean): String? {
        val want = if (front) CameraMetadata.LENS_FACING_FRONT else CameraMetadata.LENS_FACING_BACK
        return mgr.cameraIdList.firstOrNull {
            mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want
        }
    }

    @SuppressLint("MissingPermission")
    fun open(front: Boolean, videoMode: Boolean, st: SurfaceTexture, onReady: (Info) -> Unit, onError: (String) -> Unit) {
        val token = ++openToken
        handler.post {
            closeNow()
            val id = cameraId(front) ?: return@post onError("Hittar ingen kamera")
            val c = mgr.getCameraCharacteristics(id)
            chars = c
            video = videoMode
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val aspect = if (videoMode) 16f / 9f else 4f / 3f
            val sizes = map.getOutputSizes(SurfaceTexture::class.java)
            val stream = pick(sizes, aspect, 1920) ?: Size(1920, 1080)
            st.setDefaultBufferSize(stream.width, stream.height)
            val zr = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            val inf = Info(
                stream.width, stream.height,
                c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90, front,
                zr?.lower ?: 1f, zr?.upper ?: 1f,
            )
            info = inf
            zoom = zoom.coerceIn(inf.zoomMin, inf.zoomMax)
            val surface = Surface(st)
            previewSurface = surface
            if (!videoMode) {
                val jpeg = pick(map.getOutputSizes(ImageFormat.JPEG), 4f / 3f, 4096)
                    ?: map.getOutputSizes(ImageFormat.JPEG).maxByOrNull { it.width * it.height }!!
                reader = ImageReader.newInstance(jpeg.width, jpeg.height, ImageFormat.JPEG, 10)
            }
            try {
                mgr.openCamera(id, exec, object : CameraDevice.StateCallback() {
                    override fun onOpened(d: CameraDevice) {
                        if (token != openToken) { d.close(); return }
                        device = d
                        startSession(d, surface, inf, onReady, onError)
                    }
                    override fun onDisconnected(d: CameraDevice) { d.close(); if (device == d) device = null }
                    override fun onError(d: CameraDevice, error: Int) {
                        d.close(); if (device == d) device = null
                        onError("Kameran svarar inte ($error)")
                    }
                })
            } catch (e: Exception) {
                onError("Kunde inte öppna kameran")
            }
        }
    }

    private fun pick(sizes: Array<Size>, aspect: Float, maxW: Int): Size? =
        sizes.filter { abs(it.width.toFloat() / it.height - aspect) < 0.02f && it.width <= maxW }
            .maxByOrNull { it.width * it.height }

    private fun startSession(d: CameraDevice, surface: Surface, inf: Info, onReady: (Info) -> Unit, onError: (String) -> Unit) {
        val outs = mutableListOf(OutputConfiguration(surface))
        reader?.let { outs.add(OutputConfiguration(it.surface)) }
        val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, exec,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    val b = d.createCaptureRequest(if (video) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
                    b.addTarget(surface)
                    b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    b.set(CaptureRequest.CONTROL_AF_MODE,
                        if (video) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(if (video) 30 else 15, 30))
                    if (video) {
                        val modes = chars?.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                        if (modes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true)
                            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                    }
                    val ois = chars?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    if (ois?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true)
                        b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                    b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
                    builder = b
                    try { s.setRepeatingRequest(b.build(), null, handler) } catch (_: Exception) {}
                    onReady(inf)
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { onError("Kameraläget stöds inte") }
            })
        try { d.createCaptureSession(cfg) } catch (e: Exception) { onError("Kunde inte starta kameran") }
    }

    /** Hardware zoom ratio; returns the part that must be done digitally. */
    fun setZoom(total: Float): Float {
        val inf = info ?: return total
        val hw = total.coerceIn(inf.zoomMin, inf.zoomMax)
        if (abs(hw - zoom) > 0.001f) {
            zoom = hw
            handler.post {
                val b = builder ?: return@post
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, hw)
                try { session?.setRepeatingRequest(b.build(), null, handler) } catch (_: Exception) {}
            }
        }
        return total / hw
    }

    /** Tap to focus. nx, ny: 0..1 in the upright, unmirrored frame (top-left origin). */
    fun focus(nx: Float, ny: Float, totalZoom: Float) {
        handler.post {
            val b = builder ?: return@post
            val s = session ?: return@post
            val c = chars ?: return@post
            val arr = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            val so = info?.sensorOrientation ?: 90
            // upright -> sensor (both top-left origin)
            var sx: Float; var sy: Float
            when (so) {
                90 -> { sx = ny; sy = 1f - nx }
                270 -> { sx = 1f - ny; sy = nx }
                180 -> { sx = 1f - nx; sy = 1f - ny }
                else -> { sx = nx; sy = ny }
            }
            val z = totalZoom / zoom.coerceAtLeast(1f)
            sx = 0.5f + (sx - 0.5f) / z
            sy = 0.5f + (sy - 0.5f) / z
            val half = (arr.width() * 0.06f).toInt()
            val cx = (sx * arr.width()).toInt()
            val cy = (sy * arr.height()).toInt()
            val r = Rect(
                (cx - half).coerceIn(0, arr.width() - 1), (cy - half).coerceIn(0, arr.height() - 1),
                (cx + half).coerceIn(1, arr.width()), (cy + half).coerceIn(1, arr.height()),
            )
            val m = arrayOf(MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX - 1))
            try {
                b.set(CaptureRequest.CONTROL_AF_REGIONS, m)
                b.set(CaptureRequest.CONTROL_AE_REGIONS, m)
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                s.capture(b.build(), null, handler)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                s.setRepeatingRequest(b.build(), null, handler)
            } catch (_: Exception) {}
            handler.removeCallbacksAndMessages(RESUME_AF)
            handler.postAtTime({
                val bb = builder ?: return@postAtTime
                bb.set(CaptureRequest.CONTROL_AF_REGIONS, null)
                bb.set(CaptureRequest.CONTROL_AE_REGIONS, null)
                bb.set(CaptureRequest.CONTROL_AF_MODE,
                    if (video) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                try { session?.setRepeatingRequest(bb.build(), null, handler) } catch (_: Exception) {}
            }, RESUME_AF, android.os.SystemClock.uptimeMillis() + 5000)
        }
    }

    /** Burst of [n] full-resolution frames for multi-frame merging. Calls back once with all frames received. */
    fun takeBurst(n: Int, jpegOrientation: Int, cb: (List<ByteArray>) -> Unit) {
        handler.post {
            val d = device; val s = session; val r = reader; val p = previewSurface
            if (d == null || s == null || r == null || p == null) { cb(emptyList()); return@post }
            val frames = ArrayList<ByteArray>()
            var done = false
            val finish = {
                if (!done) {
                    done = true
                    r.setOnImageAvailableListener(null, null)
                    cb(ArrayList(frames))
                }
            }
            r.setOnImageAvailableListener({ rd ->
                while (true) {
                    val img = try { rd.acquireNextImage() } catch (_: Exception) { null } ?: break
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    img.close()
                    if (!done) frames.add(bytes)
                }
                if (frames.size >= n) finish()
            }, handler)
            handler.postDelayed({ finish() }, 4000)
            try {
                val modes = chars?.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                val nr = when {
                    modes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) == true -> CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                    modes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST) == true -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
                    else -> null
                }
                val reqs = (0 until n).map {
                    val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                    b.addTarget(r.surface)
                    b.addTarget(p)
                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
                    b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    b.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
                    if (nr != null) b.set(CaptureRequest.NOISE_REDUCTION_MODE, nr)
                    b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
                    b.build()
                }
                s.captureBurst(reqs, null, handler)
            } catch (e: Exception) {
                finish()
            }
        }
    }

    fun close() {
        openToken++
        handler.post { closeNow() }
    }

    private fun closeNow() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        reader?.close(); reader = null
        previewSurface?.release(); previewSurface = null
        builder = null
    }

    companion object {
        private val RESUME_AF = Any()
    }
}
