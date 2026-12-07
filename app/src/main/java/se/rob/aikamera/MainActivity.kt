package se.rob.aikamera

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.util.Size
import android.view.OrientationEventListener
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import kotlin.math.max

class MainActivity : Activity() {
    private lateinit var surfaceView: SurfaceView
    private lateinit var hud: Hud
    private lateinit var pipeline: Pipeline
    private lateinit var cam: Cam

    private var texture: SurfaceTexture? = null
    private var front = false
    private var video = false
    private var recording = false
    private var busy = false
    private var deviceRot = 0
    private var lastUri: Uri? = null
    private var lastIsVideo = false
    private var resumed = false
    private var pendingUpdate: Updater.Release? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setDecorFitsSystemWindows(false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        cam = Cam(this)
        pipeline = Pipeline(
            onReady = { st -> runOnUiThread { texture = st; openCamera() } },
            onFrameRect = { l, t, r, b -> runOnUiThread { hud.setFrame(l, t, r, b) } },
        )

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) { pipeline.setDisplay(h.surface, w, hh) }
            override fun surfaceDestroyed(h: SurfaceHolder) { pipeline.setDisplay(null, 0, 0) }
        })
        hud = Hud(this)
        hud.onGlass = { g -> pipeline.glass = g }
        hud.actions = actions
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        root.addView(hud, FrameLayout.LayoutParams(-1, -1))
        root.setOnApplyWindowInsetsListener { v, ins ->
            val bars = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            hud.setInsets(bars.top, bars.bottom)
            ins
        }
        setContentView(root)

        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                // hysteresis: only switch when clearly past the 45° boundary
                val diff = Math.abs(((o - deviceRot + 540) % 360) - 180)
                if (diff > 55) return
                val r = ((o + 45) / 90 * 90) % 360
                if (r != deviceRot) { deviceRot = r; hud.setDeviceRotation(r) }
            }
        }

        setAiLevel(getSharedPreferences("k", MODE_PRIVATE).getInt("ai", 1))
        SuperRes.preload(this)

        Thread {
            val r = Updater.check()
            if (r != null) runOnUiThread { pendingUpdate = r; hud.setUpdate(true) }
        }.start()
    }

    private lateinit var orientation: OrientationEventListener

    override fun onResume() {
        super.onResume()
        resumed = true
        orientation.enable()
        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            hud.setMessage("Kameran behöver tillåtelse")
            requestPermissions(need.toTypedArray(), 1)
        } else {
            hud.setMessage(null)
            openCamera()
        }
    }

    override fun onPause() {
        resumed = false
        orientation.disable()
        if (recording) stopRecording()
        pipeline.streamChanging()
        cam.close()
        super.onPause()
    }

    override fun onDestroy() {
        pipeline.release()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            hud.setMessage(null)
            openCamera()
        } else {
            hud.setMessage("Tillåt kameran i inställningarna")
        }
    }

    private fun openCamera() {
        val st = texture ?: return
        if (!resumed || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        pipeline.streamChanging()
        cam.open(front, video, st,
            onReady = { info ->
                pipeline.setStream(info.streamW, info.streamH, info.sensorOrientation, info.front)
                runOnUiThread {
                    hud.setZoomRange(info.zoomMin, info.zoomMax)
                    applyZoom(hud.zoom)
                }
            },
            onError = { msg -> runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() } })
    }

    private fun setAiLevel(l: Int) {
        hud.setAiLevel(l)
        pipeline.aiTarget = if (l > 0) 1f else 0f
        pipeline.amount = if (l == 2) 1.6f else 1f
    }

    private fun applyZoom(z: Float) {
        val digital = cam.setZoom(z)
        pipeline.digitalZoom = max(1f, digital)
        pipeline.totalZoom = z
    }

    private val actions = object : Hud.Actions {
        override fun shutter() { if (video) toggleRecording() else takePhoto() }

        override fun mode(video: Boolean) {
            this@MainActivity.video = video
            openCamera()
        }

        override fun flip() {
            front = !front
            openCamera()
        }

        override fun zoom(z: Float) = applyZoom(z)

        override fun aiToggle() {
            val l = when (hud.aiLevel) { 1 -> 2; 2 -> 0; else -> 1 }
            setAiLevel(l)
            getSharedPreferences("k", MODE_PRIVATE).edit().putInt("ai", l).apply()
        }

        override fun compare(x: Float) {
            pipeline.splitX = if (hud.aiOn) x else -1f
        }

        override fun focus(nx: Float, ny: Float) {
            val x = if (front) 1f - nx else nx
            cam.focus(x, ny, pipeline.totalZoom)
        }

        override fun thumb() {
            val u = lastUri ?: return
            try {
                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, if (lastIsVideo) "video/*" else "image/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (_: Exception) {}
        }

        override fun update() {
            val r = pendingUpdate ?: return
            Toast.makeText(this@MainActivity, "Laddar ner uppdatering…", Toast.LENGTH_SHORT).show()
            Thread {
                try {
                    val f = Updater.download(this@MainActivity, r) {}
                    runOnUiThread {
                        if (!Updater.install(this@MainActivity, f))
                            Toast.makeText(this@MainActivity, "Tillåt installation från AI Kamera och tryck igen", Toast.LENGTH_LONG).show()
                    }
                } catch (_: Exception) {
                    runOnUiThread { Toast.makeText(this@MainActivity, "Uppdateringen misslyckades", Toast.LENGTH_SHORT).show() }
                }
            }.start()
        }
    }

    private fun jpegOrientation(): Int {
        val so = cam.info?.sensorOrientation ?: 90
        val dev = if (front) -deviceRot else deviceRot
        return (so + dev + 360) % 360
    }

    private fun takePhoto() {
        if (busy) return
        busy = true
        pipeline.flashTarget = 1f
        hud.flash()
        val zoom = pipeline.digitalZoom
        val n = if (pipeline.totalZoom > 1.5f) 8 else 6
        hud.setBusy(true)
        cam.takeBurst(n, jpegOrientation()) { frames ->
            if (frames.isEmpty()) {
                busy = false
                runOnUiThread { hud.setBusy(false); Toast.makeText(this, "Bilden kunde inte tas", Toast.LENGTH_SHORT).show() }
                return@takeBurst
            }
            val total = pipeline.totalZoom
            val useAi = hud.aiOn && total >= 2f && !(total in 2.9f..3.4f)
            pipeline.processBurst(frames, zoom) { merged -> Thread {
                // Beyond the optical zoom the picture is upscaled; the neural network rebuilds the detail.
                val bmp = if (useAi && merged != null) {
                    (try { SuperRes.enhance(this, merged) } catch (_: Throwable) { null })
                        ?.also { merged.recycle() } ?: merged
                } else merged
                val uri = bmp?.let { Store.saveJpeg(this, it) }
                val small = bmp?.let { Bitmap.createScaledBitmap(it, 160, max(1, 160 * it.height / it.width), true) }
                bmp?.recycle()
                runOnUiThread {
                    busy = false
                    hud.setBusy(false)
                    if (uri != null) { lastUri = uri; lastIsVideo = false; hud.setThumb(small) }
                    else Toast.makeText(this, "Bilden kunde inte sparas", Toast.LENGTH_SHORT).show()
                }
            }.start() }
        }
    }

    private fun toggleRecording() {
        if (recording) { stopRecording(); return }
        val (w, h) = pipeline.encoderSize()
        val audio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val rec = try {
            Recorder(this, w, h, (90 + deviceRot) % 360, audio)
        } catch (e: Exception) {
            Toast.makeText(this, "Inspelningen kunde inte starta", Toast.LENGTH_SHORT).show(); return
        }
        recording = true
        hud.setRecording(true)
        pipeline.startRecording(rec)
    }

    private fun stopRecording() {
        recording = false
        hud.setRecording(false)
        pipeline.stopRecording { uri ->
            val thumb = uri?.let {
                try { contentResolver.loadThumbnail(it, Size(240, 240), null) } catch (_: Exception) { null }
            }
            runOnUiThread {
                if (uri != null) { lastUri = uri; lastIsVideo = true; hud.setThumb(thumb) }
                else Toast.makeText(this, "Videon kunde inte sparas", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
