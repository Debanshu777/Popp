package com.debanshu777.popp.ui.features.camera.dual

import android.Manifest
import android.annotation.SuppressLint
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner
import com.debanshu777.popp.data.media.MediaStoreGateway
import kotlinx.coroutines.CoroutineDispatcher

private const val TAG = "DualCameraSession"

/**
 * Owns the GL composite renderer + two CameraX `Preview` use cases (one per facing). Unlike
 * the legacy `ConcurrentCamera` + `CompositionSettings` path, we use TWO separate Previews
 * (each driving its own SurfaceTexture) and let [DualCameraRenderer] composite in GLES.
 * Live primary/PiP swap is a `Volatile` flip in the renderer — no rebind, no encoder reset.
 *
 * We still bind via `ConcurrentCamera.bindToLifecycle(listOf(configs))` even though we don't
 * want CameraX's compositor: calling `provider.bindToLifecycle(...)` twice against the same
 * `LifecycleOwner` throws `IllegalArgumentException: Multiple LifecycleCameras ...`. The
 * `ConcurrentCamera` API registers BOTH cameras as one lifecycle bind, sidestepping that.
 */
class DualCameraSession {

    private val renderer = DualCameraRenderer()
    private var backCamera: Camera? = null
    private var frontCamera: Camera? = null

    private var backPreview: Preview? = null
    private var frontPreview: Preview? = null

    @Volatile
    private var displayRotationDegrees: Int = 0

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

        // Pin resolution deterministically. Without this, CameraX picks the device default
        // (often 4:3 or different sizes per camera) and the renderer's aspect-correction math
        // runs on stale assumptions → visible stretch.
        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(TARGET_WIDTH, TARGET_HEIGHT),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        // setTargetRotation tells CameraX to rotate the buffer to display-upright before
        // handing it to the SurfaceTexture; SurfaceTexture.getTransformMatrix() then contains
        // the right rotation so the GL renderer doesn't add any of its own. Without this the
        // ST transform is sensor-native and the composite renders sideways.
        val targetRotation = degreesToSurfaceRotation(displayRotationDegrees)
        val backPreview = Preview.Builder()
            .setResolutionSelector(selector)
            .setTargetRotation(targetRotation)
            .build()
            .apply {
                setSurfaceProvider { req ->
                    val res = req.resolution
                    renderer.setBufferSize(CameraFacing.BACK, res.width, res.height)
                    val surface = Surface(backST)
                    req.provideSurface(
                        surface,
                        java.util.concurrent.Executors.newSingleThreadExecutor()
                    ) {
                        surface.release()
                    }
                }
            }
        val frontPreview = Preview.Builder()
            .setResolutionSelector(selector)
            .setTargetRotation(targetRotation)
            .build()
            .apply {
                setSurfaceProvider { req ->
                    val res = req.resolution
                    renderer.setBufferSize(CameraFacing.FRONT, res.width, res.height)
                    val surface = Surface(frontST)
                    req.provideSurface(
                        surface,
                        java.util.concurrent.Executors.newSingleThreadExecutor()
                    ) {
                        surface.release()
                    }
                }
            }
        this.backPreview = backPreview
        this.frontPreview = frontPreview

