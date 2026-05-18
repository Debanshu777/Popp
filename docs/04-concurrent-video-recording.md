# Recording the Dual Camera Feed

> **Historical note.** This doc describes the recording path tied to the original
> `ConcurrentCamera` binding (see [doc 03](./03-concurrent-camera.md)). The current code
> records via a custom MediaCodec pipeline (see [doc 06](./06-live-dual-swap.md)) so
> mid-recording primary/PiP swaps land in the saved MP4. The "trade-offs" section near the
> bottom — especially the "Composition is fixed at bind time" bullet — is exactly what
> motivated the GL rewrite.

## The problem

Two cameras going at once is one thing on screen. Saving the result is the part that usually goes off the rails. The "obvious" approaches all suck:

- **Two `MediaRecorder`s, two files.** Now you have to stitch them on a background thread, deal with audio drift, and write a UI to "open the dual recording" that has to play two files in sync. Ugh.
- **One `MediaRecorder` + manual composition with `MediaMuxer`.** You're hand-rolling NV21/YUV blits, tracking timestamps, and reinventing what the encoder hardware already does for you.
- **FFmpeg post-process.** Adds a 10MB+ native binary, doubles encode time, kills battery, and you still need the two-file capture path.

Popp does none of that. The composited preview surface — the same one CameraX rendered the picture-in-picture into — *is* what gets handed to the encoder. One file, one encoder, one audio track. The recording code is identical to single-camera video recording. That's the whole point.

## The setup (recap)

From the dual binding: a single `Preview` and a single `VideoCapture` live in one `UseCaseGroup` shared between both `SingleCameraConfig`s. CameraX's concurrent session composites the two cameras (per `CompositionSettings`) into the surface backing both the viewfinder and the encoder.

```kotlin
val recorder = Recorder.Builder()
    .setQualitySelector(QualitySelector.from(Quality.HD))   // 720p in dual mode
    .build()
val videoCaptureUseCase = VideoCapture.withOutput(recorder)

val sharedUseCases = UseCaseGroup.Builder()
    .addUseCase(preview)
    .addUseCase(videoCaptureUseCase)
    .build()
```

By the time the recorder receives a frame, that frame is already the composited fill+PiP image. CameraX did the merge — you don't.

## Starting the recording

Same call, same builder, same `MediaStore` plumbing as single-camera video. The output ends up in `DCIM/Popp` with the same `POPP_VID_<timestamp>.mp4` prefix, so it shows up in the in-app gallery alongside regular videos with no extra wiring.

```kotlin
val name = "${MediaConstants.VIDEO_PREFIX}${System.currentTimeMillis()}.mp4"
val contentValues = ContentValues().apply {
    put(MediaStore.Video.Media.DISPLAY_NAME, name)
    put(MediaStore.Video.Media.MIME_TYPE,    "video/mp4")
    put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Popp")
    put(MediaStore.Video.Media.DATE_TAKEN,   System.currentTimeMillis())
    put(MediaStore.Video.Media.DATE_ADDED,   System.currentTimeMillis() / 1000)
}

val outputOptions = MediaStoreOutputOptions.Builder(
    context.contentResolver,
    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
).setContentValues(contentValues).build()

val recording = capture.output
    .prepareRecording(context, outputOptions)
    .withAudioEnabled()
    .start(ContextCompat.getMainExecutor(context)) { /* events */ }

_activeRecording.value = recording
```

That's the same `toggleRecording` body that handles single-camera video — there is no separate "dual recording" code path. The dual-ness is invisible to the recording layer; it's a property of how the cameras were *bound*, not how the recording is *captured*.

## What the resulting MP4 looks like

- Single MP4 in `DCIM/Popp/POPP_VID_<ts>.mp4`.
- 720p (HD), one video track, one audio track.
- Frame contents already include the picture-in-picture (PiP rectangle drawn over the fill camera at the offset/scale set by `CompositionSettings`).
- Identical container & codec to single-camera videos, so playback works in any app — no special player required.
- Reads out of `MediaStore.Video.Media.EXTERNAL_CONTENT_URI` like everything else, picked up by the `DISPLAY_NAME LIKE 'POPP_VID_%'` selection in the gallery repository.

## Why this is "boring" in the best way

Because the composition lives in CameraX, the rest of the app stack never had to learn that dual mode exists:

- `MediaStore` writes — same builder, same URI, same prefix.
- Gallery query — same `LIKE` clause, same row shape.
- Player UI — same `MediaDescriptor.Content.Video`, same thumbnail loader.
- Repository merge — same `(images + videos).sortedByDescending { it.dateAdded }`.

The only thing that changed for "dual" was the *binding*; everything downstream stayed put.

## Trade-offs you inherit

- **720p ceiling.** Concurrent video can't run at `HIGHEST`. If you need 4K, you cannot also have dual. Pick one.
- **Single audio track.** One `Recording` means one mic input — no separate front/back audio mixing.
- **Composition is fixed at bind time.** You can flip primary/PiP via rebind (and Popp does, by toggling `dualBackPrimary` and letting `LifecycleStartEffect` re-bind), but you cannot smoothly animate the PiP from one corner to another mid-recording. Mid-recording rebind is blocked on purpose, since it would create a new encoder while the old recording keeps writing stale composition.
- **No still capture in dual.** `ImageCapture` is `null` while concurrent is bound — the only way to grab a still in dual mode would be to read a frame out of the Preview surface, which Popp doesn't do.

## Stop / cleanup

Stop is a method on the handle returned at start time, and the same `StateFlow<Recording?>` flips back to `null`:

```kotlin
val current = _activeRecording.value
if (current != null) {
    current.stop()
    _activeRecording.value = null
    _uiState.update { it.copy(isRecording = false) }
    _snackbarMessage.trySend("Recording stopped")
    return
}
```

`onCleared` in the ViewModel also calls `stop()` defensively, so a recording that survives configuration changes still gets finalized when the ViewModel goes away — otherwise the MP4 would be left with no `moov` atom and unplayable.

## Future blog angle

> *"How to record picture-in-picture video on Android without a single line of muxer code: `ConcurrentCamera` + `CompositionSettings` make the encoder do the work, and your recording path becomes the same five lines you'd write for any other CameraX video."*
