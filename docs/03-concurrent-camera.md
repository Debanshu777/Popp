# Concurrent (Dual) Camera

> **Historical note.** This doc describes Popp's original dual-camera path using CameraX
> `ConcurrentCamera` + `CompositionSettings`. The current code uses a custom GLES + MediaCodec
> pipeline instead (see [doc 06](./06-live-dual-swap.md)) so primary/PiP can flip
> mid-recording without splitting the MP4. This doc is kept because it explains the OS-level
> constraints (immutable composition, encoder bound to use case) that motivated the GL
> rewrite — required reading before doc 06.

## The problem

Modern phones can run the front and back camera at the same time, but the Android API for it is awkward enough that most apps either fake it (front camera as a separate `SurfaceView` overlay) or skip it. Faking it has a sneaky failure mode: if you bind two `Preview` use cases — one per camera — each `Preview` only gets frames from its own camera, and any composition you try to do in Compose has to fight the lifecycle, the surface sync, and the encoder later.

The clean solution is to stop thinking of "front feed + back feed" as two surfaces. CameraX's `ConcurrentCamera` lets you bind **one** `UseCaseGroup` to **two** physical cameras, with per-camera `CompositionSettings` telling CameraX how to overlay them onto a single Preview surface. The composite frame is what comes out — you never see two streams, your encoder never sees two streams, your composable never sees two streams.

That's what Popp does in Video → Dual mode.

## Capability gate

Concurrent camera is hardware-dependent. Two checks before we even attempt it:

```kotlin
// 1) Static device feature flag.
val supported = context.packageManager
    .hasSystemFeature(PackageManager.FEATURE_CAMERA_CONCURRENT)

// 2) Runtime: a back+front pair must exist in the available concurrent infos.
private fun canBindConcurrentCameras(provider: ProcessCameraProvider): Boolean {
    if (!_uiState.value.isConcurrentCameraSupported) return false
    return provider.availableConcurrentCameraInfos.any { pair ->
        val facings = pair.map { it.lensFacing }
        CameraSelector.LENS_FACING_BACK in facings &&
            CameraSelector.LENS_FACING_FRONT in facings
    }
}
```

If either check fails, the app silently falls back to single-camera and surfaces a snackbar.

## One UseCaseGroup, two SingleCameraConfigs

This is the load-bearing pattern. A single `Preview` and a single `VideoCapture` go into one `UseCaseGroup`. Both `SingleCameraConfig` instances reference *the same* group.

```kotlin
val preview = Preview.Builder().build().apply {
    setSurfaceProvider { req -> _surfaceRequest.value = req }
}
val recorder = Recorder.Builder()
    .setQualitySelector(QualitySelector.from(Quality.HD))   // 720p cap
    .build()
val videoCaptureUseCase = VideoCapture.withOutput(recorder)

val sharedUseCases = UseCaseGroup.Builder()
    .addUseCase(preview)
    .addUseCase(videoCaptureUseCase)
    .build()
```

If you instead created two `Preview` instances (one per `SingleCameraConfig`), each surface would only carry one camera's frames — you'd see the back feed and a black PiP. The shared `UseCaseGroup` is what lets CameraX composite both cameras into the one preview surface and the one encoder.

## CompositionSettings: fill vs PiP

`CompositionSettings` uses normalized coordinates: offset `x/y` in `[-1, 1]` measured from the frame center, scale in `[0, 1]`. Popp uses two — a fill that covers the frame, and a PiP roughly one-third the size in the top-right with a small inset.

```kotlin
val fillComposition = CompositionSettings.Builder()
    .setAlpha(1f)
    .setOffset(0f, 0f)
    .setScale(1f, 1f)
    .build()

val pipComposition = CompositionSettings.Builder()
    .setAlpha(1f)
    .setOffset(2 / 3f - 0.1f, -2 / 3f + 0.1f)   // top-right with inset
    .setScale(1 / 3f, 1 / 3f)
    .build()
```

## Binding both cameras

Each camera gets its own `SingleCameraConfig`: a selector, the *same* shared `UseCaseGroup`, the relevant composition, and the lifecycle owner. `dualBackPrimary` chooses which one fills vs PiPs.

```kotlin
val backPrimary = _uiState.value.dualBackPrimary
val backComposition  = if (backPrimary) fillComposition else pipComposition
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
```

Selector order is kept stable across primary/PiP swaps so CameraX's concurrent session keeps the same physical-camera→encoder mapping. Only the per-config composition flips, and CameraX honors that flip in **both** the Preview surface and the VideoCapture encoder.

## Picking which camera "owns" flash + zoom

`CameraInfo.torchState` and `zoomState` belong to *individual* cameras. With two bound, Popp tracks whichever one is currently the primary (the filling one) and forwards its state into the UI.

```kotlin
val primaryFacing = if (backPrimary) {
    CameraSelector.LENS_FACING_BACK
} else {
    CameraSelector.LENS_FACING_FRONT
}
val primary = concurrent.cameras.firstOrNull {
    it.cameraInfo.lensFacing == primaryFacing
} ?: concurrent.cameras.first()
camera = primary
imageCapture = null            // no still capture in concurrent mode
videoCapture = videoCaptureUseCase
attachCameraInfoObservers(primary.cameraInfo)
```

## The Compose side is unchanged

Because dual mode produces a single composited `SurfaceRequest`, the viewfinder is identical to single-camera mode. There's no separate front-camera composable, no z-ordering in Compose, no `Box` overlay.

```kotlin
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

## Constraints baked into the design

- **Video-only.** `ImageCapture` isn't supported in a concurrent session. `imageCapture = null` while dual is active; the UI hides the dual toggle when in Photo mode.
- **720p cap.** Concurrent capture forces `Quality.HD` instead of `Quality.HIGHEST`. Hardware concurrent pipelines can't push two streams at full sensor resolution.
- **No mid-recording swap.** Toggling `dualBackPrimary` while a `Recording` is active is blocked by a snackbar. The active recording is bound to the current `videoCapture`+`recorder`; rebinding mid-recording would create a new encoder while the old recording keeps writing the previous composition.
- **No mid-recording mode flip either.** Same reason — `toggleDualCamera` refuses if a recording is active.

## Where the dual UI hooks in

The dual button only shows up in Video mode and only on devices that support concurrent camera:

```kotlin
if (selectedMode == CameraMode.Video && isDualSupported) {
    IconButtonWithBadge(
        onClick = { toggleDualCamera() },
        icon = Icons.Default.PictureInPicture,
        contentDescription = "Toggle Dual Camera",
        showBadge = useDualCamera,
        badgeText = "ON",
        isDefault = !useDualCamera
    )
}
```

Switching mode away from Video resets the dual flag — avoids stale state on re-entry.

## Future blog angle

> *"One Preview, two cameras, zero `Box` overlays: how `ConcurrentCamera` + `CompositionSettings` move picture-in-picture composition out of Compose and into the camera pipeline."*
