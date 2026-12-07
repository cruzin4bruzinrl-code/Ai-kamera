package se.rob.aikamera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import java.nio.ByteBuffer

/**
 * H.264 + AAC recorder fed by the GL pipeline. Video frames arrive on the encoder's input surface;
 * timestamps for both tracks come from System.nanoTime so they stay in sync.
 */
class Recorder(
    private val ctx: Context,
    val width: Int,
    val height: Int,
    orientationHint: Int,
    private val withAudio: Boolean,
) {
    private val video: MediaCodec
    val surface: Surface
    private val uri: Uri
    private val pfd: ParcelFileDescriptor
    private val muxer: MediaMuxer
    private val lock = Object()
    private var videoTrack = -1
    private var audioTrack = -1
    private var started = false
    private var startUs = -1L
    private var lastVideoUs = -1L
    private var lastAudioUs = -1L
    private val pending = ArrayList<Triple<Int, ByteBuffer, MediaCodec.BufferInfo>>()
    private val info = MediaCodec.BufferInfo()

    @Volatile private var audioRunning = false
    private var audioThread: Thread? = null

    init {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 24_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
        }
        video = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            video.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            fmt.removeKey(MediaFormat.KEY_LEVEL)
            video.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        surface = video.createInputSurface()
        video.start()

        val name = "AIK_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
        val cv = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Store.FOLDER)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        uri = ctx.contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv)
            ?: error("Kunde inte skapa videofil")
        pfd = ctx.contentResolver.openFileDescriptor(uri, "rw") ?: error("Kunde inte öppna videofil")
        muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer.setOrientationHint(orientationHint)
        if (withAudio) startAudio()
    }

    /** Called on the GL thread after each swap. */
    fun drainVideo(end: Boolean) {
        if (end) video.signalEndOfInputStream()
        while (true) {
            val idx = video.dequeueOutputBuffer(info, if (end) 10_000 else 0)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!end) return else continue
            }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(lock) { videoTrack = muxer.addTrack(video.outputFormat); maybeStart() }
                continue
            }
            if (idx < 0) continue
            val buf = video.getOutputBuffer(idx)!!
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
            if (info.size > 0) write(true, buf, info)
            video.releaseOutputBuffer(idx, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
        }
    }

    private fun write(isVideo: Boolean, buf: ByteBuffer, bi: MediaCodec.BufferInfo) {
        synchronized(lock) {
            if (isVideo && startUs < 0) startUs = bi.presentationTimeUs
            if (startUs < 0) return               // audio before the first frame
            var pts = bi.presentationTimeUs - startUs
            if (pts < 0) return
            if (isVideo) { if (pts <= lastVideoUs) pts = lastVideoUs + 1; lastVideoUs = pts }
            else { if (pts <= lastAudioUs) pts = lastAudioUs + 1; lastAudioUs = pts }
            val copyInfo = MediaCodec.BufferInfo().apply { set(0, bi.size, pts, bi.flags) }
            val track = if (isVideo) 0 else 1
            if (!started) {
                val copy = ByteBuffer.allocateDirect(bi.size)
                buf.position(bi.offset); buf.limit(bi.offset + bi.size)
                copy.put(buf); copy.flip()
                pending.add(Triple(track, copy, copyInfo))
                return
            }
            buf.position(bi.offset); buf.limit(bi.offset + bi.size)
            muxer.writeSampleData(if (isVideo) videoTrack else audioTrack, buf, copyInfo)
        }
    }

    private fun maybeStart() {
        if (started || videoTrack < 0 || (withAudio && audioTrack < 0)) return
        muxer.start()
        started = true
        for ((t, b, i) in pending) muxer.writeSampleData(if (t == 0) videoTrack else audioTrack, b, i)
        pending.clear()
    }

    @SuppressLint("MissingPermission")
    private fun startAudio() {
        val rate = 48000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, max(minBuf * 4, 16384))
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        rec.startRecording()
        audioRunning = true
        audioThread = Thread({
            val ai = MediaCodec.BufferInfo()
            var eos = false
            var sentEos = false
            while (!eos) {
                if (!sentEos) {
                    val ii = enc.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val ib = enc.getInputBuffer(ii)!!
                        ib.clear()
                        val n = rec.read(ib, min(ib.capacity(), 4096))
                        val samples = max(n, 0) / 2
                        val pts = System.nanoTime() / 1000 - samples * 1_000_000L / rate
                        if (!audioRunning) {
                            enc.queueInputBuffer(ii, 0, max(n, 0), pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sentEos = true
                        } else {
                            enc.queueInputBuffer(ii, 0, max(n, 0), pts, 0)
                        }
                    }
                }
                while (true) {
                    val oi = enc.dequeueOutputBuffer(ai, 0)
                    if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized(lock) { audioTrack = muxer.addTrack(enc.outputFormat); maybeStart() }
                        continue
                    }
                    if (oi < 0) continue
                    val ob = enc.getOutputBuffer(oi)!!
                    if (ai.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) ai.size = 0
                    if (ai.size > 0) write(false, ob, ai)
                    enc.releaseOutputBuffer(oi, false)
                    if (ai.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { eos = true; break }
                }
            }
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
            enc.stop(); enc.release()
        }, "audio")
        audioThread!!.start()
    }

    /** Called on the GL thread once the last frame is drawn. Returns the finished video. */
    fun finish(): Uri? {
        try { drainVideo(true) } catch (_: Exception) {}
        audioRunning = false
        audioThread?.join(3000)
        var ok = false
        synchronized(lock) {
            try {
                if (started) { muxer.stop(); ok = true }
            } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
        }
        try { video.stop() } catch (_: Exception) {}
        video.release()
        surface.release()
        pfd.close()
        return if (ok) {
            ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            uri
        } else {
            ctx.contentResolver.delete(uri, null, null)
            null
        }
    }

    private fun max(a: Int, b: Int) = if (a > b) a else b
    private fun min(a: Int, b: Int) = if (a < b) a else b
}
