package com.debanshu777.popp.ui.features.camera.usecase

import android.content.Context
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.core.CameraSelector
import com.debanshu777.popp.data.camera.CameraProviderRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * Returns true iff the device exposes a back+front concurrent camera pair AND CameraX agrees
 * it's bindable. Pure read — no state mutation.
 */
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
