package com.debanshu777.popp.data.camera

import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner

/** Interface seam over `ProcessCameraProvider` so use cases / tests bypass the static `awaitInstance` call. */
interface CameraProviderRepository {

    suspend fun awaitProvider(): ProcessCameraProvider

    fun availableConcurrentCameraInfos(provider: ProcessCameraProvider): List<List<CameraInfo>>

    fun bindToLifecycle(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        selector: CameraSelector,
        vararg useCases: UseCase
    ): androidx.camera.core.Camera

    fun bindConcurrent(
        provider: ProcessCameraProvider,
        configs: List<ConcurrentCamera.SingleCameraConfig>
    ): ConcurrentCamera

    fun unbindAll(provider: ProcessCameraProvider?)
}
