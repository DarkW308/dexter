# Dexter Android Project — Persistent Agent Memory & Rules

## 1. Environment & Local Build Rules
- **App / Package**: `com.aistudio.dexter.app` (`namespace = "com.aistudio.dexter"`), `minSdk = 21`, `targetSdk = 34`, `compileSdk = 35`.
- **Toolchain**: `app/build.gradle.kts` sets `JavaVersion.VERSION_21` and `jvmToolchain(21)`. Requires **JDK 21** locally (CI uses Java 17/21 + Android SDK `platforms;android-35` and `build-tools;35.0.0`).
- **Local Verification**: Run `./gradlew testDebugUnitTest` and `./gradlew assembleDebug` locally once JDK 21 + Android SDK (`local.properties`, gitignored) are present. Always run unit tests before committing/pushing.
- **APK Signing**: Preserve the committed `debug.keystore` (`cf241bc`) so builds can update in place on test devices without uninstalling.
- **Device Debugging**: `adb` is available locally (`adb devices`, `adb install -r app/build/outputs/apk/debug/app-debug.apk`, `adb logcat -s DexterSTTDiagnostics LayaEngine Harness2Engine`).

## 2. Target Hardware & Privacy Invariants
- **Hardware Floor**: Vivo V11 (Android 8.1 / API 27, MediaTek Helio P60, 6 GB RAM). Must scale cleanly through Android 15/16+ (API 35/36+, 16 KB page alignment via `packaging.jniLibs.useLegacyPackaging = false`).
- **100% Offline Privacy**: Personal database records and raw voice audio must never leave the device (`dexter.db` encrypted via SQLCipher + Android KeyStore).

## 3. Mandatory Code Contracts
- Preserve `requestId: String = ""` default parameters on repository mutation methods and Build #18 idempotency / 5-second rollback (`DexterDatabaseHelper.rollbackLastAction()`).
- Keep `LayaEngine.tokenizeText(text: String, maxLen: Int)` public signature intact.
- Wrap every `OnnxTensor` and `OrtSession.Result` in `.use {}` blocks to avoid native memory leaks.
- Execute SQLite `PRAGMA` queries with `rawQuery(...).close()`, never `execSQL()`.
- Keep both `DexterRepository.notifyDataChanged()` (companion) and instance `notifyDataChanged()` working.
- Keep zero-stub discipline in production classes.

## 4. Current Voice & Edge-AI Architecture Truth (Verified)
- **Active Voice Mode**: Basic foreground tap-to-talk (`MainActivity` -> `VoiceInteractionDialog` -> `DexterSpeechManager`). Background wake-word (`DexterVoiceService` / `DexterAudioEngine.isAlexaHandsFreeEnabled = false` / `cardAlexaMode = View.GONE`) is paused until basic tap-to-talk is rock solid.
- **Harness² Loop**: `Harness2Engine.executeHarness()` runs `propose -> probe -> compose` plus audit logging (`HARNESS2_STEP`).
- **Known Active Gaps to Fix**:
  1. `DexterSpeechManager` forces `PREFER_OFFLINE = true` and `currentLocale.toString()` (`en_IN` underscore), causing `SpeechRecognizer` failures on devices without downloaded offline voice packs, with no automatic fallback to `RecognizerIntent` activity.
  2. `LayaEngine.initialize()` is not called on the `MainActivity` / `Harness2Engine` path (`classify()` does not call `initialize()`), and `LayaEngine.runOnnxInference()` only passes 2 tensors (`input_ids`, `attention_mask`) instead of the 5 tensors (`input_ids`, `attention_mask`, `marker_pos`, `marker_mask`, `qtype`) required by the real `laya` ONNX model.
  3. `Needle3Engine.extractStructuredSlots()` is unreferenced; `Gemma3Engine.runGenerativeInference()` currently returns a stub string rather than autoregressive token generation.
