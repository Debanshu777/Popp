# Use-Case Architecture (Camera + Gallery)

## The problem

`CameraViewModel.kt` had grown to ~580 LoC: CameraX bind logic, MediaStore inserts, `WindowManager` rotation reads, `ContentResolver` calls, `DualVideoEncoder` lifecycle, observer wiring, and UI state mutation all sat in one class. Several methods blocked the main thread (MediaStore inserts inside `capturePhoto`, codec setup inside `startDualRecording`). Tests would have needed full Hilt + Robolectric.

`GalleryViewModel.kt` was smaller but did the same: hit `MediaRepository` directly, no dispatcher injection, no way to fake repository in tests without subclassing the VM.

## Design rules

1. **Per-action use cases.** One file per public VM method. Easy to spot the surface area; easy to test in isolation.
2. **Use cases own threading.** Each `suspend operator fun invoke(...)` wraps blocking work in `withContext(@IoDispatcher)`. The VM just `viewModelScope.launch { useCase() }` — never thinks about dispatchers.
3. **CameraX bind on `Main.immediate`.** CameraX requires main-thread binding. Forced inside the bind use cases regardless of caller dispatcher.
4. **Mutable hardware state lives in a singleton repository.** `CameraSessionRepository` holds the live `Camera`, `ImageCapture`, `VideoCapture`, `SurfaceRequest`, `Recording`, `DualCameraSession`, `DualVideoEncoder`, and `DualPreviewTarget` handles as a `StateFlow<CameraSessionState>`. Use cases mutate via narrow setters; the VM observes derived fields.
5. **CameraX provider wrapped.** `CameraProviderRepository` interface (impl: `DefaultCameraProviderRepository`) hides `ProcessCameraProvider.awaitInstance(...)` and `bindToLifecycle(...)` behind injected calls. The impl injects `@ApplicationContext` itself so `awaitProvider()` takes no parameters — Context does not get threaded through use cases. Tests can fake it.
6. **MediaStore writes go through a gateway.** `MediaStoreGateway` (`data/media/MediaStoreGateway.kt`) is a `@Singleton` injected with `@ApplicationContext`. It owns ContentValues + RELATIVE_PATH + MIME scaffolding for image/video inserts, exposes `mainExecutor`, hides CameraX's `prepareRecording(context, ...)` Context dependency, and centralizes the dual-encoder pending-video lifecycle (`insertPendingVideo` / `finalizePendingVideo`, with Q-only IS_PENDING branching). Use cases inject the gateway instead of raw `Context`. Gallery reads stay in `LocalMediaRepository` (different role: cursor scans).
7. **Dispatcher qualifiers.** `@IoDispatcher` / `@DefaultDispatcher` provided by `DispatcherModule`. Tests substitute `UnconfinedTestDispatcher`.

## Layout

