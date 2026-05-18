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

data class DualPreviewTarget(
    val surface: Surface,
    val width: Int,
    val height: Int,
)
