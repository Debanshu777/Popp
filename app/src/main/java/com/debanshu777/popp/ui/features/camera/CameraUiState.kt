package com.debanshu777.popp.ui.features.camera

import com.debanshu777.popp.ui.features.camera.dual.DualLayout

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
    /**
     * Active composite layout in dual mode. Cycled via tap on the GL preview area; blocked
     * while a recording is active (encoder canvas is dim-locked at record-start).
     */
    val dualLayout: DualLayout = DualLayout.PIP_RECT,
    val flashEnabled: Boolean = false,
    val currentZoom: Float = 1.0f,
    val availableZoomLevels: List<Float> = listOf(1.0f),
    val hasFlashUnit: Boolean = false,
    val isRecording: Boolean = false,
    val isCameraReady: Boolean = false,
    /** Device exposes [PackageManager.FEATURE_CAMERA_CONCURRENT] AND CameraX reports a usable concurrent pair. */
    val isConcurrentCameraSupported: Boolean = false,
    /**
     * PiP placement in canvas-normalized coords [0,1]. (0,0)=top-left, (1,1)=bottom-right.
     * Initial center values are approximate — [PipDragOverlay] re-seeds these to the canonical
     * bottom-right anchor on first layout once it knows the real canvas aspect (the rect's
     * height depends on canvas aspect, which isn't known here). UiState reflects truth from
     * frame 1 onward.
     */
    val pipNormCenterX: Float = 1f - PIP_MARGIN - PIP_DEFAULT_NORM_W / 2f,
    val pipNormCenterY: Float = 1f - PIP_MARGIN - PIP_DEFAULT_NORM_W / 2f,
    /** Width of PiP as fraction of canvas width. Height derived from fixed 9:16 aspect. */
    val pipNormW: Float = PIP_DEFAULT_NORM_W,
) {
    companion object {
        const val PIP_MIN_NORM_W = 0.20f
        const val PIP_MAX_NORM_W = 0.55f
        const val PIP_DEFAULT_NORM_W = 0.35f
        const val PIP_MARGIN = 0.03f
    }
}