```
data/camera/
├── CameraProviderRepository.kt          ← interface (awaitProvider() takes no Context)
├── DefaultCameraProviderRepository.kt   ← wraps ProcessCameraProvider singleton; holds @ApplicationContext
├── CameraSessionRepository.kt           ← interface (StateFlow + setters)
├── DefaultCameraSessionRepository.kt    ← singleton impl
└── CameraSessionState.kt                ← data class snapshot + DualPreviewTarget

data/media/
├── MediaRepository.kt                   ← interface (gallery reads)
├── LocalMediaRepository.kt              ← MediaStore cursor scans; owns ContentResolver for reads
├── MediaStoreGateway.kt                 ← @Singleton write seam: image/video output options, mainExecutor,
│                                          prepareVideoRecording, insertPending/finalizePending video
└── MediaConstants.kt                    ← IMAGE_PREFIX / VIDEO_PREFIX

di/
├── DispatcherModule.kt                  ← @Provides @IoDispatcher / @DefaultDispatcher
├── CameraDataModule.kt                  ← @Binds for both camera repos
├── MediaModule.kt                       ← @Binds MediaRepository (unchanged)
└── qualifiers/Dispatchers.kt            ← @IoDispatcher, @DefaultDispatcher annotations

ui/features/camera/usecase/
├── StartCameraUseCase.kt                ← orchestrator: awaits provider → picks dual or single → routes
├── StopCameraUseCase.kt                 ← unbinds, releases dual session, clears repo
├── BindSingleCameraUseCase.kt           ← Preview + ImageCapture(ZSL) + VideoCapture(HIGHEST)
├── BindDualCameraUseCase.kt             ← waits for DualPreviewTarget, starts DualCameraSession
├── CapturePhotoUseCase.kt               ← MediaStore insert + ImageCapture.takePicture (suspendCancellableCoroutine)
├── ToggleVideoRecordingUseCase.kt       ← single-cam start/stop (returns sealed Result)
├── ToggleDualRecordingUseCase.kt        ← dual-cam GL encoder start/stop (returns sealed Result)
├── StopDualRecordingIfActiveUseCase.kt  ← cleanup helper (mode switch + onCleared)
├── ToggleCameraFacingUseCase.kt         ← dual: live primary/PiP swap; single: returns SingleFlip sentinel
├── ToggleFlashUseCase.kt                ← cameraControl.enableTorch
├── CycleZoomUseCase.kt                  ← next preset zoom level
├── SetDisplayRotationUseCase.kt         ← pushes rotation into repo + dual session
└── CanBindConcurrentCamerasUseCase.kt   ← provider.availableConcurrentCameraInfos check

ui/features/gallery/usecase/
├── LoadMediaUseCase.kt                  ← repo.getAllMedia() on @IoDispatcher → Result<List<...>>
└── DeleteMediaUseCase.kt                ← repo.deleteMedia(...) on @IoDispatcher → Boolean
```

## Why a `CameraSessionRepository` instead of leaving handles in the VM

The VM owned a `Camera?`, `ImageCapture?`, `VideoCapture<Recorder>?`, `Recording?`, `DualCameraSession?`, and `DualVideoEncoder?`. Every use case that needed one of those would have had to take it as a parameter — pushing the same state-marshalling logic back into the VM. Putting them in a singleton `StateFlow<CameraSessionState>` means:

- Use cases pull what they need (`sessionRepository.state.value.camera?.cameraControl`).
- Result flows are derived in the VM with `.map { it.surfaceRequest }` → no manual setter calls per field.
- State survives a brief VM teardown (process-scoped) — handy if we ever add multi-screen camera flows.

The trade-off: any code path that forgets to clean up via `StopCameraUseCase` leaks a hardware handle. `onCleared` always calls `stopCamera()`, so this is bounded.

## Returning sealed `Result` from action use cases

Three use cases return their own sealed `Result` union instead of throwing. Each variant maps to a distinct UI follow-up the VM needs to perform:

### `StartCameraUseCase.Result`

```kotlin
sealed interface Result {
    data object Single : Result                              // single-cam bound
    data class Dual(val session: DualCameraSession) : Result // dual-cam bound; VM stores session ref
    data class DualUnsupported(val fallbackToSingle: Single) : Result
                                                             // wanted dual but device/perm blocked it;
                                                             // fell back to single. VM shows snackbar
                                                             // and flips dualEnabled off in UiState.
    data class Failed(val reason: String) : Result          // provider await or bind threw
}
```

The orchestrator handles the gating internally: dual is attempted only when `selectedMode == Video && useDualCamera && canBindConcurrentCameras(...)`, and falls back to single on `BindDualCameraUseCase` failure. The VM only has to switch on the outer Result.

### `ToggleVideoRecordingUseCase.Result` / `ToggleDualRecordingUseCase.Result`

```kotlin
// single-cam
sealed interface Result {
    data object Started : Result
    data object Stopped : Result
    data class Failed(val reason: String) : Result
}

// dual-cam (same shape, Started carries the encoder handle)
sealed interface Result {
    data class Started(val encoder: DualVideoEncoder) : Result
    data object Stopped : Result
    data class Failed(val reason: String) : Result
}
```

The VM does:

```kotlin
when (val r = toggleVideoRecordingUseCase()) {
    is Result.Started -> { _uiState.update { it.copy(isRecording = true) }; _snackbar.send("Recording started") }
    is Result.Stopped -> { _uiState.update { it.copy(isRecording = false) }; _snackbar.send("Recording stopped") }
    is Result.Failed  -> _snackbar.send(r.reason)
}
```

