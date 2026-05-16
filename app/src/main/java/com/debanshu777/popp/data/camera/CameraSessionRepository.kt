package com.debanshu777.popp.data.camera

import androidx.camera.core.Camera
import androidx.camera.core.ImageCapture
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import com.debanshu777.popp.ui.features.camera.dual.DualCameraSession
import com.debanshu777.popp.ui.features.camera.dual.DualVideoEncoder
import kotlinx.coroutines.flow.StateFlow

/**
 * Holds live camera session state in a `StateFlow<CameraSessionState>`. Use cases mutate
 * through narrow setters; consumers observe the flow (or pull current value).
 *
 * Singleton scope — survives Compose recomposition / config change of the screen, but tied
 * to the application process.
 */
interface CameraSessionRepository {

    val state: StateFlow<CameraSessionState>

    fun setProvider(provider: ProcessCameraProvider?)

    fun setSingleCameraBinding(
        camera: Camera?,
        imageCapture: ImageCapture?,
        videoCapture: VideoCapture<Recorder>?,
    )

    fun setSurfaceRequest(surfaceRequest: SurfaceRequest?)

    fun setActiveRecording(recording: Recording?)

    fun setDualSession(session: DualCameraSession?)

    fun setDualEncoder(encoder: DualVideoEncoder?)

    fun setDualPreviewTarget(target: DualPreviewTarget?)

    fun setDisplayRotationDegrees(degrees: Int)

    /** Wipe all session handles. Called by StopCamera use case. */
    fun clearSession()
}
