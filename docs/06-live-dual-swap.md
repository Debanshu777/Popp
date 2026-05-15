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

If the camera pipeline can't produce the composite frame, **we** can. The OS happily lets us bind back and front cameras as **two independent CameraX `Preview` use cases** on a device that supports `FEATURE_CAMERA_CONCURRENT`. Each `Preview` writes to its own `SurfaceTexture` — and from that point on, "compositing" is just a fragment shader sampling two textures.

```
back cam ──→ SurfaceTexture(back) ─┐
                                    ├─→ GL composite shader ─→ shared EGL ┬─→ SurfaceView (preview)
front cam ─→ SurfaceTexture(front) ┘    (reads dualBackPrimary)           └─→ MediaCodec ─→ MediaMuxer ─→ MP4
```

The "primary" decision becomes a single `volatile Boolean` inside the renderer. Flipping it is one field write, no rebind, no encoder reset — and because the same shader output also feeds the encoder, the swap lands in the saved MP4 mid-frame.

## Wiring back + front concurrently (without `ConcurrentCamera`)

The same `FEATURE_CAMERA_CONCURRENT` device gate applies — we're still using two physical cameras at once. The difference is we use **two** `bindToLifecycle` calls with single-cam selectors instead of one `bindToLifecycle(listOf(SingleCameraConfig × 2))`. From `DualCameraSession.bindCameras`:

```kotlin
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
```

Each `Preview.surfaceProvider` wraps the renderer's pre-allocated `SurfaceTexture` in a `Surface`:

```kotlin
backST.setDefaultBufferSize(PREVIEW_WIDTH, PREVIEW_HEIGHT)
val backPreview = Preview.Builder().build().apply {
    setSurfaceProvider { req ->
        val surface = Surface(backST)
        req.provideSurface(surface, executor) { surface.release() }
    }
}
```

If the device exposes the feature flag but the simultaneous bind throws, we fall back to single-cam — see `bindDualGl`'s catch block.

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

