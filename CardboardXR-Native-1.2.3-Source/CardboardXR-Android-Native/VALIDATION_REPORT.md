# CardboardXR Native 1.2.3 — validation report

## Checks completed in this workspace

- Source archive from the previous milestone was unpacked and inspected.
- `AndroidManifest.xml` parses as valid XML.
- Both bundled ONNX files are present in `app/src/main/assets/models/`.
- The pure Kotlin `PinchGate` and `CameraOrientationMapper` classes compile with the local Kotlin compiler.
- Manual executable checks passed for pinch acquisition/release/hand-loss reset and rear-camera orientation mapping.
- Kotlin source files were parsed by the local compiler with no parser/syntax diagnostics. A full Android type-check was not possible because Android/ARCore/CameraX/ONNX dependencies are unavailable locally.

## Not completed / cannot be claimed

- `gradle :app:testDebugUnitTest` was not run.
- `gradle :app:assembleDebug` was not run; there is no Gradle installation, Android SDK, or Android Build Tools in this environment, and outbound network/DNS is unavailable to install them.
- The ONNX startup self-test is implemented in the app but was not executed here; it runs on the Android device when the hand-tracking engine is initialized.
- No ARCore phone, ARCore-unsupported phone, or Android emulator was available for physical/runtime testing.
- Camera orientation, CameraX fallback, MediaProjection frame display, inference latency, thermals, and pinch accuracy remain unverified on hardware.

## Expected CI build

The included `.github/workflows/android-apk.yml` installs Android SDK Platform 35 / Build Tools 35.0.0, runs JVM unit tests, builds `:app:assembleDebug`, and uploads `app-debug.apk` as the `CardboardXR-Native-debug-apk` workflow artifact. The workflow must be pushed to a GitHub repository and run there before an APK can be claimed as built.
