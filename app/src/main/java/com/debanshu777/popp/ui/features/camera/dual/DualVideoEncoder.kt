package com.debanshu777.popp.ui.features.camera.dual

import android.Manifest
import android.content.ContentResolver
import android.content.ContentValues
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import com.debanshu777.popp.data.media.MediaConstants
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "DualVideoEncoder"

private const val VIDEO_MIME = "video/avc"
// Encoder buffer dims are passed in per-recording so the saved MP4 matches the on-screen
// preview aspect ratio exactly. Bitrate / framerate / I-frame interval stay fixed.
private const val VIDEO_BITRATE = 6_000_000
private const val VIDEO_FRAMERATE = 30
private const val VIDEO_IFRAME_INTERVAL = 1

private const val AUDIO_MIME = "audio/mp4a-latm"
private const val AUDIO_SAMPLE_RATE = 44_100
private const val AUDIO_CHANNEL_COUNT = 1
private const val AUDIO_BITRATE = 128_000
private const val AUDIO_BUFFER_SIZE = 4 * 1024

/**
 * Owns the MediaCodec H264 video encoder + AAC audio encoder + MediaMuxer for the GL
 * composite recording path.
 *
 * Architecture:
 *  - Video: MediaCodec(H264) configured with COLOR_FormatSurface; createInputSurface()
 *    returns a Surface that becomes a 2nd eglSurface in DualCameraRenderer's EGL context.
 *    Renderer draws the composite to BOTH the preview eglSurface AND this encoder eglSurface
 *    each frame. Encoder turns those frames into NAL units.
 *  - Audio: AudioRecord (PCM16 mono 44.1kHz) on its own thread feeds raw bytes into
 *    MediaCodec(AAC).
 *  - Muxer: MediaMuxer (MP4) writes encoded video + audio NALU bundles to a MediaStore
 *    file descriptor. Tracks added on first INFO_OUTPUT_FORMAT_CHANGED for each codec, then
 *    muxer.start() once both are ready.
 *
 * Threading:
 *  - Video drain runs on its own HandlerThread.
 *  - Audio capture+encode runs on its own HandlerThread.
 *  - Muxer is locked: track add + writeSampleData go through synchronized blocks.
 */
