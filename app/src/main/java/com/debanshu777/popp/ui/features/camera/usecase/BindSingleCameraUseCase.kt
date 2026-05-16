package com.debanshu777.popp.ui.features.camera.usecase

import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.lifecycle.LifecycleOwner
import com.debanshu777.popp.data.camera.CameraProviderRepository
import com.debanshu777.popp.data.camera.CameraSessionRepository
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Bind a single camera (back or front depending on [useFront]) with Preview + ImageCapture
 * (ZSL) + VideoCapture(HIGHEST). Surface request from Preview is pushed into the session
 * repository so the Composable can render via `CameraXViewfinder`.
 *
 * CameraX binding MUST run on the main thread — we force `Main.immediate` regardless of
 * caller dispatcher. The work itself is fast (no IO).
 */
class BindSingleCameraUseCase @Inject constructor(
    private val providerRepository: CameraProviderRepository,
    private val sessionRepository: CameraSessionRepository,
) {
    @OptIn(ExperimentalZeroShutterLag::class)
    suspend operator fun invoke(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        useFront: Boolean,
    ) {
        withContext(Dispatchers.Main.immediate) {
            val selector = if (useFront) CameraSelector.DEFAULT_FRONT_CAMERA
                           else CameraSelector.DEFAULT_BACK_CAMERA

            val preview = Preview.Builder().build().apply {
                setSurfaceProvider { req -> sessionRepository.setSurfaceRequest(req) }
            }
            val imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG)
                .build()
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.HIGHEST))
                .build()
            val videoCapture = VideoCapture.withOutput(recorder)

            val camera = providerRepository.bindToLifecycle(
                provider,
                lifecycleOwner,
                selector,
                preview,
                imageCapture,
                videoCapture,
            )
            sessionRepository.setSingleCameraBinding(camera, imageCapture, videoCapture)
        }
    }
}
