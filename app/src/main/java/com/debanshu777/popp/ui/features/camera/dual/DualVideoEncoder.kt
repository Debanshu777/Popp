package com.debanshu777.popp.ui.features.camera.dual

import android.Manifest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Surface
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import com.debanshu777.popp.data.media.MediaConstants
import com.debanshu777.popp.data.media.MediaStoreGateway
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

private const val TAG = "DualVideoEncoder"

private const val VIDEO_MIME = "video/avc"
// Encoder dims are passed per-recording so saved MP4 matches preview aspect.
private const val VIDEO_BITRATE = 6_000_000
private const val VIDEO_FRAMERATE = 30
private const val VIDEO_IFRAME_INTERVAL = 1

private const val AUDIO_MIME = "audio/mp4a-latm"
private const val AUDIO_SAMPLE_RATE = 44_100
private const val AUDIO_CHANNEL_COUNT = 1
private const val AUDIO_BITRATE = 128_000
private const val AUDIO_BUFFER_SIZE = 4 * 1024

/**
 * Owns the H264 video + AAC audio encoders + MediaMuxer for the GL composite recording path.
 *
 * Video: MediaCodec(H264) with COLOR_FormatSurface — `createInputSurface()` returns a Surface
 *   wired as a 2nd eglSurface in [DualCameraRenderer]'s EGL context, so the renderer draws
 *   the composite to both preview and encoder each frame.
 * Audio: AudioRecord (PCM16 mono 44.1kHz) → MediaCodec(AAC).
 * Muxer: MediaMuxer (MP4) writes to a MediaStore fd. Tracks added on first
 *   INFO_OUTPUT_FORMAT_CHANGED per codec; muxer.start() once both are ready.
 *
 * Threading: internal [scope] uses [SupervisorJob] + injected [ioDispatcher]. [start]
 * launches a single orchestrator coroutine that fans out to video + audio child coroutines
 * via [coroutineScope] and joins them before tearing down shared resources — avoids the
 * race where one loop releases a codec the other is still draining. [stop] flips
 * [stopRequested]; loops cooperatively flush, signal EOS, and exit.
 */
