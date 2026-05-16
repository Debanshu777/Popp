package com.debanshu777.popp.ui.features.camera.usecase

import android.Manifest
import androidx.annotation.RequiresPermission
import androidx.camera.video.Recording
import com.debanshu777.popp.data.camera.CameraSessionRepository
import com.debanshu777.popp.data.media.MediaConstants
import com.debanshu777.popp.data.media.MediaStoreGateway
import com.debanshu777.popp.di.qualifiers.IoDispatcher
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Single-camera video record toggle. If a recording is active → stop it (returns
 * [Result.Stopped]). Otherwise start a new one (returns [Result.Started]). Failure surfaces
 * a snackbar message via [Result.Failed]. The VM does the StateFlow / snackbar plumbing.
 *
 * MediaStore-options build runs on IO dispatcher; the actual `prepareRecording().start(...)`
 * hop back to main executor is handled by CameraX.
 */
class ToggleVideoRecordingUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
    private val mediaStore: MediaStoreGateway,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    sealed interface Result {
        data class Started(val recording: Recording) : Result
        data object Stopped : Result
        data class Failed(val reason: String) : Result
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    suspend operator fun invoke(): Result {
        val state = sessionRepository.state.value
        val capture = state.videoCapture
            ?: return Result.Failed("Camera not ready")

        state.activeRecording?.let { existing ->
            return try {
                existing.stop()
                sessionRepository.setActiveRecording(null)
                Result.Stopped
            } catch (e: Exception) {
                Result.Failed("Failed to stop recording")
            }
        }

        val name = "${MediaConstants.VIDEO_PREFIX}${System.currentTimeMillis()}.mp4"
        val outputOptions = withContext(ioDispatcher) {
            mediaStore.videoOutputOptions(name)
        }

        return try {
            val recording = mediaStore.prepareVideoRecording(capture, outputOptions)
                .withAudioEnabled()
                .start(mediaStore.mainExecutor) {}
            sessionRepository.setActiveRecording(recording)
            Result.Started(recording)
        } catch (e: Exception) {
            Result.Failed("Failed to start recording")
        }
    }
}
