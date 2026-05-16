package com.debanshu777.popp.ui.features.camera.usecase

import com.debanshu777.popp.data.camera.CameraSessionRepository
import javax.inject.Inject

/**
 * Cycle through the preset zoom levels in [availableZoomLevels]. Picks the next level after
 * the current zoom value; wraps back to the first when the last is reached. No-op if the
 * camera is missing or zoom levels are empty.
 */
class CycleZoomUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
) {
    operator fun invoke(availableZoomLevels: List<Float>, currentZoom: Float) {
        val cam = sessionRepository.state.value.camera ?: return
        if (availableZoomLevels.isEmpty()) return

        val currentIndex = availableZoomLevels.indexOfFirst {
            kotlin.math.abs(it - currentZoom) < 0.01f
        }
        val nextIndex = if (currentIndex >= 0 && currentIndex < availableZoomLevels.size - 1) {
            currentIndex + 1
        } else {
            0
        }
        cam.cameraControl.setZoomRatio(availableZoomLevels[nextIndex])
    }
}
