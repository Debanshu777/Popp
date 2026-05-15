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
import androidx.camera.core.CompositionSettings
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.TorchState
import androidx.camera.core.UseCaseGroup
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
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    // Hardware handles — kept private; not UI state.
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraJob: Job? = null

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

                val state = _uiState.value
                val wantsDual = state.selectedMode == CameraMode.Video && state.useDualCamera
                if (wantsDual && canBindConcurrentCameras(provider)) {
                    bindDual(provider, lifecycleOwner)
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

    private fun bindDual(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner
    ) {
        // Per Google's Jetpack Camera App reference:
        // ONE shared UseCaseGroup (single Preview + single VideoCapture) is passed to BOTH
        // SingleCameraConfigs. CameraX uses CompositionSettings to merge both cameras into
        // that one Preview surface AND into the VideoCapture's encoder. Two separate Previews
        // would only render their own camera (front PiP black bug); the composite is the
        // single Preview output.
        //
        // Constraints:
        //   - 720p resolution cap.
        //   - No ImageCapture in concurrent mode.

        val preview = Preview.Builder().build().apply {
            setSurfaceProvider { req -> _surfaceRequest.value = req }
        }
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.HD))
            .build()
        val videoCaptureUseCase = VideoCapture.withOutput(recorder)

        val sharedUseCases = UseCaseGroup.Builder()
            .addUseCase(preview)
            .addUseCase(videoCaptureUseCase)
            .build()

        // Fill composition — primary camera renders into entire frame.
        val fillComposition = CompositionSettings.Builder()
            .setAlpha(1f)
            .setOffset(0f, 0f)
            .setScale(1f, 1f)
            .build()
        // PiP composition — secondary camera in top-right, ~1/3 size. Coords normalized:
        // x/y in [-1,1] from frame center; scale in [0,1].
        val pipComposition = CompositionSettings.Builder()
            .setAlpha(1f)
            .setOffset(2 / 3f - 0.1f, -2 / 3f + 0.1f)
            .setScale(1 / 3f, 1 / 3f)
            .build()

        // Selector order stays stable across swaps so CameraX's concurrent session keeps
        // the same physical-camera→encoder mapping. Only the per-config composition flips,
        // which CameraX honors in BOTH the Preview surface and the VideoCapture encoder.
        val backPrimary = _uiState.value.dualBackPrimary
        val backComposition = if (backPrimary) fillComposition else pipComposition
        val frontComposition = if (backPrimary) pipComposition else fillComposition

        val backConfig = ConcurrentCamera.SingleCameraConfig(
            CameraSelector.DEFAULT_BACK_CAMERA,
            sharedUseCases,
            backComposition,
            lifecycleOwner
        )
        val frontConfig = ConcurrentCamera.SingleCameraConfig(
            CameraSelector.DEFAULT_FRONT_CAMERA,
            sharedUseCases,
            frontComposition,
            lifecycleOwner
        )

        val concurrent = provider.bindToLifecycle(listOf(backConfig, frontConfig))
        // Track whichever camera is currently primary for flash/zoom.
        val primaryFacing = if (backPrimary) {
            CameraSelector.LENS_FACING_BACK
        } else {
            CameraSelector.LENS_FACING_FRONT
        }
        val primary = concurrent.cameras.firstOrNull {
            it.cameraInfo.lensFacing == primaryFacing
        } ?: concurrent.cameras.first()
        camera = primary
        imageCapture = null
        videoCapture = videoCaptureUseCase
        attachCameraInfoObservers(primary.cameraInfo)
    }

    fun stopCamera() {
        cameraJob?.cancel()
        cameraJob = null
        detachCameraInfoObservers()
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
        // Dual active: swap primary/PiP instead of changing single-cam lens.
        if (_uiState.value.useDualCamera) {
            // Active Recording is bound to current videoCapture+recorder. Rebind would create
            // a new videoCapture but old recording keeps writing the previous composition,
            // so the saved file wouldn't reflect the swap. Block until stopped.
            if (_activeRecording.value != null) {
                _snackbarMessage.trySend("Stop recording before swapping cameras")
                return
            }
            _uiState.update { it.copy(dualBackPrimary = !it.dualBackPrimary) }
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
        _uiState.update {
            // Reset dual toggle when leaving Video — avoids stale state on re-entry.
            if (mode != CameraMode.Video && it.useDualCamera) {
                it.copy(selectedMode = mode, useDualCamera = false)
            } else {
                it.copy(selectedMode = mode)
            }
        }
    }

    fun toggleDualCamera() {
        if (_activeRecording.value != null) {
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
