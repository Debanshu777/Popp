package com.debanshu777.popp.ui.features.camera

import com.debanshu777.popp.ui.features.camera.dual.DualLayout

data class CameraUiState(
    val useFront: Boolean = false,
    val selectedMode: CameraMode = CameraMode.Photo,
    val useDualCamera: Boolean = false,
    /** Dual mode: true = back fills frame + front in PiP; false = swapped. */
    val dualBackPrimary: Boolean = true,
    /** Active composite layout in dual mode. Cycled via tap; blocked while recording. */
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
     * PiP placement in canvas-normalized coords [0,1]. (0,0)=top-left. Initial values are
     * approximate — [PipDragOverlay] re-seeds to the canonical bottom-right anchor on first
     * layout once it knows the canvas aspect.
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