        val backUseCases = UseCaseGroup.Builder().addUseCase(backPreview).build()
        val frontUseCases = UseCaseGroup.Builder().addUseCase(frontPreview).build()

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
            // Sensor orientation differs per camera (back typically 90°, front 270°).
            backCamera?.cameraInfo?.sensorRotationDegrees?.let {
                renderer.setSensorRotation(CameraFacing.BACK, it)
            }
            frontCamera?.cameraInfo?.sensorRotationDegrees?.let {
                renderer.setSensorRotation(CameraFacing.FRONT, it)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Concurrent bind failed", e)
            throw e
        }
    }

    fun setBackPrimary(backPrimary: Boolean) {
        renderer.backPrimary = backPrimary
    }

    /**
     * Switch composite layout. Caller MUST block this while recording — geometry change
     * mid-stream would distort the MP4 (encoder dims are dim-locked at record-start).
     */
    fun setLayout(layout: DualLayout) {
        renderer.layout = layout
    }

    /**
     * Update PiP placement. Normalized [0,1] canvas coords (top-left origin); [normW] is
     * fraction of canvas width. Renderer clamps both center and width. Mid-record drag
     * lands seamlessly in the MP4 — same draw fields drive both targets.
     */
    fun setPipPlacement(normCenterX: Float, normCenterY: Float, normW: Float) {
        renderer.pipNormCenterX = normCenterX
        renderer.pipNormCenterY = normCenterY
        renderer.pipNormW = normW
    }

    /**
     * Push display rotation (degrees 0/90/180/270) into each [Preview]'s `targetRotation` so
     * CameraX rotates the buffer to display-upright before delivery. The renderer no longer
     * rotates UVs locally — see [DualCameraRenderer.buildTexMatrix].
     */
    fun setDisplayRotationDegrees(degrees: Int) {
        displayRotationDegrees = degrees
        renderer.displayRotationDegrees = degrees
        val surfaceRotation = degreesToSurfaceRotation(degrees)
        backPreview?.targetRotation = surfaceRotation
        frontPreview?.targetRotation = surfaceRotation
    }

    private fun degreesToSurfaceRotation(degrees: Int): Int = when (degrees) {
        0 -> Surface.ROTATION_0
        90 -> Surface.ROTATION_90
        180 -> Surface.ROTATION_180
        270 -> Surface.ROTATION_270
        else -> Surface.ROTATION_0
    }

    fun onSurfaceSizeChanged(width: Int, height: Int) {
        renderer.onSurfaceSizeChanged(width, height)
    }

    /**
     * Hand the renderer a (possibly new) Android Surface backing the SurfaceView. Renderer
     * detects identity change and re-creates its eglSurface; otherwise just updates viewport.
     */
    fun onPreviewSurface(surface: Surface, width: Int, height: Int) {
        renderer.onPreviewSurface(surface, width, height)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun startRecording(
        mediaStore: MediaStoreGateway,
        orientationDegrees: Int,
        ioDispatcher: CoroutineDispatcher,
        onFinished: (Uri?) -> Unit
    ): DualVideoEncoder? {
        // Match encoder pixel aspect to current viewport pixel aspect so the saved MP4
        // matches preview. H264 dims must be even (most encoders prefer multiples of 16).
        val (encW, encH) = computeEncoderDims(
            renderer.viewportPixelWidth,
            renderer.viewportPixelHeight
        )
        val encoder = DualVideoEncoder(
            mediaStore = mediaStore,
            orientationDegrees = orientationDegrees,
            videoWidth = encW,
            videoHeight = encH,
            ioDispatcher = ioDispatcher,
        )
        encoder.onFinished = onFinished
        if (!encoder.start()) return null
        val surface = encoder.inputSurface ?: return run {
            encoder.stop()
            null
        }
        renderer.setEncoderSurface(surface, encW, encH)
        return encoder
    }

    /**
     * Encoder dims with the SAME aspect as the live viewport, longer edge ≤ [TARGET_LONG_EDGE].
     * Both dims rounded DOWN to a multiple of 16 — arbitrary widths fail MediaCodec.configure()
     * on some Adreno/Mali chipsets.
     */
    private fun computeEncoderDims(viewW: Int, viewH: Int): Pair<Int, Int> {
        if (viewW <= 0 || viewH <= 0) return TARGET_LONG_EDGE_PORTRAIT to TARGET_LONG_EDGE
        val aspect = viewW.toFloat() / viewH.toFloat()
        val (w, h) = if (viewW >= viewH) {
            TARGET_LONG_EDGE to (TARGET_LONG_EDGE / aspect).toInt()
        } else {
            (TARGET_LONG_EDGE * aspect).toInt() to TARGET_LONG_EDGE
        }
        return floorToMultiple(w, 16) to floorToMultiple(h, 16)
    }

    private fun floorToMultiple(value: Int, multiple: Int): Int =
        (value / multiple) * multiple

    fun stopRecording(encoder: DualVideoEncoder) {
        renderer.setEncoderSurface(null, 0, 0)
        encoder.stop()
    }

    fun stop(provider: ProcessCameraProvider?) {
        provider?.unbindAll()
        backCamera = null
        frontCamera = null
        backPreview = null
        frontPreview = null
        renderer.release()
    }

    private fun runOnMain(block: () -> Unit) {
        android.os.Handler(Looper.getMainLooper()).post(block)
    }

    companion object {
        private const val TARGET_WIDTH = 1280
        private const val TARGET_HEIGHT = 720

        /**
         * Encoder long-edge cap. Real encoder dims are computed at record-start to match the
         * live viewport aspect; this caps the bitrate budget across phone screen aspects.
         */
        private const val TARGET_LONG_EDGE = 1280
        private const val TARGET_LONG_EDGE_PORTRAIT = 720
    }
}
