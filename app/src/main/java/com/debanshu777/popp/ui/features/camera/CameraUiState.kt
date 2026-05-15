package com.debanshu777.popp.ui.features.camera

/**
 * Single source of truth for camera UI. Keeps CameraX hardware handles
 * (Camera, ImageCapture, VideoCapture, SurfaceRequest, Recording) out of UI state —
 * those live as private fields on the ViewModel.
 */
data class CameraUiState(
    val useFront: Boolean = false,
    val selectedMode: CameraMode = CameraMode.Photo,
    /** User-driven dual-camera toggle. Only meaningful when [selectedMode] == [CameraMode.Video]. */
    val useDualCamera: Boolean = false,
    /** When dual is active: true = back fills frame + front in PiP; false = swapped. */
    val dualBackPrimary: Boolean = true,
    val flashEnabled: Boolean = false,
    val currentZoom: Float = 1.0f,
    val availableZoomLevels: List<Float> = listOf(1.0f),
    val hasFlashUnit: Boolean = false,
    val isRecording: Boolean = false,
    val isCameraReady: Boolean = false,
    /** Device exposes [PackageManager.FEATURE_CAMERA_CONCURRENT] AND CameraX reports a usable concurrent pair. */
    val isConcurrentCameraSupported: Boolean = false,
)
