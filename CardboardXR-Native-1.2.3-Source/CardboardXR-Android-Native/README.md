# CardboardXR Native — Android rebuild

This is the native Android/Kotlin rebuild track for the supplied CardboardXR Unity project. It is independent of Unity. ARCore + OpenGL ES 2.0 provide the 6DoF AR path; CameraX provides a 3DoF camera fallback on devices that cannot use ARCore.

## Implemented in this source milestone

- Native Android application module (`com.brenpoly.cardboardxr`), min Android 10 / API 29.
- CameraX fallback path for ARCore-unsupported phones, with camera passthrough, sensor-based 3DoF parallax, ONNX hand input, and a movable screen overlay.
- ARCore session lifecycle and camera passthrough rendered with OpenGL ES.
- ARCore display-geometry UV transform for portrait/landscape camera rendering.
- Android MediaProjection consent flow and foreground service for capturing the phone display.
- Captured display frames are uploaded as a texture and rendered on a world-anchored floating panel in the AR camera view.
- On-screen controls to move the panel and change its size.
- Frame replacement/recycling to limit bitmap buildup; ImageReader work runs on a dedicated handler thread.
- The original palm detector and hand-landmarker ONNX assets are included under `app/src/main/assets/models/`.
- GitHub Actions workflow to produce a debug APK artifact when this project is pushed to a repository.

## Experimental / not yet verified

- A Kotlin/ONNX Runtime two-stage hand-inference pipeline is now present. It ports the palm detector anchor decoding, rotated landmark crop, 21-point output mapping, and thumb/index pinch ratio from the Unity source. It has passed a Kotlin syntax check against API stubs, but has **not** been compiled against the real Android/ONNX dependencies or run on a phone.
- Pinch-to-drag is wired to the floating panel in source; gesture accuracy and camera-image orientation still need physical-device validation.
- Pointing/ray selection is not implemented.
- A non-ARCore camera fallback is not implemented. Devices must be ARCore-supported.
- This environment has Java but no Android SDK, Gradle installation, Android build tools, or network access. Therefore no APK build, emulator run, or physical-device validation has been performed here.

## Build a debug APK

### Android Studio (Windows)

1. Install Android Studio and Android SDK Platform 35 / Build Tools 35.
2. Open the `CardboardXR-Android-Native` folder as an existing Gradle project.
3. Allow Gradle sync to complete (Android Studio downloads the Android Gradle Plugin and dependencies).
4. Select **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
5. The debug APK should be at `app/build/outputs/apk/debug/app-debug.apk` if the build succeeds.

You can also run `BUILD_APK_WINDOWS.bat` if a compatible Gradle command is installed and available on PATH.

### GitHub Actions

Push this project to a GitHub repository and run the **Build CardboardXR APK** workflow (or push to `main`, `master`, or a `native-*` branch). On success, download the `CardboardXR-Native-debug-apk` artifact from the workflow run.

## First launch

- Install on an ARCore-supported Android phone running Android 10 or newer.
- Grant camera permission and install/update Google Play Services for AR if Android requests it.
- Tap **مشاركة شاشة الهاتف داخل AR** and approve the system screen-capture prompt.
- Use the arrows and +/- controls or pinch with thumb and index finger to move the floating panel; touchscreen drag and pinch remain available.
- Use **إيقاف تتبع اليد** if you want to disable camera-based hand inference.
- Tap **إيقاف المشاركة** to stop capture. Android may show a persistent capture notification while sharing is active.

## Platform limitations

- ARCore is required for full 6DoF tracking, plane detection, and a world-anchored panel. Unsupported phones use the CameraX 3DoF fallback, where the screen panel is a movable overlay over the live camera preview.
- Android requires explicit user consent for each MediaProjection session. Protected/DRM content may be blank.
- This is still an unbuilt development source milestone. A debug APK must first pass the included CI build; a release APK additionally requires signing configuration and device testing.


## Native preview update 1.2.1

- The AR surface now supports one-finger drag and two-finger pinch resizing of the floating screen panel.
- The panel is hidden until a real screen-capture frame arrives, instead of drawing an empty black quad.
- OpenGL shader compilation and program linking now report explicit failures.
- Screen capture delivery is throttled to approximately 15 FPS to reduce CPU and memory pressure, and duplicate service starts are ignored.

Camera AR, MediaProjection, panel rendering, and gestures remain source-level implementations pending an Android build and physical-device validation. The included ONNX files are not yet connected to a native inference pipeline; camera-based 21-landmark tracking and pinch/point gestures are not claimed as working.


## Native hand tracking (1.2.2)

The Android port now includes an ONNX Runtime inference path that consumes ARCore camera frames, runs the bundled palm detector and 21-point landmark model, and uses thumb/index pinch distance to drag the floating AR panel. The pipeline is based on the original Unity `PalmDecoder`, `Letterbox`, `HandRegion`, and `PinchSensor` logic. It is still marked experimental until a successful Android build and physical-device validation confirm model tensor layouts, orientation, performance, and gesture stability.


## Native fallback and validation update 1.2.3

- Devices reported as unsupported by ARCore now switch to a CameraX rear-camera preview fallback instead of stopping at the unsupported-device message. In fallback mode, the phone screen is displayed as a movable/resizable 2D overlay over the live camera preview, and the bundled ONNX hand models are used for pinch-to-drag. This fallback is 3DoF only: it does not provide ARCore plane detection or a world-locked 6DoF anchor.
- CameraX ImageProxy frames are rotated upright before ONNX inference. In ARCore mode, the hand cursor coordinates are mapped using the rear camera sensor orientation and current display rotation. These mappings still require physical-device validation.
- Palm detector search is throttled to 200 ms while no hand is tracked. Pinch acquisition/release follows the original camera pinch rule (three consecutive hand detections, close below 0.40 palm widths, release above 0.80) in a shared hysteresis gate with JVM unit tests.
- ONNX startup now executes both bundled models with correctly shaped zero-input tensors and checks the detector anchor and 21-landmark output sizes. This catches incompatible model graphs on-device, but it does not measure hand accuracy or latency; those still require a physical Android device.
- GitHub Actions now runs `:app:testDebugUnitTest` before `:app:assembleDebug`.

### Important validation status

The native source has not been built into an APK in this environment because Android SDK / Build Tools / Gradle are absent and external downloads are unavailable. No physical Android phone is attached, so ONNX inference speed, camera orientation, pinch accuracy, MediaProjection behavior, and ARCore fallback have not been device-tested.
