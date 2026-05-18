package com.debanshu777.popp.ui.features.camera.usecase

import com.debanshu777.popp.data.camera.CameraSessionRepository
import javax.inject.Inject

/**
 * Dual mode: live primary/PiP swap (`session.setBackPrimary`). Single mode: returns the new
 * `useFront` so the VM flips its UI state (triggering re-bind via the
 * `LifecycleStartEffect` key).
 */
class ToggleCameraFacingUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
) {
    sealed interface Result {
        data class DualSwap(val newBackPrimary: Boolean) : Result
        data object SingleFlip : Result
    }

    operator fun invoke(
        useDualCamera: Boolean,
        currentDualBackPrimary: Boolean,
    ): Result {
        val session = sessionRepository.state.value.dualSession
        return if (useDualCamera && session != null) {
            val newPrimary = !currentDualBackPrimary
            session.setBackPrimary(newPrimary)
            // Update camera handle to the new primary so flash/zoom observers attach to it.
            sessionRepository.setSingleCameraBinding(
                camera = session.primaryCamera,
                imageCapture = sessionRepository.state.value.imageCapture,
                videoCapture = sessionRepository.state.value.videoCapture,
            )
            Result.DualSwap(newPrimary)
        } else {
            Result.SingleFlip
        }
    }
}
