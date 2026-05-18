# Photo & Video Capture (Single Camera)

## The problem

On modern Android, apps shouldn't be writing files into arbitrary directories. Scoped storage means you go through `MediaStore` and let the system place the file. The trade-off: the file *also* shows up in the user's gallery app, mixed in with everything else they've ever shot. Popp wants its own in-app gallery to show **only** Popp captures, not random photos from elsewhere on the device.

The trick is a filename convention. Every Popp file starts with a known prefix, and the gallery query filters by `DISPLAY_NAME LIKE 'PREFIX%'`. The capture path writes the prefix; the read path filters by it. Prefixes are `POPP_IMG_` for photos and `POPP_VID_` for videos — both must be preserved exactly when changing capture code, or the gallery silently goes blank for the affected media type.

## Use-case binding (recap)

In single-camera mode, Preview, ImageCapture, and VideoCapture are bound together up front. That means switching between Photo and Video is pure UI state — no `bindToLifecycle` call when you tap the segmented button.

```kotlin
val imageCaptureUseCase = ImageCapture.Builder()
    .setCaptureMode(ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG)
    .build()
val recorder = Recorder.Builder()
    .setQualitySelector(QualitySelector.from(Quality.HIGHEST))
    .build()
val videoCaptureUseCase = VideoCapture.withOutput(recorder)
```

`ZERO_SHUTTER_LAG` matters because Popp is a tap-and-it's-saved camera; the user shouldn't perceive shutter lag.

## Photo: ContentValues + OutputFileOptions

Popp writes to `MediaStore.Images.Media.EXTERNAL_CONTENT_URI` under `RELATIVE_PATH = DCIM/Popp`. The orientation is captured from the current display rotation so the saved JPEG carries the right metadata. The ContentValues + `OutputFileOptions.Builder` scaffolding lives in `MediaStoreGateway.imageOutputOptions(name, orientation)` — the use case just asks for options and hands them to `takePicture`.

```kotlin
// CapturePhotoUseCase
val name = "${MediaConstants.IMAGE_PREFIX}${System.currentTimeMillis()}.jpg"
//                       ^ "POPP_IMG_"
val orientation = sessionRepository.state.value.displayRotationDegrees

val outputOptions = withContext(ioDispatcher) {
    mediaStore.imageOutputOptions(name, orientation)
}

capture.takePicture(
    outputOptions,
    mediaStore.mainExecutor,
    object : ImageCapture.OnImageSavedCallback {
        override fun onImageSaved(output: ImageCapture.OutputFileResults) { /* snackbar */ }
        override fun onError(exception: ImageCaptureException) { /* map error → snackbar */ }
    }
)
```

Under the hood, `mediaStore.imageOutputOptions(...)` builds:

```kotlin
val values = ContentValues().apply {
    put(MediaStore.Images.Media.DISPLAY_NAME, name)
    put(MediaStore.Images.Media.MIME_TYPE,    "image/jpeg")
    put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Popp")
    put(MediaStore.Images.Media.DATE_TAKEN,   System.currentTimeMillis())
    put(MediaStore.Images.Media.DATE_ADDED,   System.currentTimeMillis() / 1000)
    put(MediaStore.Images.Media.ORIENTATION,  orientationDegrees)
}
ImageCapture.OutputFileOptions.Builder(
    contentResolver,
    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
    values,
).build()
```

The same gateway exposes `mainExecutor` so the use case doesn't need a `Context` of its own. `takePicture` is fire-and-forget; the callback runs on the main executor so snackbar updates don't need an extra hop.

## Video: MediaStoreOutputOptions + Recorder

Same idea, different MediaStore table and a different builder. The `Recorder` is already attached to the bound `VideoCapture`; you just `prepareRecording` a fresh output for each session. The gateway hides the `Context` parameter that CameraX's `prepareRecording(context, options)` requires.

```kotlin
// ToggleVideoRecordingUseCase
val name = "${MediaConstants.VIDEO_PREFIX}${System.currentTimeMillis()}.mp4"
//                       ^ "POPP_VID_"

val outputOptions = withContext(ioDispatcher) {
    mediaStore.videoOutputOptions(name)
}

val recording = mediaStore.prepareVideoRecording(capture, outputOptions)
    .withAudioEnabled()
    .start(mediaStore.mainExecutor) { /* event listener */ }
```

`mediaStore.videoOutputOptions(...)` builds the same `MediaStoreOutputOptions.Builder(contentResolver, EXTERNAL_CONTENT_URI).setContentValues(values).build()` shape shown for photos, against `MediaStore.Video.Media`. `mediaStore.prepareVideoRecording(capture, options)` is a one-line wrapper around `capture.output.prepareRecording(context, options)` — the only reason it exists is to keep `Context` out of the use case.

The returned `Recording` handle is stashed in a `MutableStateFlow<Recording?>` so the UI knows whether the FAB should show "stop" vs "record", and the next tap calls `recording.stop()` to flush and finalize the MP4.

## The read side: filtering by prefix

The repository pulls images and videos in two queries and merges them, sorted by `DATE_ADDED DESC`. The selection clause is the entire reason the gallery is "Popp-only".

```kotlin
val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
val selectionArgs = arrayOf("${MediaConstants.IMAGE_PREFIX}%")  // or VIDEO_PREFIX

contentResolver.query(
    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
    projection,
    selection,
    selectionArgs,
    "${MediaStore.MediaColumns.DATE_ADDED} DESC"
)?.use { cursor ->
    while (cursor.moveToNext()) {
        val id = cursor.getLong(idColumn)
        val uri = ContentUris.withAppendedId(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id
        )
        // ...load thumbnail, build descriptor...
    }
}
```

A consequence worth noting: anything written *without* the prefix (e.g. by a future feature that bypasses this path) will be invisible to the in-app gallery. That's a feature, not a bug — but it's a sharp edge for whoever adds the next capture pathway.

## Constants

```kotlin
object MediaConstants {
    const val IMAGE_PREFIX = "POPP_IMG_"
    const val VIDEO_PREFIX = "POPP_VID_"
}
```

`MediaStoreGateway` adds one more:

```kotlin
const val RELATIVE_PATH = "DCIM/Popp"
```

Both prefixes share the `POPP_` stem. An earlier version used `POP_IMG_` for photos; that was renamed to `POPP_IMG_`. The gallery selection matches the current prefix only — legacy `POP_IMG_` files from older builds will not appear. Preserve both exact spellings if you change capture code.

## Where Context lives (and doesn't)

`Context` does **not** get threaded through capture use cases. `CapturePhotoUseCase` and `ToggleVideoRecordingUseCase` both inject `MediaStoreGateway` instead — the gateway holds the singleton `@ApplicationContext` and exposes only what the use case actually needs: `imageOutputOptions(name, orientation)`, `videoOutputOptions(name)`, `prepareVideoRecording(capture, options)`, `mainExecutor`. The dual-recording path uses the same gateway through `DualVideoEncoder` (see `docs/06-live-dual-swap.md`).

## Future blog angle

> *"Building a camera roll only your app can see: a 5-line `MediaStore` selection clause turns a filename prefix into a private gallery — without losing scoped-storage compliance or breaking the user's system gallery."*
