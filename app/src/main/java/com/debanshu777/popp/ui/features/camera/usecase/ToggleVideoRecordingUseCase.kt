package com.debanshu777.popp.ui.features.camera.usecase

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import androidx.annotation.RequiresPermission
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Recording
import androidx.core.content.ContextCompat
import com.debanshu777.popp.data.camera.CameraSessionRepository
import com.debanshu777.popp.data.media.MediaConstants
import com.debanshu777.popp.di.qualifiers.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Single-camera video record toggle. If a recording is active → stop it (returns
 * [Result.Stopped]). Otherwise start a new one (returns [Result.Started]). Failure surfaces
 * a snackbar message via [Result.Failed]. The VM does the StateFlow / snackbar plumbing.
 *
 * MediaStore insert runs on IO dispatcher; the actual `prepareRecording().start(...)` hop
 * back to main executor is handled by CameraX.
 */
class ToggleVideoRecordingUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
    @param:ApplicationContext private val context: Context,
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
        val contentValues = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Popp")
            put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
        }

        val outputOptions = withContext(ioDispatcher) {
            MediaStoreOutputOptions.Builder(
                context.contentResolver,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            ).setContentValues(contentValues).build()
        }

        return try {
            val recording = capture.output
                .prepareRecording(context, outputOptions)
                .withAudioEnabled()
                .start(ContextCompat.getMainExecutor(context)) {}
            sessionRepository.setActiveRecording(recording)
            Result.Started(recording)
        } catch (e: Exception) {
            Result.Failed("Failed to start recording")
        }
    }
}