class DualVideoEncoder(
    private val contentResolver: ContentResolver,
    private val orientationDegrees: Int,
    private val videoWidth: Int,
    private val videoHeight: Int,
) {
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var outputUri: Uri? = null
    private var fd: android.os.ParcelFileDescriptor? = null

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private val muxerLock = Any()
    private val muxerStarted = AtomicBoolean(false)

    private val running = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val endOfStreamSignaled = AtomicBoolean(false)

    private var videoThread: HandlerThread? = null
    private var audioThread: HandlerThread? = null

    private var audioRecord: AudioRecord? = null

    /** The Surface MediaCodec exposes for video input. Wire this as the encoder eglSurface. */
    var inputSurface: Surface? = null
        private set

    /** Optional callback for the recording finishing (e.g. update UI state, snackbar). */
    var onFinished: ((Uri?) -> Unit)? = null

    /**
     * Configure codecs + muxer + AudioRecord and start encoding loops. Returns true on
     * successful start.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun start(): Boolean {
        try {
            setupVideo()
            setupAudio()
            setupMuxer()
            running.set(true)
            stopRequested.set(false)
            endOfStreamSignaled.set(false)
            startVideoLoop()
            startAudioLoop()
            return true
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            cleanup()
            return false
        }
    }

    /** Signal end of stream + wait for both loops to drain remaining buffers, then close muxer. */
    fun stop() {
        if (!running.get()) return
        stopRequested.set(true)
        // Loops will see the flag and exit; cleanup is invoked by the video loop on EOS.
    }

    private fun setupVideo() {
        val format = MediaFormat.createVideoFormat(VIDEO_MIME, videoWidth, videoHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FRAMERATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, VIDEO_IFRAME_INTERVAL)
        }
        videoCodec = MediaCodec.createEncoderByType(VIDEO_MIME).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = createInputSurface()
            start()
        }
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun setupAudio() {
        val minBuf = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(AUDIO_BUFFER_SIZE)
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        check(audioRecord!!.state == AudioRecord.STATE_INITIALIZED) {
            "AudioRecord init failed"
        }

        val format = MediaFormat.createAudioFormat(AUDIO_MIME, AUDIO_SAMPLE_RATE, AUDIO_CHANNEL_COUNT).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AUDIO_BUFFER_SIZE)
        }
        audioCodec = MediaCodec.createEncoderByType(AUDIO_MIME).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun setupMuxer() {
        val name = "${MediaConstants.VIDEO_PREFIX}${System.currentTimeMillis()}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Popp")
            put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore insert returned null")
        outputUri = uri
        val pfd = contentResolver.openFileDescriptor(uri, "rw")
            ?: error("openFileDescriptor returned null")
        fd = pfd
        muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
            setOrientationHint(orientationDegrees)
        }
    }

    private fun startVideoLoop() {
        val thread = HandlerThread("DualVideoEncoder").apply { start() }
        videoThread = thread
        android.os.Handler(thread.looper).post { videoLoop() }
    }

    private fun startAudioLoop() {
        val thread = HandlerThread("DualAudioEncoder").apply { start() }
        audioThread = thread
        android.os.Handler(thread.looper).post { audioLoop() }
    }

    private fun videoLoop() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                if (stopRequested.get() && !endOfStreamSignaled.get()) {
                    codec.signalEndOfInputStream()
                    endOfStreamSignaled.set(true)
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (stopRequested.get() && endOfStreamSignaled.get()) {
                            // Encoder draining; small spin until EOS reached.
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            videoTrackIndex = muxer!!.addTrack(codec.outputFormat)
                            maybeStartMuxer()
                        }
                    }
                    outIdx >= 0 -> {
                        val buf = codec.getOutputBuffer(outIdx) ?: continue
                        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            info.size = 0
                        }
                        if (info.size > 0 && muxerStarted.get()) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            synchronized(muxerLock) {
                                muxer!!.writeSampleData(videoTrackIndex, buf, info)
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            running.set(false)
                            break
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "videoLoop", e)
        } finally {
            cleanup()
            onFinished?.invoke(outputUri)
        }
    }

    private fun audioLoop() {
        val codec = audioCodec ?: return
        val record = audioRecord ?: return
        val info = MediaCodec.BufferInfo()
        val pcmBuffer = ByteArray(AUDIO_BUFFER_SIZE)
        record.startRecording()
        val startNs = System.nanoTime()
        try {
            while (running.get()) {
                val read = record.read(pcmBuffer, 0, pcmBuffer.size)
                if (read <= 0) continue
                val inIdx = codec.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val inBuf: ByteBuffer = codec.getInputBuffer(inIdx) ?: continue
                    inBuf.clear()
                    inBuf.put(pcmBuffer, 0, read)
                    val pts = (System.nanoTime() - startNs) / 1_000L
                    val flags = if (stopRequested.get()) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                    codec.queueInputBuffer(inIdx, 0, read, pts, flags)
                }
                drainAudioOutput(codec, info)
                if (stopRequested.get()) break
            }
            // Final drain after EOS pushed.
            drainAudioOutput(codec, info, drainAll = true)
        } catch (e: Exception) {
            Log.e(TAG, "audioLoop", e)
        } finally {
            try { record.stop() } catch (_: Exception) {}
            try { record.release() } catch (_: Exception) {}
        }
    }

    private fun drainAudioOutput(
        codec: MediaCodec,
        info: MediaCodec.BufferInfo,
        drainAll: Boolean = false
    ) {
        while (true) {
            val outIdx = codec.dequeueOutputBuffer(info, if (drainAll) 10_000L else 0L)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        audioTrackIndex = muxer!!.addTrack(codec.outputFormat)
                        maybeStartMuxer()
                    }
                }
                outIdx >= 0 -> {
                    val buf = codec.getOutputBuffer(outIdx) ?: return
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        info.size = 0
                    }
                    if (info.size > 0 && muxerStarted.get()) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        synchronized(muxerLock) {
                            muxer!!.writeSampleData(audioTrackIndex, buf, info)
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
            }
        }
    }

    private fun maybeStartMuxer() {
        if (videoTrackIndex >= 0 && audioTrackIndex >= 0 && !muxerStarted.get()) {
            muxer!!.start()
            muxerStarted.set(true)
        }
    }

    private fun cleanup() {
        try {
            audioCodec?.stop(); audioCodec?.release()
        } catch (_: Exception) {}
        try {
            videoCodec?.stop(); videoCodec?.release()
        } catch (_: Exception) {}
        try {
            if (muxerStarted.get()) muxer?.stop()
            muxer?.release()
        } catch (_: Exception) {}
        try {
            outputUri?.let { uri ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    contentResolver.update(uri, v, null, null)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore finalize failed", e)
        }
        try { fd?.close() } catch (_: Exception) {}

        videoCodec = null
        audioCodec = null
        muxer = null
        fd = null
        inputSurface = null
        videoTrackIndex = -1
        audioTrackIndex = -1
        muxerStarted.set(false)
        videoThread?.quitSafely(); videoThread = null
        audioThread?.quitSafely(); audioThread = null
    }
}
