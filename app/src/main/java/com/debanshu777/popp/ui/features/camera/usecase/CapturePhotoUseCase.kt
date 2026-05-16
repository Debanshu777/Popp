package com.debanshu777.popp.ui.features.camera.usecase

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.core.content.ContextCompat
import com.debanshu777.popp.data.camera.CameraSessionRepository
import com.debanshu777.popp.data.media.MediaConstants
import com.debanshu777.popp.di.qualifiers.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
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
 * IO dispatcher for MediaStore.insert (ContentValues build is cheap, the insert hop is what
 * needs to be off-main). The actual `takePicture` callback already arrives on the executor
 * we pass — we use the main executor and suspend until it fires.
 */
class CapturePhotoUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    suspend operator fun invoke(): Result<Uri?> {
        val capture: ImageCapture = sessionRepository.state.value.imageCapture
            ?: return Result.failure(IllegalStateException("Camera not ready"))

        val name = "${MediaConstants.IMAGE_PREFIX}${System.currentTimeMillis()}.jpg"
        val orientation = sessionRepository.state.value.displayRotationDegrees

        val contentValues = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Popp")
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
            put(MediaStore.Images.Media.ORIENTATION, orientation)
        }

        val outputOptions = withContext(ioDispatcher) {
            ImageCapture.OutputFileOptions.Builder(
                context.contentResolver,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                contentValues,
            ).build()
        }

        return suspendCancellableCoroutine { cont ->
            capture.takePicture(
                outputOptions,
                ContextCompat.getMainExecutor(context),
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
