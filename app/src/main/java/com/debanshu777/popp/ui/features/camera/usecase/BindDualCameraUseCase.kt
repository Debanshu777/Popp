package com.debanshu777.popp.ui.features.camera.usecase

import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner
import com.debanshu777.popp.data.camera.CameraSessionRepository
import com.debanshu777.popp.data.camera.DualPreviewTarget
import com.debanshu777.popp.ui.features.camera.dual.DualCameraSession
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Suspend until a Compose-owned [DualPreviewTarget] arrives in the session repo, then build
 * and start a [DualCameraSession]. Bind runs on `Main.immediate` (CameraX requirement).
 * The `onPrimaryReady` callback fires once the GL renderer has a real primary CameraInfo.
 */
class BindDualCameraUseCase @Inject constructor(
    private val sessionRepository: CameraSessionRepository,
) {
    suspend operator fun invoke(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        onPrimaryReady: (DualCameraSession) -> Unit,
    ): Result<DualCameraSession> = runCatching {
        val target: DualPreviewTarget = sessionRepository.state
            .map { it.dualPreviewTarget }
            .filterNotNull()
            .first()

        withContext(Dispatchers.Main.immediate) {
            val session = DualCameraSession()
            sessionRepository.setDualSession(session)
            // Push cached display rotation BEFORE start so first frames are upright.
            session.setDisplayRotationDegrees(sessionRepository.state.value.displayRotationDegrees)
            session.start(
                provider = provider,
                lifecycleOwner = lifecycleOwner,
                outputSurface = target.surface,
                width = target.width,
                height = target.height,
                onPrimaryChanged = { onPrimaryReady(session) },
            )
            // Dual path doesn't bind ImageCapture/VideoCapture — null them so any single-cam
            // photo/record attempt fails fast.
            sessionRepository.setSingleCameraBinding(
                camera = null,
                imageCapture = null,
                videoCapture = null,
            )
            session
        }
    }
}
