package com.debanshu777.popp.ui.features.camera.usecase

import com.debanshu777.popp.data.camera.CameraSessionRepository
import javax.inject.Inject

/** Stop any in-flight dual recording. Called when leaving Video mode. */
class StopDualRecordingIfActiveUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
) {
    operator fun invoke() {
        sessionRepository.state.value.dualEncoder?.let { encoder ->
            try {
                encoder.stop()
            } catch (_: Exception) {
                // Best-effort; encoder may already be torn down.
            }
        }
        sessionRepository.setDualEncoder(null)
    }
}
