package com.debanshu777.popp.ui.features.camera.usecase

import android.net.Uri
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import com.debanshu777.popp.data.camera.CameraSessionRepository
import com.debanshu777.popp.data.media.MediaConstants
import com.debanshu777.popp.data.media.MediaStoreGateway
import com.debanshu777.popp.di.qualifiers.IoDispatcher
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Capture a still via the currently-bound [ImageCapture]. Writes through MediaStore
 * (DCIM/Popp) with display orientation baked into EXIF. OutputFileOptions build (MediaStore
 * insert under the hood) hops to [IoDispatcher]; CameraX callback returns on main executor.
 */
class CapturePhotoUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
    private val mediaStore: MediaStoreGateway,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    suspend operator fun invoke(): Result<Uri?> {
        val capture: ImageCapture = sessionRepository.state.value.imageCapture
            ?: return Result.failure(IllegalStateException("Camera not ready"))

        val name = "${MediaConstants.IMAGE_PREFIX}${System.currentTimeMillis()}.jpg"
        val orientation = sessionRepository.state.value.displayRotationDegrees

        val outputOptions = withContext(ioDispatcher) {
            mediaStore.imageOutputOptions(name, orientation)
        }

        return suspendCancellableCoroutine { cont ->
            capture.takePicture(
                outputOptions,
                mediaStore.mainExecutor,
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                        cont.resume(Result.success(output.savedUri))
                    }

                    override fun onError(exception: ImageCaptureException) {
                        cont.resume(Result.failure(exception))
                    }
                },
            )
        }
    }
}
