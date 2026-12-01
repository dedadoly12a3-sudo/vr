# Native port status — 1.2.3

| Feature | Status | Notes |
|---|---|---|
| Native Android project | Implemented in source | Kotlin / Gradle; Unity is not required |
| ARCore 6DoF camera passthrough | Implemented in source, unbuilt | ARCore + OpenGL ES; requires an ARCore-supported phone |
| World-anchored screen panel | Implemented in source, unbuilt | ARCore pose anchor; MediaProjection texture |
| Live phone screen capture | Implemented in source, unbuilt | Android MediaProjection consent + foreground service |
| Touch move / resize | Implemented in source, unbuilt | ARCore mode and CameraX fallback mode |
| Native ONNX hand inference | Implemented in source, runtime unverified | BlazePalm 2016-anchor detector + 21-landmark model; ONNX Runtime Android |
| Pinch-to-drag | Implemented in source, runtime unverified | 0.40 close / release only above 0.80; three consecutive hand detections to acquire |
| Camera orientation mapping | Implemented in source, device validation required | ARCore path uses rear-camera sensor orientation and display rotation; CameraX fallback rotates ImageProxy frames upright |
| Unsupported ARCore devices | Implemented in source as a 3DoF fallback | CameraX live camera preview + ONNX tracking + movable screen overlay; no plane detection or true 6DoF world anchors |
| Pointing / ray selection | Not implemented | No pointing gesture interaction yet |
| Debug APK | Not built | This workspace has no Android SDK / build-tools / Gradle distribution and no network access to install them |
| ONNX runtime validation | Not run | Requires Android build and an actual Android device; model graph tensor counts and zero-input output sizes are checked by a startup inference self-test |
| Physical-device gesture / orientation tests | Not run | Requires camera-equipped Android phones, including one ARCore-unsupported device for fallback validation |

## 1.2.3 source changes

- Added a CameraX fallback path for devices that do not support ARCore. It shows a live rear-camera preview, uses the same bundled ONNX models for hand landmarks, and displays the captured phone screen as a movable/resizable 2D overlay. It is explicitly 3DoF and does not claim ARCore plane tracking or world-locked anchors.
- Added camera image rotation handling for CameraX and sensor/display rotation mapping for ARCore hand cursor coordinates.
- Added detector search throttling (200 ms) to reduce repeated palm-detector work when no hand is currently tracked.
- Added a shared, unit-testable pinch hysteresis gate and tests for acquisition, release, and hand-loss reset.
- Added a startup ONNX self-test that executes both bundled graphs with correctly shaped zero-input tensors and checks detector/landmark output sizes; closes ONNX resources more safely.
- Updated GitHub Actions to run JVM unit tests before building the debug APK.

## Validation boundary

The ZIP archive can be checked locally, and pure Kotlin pinch-gate tests can run with the local Kotlin compiler. These checks do not replace Android Gradle compilation, ONNX Runtime execution, CameraX/ARCore runtime checks, or physical-device testing. Do not treat this source milestone as a tested APK.
