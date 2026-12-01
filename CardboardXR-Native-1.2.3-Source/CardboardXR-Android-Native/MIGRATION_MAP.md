# Migration map from the supplied Unity source

| Existing Unity source | Native rebuild status |
|---|---|
| `Assets/_Project/Scripts/Stereo/ArPoseSource.cs`, `HeadPoseFusion.cs`, `GyroHeadTracker.cs` | ARCore camera pose is used in the initial renderer. The Unity fusion/filter code still needs a Kotlin port. |
| `Assets/_Project/Scripts/Hands/HandTracker.cs`, `HandSubsystemFeed.cs`, `HandSkeleton.cs`, `PinchDetector.cs` | Original detector and landmark ONNX files are copied into `app/src/main/assets/models/`. Runtime inference, 21-joint decoding and pinch interaction are not ported yet. |
| `Assets/_Project/Hands/Models/hand_detector.onnx` | Included unchanged. |
| `Assets/_Project/Hands/Models/hand_landmarks_detector.onnx` | Included unchanged. |
| New Android `MediaProjection` capture path | Implemented in `ScreenCaptureService`; output is uploaded to a texture rendered on a camera-relative AR panel. |

The source project uses Unity 6.0.6f1 and Unity packages AR Foundation 6.6.2 / ARCore 6.6.2 / XR Hands 1.9.0. Those Unity packages are not used by this native Android app.
