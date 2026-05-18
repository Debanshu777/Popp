package com.debanshu777.popp.ui.features.camera.usecase

import com.debanshu777.popp.data.camera.CameraSessionRepository
import javax.inject.Inject

/**
 * Push display rotation (degrees) into the session repo AND the live dual session (so
 * `Preview.targetRotation` updates → SurfaceTexture transform rotates).
 */
class SetDisplayRotationUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
) {
    operator fun invoke(degrees: Int) {
        sessionRepository.setDisplayRotationDegrees(degrees)
        sessionRepository.state.value.dualSession?.setDisplayRotationDegrees(degrees)
    }
}
