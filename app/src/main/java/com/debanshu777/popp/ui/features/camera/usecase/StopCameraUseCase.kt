package com.debanshu777.popp.ui.features.camera.usecase

import com.debanshu777.popp.data.camera.CameraProviderRepository
import com.debanshu777.popp.data.camera.CameraSessionRepository
import javax.inject.Inject

/** Tear down the active camera session. Display rotation is preserved (UI value). */
class StopCameraUseCase @Inject constructor(
    private val providerRepository: CameraProviderRepository,
    private val sessionRepository: CameraSessionRepository,
    private val stopDualRecordingIfActive: StopDualRecordingIfActiveUseCase,
) {
    operator fun invoke() {
        stopDualRecordingIfActive()
        val state = sessionRepository.state.value
        state.dualSession?.stop(state.provider)
        providerRepository.unbindAll(state.provider)
        sessionRepository.clearSession()
    }
}
