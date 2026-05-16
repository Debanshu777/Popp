# Live Dual-Camera Swap (GL Composite Pipeline)

## The problem

Docs [03](./03-concurrent-camera.md) and [04](./04-concurrent-video-recording.md) cover the original Popp dual-camera path: `ConcurrentCamera` + `CompositionSettings` get the front/back composite onto one preview surface and one MP4, with zero compositor code. That works great for "set it once, record it" — but the moment you want a user-facing **flip primary/PiP** button that works **mid-recording**, the pattern falls apart.

The naive fix is to re-bind: change which camera fills the frame, call `provider.bindToLifecycle(...)` again. The preview swap is instant and looks fine — but the active `Recording` is bound to the OLD `VideoCapture`, and `provider.unbindAll()` tears that down. You end up with two MP4 files split at the swap point. Stitching them after the fact is its own can of worms (`MediaMuxer` timestamps, audio drift, the gallery now shows two thumbnails for one user-perceived clip…).

We want: one tap, one MP4 file, the swap landing seamlessly in both preview AND the saved video.

## Why neither CameraX nor Camera2 can do this natively

The constraint isn't a CameraX limitation — it's an OS-level invariant baked into `CameraCaptureSession`:

- **`CompositionSettings` is bind-time only.** It's constructed inside a `ConcurrentCamera.SingleCameraConfig`, which is consumed at `bindToLifecycle`. There is no public API to mutate the composition on a live session.
- **`CameraCaptureSession` output Surfaces are immutable.** Camera2 (which CameraX wraps) requires you to `close()` and `createCaptureSession(...)` to change which Surfaces a session writes to. That kills any encoder fed by the old session.
- **`Recording` is bound to a `VideoCapture` instance.** Stopping the use case stops the recording.
- **The Camera2 multi-camera API doesn't help.** `LOGICAL_MULTI_CAMERA` + `OutputConfiguration.setPhysicalCameraId` is for cameras facing the **same direction** (multi back-cam fusion for zoom/bokeh). Back+front concurrent uses `getConcurrentCameraIds()`, the same OS mechanism CameraX `ConcurrentCamera` already wraps.
- **There is no `Recording.swapSource(...)` API.** Only `pause()` / `resume()` / `stop()`.

→ Any solution layered on top of `ConcurrentCamera` (or raw concurrent Camera2 sessions) MUST re-bind on swap, which means the encoder restarts, which means the MP4 splits.

## The escape hatch: do the compositing ourselves

If the camera pipeline can't produce the composite frame, **we** can. The OS happily lets us bind back and front cameras concurrently on a device that supports `FEATURE_CAMERA_CONCURRENT`. Each `Preview` writes to its own `SurfaceTexture` — and from that point on, "compositing" is just a fragment shader sampling two textures.

```
back cam ──→ SurfaceTexture(back) ─┐
                                    ├─→ GL composite shader ─→ shared EGL ┬─→ SurfaceView (preview)
front cam ─→ SurfaceTexture(front) ┘    (reads dualBackPrimary)           └─→ MediaCodec ─→ MediaMuxer ─→ MP4
```

The "primary" decision becomes a single `volatile Boolean` inside the renderer. Flipping it is one field write, no rebind, no encoder reset — and because the same shader output also feeds the encoder, the swap lands in the saved MP4 mid-frame.

## Wiring back + front concurrently

We still need the `FEATURE_CAMERA_CONCURRENT` device gate. The wiring uses `ConcurrentCamera.bindToLifecycle(listOf(configs))` with two `SingleCameraConfig`s — NOT two separate `provider.bindToLifecycle(...)` calls. Reason: the second `bindToLifecycle` against the same `LifecycleOwner` throws `IllegalArgumentException: Multiple LifecycleCameras with use cases are registered to the same LifecycleOwner`. `ConcurrentCamera` registers both cameras as one lifecycle bind, sidestepping the check.

```kotlin
val backConfig = ConcurrentCamera.SingleCameraConfig(
    CameraSelector.DEFAULT_BACK_CAMERA, backUseCases, lifecycleOwner)
val frontConfig = ConcurrentCamera.SingleCameraConfig(
    CameraSelector.DEFAULT_FRONT_CAMERA, frontUseCases, lifecycleOwner)
provider.bindToLifecycle(listOf(backConfig, frontConfig))
```

Each `Preview.surfaceProvider` wraps the renderer's pre-allocated `SurfaceTexture` in a `Surface`:

```kotlin
val selector = ResolutionSelector.Builder()
    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
    .setResolutionStrategy(ResolutionStrategy(Size(1280, 720),
        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
    .build()

val backPreview = Preview.Builder()
    .setResolutionSelector(selector)
    .setTargetRotation(targetRotation)    // ← KEY: see "Rotation" below
    .build()
    .apply {
        setSurfaceProvider { req ->
            val res = req.resolution       // ← actual negotiated size, sync inside the callback
            renderer.setBufferSize(CameraFacing.BACK, res.width, res.height)
            val surface = Surface(backST)
            req.provideSurface(surface, executor) { surface.release() }
        }
    }
```

`ResolutionSelector` is **load-bearing** — without it CameraX picks the device default (often 4:3 like 1440×1080, sometimes different sizes per camera). The renderer's UV-space crop math needs the *true* buffer dims; reading them from `SurfaceRequest.resolution` and pushing them to the renderer keeps the crop honest.

## Rotation — the lesson that cost us a day

**This is the single most-fucked-up part of the original pipeline.** Original code assumed `SurfaceTexture.getTransformMatrix(...)` returned just a Y-flip and we needed to rotate UV coords ourselves by `(sensorRotation - displayRotation)`. **Wrong for CameraX Previews.**

The CameraX `Preview` use case configures its `SurfaceTexture` so that **the transform matrix already bakes the rotation needed to display upright on the current `targetRotation`.** Sampling at unit UV after applying `getTransformMatrix(...)` yields a display-upright frame. No further UV rotation needed.

Stacking our own `Matrix.rotateM(rotation, ...)` on top of CameraX's already-rotated matrix produces a **double rotation** — the visible symptom was a frame tilted exactly 90° CCW from upright, with both cameras tilted the same direction.

**Current design:**
- Each `Preview` gets `setTargetRotation(degreesToSurfaceRotation(displayRotationDegrees))` at build time.
- `setDisplayRotationDegrees(int)` on the session updates `backPreview.targetRotation` / `frontPreview.targetRotation` so device-rotation events propagate into CameraX.
- The GL renderer's `buildTexMatrix(...)` does NOT rotate. Order: `ST matrix → mirror (selfie only) → aspect crop`. The `sensorRotationDeg` / `displayRotationDeg` params are kept only to determine whether the ST matrix swaps axes (90°/270° offset), which the crop math needs.
- Mirror is applied as the OUTERMOST local-UV transform so it flips along the visible X axis regardless of how CameraX rotated the buffer.

```kotlin
// DualCameraRenderer.buildTexMatrix — final shape
val rotationDelta = ((sensorRotation - displayRotation) % 360 + 360) % 360
val axesSwapped = rotationDelta == 90 || rotationDelta == 270
val (effW, effH) = if (axesSwapped) bufH to bufW else bufW to bufH
val bufAspect = effW.toFloat() / effH.toFloat()
val (cropX, cropY) = if (bufAspect > placementAspect)
    (placementAspect / bufAspect) to 1f
    else 1f to (bufAspect / placementAspect)

Matrix.setIdentityM(local, 0)
Matrix.translateM(local, 0, 0.5f, 0.5f, 0f)
if (mirrorX) Matrix.scaleM(local, 0, -1f, 1f, 1f)
Matrix.scaleM(local, 0, cropX, cropY, 1f)
Matrix.translateM(local, 0, -0.5f, -0.5f, 0f)
Matrix.multiplyMM(result, 0, stMatrix, 0, local, 0)
```

## Distortion-free composite (aspect + crop)

The crop above runs against the **placement rect's aspect**, not the canvas aspect. That matters for PiP: primary fills the canvas (placementAspect = canvasW/canvasH), PiP fills a smaller rect with its own aspect (we hardcode 9:16). Each layer gets its own crop computed against its own rect — no preview-vs-MP4 framing drift caused by canvas-aspect leakage.

## PiP placement (matches legacy `CompositionSettings`)

```kotlin
val pipNormW = 0.35f                  // 35% of canvas width
val pipAspectFixed = 9f / 16f         // portrait rect — matches camera aspect
val pipMargin = 0.03f
val pipNormH = (canvasW * pipNormW) / (canvasH * pipAspectFixed)
// Bottom-right anchor with margin; clip-space Y is +1 at TOP, -1 at BOTTOM.
val pipCenterClipX = 2f * (1f - pipMargin - pipNormW/2f) - 1f
val pipCenterClipY = 2f * (pipMargin + pipNormH/2f) - 1f
```

