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
 * Capture a still photo through the currently-bound [ImageCapture] use case. Writes through
 * MediaStore (DCIM/Popp) with display orientation baked into EXIF. Returns:
 *   Success(uri) when the file is saved (uri may be null if MediaStore didn't echo one back),
 *   Failure(...) when the camera isn't ready or capture errors out.
 *
 * IO dispatcher for `OutputFileOptions` build (the MediaStore insert under the hood is the
 * blocking bit). The actual `takePicture` callback arrives on the executor we pass — main.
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
