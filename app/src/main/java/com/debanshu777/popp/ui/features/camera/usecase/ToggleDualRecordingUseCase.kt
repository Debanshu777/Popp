package com.debanshu777.popp.ui.features.camera.usecase

import android.Manifest
import android.os.Build
import androidx.annotation.RequiresPermission
import com.debanshu777.popp.data.camera.CameraSessionRepository
import com.debanshu777.popp.data.media.MediaStoreGateway
import com.debanshu777.popp.di.qualifiers.IoDispatcher
import com.debanshu777.popp.ui.features.camera.dual.DualVideoEncoder
import kotlinx.coroutines.CoroutineDispatcher
import javax.inject.Inject

/**
 * Dual-camera (GL pipeline) record toggle. If a [DualVideoEncoder] is active → stop it;
 * otherwise start a new one. Dual session must already be bound via [StartCameraUseCase].
 *
 * SDK gate: [DualVideoEncoder] uses `MediaMuxer(FileDescriptor, int)` + `IS_PENDING`, both
 * API 26+ surfaces. minSdk is 24, so a runtime check is required (`@RequiresApi` only
 * documents; it does not stop execution).
 */
class ToggleDualRecordingUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
    private val mediaStore: MediaStoreGateway,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    sealed interface Result {
        data class Started(val encoder: DualVideoEncoder) : Result
        data object Stopped : Result
        data class Failed(val reason: String) : Result
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    operator fun invoke(): Result {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return Result.Failed("Dual recording requires Android 8.0+")
        }

        val state = sessionRepository.state.value
        val session = state.dualSession
            ?: return Result.Failed("Dual camera not ready")

        state.dualEncoder?.let { existing ->
            return try {
                session.stopRecording(existing)
                sessionRepository.setDualEncoder(null)
                Result.Stopped
            } catch (e: Exception) {
                Result.Failed("Failed to stop recording")
            }
        }

        return try {
            // Encoder buffer is drawn display-upright, so MP4 needs no playback rotation.
            val encoder = session.startRecording(
                mediaStore = mediaStore,
                orientationDegrees = 0,
                ioDispatcher = ioDispatcher,
                onFinished = { _ ->
                    // Encoder ended on its own (e.g. error) — clear handle so next tap retries.
                    if (sessionRepository.state.value.dualEncoder != null) {
                        sessionRepository.setDualEncoder(null)
                    }
                },
            ) ?: return Result.Failed("Failed to start recording")

            sessionRepository.setDualEncoder(encoder)
            Result.Started(encoder)
        } catch (e: Exception) {
            Result.Failed("Failed to start recording")
        }
    }
}
