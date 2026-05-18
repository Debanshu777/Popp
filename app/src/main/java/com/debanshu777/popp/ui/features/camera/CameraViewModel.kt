package com.debanshu777.popp.ui.features.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.annotation.RequiresPermission
import androidx.camera.core.CameraInfo
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.TorchState
import androidx.camera.core.ZoomState
import androidx.camera.video.Recording
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.debanshu777.popp.data.camera.CameraSessionRepository
import com.debanshu777.popp.data.camera.DualPreviewTarget
import com.debanshu777.popp.ui.features.camera.dual.DualLayout
import com.debanshu777.popp.ui.features.camera.usecase.CapturePhotoUseCase
import com.debanshu777.popp.ui.features.camera.usecase.CycleZoomUseCase
import com.debanshu777.popp.ui.features.camera.usecase.SetDisplayRotationUseCase
import com.debanshu777.popp.ui.features.camera.usecase.StartCameraUseCase
import com.debanshu777.popp.ui.features.camera.usecase.StopCameraUseCase
import com.debanshu777.popp.ui.features.camera.usecase.StopDualRecordingIfActiveUseCase
import com.debanshu777.popp.ui.features.camera.usecase.ToggleCameraFacingUseCase
import com.debanshu777.popp.ui.features.camera.usecase.ToggleDualRecordingUseCase
import com.debanshu777.popp.ui.features.camera.usecase.ToggleFlashUseCase
import com.debanshu777.popp.ui.features.camera.usecase.ToggleVideoRecordingUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "CameraViewModel"
private val PRESET_ZOOM_LEVELS = listOf(0.5f, 1.0f, 1.5f, 2.0f, 3.0f, 4.0f, 5.0f)

/**
 * UI orchestration only. Hardware/session work lives in use cases (`usecase/`) and
 * [CameraSessionRepository]. The VM holds [uiState], mirrors hot session-repo fields for
 * Compose, and attaches torch/zoom LiveData observers (LiveData is main-thread-only).
 */