Snackbar messages and UI flag updates stay in one place (the VM); the use case owns the state transition.

### Why not `kotlin.Result<T>` everywhere

`CapturePhotoUseCase` returns `kotlin.Result<Uri?>` because the only outcomes are success-with-URI or failure-with-throwable. The toggle use cases return sealed unions because Started/Stopped are **both** success outcomes that demand different UI handling — `kotlin.Result` would collapse that distinction.

## Threading invariants

| Operation | Where it happens | Dispatcher |
|-----------|------------------|------------|
| `ProcessCameraProvider.awaitInstance(context)` | `DefaultCameraProviderRepository.awaitProvider()` (called by `StartCameraUseCase`) | suspend-safe (CameraX hops internally) |
| `provider.bindToLifecycle(...)` | `BindSingle/DualCameraUseCase` | `Dispatchers.Main.immediate` (CameraX requirement) |
| `MediaStoreGateway.imageOutputOptions / videoOutputOptions` (ContentValues build + `MediaStore.insert` under the hood) | `CapturePhotoUseCase`, `ToggleVideoRecordingUseCase` | `@IoDispatcher` |
| `MediaCodec.configure(...)` + `createInputSurface()` + `MediaStoreGateway.insertPendingVideo` | `DualVideoEncoder.start()` (called from `ToggleDualRecordingUseCase`) | DualVideoEncoder owns its own HandlerThreads — use case is sync. **SDK gate**: ToggleDualRecordingUseCase early-returns `Result.Failed` on `Build.VERSION.SDK_INT < O` (MediaMuxer FD ctor + IS_PENDING are API 26+). |
| `ContentResolver.delete(...)` | `DeleteMediaUseCase` | `@IoDispatcher` |
| `MediaRepository.getAllMedia()` | `LoadMediaUseCase` | `@IoDispatcher` (repo also wraps internally; outer wrap lets tests fake the dispatcher) |
| `cameraControl.enableTorch/setZoomRatio` | `ToggleFlashUseCase`, `CycleZoomUseCase` | caller thread (returns `ListenableFuture` we ignore) |
| State mutation in `CameraSessionRepository` | All use cases | caller thread — `MutableStateFlow.update` is lock-free |

## Context injection: where it lives, where it doesn't

`@ApplicationContext Context` is injected in **only two places** in the camera/media stack:

- `DefaultCameraProviderRepository` — needs Context for `ProcessCameraProvider.awaitInstance(...)`.
- `MediaStoreGateway` — needs Context for `contentResolver`, `ContextCompat.getMainExecutor(...)`, and CameraX's `prepareRecording(context, ...)`. Also used by `LocalMediaRepository` for the same `contentResolver`, but that injection stays in the read-side repo because it owns cursor scans, not writes.

Use cases inject `MediaStoreGateway` (writes) or the relevant repository (reads) — never raw `Context`. `CameraViewModel` injects `@ApplicationContext context: Context` transiently in its init block for one `PackageManager.hasSystemFeature(FEATURE_CAMERA_CONCURRENT)` check (not stored as a field, no leak risk).

This shape replaces an earlier layout where six different classes (the use cases above + `StartCameraUseCase`) each injected Context and threaded it through to `CameraProviderRepository.awaitProvider(context)` or to MediaStore inserts. The current shape keeps the Context footprint to the two repos that legitimately own it.

## Permission / API annotations

`@RequiresPermission(RECORD_AUDIO)` is on every site that touches `AudioRecord` / `MediaRecorder` (5 sites: `CameraViewModel.toggleRecording`, both record-toggle use cases, `DualVideoEncoder.start` and `.setupAudio`). Lint does not follow control flow into `MainActivity`'s accompanist-permissions gate; the annotation is what stops `MissingPermission` lint errors at the call site.

`@RequiresPermission(CAMERA)` is **not** added anywhere. CameraX's own `bindToLifecycle` is not lint-annotated either; the convention is to suppress at the bind site with `@SuppressLint("MissingPermission")` (see `DualCameraSession.start`) rather than annotate the chain. CAMERA is verified once at activity entry through the same permission gate.

