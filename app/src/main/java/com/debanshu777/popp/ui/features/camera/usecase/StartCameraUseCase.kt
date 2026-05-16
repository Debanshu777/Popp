package com.debanshu777.popp.ui.features.camera.usecase

import androidx.lifecycle.LifecycleOwner
import com.debanshu777.popp.data.camera.CameraProviderRepository
import com.debanshu777.popp.data.camera.CameraSessionRepository
import com.debanshu777.popp.ui.features.camera.CameraMode
import com.debanshu777.popp.ui.features.camera.dual.DualCameraSession
import javax.inject.Inject

/**
 * Top-level camera bring-up. Awaits the CameraX provider, unbinds anything stale, then
 * routes to either [BindDualCameraUseCase] (Video + dual flag + device supports concurrent)
 * or [BindSingleCameraUseCase].
 *
 * CAMERA permission is checked at activity entry via accompanist-permissions; no
 * per-call-site check needed (matches CameraX convention — its own `bindToLifecycle` is not
 * `@RequiresPermission`-annotated).
 *
 * Returns a [Result] describing which path was taken so the VM can wire its observers.
 */
class StartCameraUseCase @Inject constructor(
    private val providerRepository: CameraProviderRepository,
    private val sessionRepository: CameraSessionRepository,
    private val bindSingleCamera: BindSingleCameraUseCase,
    private val bindDualCamera: BindDualCameraUseCase,
    private val canBindConcurrentCameras: CanBindConcurrentCamerasUseCase,
    private val stopDualRecordingIfActive: StopDualRecordingIfActiveUseCase,
) {
    sealed interface Result {
        data object Single : Result
        data class Dual(val session: DualCameraSession) : Result
        data class DualUnsupported(val fallbackToSingle: Single) : Result
        data class Failed(val reason: String) : Result
    }

    suspend operator fun invoke(
        lifecycleOwner: LifecycleOwner,
        selectedMode: CameraMode,
        useFront: Boolean,
        useDualCamera: Boolean,
        isConcurrentSupported: Boolean,
        onDualPrimaryReady: (DualCameraSession) -> Unit,
    ): Result {
        return try {
            val provider = providerRepository.awaitProvider()
            sessionRepository.setProvider(provider)

            // Release any prior recording + provider bindings.
            stopDualRecordingIfActive()
            sessionRepository.setDualSession(null)
            providerRepository.unbindAll(provider)

            val wantsDual = selectedMode == CameraMode.Video && useDualCamera
            if (wantsDual && canBindConcurrentCameras(provider, isConcurrentSupported)) {
                bindDualCamera(provider, lifecycleOwner, onDualPrimaryReady)
                    .fold(
                        onSuccess = { Result.Dual(it) },
                        onFailure = {
                            // Dual bind threw — fall back to single.
                            bindSingleCamera(provider, lifecycleOwner, useFront)
                            Result.DualUnsupported(Result.Single)
                        },
                    )
            } else {
                if (wantsDual) {
                    // Caller requested dual but device doesn't support it — UI snackbar
                    // will be shown by the VM.
                    bindSingleCamera(provider, lifecycleOwner, useFront)
                    Result.DualUnsupported(Result.Single)
                } else {
                    bindSingleCamera(provider, lifecycleOwner, useFront)
                    Result.Single
                }
            }
        } catch (e: Exception) {
            Result.Failed(e.message ?: "Failed to start camera")
        }
    }
}
