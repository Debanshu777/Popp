package com.debanshu777.popp.ui.features.camera.dual

import android.annotation.SuppressLint
import android.util.Log
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner

private const val TAG = "DualCameraSession"

/**
 * Owns the GL composite renderer + two CameraX Preview use cases (one per facing).
 *
 * Differences vs the legacy `ConcurrentCamera` + `CompositionSettings` path:
 *  - Two **separate** `Preview` use cases (one per `SingleCameraConfig`) — NOT a shared one
 *    with `CompositionSettings`. Each Preview drives its own SurfaceTexture (back vs front).
 *  - CameraX-level composition (`CompositionSettings`) is omitted entirely; composition is
 *    performed by [DualCameraRenderer] in GLES.
 *  - Live primary/PiP swap is a `Volatile` Boolean flip in the renderer — no rebind, no
 *    encoder reset.
 *
 * Why we still use `ConcurrentCamera.bindToLifecycle(listOf(configs))` even though we
 * don't want CameraX's compositor: calling `provider.bindToLifecycle(...)` twice against
 * the same `LifecycleOwner` throws `IllegalArgumentException: Multiple LifecycleCameras
 * with use cases are registered to the same LifecycleOwner`. The `ConcurrentCamera` API
 * registers BOTH cameras as a single lifecycle bind, sidestepping that check.
 */
class DualCameraSession {

    private val renderer = DualCameraRenderer()
    private var backCamera: Camera? = null
    private var frontCamera: Camera? = null

    val primaryCameraInfo: CameraInfo?
        get() = if (renderer.backPrimary) backCamera?.cameraInfo else frontCamera?.cameraInfo

    val primaryCamera: Camera?
        get() = if (renderer.backPrimary) backCamera else frontCamera

    @SuppressLint("MissingPermission")
    fun start(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        outputSurface: Surface,
        width: Int,
        height: Int,
        onPrimaryChanged: () -> Unit
    ) {
        renderer.init(outputSurface, width, height) {
            runOnMain {
                bindCameras(provider, lifecycleOwner)
                onPrimaryChanged()
            }
        }
    }

    private fun bindCameras(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner
    ) {
        val backST = renderer.surfaceTextureFor(CameraFacing.BACK) ?: return
        val frontST = renderer.surfaceTextureFor(CameraFacing.FRONT) ?: return

        backST.setDefaultBufferSize(PREVIEW_WIDTH, PREVIEW_HEIGHT)
        frontST.setDefaultBufferSize(PREVIEW_WIDTH, PREVIEW_HEIGHT)

        // One Preview per facing — each writes into its own SurfaceTexture. Wrapped in its
        // own UseCaseGroup because ConcurrentCamera.SingleCameraConfig requires a UseCaseGroup.
        val backPreview = Preview.Builder().build().apply {
            setSurfaceProvider { req ->
                val surface = Surface(backST)
                req.provideSurface(surface, java.util.concurrent.Executors.newSingleThreadExecutor()) {
                    surface.release()
                }
            }
        }
        val frontPreview = Preview.Builder().build().apply {
            setSurfaceProvider { req ->
                val surface = Surface(frontST)
                req.provideSurface(surface, java.util.concurrent.Executors.newSingleThreadExecutor()) {
                    surface.release()
                }
            }
        }

        val backUseCases = UseCaseGroup.Builder().addUseCase(backPreview).build()
        val frontUseCases = UseCaseGroup.Builder().addUseCase(frontPreview).build()

        // No CompositionSettings — we don't want CameraX to composite. Each SingleCameraConfig
        // carries only its own Preview, so each camera writes only to its own SurfaceTexture.
        val backConfig = ConcurrentCamera.SingleCameraConfig(
            CameraSelector.DEFAULT_BACK_CAMERA,
            backUseCases,
            lifecycleOwner
        )
        val frontConfig = ConcurrentCamera.SingleCameraConfig(
            CameraSelector.DEFAULT_FRONT_CAMERA,
            frontUseCases,
            lifecycleOwner
        )

        try {
            val concurrent = provider.bindToLifecycle(listOf(backConfig, frontConfig))
            backCamera = concurrent.cameras.firstOrNull {
                it.cameraInfo.lensFacing == CameraSelector.LENS_FACING_BACK
            }
            frontCamera = concurrent.cameras.firstOrNull {
                it.cameraInfo.lensFacing == CameraSelector.LENS_FACING_FRONT
            }
        } catch (e: Exception) {
            Log.e(TAG, "Concurrent bind failed", e)
            throw e
        }
    }

    fun setBackPrimary(backPrimary: Boolean) {
        renderer.backPrimary = backPrimary
    }

    fun isBackPrimary(): Boolean = renderer.backPrimary

    /**
     * Display rotation in degrees (0/90/180/270). Camera sensors are landscape natively;
     * pass the device rotation so the renderer rotates the preview UV coords to upright.
     * Encoder output stays sensor-native landscape — orientationHint on the muxer rotates
     * on playback.
     */
    fun setDisplayRotationDegrees(degrees: Int) {
        renderer.displayRotationDegrees = degrees
    }

    fun onSurfaceSizeChanged(width: Int, height: Int) {
        renderer.onSurfaceSizeChanged(width, height)
    }

    fun startRecording(
        contentResolver: android.content.ContentResolver,
        orientationDegrees: Int,
        onFinished: (android.net.Uri?) -> Unit
    ): DualVideoEncoder? {
        val encoder = DualVideoEncoder(contentResolver, orientationDegrees)
        encoder.onFinished = onFinished
        if (!encoder.start()) return null
        val surface = encoder.inputSurface ?: return run {
            encoder.stop()
            null
        }
        renderer.setEncoderSurface(surface, ENCODER_WIDTH, ENCODER_HEIGHT)
        return encoder
    }

    fun stopRecording(encoder: DualVideoEncoder) {
        renderer.setEncoderSurface(null, 0, 0)
        encoder.stop()
    }

    fun stop(provider: ProcessCameraProvider?) {
        provider?.unbindAll()
        backCamera = null
        frontCamera = null
        renderer.release()
    }

    private fun runOnMain(block: () -> Unit) {
        android.os.Handler(android.os.Looper.getMainLooper()).post(block)
    }

    companion object {
        private const val PREVIEW_WIDTH = 1280
        private const val PREVIEW_HEIGHT = 720
        private const val ENCODER_WIDTH = 1280
        private const val ENCODER_HEIGHT = 720
    }
}