`@RequiresApi(Build.VERSION_CODES.O)` is on `DualVideoEncoder.start` and `.setupMuxer` because `MediaMuxer(FileDescriptor, int)` and the `MediaStore.Video.Media.IS_PENDING` column are API 26+ / 29+. `minSdk = 24`, so a runtime gate is required — annotation alone documents the contract but does not stop execution. The gate lives in **two places**:

1. `CameraViewModel.toggleDualCamera()` — early-returns with snackbar "Dual recording requires Android 8.0+" so the user can't even flip the dual switch on pre-O.
2. `ToggleDualRecordingUseCase.invoke()` — defensive early-return with `Result.Failed("Dual recording requires Android 8.0+")` if the toggle is somehow already on.

## What stays in the ViewModel

Even after the refactor, some things live in the VM:

- **`uiState: StateFlow<CameraUiState>`** — Compose binds to this. The repo's `CameraSessionState` is hardware-shaped, not UI-shaped (no `isRecording`, no `availableZoomLevels`, no `flashEnabled`). VM derives UI fields from repo flow + own mutations.
- **Snackbar `Channel<String>(CONFLATED)`** — UI-side concern; use cases return reasons and the VM decides which message to push.
- **Torch/Zoom LiveData observers.** `CameraInfo.torchState` and `zoomState` are `LiveData` (main-thread only). Observers re-attach in `attachCameraInfoObservers` whenever the camera handle changes. Use cases can't own these because Lifecycle observers don't belong on a singleton.
- **Compose surface ready/changed/destroyed callbacks** — thin pass-throughs to the session repo (no `_useCase_` per callback to avoid file sprawl). The VM's `onDualPreviewSurfaceReady(...)` also forwards directly to the dual session for eglSurface recreate; turning this into a use case would just wrap one line of indirection.
- **PiP placement forwarders.** `setPipPlacementLive(cx, cy, w)` and `commitPipPlacement(cx, cy, w)` route gesture state from `PipDragOverlay` to the dual session's `setPipPlacement(...)` (which writes the renderer's `@Volatile` fields). Live calls **deliberately do not** touch `_uiState` — the whole point of the split is to keep the gesture hot path off the recomposition path. Only `commitPipPlacement` writes `_uiState` (one recomposition per gesture, on release). Not extracted into a use case: zero blocking work, zero dispatcher hop, and the renderer field write IS the side effect. Wrapping it in a `class PipPlacementUseCase` would add a constructor and an indirection for two field writes. See `docs/06-live-dual-swap.md` → "PiP placement" for the full state-flow diagram.

## Test surface

Each use case is a `class` with `@Inject constructor`, dependencies as ctor args. Test setup:

```kotlin
val fakeProviderRepo = FakeCameraProviderRepository()
val fakeSessionRepo = DefaultCameraSessionRepository()    // safe to use real one
val fakeMediaStore = FakeMediaStoreGateway()              // or real with Robolectric
val testDispatcher = UnconfinedTestDispatcher()
val useCase = CapturePhotoUseCase(fakeSessionRepo, fakeMediaStore, testDispatcher)

fakeSessionRepo.setSingleCameraBinding(fakeCamera, fakeImageCapture, null)
val result = useCase()                                     // synchronous because TestDispatcher
assertTrue(result.isSuccess)
```

No Hilt needed for unit tests. The VM is still Hilt-injected but the use cases mock out trivially.

## Adding a new camera action

1. Add `Foo` use case in `ui/features/camera/usecase/Foo.kt` with `@Inject constructor`. Pull state from `CameraSessionRepository`; inject `MediaStoreGateway` if you need to write to MediaStore; wrap blocking work in `withContext(@IoDispatcher)`. **Do not** inject raw `@ApplicationContext` — extend the gateway instead if you need a new MediaStore operation.
2. Add a method to `CameraViewModel` that does `viewModelScope.launch { foo() }`.
3. Bind the method into `CameraScreen`'s `ModeSelectorRow` (or wherever the trigger lives).
4. No DI changes — `@Inject constructor` is auto-wired.

## Adding a new repository dependency

If a use case needs something outside the existing repos (e.g. analytics, network), wrap it in an interface + `@Binds` in a new module under `di/`. Don't grow `CameraSessionRepository` to hold non-session state.
