# AutoDub Media Player for Android (Kotlin + AndroidX Media3 / ExoPlayer)

The desktop version (`autodub-player-v2.zip`) uses **PyQt6 + libmpv**, which runs on Windows, Linux, and macOS.  
This **Android Edition (`autodub-android`)** is a native Kotlin Android Studio project built with **AndroidX Media3 (ExoPlayer)**, **Google ML Kit On-Device Translation**, and **Android TextToSpeech (TTS)** + **Audio Ducking**.

## Architecture Highlights
1. **Media3 (ExoPlayer) Playback Engine (`DualAudioDubManager.kt`):**
   - Uses a primary `ExoPlayer` for video + original audio, synchronized frame-accurately with a secondary `ExoPlayer` playing the generated AI dubbed track.
   - Automatically **ducks original audio volume to 18%** while the AI dubbed track plays at 100%, keeping background music and sound effects alive.
   - Includes a real-time **Sync Offset (`-5.0s` to `+5.0s`)** adjuster and **Original / Dubbed** instant toggle.
2. **On-Device AI Auto-Dub Pipeline (`AndroidAutoDubEngine.kt`):**
   - **Step 1 — Audio Extraction:** Extracts 16 kHz mono PCM audio from any local `.mp4`, `.mkv`, `.webm`, or `.mp3` URI using Android's native `MediaExtractor` + `MediaCodec` (no external FFmpeg binary bloat required).
   - **Step 2 — Speech-to-Text (ASR) with Timestamps:**
     - Supports **Whisper Tiny/Base ONNX / Whisper.cpp JNI** hook OR **Android SpeechRecognizer / Cloud Whisper API** (configurable in `SpeechTranscriber.kt` with a ready-to-run local energy-based VAD + Whisper endpoint/JNI interface).
   - **Step 3 — Offline Translation:** Uses **Google ML Kit On-Device Translation** (`TranslateLanguage.TAMIL`, `HINDI`, `ENGLISH`, `SPANISH`, `JAPANESE`, `KOREAN`, `FRENCH`, `GERMAN`, etc.) — downloads the ~30 MB language pack once and translates 100% offline.
   - **Step 4 — Voice Synthesis & Timeline Assembly:** Synthesizes each translated segment to WAV via Android `TextToSpeech.synthesizeToFile()`, applies time-compression (`PlaybackParams` / sample-rate fit) if a line exceeds its dialogue window, places every clip at its exact millisecond offset on a 16-bit PCM WAV timeline, and generates a synchronized `.srt` subtitle file inside `context.cacheDir/autodub_cache/`.

## How to Open & Build in Android Studio
1. Extract `autodub-android.zip`.
2. Open Android Studio (`Ladybug` or newer, JDK 17) -> **Open** -> select the `autodub-android` folder.
3. Let Gradle sync dependencies (`androidx.media3:media3-exoplayer`, `com.google.mlkit:translate`, `kotlinx-coroutines-android`).
4. Run on any Android 8.0+ (API 26+) phone or emulator.
