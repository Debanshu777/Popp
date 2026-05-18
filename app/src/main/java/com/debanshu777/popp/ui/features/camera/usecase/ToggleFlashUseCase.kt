package com.debanshu777.popp.ui.features.camera.usecase

import com.debanshu777.popp.data.camera.CameraSessionRepository
import javax.inject.Inject

/** Toggle flash/torch on the bound primary camera. No-op if missing flash unit. */
class ToggleFlashUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
) {
    operator fun invoke(enable: Boolean) {
        sessionRepository.state.value.camera?.cameraControl?.enableTorch(enable)
    }
}
