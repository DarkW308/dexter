# Dexter Android App — Engineering Rules & Constraints

**Status:** Active Codebase Standard (`DATABASE_VERSION = 6`)  
**Target Hardware:** Vivo V11 (MediaTek Helio P60, 6 GB RAM, Android 8.1 / API 27) through Android 15/16+ (API 35/36+)  
**Minimum Supported Android:** `minSdk = 21` (`targetSdk = 34`, `compileSdk = 35`)  
**Toolchain:** Kotlin 2.2 · JDK 21 (`jvmToolchain(21)`) · AGP 9.1

---

## RULE 1 — SQLCipher SQLite Is the Single Source of Truth
- All structured data across all 16 life segments lives in `dexter.db`, accessed via `DexterDatabaseHelper` extending `net.zetetic.database.sqlcipher.SQLiteOpenHelper` (`net.zetetic:sqlcipher-android:4.9.0` + `androidx.sqlite:sqlite:2.2.0`).
- `DexterKeyStoreManager` protects the 256-bit DB passphrase in `AndroidKeyStore` (AES/GCM). Legacy plaintext DBs (`"SQLite format 3\u0000"`) migrate once atomically via `sqlcipher_export` before opening (`migratePlaintextToSqlCipherIfNeeded`).
- Every connection configures `setForeignKeyConstraintsEnabled(true)`, `enableWriteAheadLogging()`, `PRAGMA synchronous = NORMAL;`, and `PRAGMA busy_timeout = 3000;`. Execute `PRAGMA` statements via `rawQuery(..., null as Array<String>?)?.close()`, never `execSQL()`.

## RULE 2 — Privacy & Backup Isolation
- `android:allowBackup="false"` is enforced in `app/src/main/AndroidManifest.xml`.
- Zero cloud telemetry, analytics SDKs, or off-device PII/audio transmission. Model downloads happen only through explicit user action in `ModelManagerDialog`.
- User exports use local JSON via `DexterBackupManager` (`FileProvider` / `Documents`) rather than cloud sync.

## RULE 3 — AI Models Propose; Code Validates & Executes
- `DexterIntentRouter`, `LayaEngine`, `Needle3Engine`, and `Gemma3Engine` only produce structured proposals inside `Harness2Engine`.
- `DexterContractValidator` rejects `< 0.30` confidence envelopes, blocks hallucinated primary IDs on creation, validates numeric bounds, and forces confirmation (`ConfirmationRequiredException`) on destructive mutations (`COMPLETE_TASK`, `CANCEL_TASK`, `COMPLETE_ALL_TASKS`, `CANCEL_ALARMS`, bulk `MATRIX_DELETE`, Strict Segment 15 rules).
- Segments `14` (`briefing_runs`) and `16` (`audit`) remain strictly read-only (`COUNT`, `LIST`, `SEARCH`) under Matrix CRUD.

## RULE 4 — Idempotency, Compound Suffixes & 2-Minute Undo
- Mutation methods accept `requestId: String = ""` backed by partial unique indexes (`CONFLICT_IGNORE`) and `undo_log` JSON snapshots (`UNDO_WINDOW_MS = 120_000L`).
- `Harness2Engine.proposeWithResolved()` appends `"_${idx}"` per compound sub-action and `CREATE_PROJECT` appends `"_m$idx"` per milestone so multi-item inserts in the same table are never dropped as duplicates.
- Internal telemetry (`HARNESS2_STEP`, `RAG_READ`, `MODEL_WRITE`) uses `requestId = ""` so system logs never overwrite user undo targets.

## RULE 5 — Millisecond Alarms & Boot Restore
- `DexterAlarmReceiver.scheduleExactAlarm(context, alarmId, label, triggerMillis)` always takes epoch **milliseconds** (`triggerMillis: Long`). No caller divides or multiplies timestamps by `1000L` (except defensive sub-10-digit legacy parameter normalization in `CREATE_ALARM`).
- `BOOT_COMPLETED` reschedules only `isEnabled && alarmTime > nowMs`.
- `CANCEL_ALARMS` captures enabled alarm IDs before disabling `is_enabled = 0` and invokes `DexterAlarmReceiver.cancelExactAlarm()` for each ID.

## RULE 6 — Native Run-Times & Foreground Execution Limits
- `NeedleProcessManager` executes `libneedle3.so` (`applicationInfo.nativeLibraryDir`, `packaging.jniLibs.useLegacyPackaging = true`) on `127.0.0.1:8081`; `NeedleHttpClient` parses responses using built-in `org.json` (`kotlinx.serialization` was removed).
- `Gemma3Engine` runs GGUF models via `SmolLM` (`MAX_NEW_TOKENS = 96`, `SCHEMA_MAX_TOKENS = 48`) with `Dispatchers.IO`, adaptive idle unload, and `ComponentCallbacks2.onTrimMemory` cleanup.
- Every ONNX `OnnxTensor` and `OrtSession.Result` must be wrapped in `.use {}`.
- Foreground tap-to-talk (`VoiceInteractionDialog` + `DexterSpeechManager`) is the primary voice flow; background wake-word (`DexterVoiceService` / `DexterAudioEngine`) stays paused until explicitly enabled.

## RULE 7 — Stack & Build Discipline
- **UI**: Hybrid XML + Jetpack Compose (Material 3 Obsidian Graphite tokens in `DESIGN.md` / `Color.kt`).
- **Networking / JSON**: `OkHttp 4` + Android `org.json` (no Retrofit, no `kotlinx.serialization-json`, no Firebase/Play Services/Hilt/RxJava).
- **Signing & Release**: Preserve `debug.keystore` for in-place `adb install -r` upgrades. `release` sets `isMinifyEnabled = true` and `isShrinkResources = true` (`app/proguard-rules.pro`).
