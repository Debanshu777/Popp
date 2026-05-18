package com.debanshu777.popp.ui.features.camera.usecase

import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.core.CameraSelector
import com.debanshu777.popp.data.camera.CameraProviderRepository
import javax.inject.Inject

/** True iff device exposes back+front concurrent pair AND CameraX agrees it's bindable. */
class CanBindConcurrentCamerasUseCase @Inject constructor(
    private val providerRepository: CameraProviderRepository
) {
    operator fun invoke(provider: ProcessCameraProvider, isConcurrentSupported: Boolean): Boolean {
        if (!isConcurrentSupported) return false
        return providerRepository.availableConcurrentCameraInfos(provider).any { pair ->
            val facings = pair.map { it.lensFacing }
            CameraSelector.LENS_FACING_BACK in facings &&
                CameraSelector.LENS_FACING_FRONT in facings
        }
    }
}