1. `updateTexImage()` on both `SurfaceTexture`s (always — even if we won't visibly render one).
2. Draw a fullscreen quad with the **primary** OES texture, MVP = identity, UV transformed by `SurfaceTexture.getTransformMatrix`.
3. Draw a smaller quad with the **secondary** OES texture, MVP = the PiP transform (translate + scale), reproducing the original `CompositionSettings` PiP rect (top-right, ~1/3 size).
4. `eglSwapBuffers`.

The **primary/secondary** selection comes from one read of `volatile var backPrimary: Boolean`. That's the entire swap mechanism. No EGL state changes, no rebind, no callback.

## Two eglSurfaces, one EGL context

This is the key trick that makes the recording path work. After preview is up, the `MediaCodec` H264 encoder is created (`COLOR_FormatSurface`), and its `createInputSurface()` Surface is attached to the renderer as a **second** `eglSurface` in the same EGL context:

```kotlin
fun setEncoderSurface(surface: Surface?, width: Int, height: Int) {
    post {
        if (encoderSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, encoderSurface)
            encoderSurface = EGL14.EGL_NO_SURFACE
        }
        encoderInputSurface = surface
        encoderWidth = width; encoderHeight = height
        if (surface != null && eglConfig != null) {
            encoderSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
        }
    }
}
```

`drawFrame()` then runs the same composite to BOTH surfaces:

```kotlin
drawToSurface(previewSurface, viewportWidth, viewportHeight, frameTimestampNs)
if (encoderSurface != EGL14.EGL_NO_SURFACE) {
    drawToSurface(encoderSurface, encoderWidth, encoderHeight, frameTimestampNs)
}
```

For the encoder surface, the frame's PTS is set with `EGLExt.eglPresentationTimeANDROID(...)` using the back camera's `SurfaceTexture.getTimestamp()`. That keeps the video clock aligned with the audio capture clock for AV sync.

When recording stops, `setEncoderSurface(null, …)` detaches the eglSurface, and the encoder receives an EOS via `signalEndOfInputStream()`. Preview keeps drawing — the user never sees a hiccup.

## `DualVideoEncoder`: codecs, audio, and the muxer

Three threads:

- **Video encode** (`videoLoop`): drains `MediaCodec` output buffers, writes them to `MediaMuxer`. The codec produces frames as the renderer pushes pixels into the input Surface.
- **Audio capture+encode** (`audioLoop`): `AudioRecord` (PCM 16 mono 44.1kHz) → `MediaCodec(AAC)` input buffers, drained into the muxer.
- **Muxer ops**: serialized through `synchronized(muxerLock) { … }`. The muxer can't `start()` until both tracks (video + audio) have reported their output formats, so `maybeStartMuxer()` checks both indices.

Output goes through `MediaStore` like the rest of Popp's media:

```kotlin
val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, contentValues)
val pfd = contentResolver.openFileDescriptor(uri, "rw")
muxer = MediaMuxer(pfd.fileDescriptor, MUXER_OUTPUT_MPEG_4).apply {
    setOrientationHint(orientationDegrees)
}
```

Filename keeps the `MediaConstants.VIDEO_PREFIX` (`POPP_VID_`) convention, so the existing gallery `LIKE` clause picks the file up unchanged. `IS_PENDING` is flipped on cleanup so the file appears atomically.

## Orientation

`setOrientationHint(...)` is set at encoder creation time from `WindowManager.defaultDisplay.rotation`:

```kotlin
val orientation = when (windowManager.defaultDisplay.rotation) {
    Surface.ROTATION_0 -> 90       // back camera natural-mount → portrait MP4
    Surface.ROTATION_90 -> 0
    Surface.ROTATION_180 -> 270
    Surface.ROTATION_270 -> 180
    else -> 90
}
```

Mid-recording rotation isn't supported — changing the orientation hint would require re-encoding. Most camera apps lock orientation during recording, and so do we (implicitly).

## What changed in the ViewModel

`CameraViewModel.toggleRecording` now dispatches:

- **Single-cam**: existing CameraX `VideoCapture` path, untouched.
- **Dual-cam**: `toggleDualRecording(session)` → `session.startRecording(...)` returns a `DualVideoEncoder`; subsequent tap calls `session.stopRecording(encoder)`.

`UiState.isRecording` now drives the FAB icon for both paths (was `activeRecording != null` only).

`toggleCamera` in dual mode calls `session.setBackPrimary(!current)` — instant, no rebind, no encoder hiccup. This works **whether or not** a recording is active.

`toggleDualCamera` (the on/off switch for dual itself) still blocks if a recording is active — flipping back to single-cam mid-record WOULD require unwinding the encoder, which we're avoiding.

`onCleared` stops the dual encoder BEFORE `stopCamera()` so the muxer finalizes (writes the moov atom) before the renderer — which owns the encoder eglSurface — is torn down. Otherwise the file would be unplayable.

## Trade-offs we accepted

- **~600 lines of plumbing** (`DualCameraRenderer` + `DualCameraSession` + `DualVideoEncoder` + `DualPreviewSurface`) vs. `ConcurrentCamera`'s ~50 lines. We're trading "boring" for "live-swappable".
- **AV sync is on us.** The encoder PTS uses the camera frame timestamp; audio uses `System.nanoTime()`. Acceptable for casual capture; pro-grade sync would need a dedicated clock domain.
- **Rotation locked during recording.** Hint is set at encoder creation and not updated.
- **Memory** — two OES textures + the encoder = ~50MB more than single-cam recording. Fine on modern devices, watch on minSdk 24 low-end.
- **No still capture in dual.** Same constraint as the original `ConcurrentCamera` path; `ImageCapture` isn't bound. Photo mode hides the dual toggle anyway.
- **Resolution capped at 720p.** Concurrent capture from two physical cameras + real-time GL composite + H264 encode is a lot to ask. The original 720p cap from `ConcurrentCamera` carries over.

## Where dual lives in the UI

Same gating as the original implementation — the dual button only appears in Video mode on devices with `FEATURE_CAMERA_CONCURRENT`. Cameraswitch in dual now flips primary/PiP without restriction, including mid-recording.

## Future blog angle

> *"When CameraX hits its ceiling: dropping into GLES + MediaCodec to keep two cameras and one MP4 alive while the user flips PiP."*
