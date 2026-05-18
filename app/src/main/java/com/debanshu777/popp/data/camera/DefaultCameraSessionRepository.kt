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
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

@Singleton
class DefaultCameraSessionRepository @Inject constructor() : CameraSessionRepository {

    private val _state = MutableStateFlow(CameraSessionState())
    override val state: StateFlow<CameraSessionState> = _state.asStateFlow()

    override fun setProvider(provider: ProcessCameraProvider?) {
        _state.update { it.copy(provider = provider) }
    }

    override fun setSingleCameraBinding(
        camera: Camera?,
        imageCapture: ImageCapture?,
        videoCapture: VideoCapture<Recorder>?,
    ) {
        _state.update {
            it.copy(camera = camera, imageCapture = imageCapture, videoCapture = videoCapture)
        }
    }

    override fun setSurfaceRequest(surfaceRequest: SurfaceRequest?) {
        _state.update { it.copy(surfaceRequest = surfaceRequest) }
    }

    override fun setActiveRecording(recording: Recording?) {
        _state.update { it.copy(activeRecording = recording) }
    }

    override fun setDualSession(session: DualCameraSession?) {
        _state.update { it.copy(dualSession = session) }
    }

    override fun setDualEncoder(encoder: DualVideoEncoder?) {
        _state.update { it.copy(dualEncoder = encoder) }
    }

    override fun setDualPreviewTarget(target: DualPreviewTarget?) {
        _state.update { it.copy(dualPreviewTarget = target) }
    }

    override fun setDisplayRotationDegrees(degrees: Int) {
        _state.update { it.copy(displayRotationDegrees = degrees) }
    }

    override fun clearSession() {
        _state.update {
            // Preserve display rotation across re-binds — it's a UI-driven value, not a session one.
            CameraSessionState(displayRotationDegrees = it.displayRotationDegrees)
        }
    }
}
