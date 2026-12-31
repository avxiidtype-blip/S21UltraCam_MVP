# Processing Gallery update

## What changed

- Replaced the fourth bottom-navigation label `IDs` with `Галерея`.
- Tapping `Галерея` opens an in-app recent-processing queue; long-pressing it still opens the diagnostics dialog.
- A queue item is created when the shutter accepts a capture. The shutter is temporarily disabled so progress callbacks cannot be attributed to the wrong photo.
- `Camera2Controller` now returns whether the capture request was successfully queued.
- Real `onProgress` callbacks update the card stage and percentage. A moving scan beam and progress ring animate over the preview thumbnail while processing is active.
- A successful JPEG result changes the card to `ГОТОВО`, stores its URI, and asynchronously replaces the preview thumbnail with a small thumbnail of the final JPEG.
- Capture / RAW processing / save errors mark the card as failed.
- The queue is session-only for now (up to 20 entries). The actual JPEG/DNG files continue to be saved in `DCIM/S21UltraCam` as before.

## Important scope note

This update adds the gallery UI and truthful progress reporting for the processing stages that already exist in the project. It does **not** add an AI model, AI semantic segmentation, generative zoom, or a new reconstruction algorithm. The gallery footer explicitly says that the AI stage will appear once a real model is connected. The animated scan line is a visual treatment of the current processing state, not a fabricated AI progress measurement.

## Main files

- `ProcessingGalleryStore.kt` — in-memory processing queue and states.
- `ProcessingGalleryDialog.kt` — gallery screen, cards, progress bars, and scan animation.
- `MainActivity.kt` — navigation and camera callback integration.
- `Camera2controller.kt` — `takePhoto()` now returns `Boolean` to indicate whether the request was queued.

## Build verification

The XML resources parse successfully and the Kotlin sources passed a parser-level syntax check. A full Android Gradle build was not run because this environment does not contain Gradle, the Android SDK, or `android.jar`. Build and test on the project's normal Android Studio / GitHub Actions setup before installing on the phone.
