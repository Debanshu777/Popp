package com.debanshu777.popp.ui.features.camera

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.annotation.RequiresPermission
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.TorchState
import androidx.camera.core.ZoomState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.debanshu777.popp.data.media.MediaConstants
import com.debanshu777.popp.ui.features.camera.dual.DualCameraSession
import com.debanshu777.popp.ui.features.camera.dual.DualVideoEncoder
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "CameraViewModel"
private val PRESET_ZOOM_LEVELS = listOf(0.5f, 1.0f, 1.5f, 2.0f, 3.0f, 4.0f, 5.0f)

@OptIn(ExperimentalZeroShutterLag::class)
@HiltViewModel
class CameraViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        CameraUiState(
            isConcurrentCameraSupported = context.packageManager
                .hasSystemFeature(PackageManager.FEATURE_CAMERA_CONCURRENT)
        )
    )
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    /** Primary preview surface. In Dual mode CameraX composites both cameras into this surface. */
    private val _surfaceRequest = MutableStateFlow<SurfaceRequest?>(null)
    val surfaceRequest: StateFlow<SurfaceRequest?> = _surfaceRequest.asStateFlow()

    private val _activeRecording = MutableStateFlow<Recording?>(null)
    val activeRecording: StateFlow<Recording?> = _activeRecording.asStateFlow()

    private val _snackbarMessage = Channel<String>(Channel.CONFLATED)
    val snackbarMessage = _snackbarMessage.receiveAsFlow()

    /**
     * Holder for the dual-mode preview SurfaceView's Surface. Compose pushes here when the
     * SurfaceView surfaceChanged fires; ViewModel observes and triggers GL bind.
     */
    private data class DualPreviewTarget(val surface: Surface, val width: Int, val height: Int)
    private val _dualPreviewTarget = MutableStateFlow<DualPreviewTarget?>(null)

    fun onDualPreviewSurfaceReady(surface: Surface, width: Int, height: Int) {
        _dualPreviewTarget.value = DualPreviewTarget(surface, width, height)
    }

    fun onDualPreviewSurfaceChanged(width: Int, height: Int) {
        dualSession?.onSurfaceSizeChanged(width, height)
    }

    fun onDualPreviewSurfaceDestroyed() {
        _dualPreviewTarget.value = null
    }

    // Hardware handles — kept private; not UI state.
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraJob: Job? = null
    private var dualSession: DualCameraSession? = null
    private var dualEncoder: DualVideoEncoder? = null

    private val torchObserver = Observer<Int> { torchState ->
        _uiState.update { it.copy(flashEnabled = torchState == TorchState.ON) }
    }
    private val zoomObserver = Observer<ZoomState> { zoomState ->
        _uiState.update { it.copy(currentZoom = zoomState.zoomRatio) }
    }
    private var observedCameraInfo: CameraInfo? = null

    private val singleSelector: CameraSelector
        get() = if (_uiState.value.useFront) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }

    fun startCamera(lifecycleOwner: LifecycleOwner) {
        // Serialize against any prior in-flight start to avoid duplicate bindings.
        val previous = cameraJob
        cameraJob = viewModelScope.launch {
            previous?.cancelAndJoin()
            try {
                val provider = ProcessCameraProvider.awaitInstance(context)
                cameraProvider = provider
                provider.unbindAll()
                releaseDualSession()

                val state = _uiState.value
                val wantsDual = state.selectedMode == CameraMode.Video && state.useDualCamera
                if (wantsDual && canBindConcurrentCameras(provider)) {
                    bindDualGl(provider, lifecycleOwner)
                } else {
                    if (wantsDual) {
                        _snackbarMessage.trySend("Dual camera not supported on this device")
                    }
                    bindSingle(provider, lifecycleOwner)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start camera", e)
                clearCameraHandles()
                _snackbarMessage.trySend("Failed to start camera")
            }
        }
    }

    /**
     * Dual mode: wait for the SurfaceView to deliver its Surface, then init GL renderer +
     * bind back/front Preview use cases as **two independent** bindToLifecycle calls (no
     * ConcurrentCamera). Composition is handled in our [DualCameraSession]'s GL pipeline.
     */
    private suspend fun bindDualGl(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner
    ) {
        val target = _dualPreviewTarget.value
            ?: run {
                // Wait once for first surface arrival. Compose will populate after first frame.
                _dualPreviewTarget
                    .filterNotNull()
                    .first()
            }
        val session = DualCameraSession()
        dualSession = session
        try {
            // Camera sensors are mounted landscape; rotate UV by display→sensor delta so
            // portrait preview shows upright frames. For a portrait device (ROTATION_0) and
            // a back-cam mounted at 90° sensor orientation, that's a 90° rotation.
            session.setDisplayRotationDegrees(displayRotationToSensorDeltaDegrees())
            session.start(
                provider = provider,
                lifecycleOwner = lifecycleOwner,
                outputSurface = target.surface,
                width = target.width,
                height = target.height,
                onPrimaryChanged = {
                    val info = session.primaryCameraInfo
                    if (info != null) {
                        camera = session.primaryCamera
                        attachCameraInfoObservers(info)
                    }
                }
            )
            // ImageCapture/VideoCapture not bound in this phase. Recording dual = no-op snackbar.
            imageCapture = null
            videoCapture = null
        } catch (e: Exception) {
            Log.e(TAG, "Dual GL bind failed, falling back", e)
            _snackbarMessage.trySend("Dual camera failed; using single")
            session.stop(provider)
            dualSession = null
            bindSingle(provider, lifecycleOwner)
        }
    }

    /**
     * Returns degrees the camera buffer must be rotated to appear upright on the device.
     * For a back camera mounted at 90° sensor orientation on a portrait device:
     *   ROTATION_0   → 90  (rotate camera 90° CW to make landscape buffer portrait)
     *   ROTATION_90  → 0   (device landscape matches sensor)
     *   ROTATION_180 → 270
     *   ROTATION_270 → 180
     */
    private fun displayRotationToSensorDeltaDegrees(): Int {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_0 -> 90
            Surface.ROTATION_90 -> 0
            Surface.ROTATION_180 -> 270
            Surface.ROTATION_270 -> 180
            else -> 90
        }
    }

    private fun canBindConcurrentCameras(provider: ProcessCameraProvider): Boolean {
        if (!_uiState.value.isConcurrentCameraSupported) return false
        return provider.availableConcurrentCameraInfos.any { pair ->
            val facings = pair.map { it.lensFacing }
            CameraSelector.LENS_FACING_BACK in facings && CameraSelector.LENS_FACING_FRONT in facings
        }
    }

    private fun bindSingle(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner
    ) {
        val preview = Preview.Builder().build().apply {
            setSurfaceProvider { req -> _surfaceRequest.value = req }
        }
        val imageCaptureUseCase = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG)
            .build()
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.HIGHEST))
            .build()
        val videoCaptureUseCase = VideoCapture.withOutput(recorder)

        imageCapture = imageCaptureUseCase
        videoCapture = videoCaptureUseCase

        val cameraInstance = provider.bindToLifecycle(
            lifecycleOwner,
            singleSelector,
            preview,
            imageCaptureUseCase,
            videoCaptureUseCase
        )
        camera = cameraInstance
        attachCameraInfoObservers(cameraInstance.cameraInfo)
    }

    private fun releaseDualSession() {
        dualEncoder?.let {
            try { it.stop() } catch (_: Exception) {}
        }
        dualEncoder = null
        dualSession?.stop(cameraProvider)
        dualSession = null
        if (_uiState.value.isRecording) {
            _uiState.update { it.copy(isRecording = false) }
        }
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun toggleDualRecording(session: DualCameraSession) {
        val current = dualEncoder
        if (current != null) {
            try {
                session.stopRecording(current)
                dualEncoder = null
                _uiState.update { it.copy(isRecording = false) }
                _snackbarMessage.trySend("Recording stopped")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop dual recording", e)
                _snackbarMessage.trySend("Failed to stop recording")
            }
            return
        }
        try {
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val orientation = when (windowManager.defaultDisplay.rotation) {
                Surface.ROTATION_0 -> 90 // back camera natural-mount → portrait MP4
                Surface.ROTATION_90 -> 0
                Surface.ROTATION_180 -> 270
                Surface.ROTATION_270 -> 180
                else -> 90
            }
            val encoder = session.startRecording(
                contentResolver = context.contentResolver,
                orientationDegrees = orientation,
                onFinished = { _ ->
                    // Encoder loop already updated muxer + MediaStore; UI state updated above
                    // synchronously on stop call, but if encoder ended on its own (error),
                    // reflect that here.
                    if (dualEncoder != null) {
                        dualEncoder = null
                        _uiState.update { it.copy(isRecording = false) }
                    }
                }
            )
            if (encoder == null) {
                _snackbarMessage.trySend("Failed to start recording")
                return
            }
            dualEncoder = encoder
            _uiState.update { it.copy(isRecording = true) }
            _snackbarMessage.trySend("Recording started")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start dual recording", e)
            _snackbarMessage.trySend("Failed to start recording")
        }
    }

    fun stopCamera() {
        cameraJob?.cancel()
        cameraJob = null
        detachCameraInfoObservers()
        releaseDualSession()
        cameraProvider?.unbindAll()
        clearCameraHandles()
        _surfaceRequest.value = null
        _uiState.update {
            it.copy(
                isCameraReady = false,
                flashEnabled = false,
                currentZoom = 1.0f,
                availableZoomLevels = listOf(1.0f),
                hasFlashUnit = false,
            )
        }
    }

    private fun attachCameraInfoObservers(info: CameraInfo) {
        detachCameraInfoObservers()
        observedCameraInfo = info
        _uiState.update {
            it.copy(
                isCameraReady = true,
                hasFlashUnit = info.hasFlashUnit(),
                availableZoomLevels = computeZoomLevels(info),
                currentZoom = info.zoomState.value?.zoomRatio ?: 1.0f,
                flashEnabled = info.torchState.value == TorchState.ON,
            )
        }
        info.torchState.observeForever(torchObserver)
        info.zoomState.observeForever(zoomObserver)
    }

    private fun detachCameraInfoObservers() {
        observedCameraInfo?.let { info ->
            info.torchState.removeObserver(torchObserver)
            info.zoomState.removeObserver(zoomObserver)
        }
        observedCameraInfo = null
    }

    private fun clearCameraHandles() {
        camera = null
        imageCapture = null
        videoCapture = null
        cameraProvider = null
    }

    fun toggleCamera() {
        // Dual active: live swap of primary/PiP via GL renderer flag — no rebind, no encoder break.
        val session = dualSession
        if (_uiState.value.useDualCamera && session != null) {
            val newPrimary = !_uiState.value.dualBackPrimary
            session.setBackPrimary(newPrimary)
            _uiState.update { it.copy(dualBackPrimary = newPrimary) }
            // Re-attach flash/zoom observers to whichever camera is now primary.
            session.primaryCameraInfo?.let { info ->
                camera = session.primaryCamera
                attachCameraInfoObservers(info)
            }
            return
        }
        _uiState.update { it.copy(useFront = !it.useFront) }
    }

    fun toggleFlash() {
        camera?.cameraControl?.enableTorch(!_uiState.value.flashEnabled)
    }

    fun cycleZoom() {
        val cam = camera ?: return
        val levels = _uiState.value.availableZoomLevels
        if (levels.isEmpty()) return

        val current = _uiState.value.currentZoom
        val currentIndex = levels.indexOfFirst { kotlin.math.abs(it - current) < 0.01f }
        val nextIndex = if (currentIndex >= 0 && currentIndex < levels.size - 1) {
            currentIndex + 1
        } else {
            0
        }
        cam.cameraControl.setZoomRatio(levels[nextIndex])
    }

    fun setMode(mode: CameraMode) {
        // Hard-stop any in-flight dual recording when leaving Video — UI no longer surfaces
        // the recording controls and we don't want a phantom encoder running.
        if (mode != CameraMode.Video) {
            dualEncoder?.let {
                try { it.stop() } catch (_: Exception) {}
            }
            dualEncoder = null
        }
        _uiState.update {
            // Reset dual toggle when leaving Video — avoids stale state on re-entry.
            if (mode != CameraMode.Video && it.useDualCamera) {
                it.copy(selectedMode = mode, useDualCamera = false, isRecording = false)
            } else {
                it.copy(selectedMode = mode)
            }
        }
    }

    fun toggleDualCamera() {
        if (_activeRecording.value != null || dualEncoder != null) {
            _snackbarMessage.trySend("Stop recording before toggling dual camera")
            return
        }
        if (!_uiState.value.isConcurrentCameraSupported) {
            _snackbarMessage.trySend("Dual camera not supported on this device")
            return
        }
        _uiState.update { it.copy(useDualCamera = !it.useDualCamera) }
    }

    fun capturePhoto() {
        val capture = imageCapture
        if (capture == null) {
            _snackbarMessage.trySend("Camera not ready")
            return
        }

        val name = "${MediaConstants.IMAGE_PREFIX}${System.currentTimeMillis()}.jpg"

        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val orientation = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

        val contentValues = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Popp")
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
            put(MediaStore.Images.Media.ORIENTATION, orientation)
        }

        val outputOptions = ImageCapture.OutputFileOptions.Builder(
            context.contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            contentValues
        ).build()

        capture.takePicture(
            outputOptions,
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    _snackbarMessage.trySend("Photo saved")
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.e(TAG, "Image capture failed", exception)
                    val errorMessage = when (exception.imageCaptureError) {
                        ImageCapture.ERROR_CAMERA_CLOSED -> "Camera is closed"
                        ImageCapture.ERROR_CAPTURE_FAILED -> "Capture failed"
                        ImageCapture.ERROR_FILE_IO -> "File I/O error"
                        ImageCapture.ERROR_INVALID_CAMERA -> "Invalid camera"
                        else -> "Failed to capture image"
                    }
                    _snackbarMessage.trySend(errorMessage)
                }
            }
        )
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun toggleRecording() {
        // Dual mode goes through the GL encoder pipeline (DualVideoEncoder); single mode uses
        // the existing CameraX VideoCapture path.
        val session = dualSession
        if (_uiState.value.useDualCamera && session != null) {
            toggleDualRecording(session)
            return
        }
        val capture = videoCapture
        if (capture == null) {
            _snackbarMessage.trySend("Camera not ready")
            return
        }

        val current = _activeRecording.value
        if (current != null) {
            try {
                current.stop()
                _activeRecording.value = null
                _uiState.update { it.copy(isRecording = false) }
                _snackbarMessage.trySend("Recording stopped")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop recording", e)
                _snackbarMessage.trySend("Failed to stop recording")
            }
            return
        }

        try {
            val name = "${MediaConstants.VIDEO_PREFIX}${System.currentTimeMillis()}.mp4"
            val contentValues = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Popp")
                put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
                put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
            }

            val outputOptions = MediaStoreOutputOptions.Builder(
                context.contentResolver,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            ).setContentValues(contentValues).build()

            val recording = capture.output
                .prepareRecording(context, outputOptions)
                .withAudioEnabled()
                .start(ContextCompat.getMainExecutor(context)) {}

            _activeRecording.value = recording
            _uiState.update { it.copy(isRecording = true) }
            _snackbarMessage.trySend("Recording started")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording", e)
            _snackbarMessage.trySend("Failed to start recording")
        }
    }

    private fun computeZoomLevels(cameraInfo: CameraInfo): List<Float> {
        val zoomState = cameraInfo.zoomState.value ?: return listOf(1.0f)
        val minZoom = zoomState.minZoomRatio
        val maxZoom = zoomState.maxZoomRatio
        val available = PRESET_ZOOM_LEVELS.filter { it in minZoom..maxZoom }
        val withUnity = if (1.0f in minZoom..maxZoom && 1.0f !in available) available + 1.0f else available
        return withUnity.sorted().ifEmpty { listOf(1.0f.coerceIn(minZoom, maxZoom)) }
    }

    override fun onCleared() {
        super.onCleared()
        // Stop dual encoder first so the muxer finalizes BEFORE the renderer (which owns the
        // encoder eglSurface) is torn down. Otherwise the MP4 may be left without a moov atom.
        dualEncoder?.let {
            try { it.stop() } catch (_: Exception) {}
        }
        dualEncoder = null
        stopCamera()
        _activeRecording.value?.let { recording ->
            try {
                recording.stop()
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping recording in onCleared", e)
            }
        }
        _activeRecording.value = null
    }
}