@OptIn(ExperimentalZeroShutterLag::class)
@HiltViewModel
class CameraViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val sessionRepository: CameraSessionRepository,
    private val startCameraUseCase: StartCameraUseCase,
    private val stopCameraUseCase: StopCameraUseCase,
    private val capturePhotoUseCase: CapturePhotoUseCase,
    private val toggleVideoRecordingUseCase: ToggleVideoRecordingUseCase,
    private val toggleDualRecordingUseCase: ToggleDualRecordingUseCase,
    private val toggleCameraFacingUseCase: ToggleCameraFacingUseCase,
    private val toggleFlashUseCase: ToggleFlashUseCase,
    private val cycleZoomUseCase: CycleZoomUseCase,
    private val setDisplayRotationUseCase: SetDisplayRotationUseCase,
    private val stopDualRecordingIfActiveUseCase: StopDualRecordingIfActiveUseCase,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        CameraUiState(
            isConcurrentCameraSupported = context.packageManager
                .hasSystemFeature(PackageManager.FEATURE_CAMERA_CONCURRENT)
        )
    )
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    val surfaceRequest: StateFlow<SurfaceRequest?> = sessionRepository.state
        .map { it.surfaceRequest }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val activeRecording: StateFlow<Recording?> = sessionRepository.state
        .map { it.activeRecording }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _snackbarMessage = Channel<String>(Channel.CONFLATED)
    val snackbarMessage = _snackbarMessage.receiveAsFlow()

    private val torchObserver = Observer<Int> { torchState ->
        _uiState.update { it.copy(flashEnabled = torchState == TorchState.ON) }
    }
    private val zoomObserver = Observer<ZoomState> { zoomState ->
        _uiState.update { it.copy(currentZoom = zoomState.zoomRatio) }
    }
    private var observedCameraInfo: CameraInfo? = null

    private var cameraJob: Job? = null

    fun onDualPreviewSurfaceReady(surface: Surface, width: Int, height: Int) {
        sessionRepository.setDualPreviewTarget(DualPreviewTarget(surface, width, height))
        // SurfaceHolder may hand us a new Surface identity on rotation/visibility — forward
        // unconditionally; the renderer no-ops on identity-equal.
        sessionRepository.state.value.dualSession?.onPreviewSurface(surface, width, height)
    }

    fun onDualPreviewSurfaceChanged(width: Int, height: Int) {
        sessionRepository.state.value.dualSession?.onSurfaceSizeChanged(width, height)
    }

    fun onDualPreviewSurfaceDestroyed() {
        sessionRepository.setDualPreviewTarget(null)
    }

    fun setDisplayRotation(degrees: Int) {
        setDisplayRotationUseCase(degrees)
    }

    /**
     * Live PiP placement update from drag/pinch — forwards to renderer @Volatile fields only,
     * no UiState write. The renderer fields drive both preview AND encoder draws each frame,
     * so this avoids a Compose recomposition on every pointer event (which was choppy).
     */
    fun setPipPlacementLive(normCenterX: Float, normCenterY: Float, normW: Float) {
        sessionRepository.state.value.dualSession?.setPipPlacement(
            normCenterX, normCenterY, normW
        )
    }

    /**
     * Commit final PiP placement on gesture release / snap. Writes UiState so the overlay's
     * hit box reflects the snapped position on next recompose, then re-syncs the renderer
     * (the snap may have moved the values since the last live call).
     */
    fun commitPipPlacement(normCenterX: Float, normCenterY: Float, normW: Float) {
        val clampedW = normW.coerceIn(CameraUiState.PIP_MIN_NORM_W, CameraUiState.PIP_MAX_NORM_W)
        _uiState.update {
            it.copy(
                pipNormCenterX = normCenterX,
                pipNormCenterY = normCenterY,
                pipNormW = clampedW,
            )
        }
        sessionRepository.state.value.dualSession?.setPipPlacement(
            normCenterX, normCenterY, clampedW
        )
    }

    fun startCamera(lifecycleOwner: LifecycleOwner) {
        val previous = cameraJob
        cameraJob = viewModelScope.launch {
            previous?.cancelAndJoin()

            val state = _uiState.value
            val result = startCameraUseCase(
                lifecycleOwner = lifecycleOwner,
                selectedMode = state.selectedMode,
                useFront = state.useFront,
                useDualCamera = state.useDualCamera,
                isConcurrentSupported = state.isConcurrentCameraSupported,
                onDualPrimaryReady = { session ->
                    session.primaryCameraInfo?.let(::attachCameraInfoObservers)
                    // Seed renderer with current UiState layout so reopening dual after a
                    // process restart / camera rebind respects the user's last selection.
                    session.setLayout(_uiState.value.dualLayout)
                },
            )
            when (result) {
                is StartCameraUseCase.Result.Single -> attachObserversFromRepo()
                is StartCameraUseCase.Result.Dual -> Unit // observers attach via onPrimaryReady
                is StartCameraUseCase.Result.DualUnsupported -> {
                    _snackbarMessage.trySend("Dual camera not supported on this device")
                    attachObserversFromRepo()
                }
                is StartCameraUseCase.Result.Failed -> {
                    Log.e(TAG, "startCamera failed: ${result.reason}")
                    _snackbarMessage.trySend("Failed to start camera")
                }
            }
        }
    }

    fun stopCamera() {
        cameraJob?.cancel()
        cameraJob = null
        detachCameraInfoObservers()
        stopCameraUseCase()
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

    fun toggleCamera() {
        when (val r = toggleCameraFacingUseCase(_uiState.value.useDualCamera, _uiState.value.dualBackPrimary)) {
            is ToggleCameraFacingUseCase.Result.DualSwap -> {
                _uiState.update { it.copy(dualBackPrimary = r.newBackPrimary) }
                sessionRepository.state.value.dualSession?.primaryCameraInfo
                    ?.let(::attachCameraInfoObservers)
            }
            is ToggleCameraFacingUseCase.Result.SingleFlip -> {
                _uiState.update { it.copy(useFront = !it.useFront) }
            }
        }
    }

    fun toggleFlash() {
        val enable = !_uiState.value.flashEnabled
        toggleFlashUseCase(enable)
    }

    fun cycleZoom() {
        cycleZoomUseCase(_uiState.value.availableZoomLevels, _uiState.value.currentZoom)
    }

    fun setMode(mode: CameraMode) {
        if (mode != CameraMode.Video) {
            stopDualRecordingIfActiveUseCase()
        }
        _uiState.update {
            if (mode != CameraMode.Video && it.useDualCamera) {
                it.copy(selectedMode = mode, useDualCamera = false, isRecording = false)
            } else {
                it.copy(selectedMode = mode)
            }
        }
    }

    fun toggleDualCamera() {
        if (activeRecording.value != null || sessionRepository.state.value.dualEncoder != null) {
            _snackbarMessage.trySend("Stop recording before toggling dual camera")
            return
        }
        if (!_uiState.value.isConcurrentCameraSupported) {
            _snackbarMessage.trySend("Dual camera not supported on this device")
            return
        }
        // DualVideoEncoder uses MediaMuxer(FileDescriptor, int) + IS_PENDING — both API 26+.
        // minSdk is 24, so block the toggle on pre-O to avoid a downstream crash.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            _snackbarMessage.trySend("Dual recording requires Android 8.0+")
            return
        }
        _uiState.update { it.copy(useDualCamera = !it.useDualCamera) }
    }

    /**
     * Cycle to the next dual composite layout. Blocked while recording — the encoder canvas
     * is dim-locked at record-start so changing geometry mid-stream would distort the MP4
     * differently from preview.
     */
    fun cycleDualLayout() {
        if (!_uiState.value.useDualCamera) return
        if (_uiState.value.isRecording || sessionRepository.state.value.dualEncoder != null) {
            _snackbarMessage.trySend("Stop recording to change layout")
            return
        }
        val next = _uiState.value.dualLayout.next()
        _uiState.update { it.copy(dualLayout = next) }
        sessionRepository.state.value.dualSession?.setLayout(next)
    }

    fun capturePhoto() {
        viewModelScope.launch {
            capturePhotoUseCase()
                .onSuccess { _snackbarMessage.trySend("Photo saved") }
                .onFailure { e ->
                    Log.e(TAG, "Image capture failed", e)
                    _snackbarMessage.trySend(e.message ?: "Failed to capture image")
                }
        }
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun toggleRecording() {
        val session = sessionRepository.state.value.dualSession
        if (_uiState.value.useDualCamera && session != null) {
            when (val r = toggleDualRecordingUseCase()) {
                is ToggleDualRecordingUseCase.Result.Started -> {
                    _uiState.update { it.copy(isRecording = true) }
                    _snackbarMessage.trySend("Recording started")
                }
                is ToggleDualRecordingUseCase.Result.Stopped -> {
                    _uiState.update { it.copy(isRecording = false) }
                    _snackbarMessage.trySend("Recording stopped")
                }
                is ToggleDualRecordingUseCase.Result.Failed -> {
                    _snackbarMessage.trySend(r.reason)
                }
            }
            return
        }

        viewModelScope.launch {
            when (val r = toggleVideoRecordingUseCase()) {
                is ToggleVideoRecordingUseCase.Result.Started -> {
                    _uiState.update { it.copy(isRecording = true) }
                    _snackbarMessage.trySend("Recording started")
                }
                is ToggleVideoRecordingUseCase.Result.Stopped -> {
                    _uiState.update { it.copy(isRecording = false) }
                    _snackbarMessage.trySend("Recording stopped")
                }
                is ToggleVideoRecordingUseCase.Result.Failed -> {
                    _snackbarMessage.trySend(r.reason)
                }
            }
        }
    }

    private fun attachObserversFromRepo() {
        sessionRepository.state.value.camera?.cameraInfo?.let(::attachCameraInfoObservers)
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

    private fun computeZoomLevels(cameraInfo: CameraInfo): List<Float> {
        val zoomState = cameraInfo.zoomState.value ?: return listOf(1.0f)
        val minZoom = zoomState.minZoomRatio
        val maxZoom = zoomState.maxZoomRatio
        val available = PRESET_ZOOM_LEVELS.filter { it in minZoom..maxZoom }
        val withUnity = if (1.0f in minZoom..maxZoom && 1.0f !in available)
            available + 1.0f else available
        return withUnity.sorted().ifEmpty { listOf(1.0f.coerceIn(minZoom, maxZoom)) }
    }

    override fun onCleared() {
        super.onCleared()
        // Stop dual encoder BEFORE the renderer (which owns the encoder eglSurface) is torn
        // down, otherwise the MP4 may be left without a moov atom.
        stopDualRecordingIfActiveUseCase()
        stopCamera()
        sessionRepository.state.value.activeRecording?.let { recording ->
            try {
                recording.stop()
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping recording in onCleared", e)
            }
        }
        sessionRepository.setActiveRecording(null)
    }
}