class DualVideoEncoder(
    private val mediaStore: MediaStoreGateway,
    private val orientationDegrees: Int,
    private val videoWidth: Int,
    private val videoHeight: Int,
    private val ioDispatcher: CoroutineDispatcher,
) {

    /**
     * [Running] groups every handle that lives exactly as long as a single recording — kept
     * immutable so callers can snapshot without nullable juggling. Track indices and
     * muxer-started flag remain class-level since they evolve during [Running].
     */
    private sealed interface State {
        data object Idle : State

        data class Running(
            val videoCodec: MediaCodec,
            val audioCodec: MediaCodec,
            val muxer: MediaMuxer,
            val outputUri: Uri,
            val fd: ParcelFileDescriptor,
            val audioRecord: AudioRecord,
            val inputSurface: Surface,
        ) : State
    }

    @Volatile
    private var state: State = State.Idle

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private val muxerLock = Any()
    private val muxerStarted = AtomicBoolean(false)

    private val stopRequested = AtomicBoolean(false)
    private val endOfStreamSignaled = AtomicBoolean(false)

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    /** The Surface MediaCodec exposes for video input. Wire as the encoder eglSurface. */
    val inputSurface: Surface?
        get() = (state as? State.Running)?.inputSurface

    var onFinished: ((Uri?) -> Unit)? = null

    @RequiresApi(Build.VERSION_CODES.O)
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun start(): Boolean {
        if (state !is State.Idle) return false
        var partial: State.Running? = null
        try {
            val (videoCodec, surface) = setupVideo()
            val (audioRecord, audioCodec) = setupAudio()
            val (muxer, uri, fd) = setupMuxer()
            val running = State.Running(
                videoCodec = videoCodec,
                audioCodec = audioCodec,
                muxer = muxer,
                outputUri = uri,
                fd = fd,
                audioRecord = audioRecord,
                inputSurface = surface,
            )
            partial = running
            stopRequested.set(false)
            endOfStreamSignaled.set(false)
            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted.set(false)
            state = running
            scope.launch { runEncoding(running) }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            partial?.let { releaseResources(it) }
            return false
        }
    }

    /** Signal end of stream. Orchestrator drains, cleans up, and fires [onFinished]. */
    fun stop() {
        if (state !is State.Running) return
        stopRequested.set(true)
    }

    private suspend fun runEncoding(running: State.Running) {
        try {
            coroutineScope {
                launch { videoLoop(running) }
                launch { audioLoop(running) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "runEncoding", e)
        } finally {
            releaseResources(running)
            state = State.Idle
            onFinished?.invoke(running.outputUri)
        }
    }

    private fun setupVideo(): Pair<MediaCodec, Surface> {
        val format = MediaFormat.createVideoFormat(VIDEO_MIME, videoWidth, videoHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FRAMERATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, VIDEO_IFRAME_INTERVAL)
        }
        val codec = MediaCodec.createEncoderByType(VIDEO_MIME).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val surface = codec.createInputSurface()
        codec.start()
        return codec to surface
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun setupAudio(): Pair<AudioRecord, MediaCodec> {
        val minBuf = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(AUDIO_BUFFER_SIZE)
        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        check(record.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord init failed" }

        val format = MediaFormat.createAudioFormat(AUDIO_MIME, AUDIO_SAMPLE_RATE, AUDIO_CHANNEL_COUNT).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AUDIO_BUFFER_SIZE)
        }
        val codec = MediaCodec.createEncoderByType(AUDIO_MIME).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
        return record to codec
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun setupMuxer(): Triple<MediaMuxer, Uri, ParcelFileDescriptor> {
        val name = "${MediaConstants.VIDEO_PREFIX}${System.currentTimeMillis()}.mp4"
        val pending = mediaStore.insertPendingVideo(name)
            ?: error("MediaStore insert returned null")
        val muxer = MediaMuxer(
            pending.fd.fileDescriptor,
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        ).apply { setOrientationHint(orientationDegrees) }
        return Triple(muxer, pending.uri, pending.fd)
    }

    private suspend fun videoLoop(running: State.Running) {
        val codec = running.videoCodec
        val info = MediaCodec.BufferInfo()
        try {
            while (coroutineContext.isActive) {
                if (stopRequested.get() && !endOfStreamSignaled.get()) {
                    codec.signalEndOfInputStream()
                    endOfStreamSignaled.set(true)
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            videoTrackIndex = running.muxer.addTrack(codec.outputFormat)
                            maybeStartMuxer(running)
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
                                running.muxer.writeSampleData(videoTrackIndex, buf, info)
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "videoLoop", e)
        }
    }

    private suspend fun audioLoop(running: State.Running) {
        val codec = running.audioCodec
        val record = running.audioRecord
        val info = MediaCodec.BufferInfo()
        val pcmBuffer = ByteArray(AUDIO_BUFFER_SIZE)
        record.startRecording()
        val startNs = System.nanoTime()
        try {
            while (coroutineContext.isActive) {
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
                drainAudioOutput(running, codec, info)
                if (stopRequested.get()) break
            }
            drainAudioOutput(running, codec, info, drainAll = true)
        } catch (e: Exception) {
            Log.e(TAG, "audioLoop", e)
        } finally {
            try { record.stop() } catch (_: Exception) {}
        }
    }

    private fun drainAudioOutput(
        running: State.Running,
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
                        audioTrackIndex = running.muxer.addTrack(codec.outputFormat)
                        maybeStartMuxer(running)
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
                            running.muxer.writeSampleData(audioTrackIndex, buf, info)
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
            }
        }
    }

    private fun maybeStartMuxer(running: State.Running) {
        if (videoTrackIndex >= 0 && audioTrackIndex >= 0 && !muxerStarted.get()) {
            running.muxer.start()
            muxerStarted.set(true)
        }
    }

    /** Best-effort tear down. Safe to call exactly once per Running. */
    private fun releaseResources(running: State.Running) {
        try { running.audioCodec.stop(); running.audioCodec.release() } catch (_: Exception) {}
        try { running.videoCodec.stop(); running.videoCodec.release() } catch (_: Exception) {}
        try {
            if (muxerStarted.get()) running.muxer.stop()
            running.muxer.release()
        } catch (_: Exception) {}
        try { running.audioRecord.release() } catch (_: Exception) {}
        try { mediaStore.finalizePendingVideo(running.outputUri) } catch (e: Exception) {
            Log.w(TAG, "MediaStore finalize failed", e)
        }
        try { running.fd.close() } catch (_: Exception) {}
    }
}
