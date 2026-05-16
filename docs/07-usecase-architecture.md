# Use-Case Architecture (Camera + Gallery)

## The problem

`CameraViewModel.kt` had grown to ~580 LoC: CameraX bind logic, MediaStore inserts, `WindowManager` rotation reads, `ContentResolver` calls, `DualVideoEncoder` lifecycle, observer wiring, and UI state mutation all sat in one class. Several methods blocked the main thread (MediaStore inserts inside `capturePhoto`, codec setup inside `startDualRecording`). Tests would have needed full Hilt + Robolectric.

`GalleryViewModel.kt` was smaller but did the same: hit `MediaRepository` directly, no dispatcher injection, no way to fake repository in tests without subclassing the VM.

## Design rules

1. **Per-action use cases.** One file per public VM method. Easy to spot the surface area; easy to test in isolation.
2. **Use cases own threading.** Each `suspend operator fun invoke(...)` wraps blocking work in `withContext(@IoDispatcher)`. The VM just `viewModelScope.launch { useCase() }` — never thinks about dispatchers.
3. **CameraX bind on `Main.immediate`.** CameraX requires main-thread binding. Forced inside the bind use cases regardless of caller dispatcher.
4. **Mutable hardware state lives in a singleton repository.** `CameraSessionRepository` holds the live `Camera`, `ImageCapture`, `VideoCapture`, `SurfaceRequest`, `Recording`, `DualCameraSession`, `DualVideoEncoder`, and `DualPreviewTarget` handles as a `StateFlow<CameraSessionState>`. Use cases mutate via narrow setters; the VM observes derived fields.
5. **CameraX provider wrapped.** `CameraProviderRepository` interface (impl: `DefaultCameraProviderRepository`) hides `ProcessCameraProvider.awaitInstance(...)` and `bindToLifecycle(...)` behind injected calls. Tests can fake it.
6. **Dispatcher qualifiers.** `@IoDispatcher` / `@DefaultDispatcher` provided by `DispatcherModule`. Tests substitute `UnconfinedTestDispatcher`.

## Layout

```
data/camera/
├── CameraProviderRepository.kt          ← interface
├── DefaultCameraProviderRepository.kt   ← wraps ProcessCameraProvider singleton
├── CameraSessionRepository.kt           ← interface (StateFlow + setters)
├── DefaultCameraSessionRepository.kt    ← singleton impl
└── CameraSessionState.kt                ← data class snapshot + DualPreviewTarget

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

`ToggleVideoRecordingUseCase` and `ToggleDualRecordingUseCase` return a sealed `Result` (`Started`/`Stopped`/`Failed(reason)`) instead of throwing. The VM does:

```kotlin
when (val r = toggleVideoRecordingUseCase()) {
    is Result.Started -> { _uiState.update { it.copy(isRecording = true) }; _snackbar.send("Recording started") }
    is Result.Stopped -> { _uiState.update { it.copy(isRecording = false) }; _snackbar.send("Recording stopped") }
    is Result.Failed  -> _snackbar.send(r.reason)
}
```

This keeps the snackbar messages and UI flag updates in one place (the VM), while the use case owns the state transition. Compare to `CapturePhotoUseCase` which returns `kotlin.Result<Uri?>` because the only outcome is success-with-URI or failure-with-throwable.

## Threading invariants

| Operation | Where it happens | Dispatcher |
|-----------|------------------|------------|
| `ProcessCameraProvider.awaitInstance(context)` | `StartCameraUseCase` | suspend-safe (CameraX hops internally) |
| `provider.bindToLifecycle(...)` | `BindSingle/DualCameraUseCase` | `Dispatchers.Main.immediate` (CameraX requirement) |
| `MediaStore.insert(...)` | `CapturePhotoUseCase`, `ToggleVideoRecordingUseCase` | `@IoDispatcher` |
| `MediaCodec.configure(...)` + `createInputSurface()` | `DualVideoEncoder.start()` (called from `ToggleDualRecordingUseCase`) | DualVideoEncoder owns its own HandlerThreads — use case is sync |
| `ContentResolver.delete(...)` | `DeleteMediaUseCase` | `@IoDispatcher` |
| `MediaRepository.getAllMedia()` | `LoadMediaUseCase` | `@IoDispatcher` (repo also wraps internally; outer wrap lets tests fake the dispatcher) |
| `cameraControl.enableTorch/setZoomRatio` | `ToggleFlashUseCase`, `CycleZoomUseCase` | caller thread (returns `ListenableFuture` we ignore) |
| State mutation in `CameraSessionRepository` | All use cases | caller thread — `MutableStateFlow.update` is lock-free |

## What stays in the ViewModel

Even after the refactor, some things live in the VM:

- **`uiState: StateFlow<CameraUiState>`** — Compose binds to this. The repo's `CameraSessionState` is hardware-shaped, not UI-shaped (no `isRecording`, no `availableZoomLevels`, no `flashEnabled`). VM derives UI fields from repo flow + own mutations.
- **Snackbar `Channel<String>(CONFLATED)`** — UI-side concern; use cases return reasons and the VM decides which message to push.
- **Torch/Zoom LiveData observers.** `CameraInfo.torchState` and `zoomState` are `LiveData` (main-thread only). Observers re-attach in `attachCameraInfoObservers` whenever the camera handle changes. Use cases can't own these because Lifecycle observers don't belong on a singleton.
- **Compose surface ready/changed/destroyed callbacks** — thin pass-throughs to the session repo (no `_useCase_` per callback to avoid file sprawl). The VM's `onDualPreviewSurfaceReady(...)` also forwards directly to the dual session for eglSurface recreate; turning this into a use case would just wrap one line of indirection.

## Test surface

Each use case is a `class` with `@Inject constructor`, dependencies as ctor args. Test setup:

```kotlin
val fakeProviderRepo = FakeCameraProviderRepository()
val fakeSessionRepo = DefaultCameraSessionRepository()    // safe to use real one
val testDispatcher = UnconfinedTestDispatcher()
val useCase = CapturePhotoUseCase(fakeSessionRepo, context, testDispatcher)

fakeSessionRepo.setSingleCameraBinding(fakeCamera, fakeImageCapture, null)
val result = useCase()                                     // synchronous because TestDispatcher
assertTrue(result.isSuccess)
```

No Hilt needed for unit tests. The VM is still Hilt-injected but the use cases mock out trivially.

## Adding a new camera action

1. Add `Foo` use case in `ui/features/camera/usecase/Foo.kt` with `@Inject constructor`. Pull state from `CameraSessionRepository`; wrap blocking work in `withContext(@IoDispatcher)`.
2. Add a method to `CameraViewModel` that does `viewModelScope.launch { foo() }`.
3. Bind the method into `CameraScreen`'s `ModeSelectorRow` (or wherever the trigger lives).
4. No DI changes — `@Inject constructor` is auto-wired.

## Adding a new repository dependency

If a use case needs something outside the existing repos (e.g. analytics, network), wrap it in an interface + `@Binds` in a new module under `di/`. Don't grow `CameraSessionRepository` to hold non-session state.
