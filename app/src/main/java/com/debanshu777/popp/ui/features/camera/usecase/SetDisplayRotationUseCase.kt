package com.debanshu777.popp.ui.features.camera.usecase

import com.debanshu777.popp.data.camera.CameraSessionRepository
import javax.inject.Inject

/**
 * Push the current display rotation (degrees) into both the session repository (so other use
 * cases / capture flows can read it without a separate channel) and the live dual session
 * (so CameraX `Preview.targetRotation` updates → SurfaceTexture transform rotates).
 *
 * Runs synchronously; both setters are non-blocking flow writes.
 */
class SetDisplayRotationUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
) {
    operator fun invoke(degrees: Int) {
        sessionRepository.setDisplayRotationDegrees(degrees)
        sessionRepository.state.value.dualSession?.setDisplayRotationDegrees(degrees)
    }
}
