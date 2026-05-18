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

/** Singleton-scoped live camera session state. Use cases mutate via setters; consumers observe [state]. */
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

    fun clearSession()
}
