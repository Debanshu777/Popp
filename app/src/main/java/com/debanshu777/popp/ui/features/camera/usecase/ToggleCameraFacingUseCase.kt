package com.debanshu777.popp.ui.features.camera.usecase

import com.debanshu777.popp.data.camera.CameraSessionRepository
import javax.inject.Inject

/**
 * Dual mode: live primary/PiP swap (`session.setBackPrimary`). Single mode: returns the new
 * `useFront` value so the VM can flip its UI state (which triggers re-bind via
 * `LifecycleStartEffect` keying on `useFront`).
 *
 * Sealed result lets the VM tell which path was taken without re-checking state.
 */
class ToggleCameraFacingUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
) {
    sealed interface Result {
        /** Dual mode swap — UI state's `dualBackPrimary` should be set to [newBackPrimary]. */
        data class DualSwap(val newBackPrimary: Boolean) : Result

        /** Single mode flip — UI state's `useFront` should be toggled. */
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
            // Update the camera handle to the new primary so flash/zoom observers attach
            // to the right camera in the VM.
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
