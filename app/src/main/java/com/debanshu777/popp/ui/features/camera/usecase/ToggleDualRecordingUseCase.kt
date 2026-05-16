package com.debanshu777.popp.ui.features.camera.usecase

import android.Manifest
import android.content.Context
import androidx.annotation.RequiresPermission
import com.debanshu777.popp.data.camera.CameraSessionRepository
import com.debanshu777.popp.ui.features.camera.dual.DualVideoEncoder
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * Dual-camera (GL pipeline) record toggle. If a [DualVideoEncoder] is active → stop it.
 * Otherwise start a new one. The dual session itself must already be bound (set via
 * [StartCameraUseCase] → BindDualCamera path). Failure surfaces via [Result.Failed].
 *
 * No IO dispatcher: `DualVideoEncoder.start` does its own threading (HandlerThread for video
 * + audio loops). MediaStore insert lives inside the encoder, also threaded.
 */
class ToggleDualRecordingUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
    @param:ApplicationContext private val context: Context,
) {
    sealed interface Result {
        data class Started(val encoder: DualVideoEncoder) : Result
        data object Stopped : Result
        data class Failed(val reason: String) : Result
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    operator fun invoke(): Result {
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
                contentResolver = context.contentResolver,
                orientationDegrees = 0,
                onFinished = { _ ->
                    // Encoder ended on its own (e.g. error) — clear handle so the next tap
                    // tries a fresh recording.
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
