package com.debanshu777.popp.data.camera

import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner

/**
 * Thin wrapper around CameraX's `ProcessCameraProvider` singleton so use cases / tests can
 * depend on an interface instead of the static `awaitInstance(...)` call. All methods are
 * pass-throughs to the underlying provider; the provider is fetched lazily on first use and
 * cached for the process lifetime.
 *
 * Implementations hold an `@ApplicationContext` internally so callers don't have to thread
 * it through.
 */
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
