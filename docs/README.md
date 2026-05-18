# Popp Docs

Popp is a small Android camera app built on Jetpack Compose + CameraX. The point of this folder is to capture *how* each piece works, not just *that* it works — so the same notes can later be lifted into blog posts about building a modern camera app on the alpha CameraX stack.

Each doc is self-contained, hybrid-style: a short narrative explaining the "why", followed by the technical bits with key code snippets.

## Reading order

1. [Camera preview pipeline](./01-camera-preview.md) — how a Compose UI gets a live camera feed.
2. [Photo & video capture](./02-photo-and-video-capture.md) — single-camera capture and writing to scoped storage.
3. [Concurrent (dual) camera](./03-concurrent-camera.md) — front + back at the same time, behind one preview surface (legacy `ConcurrentCamera` path).
4. [Recording the dual feed](./04-concurrent-video-recording.md) — saving the picture-in-picture preview as a single MP4.
5. [Permission handling](./05-permissions.md) — Accompanist + sealed-enum queue gating the entire app.
6. [Live dual-camera swap](./06-live-dual-swap.md) — replacing `ConcurrentCamera` with a GLES + MediaCodec pipeline so primary/PiP can flip mid-recording with no file split.

## Stack snapshot

- Kotlin 2.3.0, AGP 9.0.0, JDK 21, compileSdk 36, minSdk 24.
- Compose BOM 2026.01.00, Material3 1.5.0-alpha12.
- CameraX 1.6.0-alpha02 (Preview, ImageCapture, VideoCapture, ConcurrentCamera, CompositionSettings).
- Hilt for DI, Navigation3 for backstack.
