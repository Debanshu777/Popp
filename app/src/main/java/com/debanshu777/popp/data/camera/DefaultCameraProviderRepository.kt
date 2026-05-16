package com.debanshu777.popp.data.camera

import android.content.Context
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.lifecycle.LifecycleOwner
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DefaultCameraProviderRepository @Inject constructor() : CameraProviderRepository {

    override suspend fun awaitProvider(context: Context): ProcessCameraProvider =
        ProcessCameraProvider.awaitInstance(context)

    override fun availableConcurrentCameraInfos(
        provider: ProcessCameraProvider
    ): List<List<CameraInfo>> = provider.availableConcurrentCameraInfos

    override fun bindToLifecycle(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        selector: CameraSelector,
        vararg useCases: UseCase
    ): androidx.camera.core.Camera =
        provider.bindToLifecycle(lifecycleOwner, selector, *useCases)

    override fun bindConcurrent(
        provider: ProcessCameraProvider,
        configs: List<ConcurrentCamera.SingleCameraConfig>
    ): ConcurrentCamera = provider.bindToLifecycle(configs)

    override fun unbindAll(provider: ProcessCameraProvider?) {
        provider?.unbindAll()
    }
}
