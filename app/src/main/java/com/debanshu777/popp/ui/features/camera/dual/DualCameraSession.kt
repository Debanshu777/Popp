package com.debanshu777.popp.ui.features.camera.dual

import android.annotation.SuppressLint
import android.util.Log
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner

private const val TAG = "DualCameraSession"

/**
 * Owns the GL composite renderer + two CameraX Preview use cases (one per facing).
 *
 * Differences vs the legacy `ConcurrentCamera` path:
 *  - Two **independent** `bindToLifecycle` calls instead of `ConcurrentCamera.SingleCameraConfig` ×2.
 *    Both succeed only if device supports `FEATURE_CAMERA_CONCURRENT` (caller must gate).
 *  - Composition lives in [DualCameraRenderer] (GLES) instead of `CompositionSettings`.
 *  - Live primary/PiP swap is a [Volatile] Boolean flip — no rebind, no encoder reset.
 *
 * Phase 1 wires preview-only. Phase 2 will add encoder eglSurface for recording.
 */
class DualCameraSession {

    private val renderer = DualCameraRenderer()
    private var backCamera: Camera? = null
    private var frontCamera: Camera? = null

    /**
     * Whichever camera is currently the primary (filling the frame). Used by ViewModel for
     * flash/zoom observers. Updated on swap.
     */
    val primaryCameraInfo: CameraInfo?
        get() = if (renderer.backPrimary) backCamera?.cameraInfo else frontCamera?.cameraInfo

    val primaryCamera: Camera?
        get() = if (renderer.backPrimary) backCamera else frontCamera

    /**
     * @param outputSurface the SurfaceView's Surface (preview destination).
     * @param width / height the SurfaceView's pixel size.
     * @param onPrimaryChanged invoked after a swap so caller can re-attach flash/zoom observers.
     */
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
            // Renderer is ready (on its render thread); now wire camera previews on main.
            // CameraX Preview.surfaceProvider must be set on the main thread.
            outputSurface.let { _ ->
                runOnMain {
                    bindCameras(provider, lifecycleOwner)
                    onPrimaryChanged()
                }
            }
        }
    }

    private fun bindCameras(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner
    ) {
        val backST = renderer.surfaceTextureFor(CameraFacing.BACK) ?: return
        val frontST = renderer.surfaceTextureFor(CameraFacing.FRONT) ?: return

        // Pin a reasonable preview size so both cameras feed comparable resolution into the
        // composite. SurfaceTexture.setDefaultBufferSize tells the producer side what size to
        // generate.
        backST.setDefaultBufferSize(PREVIEW_WIDTH, PREVIEW_HEIGHT)
        frontST.setDefaultBufferSize(PREVIEW_WIDTH, PREVIEW_HEIGHT)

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

        try {
            backCamera = provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                backPreview
            )
            frontCamera = provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_FRONT_CAMERA,
                frontPreview
            )
        } catch (e: Exception) {
            Log.e(TAG, "Concurrent bind failed", e)
            throw e
        }
    }

    /**
     * Live swap of primary/PiP. No rebind, no encoder reset. Caller should re-attach
     * flash/zoom observers via [primaryCameraInfo] after this returns.
     */
    fun setBackPrimary(backPrimary: Boolean) {
        renderer.backPrimary = backPrimary
    }

    fun isBackPrimary(): Boolean = renderer.backPrimary

    fun onSurfaceSizeChanged(width: Int, height: Int) {
        renderer.onSurfaceSizeChanged(width, height)
    }

    /**
     * Start recording. Creates a [DualVideoEncoder], hands its input Surface to the renderer
     * as a 2nd eglSurface; from this point each composite frame is also rendered to the
     * encoder. Live primary/PiP swap (which is just a renderer flag flip) lands in the saved
     * MP4 with no rebind, no encoder reset.
     *
     * @return the active encoder, or null on failure.
     */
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