PiP is positioned in **normalized output rect** (a fraction of the canvas), not absolute clip space. Because both preview and encoder canvases share the SAME pixel aspect (see "Encoder dims" below), the same normalized rect renders to the same shape on both surfaces → preview PiP and MP4 PiP are visually identical.

## The renderer (`DualCameraRenderer`)

A dedicated `HandlerThread` ("DualCamRenderer") owns all GL ops. EGL14 setup is straightforward:

- `eglGetDisplay`, `eglInitialize`
- `eglChooseConfig` with RGBA8 + `EGL_RECORDABLE_ANDROID` (so the same context can later host an encoder eglSurface)
- `eglCreateContext` (ES 2.0)
- `eglCreateWindowSurface(outputSurface, ...)` — backed by the `SurfaceView`'s `Surface`

Two OES textures (`GL_TEXTURE_EXTERNAL_OES`) are allocated and wrapped in `SurfaceTexture`s. Each one's `setOnFrameAvailableListener` posts a `drawFrame()` to the render handler, so we redraw on demand rather than burning a render loop.

The shader program is the textbook OES sampler:

```glsl
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES sTexture;
varying vec2 vTexCoord;
void main() {
    gl_FragColor = texture2D(sTexture, vTexCoord);
}
```

`drawFrame()` does:

1. `updateTexImage()` on both `SurfaceTexture`s (always — even if we won't visibly render one, draining is required to release back-pressure on the camera producer).
2. Draw fullscreen quad with the **primary** OES texture, fill MVP, texMatrix = ST · (mirror · crop).
3. Draw smaller PiP quad with the **secondary** OES texture, PiP MVP, texMatrix as above with PiP rect aspect.
4. `eglSwapBuffers` for preview eglSurface, then re-current to encoder eglSurface, same draws, `eglPresentationTimeANDROID` + `eglSwapBuffers`.

The **primary/secondary** selection is one read of `volatile var backPrimary: Boolean`. That's the entire swap mechanism. No EGL state changes, no rebind, no callback.

### Preview Surface lifecycle

`SurfaceHolder` can deliver a fresh Surface on visibility/rotation/size changes. The renderer tracks the current Surface identity and re-creates its preview `EGLSurface` when the identity changes:

```kotlin
fun onPreviewSurface(surface: Surface, w: Int, h: Int) {
    post {
        if (surface !== currentPreviewAndroidSurface) {
            eglDestroySurface(eglDisplay, previewSurface)
            previewSurface = eglCreateWindowSurface(eglDisplay, eglConfig, surface, ...)
            currentPreviewAndroidSurface = surface
        }
        viewportWidth = w; viewportHeight = h
    }
}
```

Without this, rotating the device freezes preview against a dead Surface handle.

## Two eglSurfaces, one EGL context

After preview is up and the user taps record, the `MediaCodec` H264 encoder is created (`COLOR_FormatSurface`), and its `createInputSurface()` Surface is attached as a **second** `eglSurface` in the same EGL context:

```kotlin
fun setEncoderSurface(surface: Surface?, width: Int, height: Int) {
    post {
        if (encoderSurface != EGL_NO_SURFACE) eglDestroySurface(eglDisplay, encoderSurface)
        encoderInputSurface = surface
        encoderWidth = width; encoderHeight = height
        firstFrameTimestampNs = -1L      // rebase PTS so first frame = 0
        if (surface != null) encoderSurface = eglCreateWindowSurface(eglDisplay, eglConfig, surface, ...)
    }
}
```

`drawFrame()` runs the same composite to BOTH surfaces:

```kotlin
drawToSurface(previewSurface, viewportWidth, viewportHeight, displayRotation, isPreview = true)
if (encoderSurface != EGL_NO_SURFACE) {
    drawToSurface(encoderSurface, encoderWidth, encoderHeight, displayRotation, isPreview = false, encoderPtsNs)
}
```

For the encoder surface, the frame's PTS is set with `EGLExt.eglPresentationTimeANDROID(...)` using the back camera's `SurfaceTexture.getTimestamp()`, rebased so the first encoded frame starts at 0. That keeps the video clock aligned with the audio capture clock for AV sync.

When recording stops, `setEncoderSurface(null, ...)` detaches the eglSurface, and the encoder receives an EOS via `signalEndOfInputStream()`. Preview keeps drawing — the user never sees a hiccup.

## Encoder dims = viewport pixel aspect (computed at record-start)

Original implementation hardcoded the encoder MediaFormat at 1280×720 landscape with `orientationHint=90/0/270/180` per device rotation. That produced two distinct bugs:

1. **Preview ≠ recording**: preview canvas was portrait (e.g. 1080×2217 on a 9:18.5 phone), encoder canvas was 1280×720 landscape. A "30% width PiP" rendered to two different physical shapes. Saved MP4 framed PiP differently from preview.
2. **Mid-record rotation chaos**: the orientation hint was baked at encoder creation. Mid-rotation = stale hint + new buffer geometry → mismatch.

**Current design**: at `startRecording`, read `renderer.viewportPixelWidth/Height` and compute encoder dims with the same aspect, capped at `TARGET_LONG_EDGE = 1280`, rounded DOWN to a 16-pixel multiple (every H264 encoder ARM/Adreno we ship to needs 16-multiple dims; arbitrary widths fail `configure()` on some chipsets).

```kotlin
private fun computeEncoderDims(viewW: Int, viewH: Int): Pair<Int, Int> {
    val aspect = viewW.toFloat() / viewH.toFloat()
    val (w, h) = if (viewW >= viewH) TARGET_LONG_EDGE to (TARGET_LONG_EDGE / aspect).toInt()
                 else (TARGET_LONG_EDGE * aspect).toInt() to TARGET_LONG_EDGE
    return floorToMultiple(w, 16) to floorToMultiple(h, 16)
}
```

The encoder MediaFormat dims are passed into `DualVideoEncoder` per recording rather than being a compile-time constant. `orientationHint` is now **0** — pixels are already display-upright (CameraX rotates the buffer, the renderer composites display-upright, the encoder captures display-upright). Player needs no rotation.

```kotlin
class DualVideoEncoder(
    private val mediaStore: MediaStoreGateway,
    orientationDegrees: Int,    // always 0 from the new ViewModel
    private val videoWidth: Int,
    private val videoHeight: Int,
) { ... }
```

## `DualVideoEncoder`: codecs, audio, and the muxer

Three threads:

- **Video encode** (`videoLoop`): drains `MediaCodec` output buffers, writes them to `MediaMuxer`. The codec produces frames as the renderer pushes pixels into the input Surface.
- **Audio capture+encode** (`audioLoop`): `AudioRecord` (PCM 16 mono 44.1kHz) → `MediaCodec(AAC)` input buffers, drained into the muxer.
- **Muxer ops**: serialized through `synchronized(muxerLock) { … }`. The muxer can't `start()` until both tracks (video + audio) have reported their output formats, so `maybeStartMuxer()` checks both indices.

Output goes through `MediaStore` like the rest of Popp's media — via the shared `MediaStoreGateway`, which handles the ContentValues + insert + `openFileDescriptor` + Q-only `IS_PENDING` flag in one call:

```kotlin
val pending = mediaStore.insertPendingVideo(name)
    ?: error("MediaStore insert returned null")
outputUri = pending.uri
fd = pending.fd
muxer = MediaMuxer(pending.fd.fileDescriptor, MUXER_OUTPUT_MPEG_4).apply {
    setOrientationHint(orientationDegrees)   // 0 — see "Encoder dims" above
}
```

On cleanup, `mediaStore.finalizePendingVideo(uri)` flips `IS_PENDING=0` (Q+) so the row becomes visible. Pre-Q the flip is a no-op — the row is already visible from insert. Filename keeps the `MediaConstants.VIDEO_PREFIX` (`POPP_VID_`) convention, so the existing gallery `LIKE` clause picks the file up unchanged.

## API 26 gate

`MediaMuxer(FileDescriptor, int)` and the `IS_PENDING` column on `MediaStore.Video.Media` are both API 26+ / 29+ surfaces. `minSdk = 24`, so `DualVideoEncoder.start` and `.setupMuxer` carry `@RequiresApi(Build.VERSION_CODES.O)` and the **call chain** enforces it at runtime in two places:

- `CameraViewModel.toggleDualCamera()` — blocks the user from even flipping the switch on pre-O, with snackbar "Dual recording requires Android 8.0+".
- `ToggleDualRecordingUseCase.invoke()` — defensive early-return with `Result.Failed("Dual recording requires Android 8.0+")` in case the toggle was somehow already on.

`@RequiresApi` documents the contract; the runtime gate is what actually prevents a `NoSuchMethodError` on API 24/25 devices.

## What the ViewModel owns

Display rotation is **not** read from `WindowManager` inside the ViewModel anymore. Compose owns the canonical source (`LocalView.current.display.rotation`), pushes degrees into the VM via `setDisplayRotation(int)`:

```kotlin
// CameraScreen
val view = LocalView.current
val configuration = LocalConfiguration.current
LaunchedEffect(configuration.orientation) {
    val degrees = when (view.display?.rotation) {
        Surface.ROTATION_0 -> 0
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }
    viewModel.setDisplayRotation(degrees)
}

// ViewModel
fun setDisplayRotation(degrees: Int) {
    displayRotationDegrees = degrees
    dualSession?.setDisplayRotationDegrees(degrees)   // → propagates to both Preview.targetRotation
}
```

`toggleCamera` in dual mode calls `session.setBackPrimary(!current)` — instant, no rebind, no encoder hiccup. This works **whether or not** a recording is active.

`toggleDualCamera` (the on/off switch for dual itself) still blocks if a recording is active — flipping back to single-cam mid-record WOULD require unwinding the encoder, which we're avoiding.

`onCleared` stops the dual encoder BEFORE `stopCamera()` so the muxer finalizes (writes the moov atom) before the renderer — which owns the encoder eglSurface — is torn down. Otherwise the file would be unplayable.

## Compose preview surface

`DualPreviewSurface` wraps `SurfaceView` in `AndroidView`. Modifier chain matches single-cam path (`fillMaxSize().padding(bottom=48.dp).clip(RoundedCornerShape(20.dp))`) — no `aspectRatio()` lock. The renderer adapts to whatever pixel dims the SurfaceView ends up with, and the encoder is sized to match at record-start, so there's no "force a 9:16 box and letterbox black bars on a 9:18.5 phone" surprise.

```kotlin
override fun surfaceChanged(holder, format, width, height) {
    onSurfaceReady(holder.surface, width, height)   // pushes Surface IDENTITY + dims
    onSurfaceChanged(width, height)                 // pushes dims (handler re-current)
}
```

## Trade-offs we accepted

- **~700 lines of plumbing** (`DualCameraRenderer` + `DualCameraSession` + `DualVideoEncoder` + `DualPreviewSurface`) vs. `ConcurrentCamera`'s ~50 lines. We're trading "boring" for "live-swappable".
- **AV sync is on us.** The encoder PTS uses the camera frame timestamp; audio uses `System.nanoTime()`. Acceptable for casual capture; pro-grade sync would need a dedicated clock domain.
- **Rotation behavior tied to CameraX `Preview` impl detail.** If a future CameraX version stops baking display rotation into the SurfaceTexture transform, our renderer goes back to needing to rotate. Regression would be visible on first run of the upgraded artifact.
- **Memory** — two OES textures + the encoder = ~50MB more than single-cam recording. Fine on modern devices, watch on minSdk 24 low-end.
- **No still capture in dual.** Same constraint as the original `ConcurrentCamera` path; `ImageCapture` isn't bound. Photo mode hides the dual toggle anyway.
- **Resolution capped at 720p long edge.** Concurrent capture from two physical cameras + real-time GL composite + H264 encode is a lot to ask. The original 720p cap from `ConcurrentCamera` carries over.
- **Mid-record rotation works for preview but bakes orientation into the encoder.** The encoder captures whatever the renderer drew. If the user rotates mid-record, the saved frame geometry changes mid-stream. Acceptable (no orientation lock today); fix would be to inject a rotation matrix into the encoder draw path independent of the preview path.

## Where dual lives in the UI

Same gating as the original implementation — the dual button only appears in Video mode on devices with `FEATURE_CAMERA_CONCURRENT`. Cameraswitch in dual now flips primary/PiP without restriction, including mid-recording.

## Debugging notes (for the next person)

If preview comes out tilted 90° CCW with both cameras tilted the same direction → **CameraX's SurfaceTexture transform already baked the rotation, and someone added a UV rotation on top.** Check `buildTexMatrix` for any `Matrix.rotateM(rotationDegrees, ...)` calls.

If preview is fine but recorded MP4 is rotated → check `setOrientationHint` value on the muxer. With our current pipeline it should be **0**, not 90.

If PiP frames differently in preview vs MP4 → encoder dims aren't matching viewport pixel aspect. Check `computeEncoderDims` in `DualCameraSession`.

If preview goes black after rotating the device → SurfaceHolder gave us a new Surface and the renderer didn't re-create its eglSurface. Check `onPreviewSurface` is being called from `ViewModel.onDualPreviewSurfaceReady` on every callback (not just the first).

## Future blog angle

> *"When CameraX hits its ceiling: dropping into GLES + MediaCodec to keep two cameras and one MP4 alive while the user flips PiP. And the rotation bug that cost a day because we didn't trust CameraX's SurfaceTexture transform matrix."*
