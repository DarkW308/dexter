# Dexter Android Project — Persistent Agent Memory & Rules

## 1. Environment & Local Build Rules
- **App / Package**: `com.aistudio.dexter.app` (`namespace = "com.aistudio.dexter"`), `minSdk = 21`, `targetSdk = 34`, `compileSdk = 35`.
- **Toolchain**: `app/build.gradle.kts` sets `JavaVersion.VERSION_21` and `jvmToolchain(21)`. Requires **JDK 21** locally (CI uses Java 21 + Android SDK `platforms;android-35` and `build-tools;35.0.0`).
- **Local Verification**: Run `.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon --console=plain` (or `./gradlew`) locally once JDK 21 + Android SDK (`local.properties`, gitignored) are present. Always run unit tests before committing/pushing.
- **Release Shrinking**: `app/build.gradle.kts` sets `isMinifyEnabled = true` and `isShrinkResources = true` on `release` (keep rules live in `app/proguard-rules.pro`).
- **APK Signing**: Preserve the committed `debug.keystore` (`cf241bc`) so builds can update in place on test devices without uninstalling.
- **Device Debugging**: `adb` is available locally (`adb devices`, `adb install -r app/build/outputs/apk/debug/app-debug.apk`, `adb logcat -s DexterSTTDiagnostics LayaEngine Harness2Engine`).

## 2. Target Hardware & Privacy Invariants
- **Hardware Floor**: Vivo V11 (Android 8.1 / API 27, MediaTek Helio P60, 6 GB RAM). Scales through Android 15/16+ (API 35/36+, `packaging.jniLibs.useLegacyPackaging = true` so `libneedle3.so` extracts cleanly into `applicationInfo.nativeLibraryDir`).
- **100% Offline Privacy**:
  - `android:allowBackup="false"` in `app/src/main/AndroidManifest.xml`.
  - `dexter.db` (`DATABASE_VERSION = 6`) uses `net.zetetic:sqlcipher-android:4.9.0` (`androidx.sqlite:sqlite:2.2.0` compile dependency) with an Android KeyStore-protected 256-bit passphrase (`DexterKeyStoreManager.getOrCreateHexPassphrase()`).
  - Legacy unencrypted installs are upgraded once atomically via `DexterDatabaseHelper.hasPlaintextSqliteHeader()` + `migratePlaintextToSqlCipherIfNeeded()` (`sqlcipher_export`). On host JVM unit tests where native `libsqlcipher.so` is absent (`!initializeSqlCipher()`), `prepareKeyAndMigrateIfNeeded()` skips KeyStore/migration cleanly.

## 3. Mandatory Code Contracts
- Preserve `requestId: String = ""` default parameters on repository mutation methods and idempotency/rollback (`DexterDatabaseHelper.UNDO_WINDOW_MS = 120_000L` 2-minute rollback via `rollbackLastAction()`, 5-second dedup window in `Harness2Engine.generateDeterministicRequestId()`, plus compound `"_${idx}"` and milestone `"_m$idx"` suffixes).
- Keep `DexterAlarmReceiver.scheduleExactAlarm(context, alarmId, label, triggerMillis)` standardized on **milliseconds** (`triggerMillis: Long`) across all callers including `BOOT_COMPLETED`, `CREATE_ALARM`, `ALARM_SNOOZE`, `DexterVoiceService`, and `SegmentDetailScreen`. `CANCEL_ALARMS` must query enabled alarm IDs before disabling and call `cancelExactAlarm()` for each.
- Keep `LayaEngine.tokenizeText(text: String, maxLen: Int)` public signature intact.
- Wrap every `OnnxTensor` and `OrtSession.Result` in `.use {}` blocks to avoid native memory leaks.
- Execute SQLite `PRAGMA` queries with `rawQuery(..., null as Array<String>?)?.close()`, never `execSQL()`.
- Keep both `DexterRepository.notifyDataChanged()` (companion) and instance `notifyDataChanged()` working, and keep `getDailyBriefing()` populating `todaySpentMinor`, `nextAlarmLabel`, and millisecond `nextAlarmTime`.
- Use `org.json` rather than `kotlinx.serialization-json` (removed) in `NeedleHttpClient.kt`.
- Keep zero-stub discipline in production classes (`laya_int8.onnx` 75B stub and `rl_agent_config.json` removed).

## 4. Current Voice & Edge-AI Architecture Truth (Verified)
- **Active Voice Mode**: Basic foreground tap-to-talk (`MainActivity` -> `VoiceInteractionDialog` -> `DexterSpeechManager` using `toLanguageTag()`, `RecognizerIntent` system fallback, and direct command bar / sample chips). Background wake-word (`DexterVoiceService` / `DexterAudioEngine` / `cardAlexaMode = View.GONE`) remains paused until wake-word tuning is resumed.
- **Harness² Loop**: `Harness2Engine.executeHarness()` runs `propose -> probe -> compose` across `DexterIntentRouter`, opt-in `LayaEngine` (5-tensor ONNX when user downloads weights), `Needle3Engine` (`.cact` daemon + `NeedleHttpClient`), and `Gemma3Engine` (`SmolLM` GGUF inference + `DexterRagRetriever` <=800-char RAG), with `HARNESS2_STEP` audit logging (`163 / 163` JVM unit tests passing).
