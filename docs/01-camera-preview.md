# Camera Preview Pipeline

## The problem

A Compose app doesn't own a `SurfaceView` or a `TextureView` the way a classic Android view-system app does. CameraX still needs *some* surface to push frames into. The bridge between "CameraX wants a surface" and "Compose wants a composable" is `SurfaceRequest` — CameraX hands one out, Compose hands it to a viewfinder, and frames start flowing.

The Popp camera screen does this once, lifecycle-aware, and only re-binds when something about the binding actually changes (lens facing, dual-camera flag, dual primary swap). Mode toggles like Photo↔Video do *not* rebind, because both `ImageCapture` and `VideoCapture` are already attached to the same surface.

## How it fits together

1. ViewModel builds use cases (`Preview`, `ImageCapture`, `VideoCapture`).
2. `Preview.setSurfaceProvider { req -> _surfaceRequest.value = req }` shoves the latest `SurfaceRequest` into a `StateFlow`.
3. ViewModel calls `provider.bindToLifecycle(...)`.
4. The composable observes that flow and feeds it into `CameraXViewfinder`.
5. CameraX's `CameraInfo` exposes `torchState` and `zoomState` as LiveData, observed forever for as long as the camera is bound.

## Wiring up the surface provider

This is the load-bearing line — `_surfaceRequest` is a `MutableStateFlow<SurfaceRequest?>` and Compose subscribes to it.

```kotlin
val preview = Preview.Builder().build().apply {
    setSurfaceProvider { req -> _surfaceRequest.value = req }
}
```

## Binding the use cases

Single-camera mode binds Preview + ImageCapture + VideoCapture together so toggling between Photo and Video doesn't require rebinding.

```kotlin
val cameraInstance = provider.bindToLifecycle(
    lifecycleOwner,
    singleSelector,                  // FRONT or BACK
    preview,
    imageCaptureUseCase,             // CAPTURE_MODE_ZERO_SHUTTER_LAG
    videoCaptureUseCase              // VideoCapture.withOutput(Recorder@HIGHEST)
)
camera = cameraInstance
attachCameraInfoObservers(cameraInstance.cameraInfo)
```

The provider itself is fetched with the suspending API, which keeps the call out of the Android main thread:

```kotlin
val provider = ProcessCameraProvider.awaitInstance(context)
```

## Rendering on the Compose side

`CameraXViewfinder` (from `androidx.camera.compose`) takes a `SurfaceRequest` directly. No `AndroidView`, no `SurfaceHolder` callbacks.

```kotlin
val surfaceRequest by viewModel.surfaceRequest.collectAsState()

surfaceRequest?.let { request ->
    CameraXViewfinder(
        surfaceRequest = request,
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = 48.dp)
            .clip(RoundedCornerShape(20.dp))
    )
}
```

## Lifecycle-aware (re)binding

`LifecycleStartEffect` runs `startCamera` whenever any of its keys change *or* the lifecycle reaches STARTED, and tears down on STOP/dispose. The keys are deliberately narrow — Photo↔Video isn't one of them.

```kotlin
LifecycleStartEffect(uiState.useFront, uiState.useDualCamera, uiState.dualBackPrimary) {
    viewModel.startCamera(lifecycleOwner)
    onStopOrDispose {
        viewModel.stopCamera()
    }
}
```

To keep things safe under rapid re-binds, `startCamera` cancels its previous job before starting a new one:

```kotlin
val previous = cameraJob
cameraJob = viewModelScope.launch {
    previous?.cancelAndJoin()
    val provider = ProcessCameraProvider.awaitInstance(context)
    cameraProvider = provider
    provider.unbindAll()
    // ...bindSingle / bindDual...
}
```

## Reactive flash + zoom from CameraInfo

Once a `Camera` is bound, its `CameraInfo` exposes torch and zoom state as LiveData. Popp observes them forever and forwards into the UiState flow. Detach is symmetric — done in `stopCamera()` and before re-attaching to a new camera, so the observers never leak.

```kotlin
private val torchObserver = Observer<Int> { torchState ->
    _uiState.update { it.copy(flashEnabled = torchState == TorchState.ON) }
}
private val zoomObserver = Observer<ZoomState> { zoomState ->
    _uiState.update { it.copy(currentZoom = zoomState.zoomRatio) }
}

// in attachCameraInfoObservers(info: CameraInfo):
info.torchState.observeForever(torchObserver)
info.zoomState.observeForever(zoomObserver)
```

User actions are pushed back into CameraX through `cameraControl`:

```kotlin
camera?.cameraControl?.enableTorch(!_uiState.value.flashEnabled)
camera?.cameraControl?.setZoomRatio(nextLevel)
```

## What you don't have to do

- No manual `SurfaceTexture` plumbing.
- No `OnImageAvailableListener` for the preview path.
- No re-binding on every UI tick — only on changes that actually affect the binding graph.
- No imperative "is the camera ready" tracking inside the composable; `surfaceRequest != null` is the gate.

## Future blog angle

> *"Compose + CameraX without ever touching a SurfaceView: how `SurfaceRequest` and `CameraXViewfinder` collapse the entire viewfinder to ~10 lines of UI code."*
