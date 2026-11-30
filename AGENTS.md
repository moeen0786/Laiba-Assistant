# Project notes — Laiba Assistant

## Build & run
- Java-only Android app (package `com.laiba.assistant`). Build with Android Studio / Gradle: `gradle assembleDebug` (JDK 17, compileSdk 35, minSdk 24). APK: `app/build/outputs/apk/debug/app-debug.apk`.
- This sandbox has no Android SDK / Gradle / JDK, so the APK cannot be compiled here. Verify by opening the project in Android Studio.

## Gemini models
- The requested ids `gemini-3.8-live` and `gemini-3.8-flash-tts` do not exist in the Gemini Developer API.
- Used closest supported models, centralized in `GeminiModels.java`: Live = `gemini-2.0-flash-live-001`, TTS = `gemini-2.5-flash-tts` (voice `Aoede`, language `ur-PK`). Update that one file to switch to newer preview models.
- Live WebSocket endpoint: `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=API_KEY` (PCM in 16 kHz, out 24 kHz).
- TTS REST: `POST .../v1beta/models/gemini-2.5-flash-tts:generateContent`.

## Audio pipeline
- Input AudioRecord 16 kHz mono 16-bit; output AudioTrack 24 kHz mono 16-bit.
- Echo Guard modes (Hardware/Software/Advanced) selectable in the call screen. Software/Advanced use an NLMS playback-reference canceller; the 24 kHz reference is decimated to 16 kHz (linear interpolation) so it aligns with the mic stream before cancellation.
- Hardware AEC/NS/AGC (`AcousticEchoCanceler` etc.) are used only when the device reports them available.

## API key security
- Key is encrypted at rest with AndroidKeyStore (AES/GCM) in `files/safe/gemini.key`. Never hardcode. Production-grade security would require a backend proxy; client-side storage is a convenience.
