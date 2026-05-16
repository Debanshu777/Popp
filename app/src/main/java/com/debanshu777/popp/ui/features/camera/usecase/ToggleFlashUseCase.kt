package com.debanshu777.popp.ui.features.camera.usecase

import com.debanshu777.popp.data.camera.CameraSessionRepository
import javax.inject.Inject

/**
 * Toggle flash/torch on the currently-bound primary camera. No-op if the camera is missing
 * or has no flash unit (camera-control silently ignores).
 *
 * Runs synchronously on the calling thread; `enableTorch` is non-blocking (returns a
 * ListenableFuture we don't care about).
 */
class ToggleFlashUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
) {
    operator fun invoke(enable: Boolean) {
        sessionRepository.state.value.camera?.cameraControl?.enableTorch(enable)
    }
}
