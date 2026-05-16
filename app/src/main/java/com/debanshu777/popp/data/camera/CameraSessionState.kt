package com.debanshu777.popp.data.camera

import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.ImageCapture
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import com.debanshu777.popp.ui.features.camera.dual.DualCameraSession
import com.debanshu777.popp.ui.features.camera.dual.DualVideoEncoder

/**
 * Snapshot of all live camera hardware/session handles. Held by [CameraSessionRepository] as
 * a `MutableStateFlow`. Use cases mutate it; the ViewModel only collects derived UI fields.
 *
 * `provider`/`camera`/etc. are nullable because they exist only between camera bind and
 * unbind. `displayRotationDegrees` carries the last value pushed from Compose so use cases
 * (CapturePhoto, StartRecording) can read it without a separate channel.
 */
data class CameraSessionState(
    val provider: ProcessCameraProvider? = null,
    val camera: Camera? = null,
    val imageCapture: ImageCapture? = null,
    val videoCapture: VideoCapture<Recorder>? = null,
    val surfaceRequest: SurfaceRequest? = null,
    val activeRecording: Recording? = null,
    val dualSession: DualCameraSession? = null,
    val dualEncoder: DualVideoEncoder? = null,
    val dualPreviewTarget: DualPreviewTarget? = null,
    val displayRotationDegrees: Int = 0,
)

/** The Compose-owned SurfaceView Surface backing dual-mode GL output. */
data class DualPreviewTarget(
    val surface: Surface,
    val width: Int,
    val height: Int,
)
