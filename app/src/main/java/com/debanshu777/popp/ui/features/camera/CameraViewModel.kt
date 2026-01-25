package com.debanshu777.popp.ui.features.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.OptIn
import androidx.annotation.RequiresPermission
import com.debanshu777.popp.data.media.MediaConstants
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "CameraViewModel"

@OptIn(ExperimentalZeroShutterLag::class)
@HiltViewModel
class CameraViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context
) : ViewModel() {

    private val _camera = MutableStateFlow<Camera?>(null)
    val camera: StateFlow<Camera?> = _camera.asStateFlow()

    private val _imageCapture = MutableStateFlow<ImageCapture?>(null)
    val imageCapture: StateFlow<ImageCapture?> = _imageCapture.asStateFlow()

    private val _videoCapture = MutableStateFlow<VideoCapture<Recorder>?>(null)
    val videoCapture: StateFlow<VideoCapture<Recorder>?> = _videoCapture.asStateFlow()

    private val _activeRecording = MutableStateFlow<Recording?>(null)
    val activeRecording: StateFlow<Recording?> = _activeRecording.asStateFlow()

    private val _useFront = MutableStateFlow(false)
    val useFront: StateFlow<Boolean> = _useFront.asStateFlow()

    private val _surfaceRequest = MutableStateFlow<SurfaceRequest?>(null)
    val surfaceRequest: StateFlow<SurfaceRequest?> = _surfaceRequest.asStateFlow()

    private val _snackbarMessage = Channel<String>(Channel.CONFLATED)
    val snackbarMessage = _snackbarMessage.receiveAsFlow()

    private val _selectedMode = MutableStateFlow<CameraMode>(CameraMode.Photo)
    val selectedMode: StateFlow<CameraMode> = _selectedMode.asStateFlow()

    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraJob: Job? = null

    val selector: CameraSelector
        get() = if (_useFront.value) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }

    fun startCamera(lifecycleOwner: LifecycleOwner) {
        stopCamera()

        cameraJob = viewModelScope.launch {
            try {
                val provider = ProcessCameraProvider.awaitInstance(context)
                cameraProvider = provider

                val preview = Preview.Builder().build().apply {
                    setSurfaceProvider { req ->
                        _surfaceRequest.value = req
                    }
                }

                val imageCaptureUseCase = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG)
                    .build()
                _imageCapture.value = imageCaptureUseCase

                val recorder = Recorder.Builder()
                    .setQualitySelector(QualitySelector.from(Quality.HIGHEST))
                    .build()
                val videoCaptureUseCase = VideoCapture.withOutput(recorder)
                _videoCapture.value = videoCaptureUseCase

                provider.unbindAll()
                val cameraInstance = provider.bindToLifecycle(
                    lifecycleOwner,
                    selector,
                    preview,
                    imageCaptureUseCase,
                    videoCaptureUseCase
                )
                _camera.value = cameraInstance
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start camera", e)
                _camera.value = null
                _snackbarMessage.trySend("Failed to start camera")
            }
        }
    }

    fun stopCamera() {
        cameraJob?.cancel()
        cameraJob = null

        cameraProvider?.unbindAll()
        cameraProvider = null

        _camera.value = null
        _imageCapture.value = null
        _videoCapture.value = null
        _surfaceRequest.value = null
    }

    fun toggleCamera() {
        _useFront.update { !it }
    }

    fun setMode(mode: CameraMode) {
        _selectedMode.value = mode
    }

    fun capturePhoto() {
        val capture = _imageCapture.value
        if (capture == null) {
            _snackbarMessage.trySend("Camera not ready")
            return
        }

        val name = "${MediaConstants.IMAGE_PREFIX}${System.currentTimeMillis()}.jpg"
        val contentValues = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Popp")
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
        val capture = _videoCapture.value
        if (capture == null) {
            _snackbarMessage.trySend("Camera not ready")
            return
        }

        val currentRecording = _activeRecording.value

        if (currentRecording != null) {
            // Stop recording
            try {
                currentRecording.stop()
                _activeRecording.value = null
                _snackbarMessage.trySend("Recording stopped")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop recording", e)
                _snackbarMessage.trySend("Failed to stop recording")
            }
        } else {
            // Start recording
            try {
                val name = "${MediaConstants.VIDEO_PREFIX}${System.currentTimeMillis()}.mp4"
                val contentValues = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Popp")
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
                _snackbarMessage.trySend("Recording started")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start recording", e)
                _snackbarMessage.trySend("Failed to start recording")
            }
        }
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
