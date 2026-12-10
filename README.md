# Dexter — Privacy-First Offline Personal Operating System

Dexter is a voice-first, offline-first personal assistant and 16-segment structured life database for Android (`minSdk = 21`, `targetSdk = 34`, `compileSdk = 35`). Everything runs locally on-device with encrypted SQLite storage, deterministic contract guardrails, and layered on-device AI.

---

## Core Architecture

### 1. Encrypted 16-Segment SQLite Vault (`dexter.db`)
- **Engine**: `net.zetetic:sqlcipher-android:4.9.0` + `androidx.sqlite:sqlite:2.2.0` (`DexterDatabaseHelper.DATABASE_VERSION = 6`), with `WAL` mode, foreign keys (`PRAGMA foreign_keys = ON`), `PRAGMA synchronous = NORMAL`, and `PRAGMA busy_timeout = 3000`.
- **Key Management & Upgrade Safety**: `DexterKeyStoreManager` stores an AES-256-GCM-encrypted 256-bit database key in `AndroidKeyStore`. On startup, `DexterDatabaseHelper.migratePlaintextToSqlCipherIfNeeded()` detects legacy unencrypted `"SQLite format 3\u0000"` headers and atomically migrates via `sqlcipher_export` before opening.
- **Backup Isolation**: `android:allowBackup="false"` in `app/src/main/AndroidManifest.xml`; user backups are local JSON exports/restores via `DexterBackupManager`.
- **Schema**: **16 primary segment tables**, **7 companion sub-tables**, **3 trigger-synced FTS5 virtual tables** (`tasks_fts`, `knowledge_fts`, `journal_fts`), plus `undo_log` (`UNDO_WINDOW_MS = 120_000L` 2-minute rollback), `voice_debug_log` (100-row ring buffer), and partial-unique `request_id` deduplication across 19 mutation tables (including `_${idx}` / `_m$idx` suffixes on compound commands and project milestones).

### 2. Harness² On-Device AI Pipeline (`Propose -> Probe -> Compose`)
- **Active Voice Mode**: Foreground tap-to-talk (`MainActivity` -> `VoiceInteractionDialog` -> `DexterSpeechManager` using BCP-47 locale tags, `RecognizerIntent` fallback, sample chips, and direct command bar). Background wake-word (`DexterAudioEngine` / `DexterVoiceService`) is present and kept paused (`cardAlexaMode = View.GONE`).
- **Working Memory (`DexterWorkingMemory`)**: 60-second `pendingSlotState` merge for multi-turn slots (e.g., `"set an alarm"` -> `"7 am"`), 3-minute `lastActiveEntity` pronoun resolution (`"that"`, `"it"`), and 4-turn conversational buffer.
- **Proposal Tiers**:
  - **Tier 1**: Deterministic regex/compound splitter (`DexterIntentRouter` — English, Chinese Hanzi, Russian Cyrillic, Hindi/Hinglish) + `MISSING_SLOT` / `NEGATION_SAFETY` guards.
  - **Tier 2 (Opt-In)**: `LayaEngine` 5-tensor INT8 ONNX classifier (runs only when user enables & installs model weights).
  - **Tier 2.5**: `Needle3Engine` (`.cact` model served by `libneedle3.so` via localhost `NeedleHttpClient` using `org.json`).
  - **Tier 3**: `Gemma3Engine` (`Gemma 3 270M` / `Qwen 2.5` GGUF via `SmolLM` JNI) + `DexterRagRetriever` (`<= 800`-char scoped RAG packets across Segment 15 rules & Segment 11 core memories).
- **Guardrails & Execution**: `DexterContractValidator` blocks AI-invented primary keys, rejects `< 0.30` confidence, validates bounds, and enforces confirmations on destructive operations before `DexterActionExecutor` mutates SQLite and triggers `DexterAlarmReceiver` (`triggerMillis: Long`, `BOOT_COMPLETED` restore, active ID cancellation).

### 3. UI Surfaces (Obsidian Graphite Hybrid Compose + XML)
- **`MainActivity`**: Animated Voice Orb + `VoiceOrbFab`, quick command bar & sample chips, live `DailyBriefing` card (`pendingTasksCount`, `todaySpentMinor`, `nextAlarmLabel` / `nextAlarmTime` -> Segment 14), Model Manager status chip, and Bottom Nav (`Home`, `Tasks`, `Finance`, `All 16 Segments`).
- **Dedicated Segment Screens**: `TasksActivity` (`TaskManagerScreen`), `FinanceActivity` (`FinanceScreen`), `JournalActivity` (`JournalScreen`).
- **Unified Hub & Tools**: `SegmentsActivity` + `SegmentDetailActivity` (`SegmentDetailScreen`) for all 16 segments, `ProfileActivity` (`ProfileScreen`), and `VoiceLabActivity` (`VoiceLabScreen`).

---

## Build, Test & Deploy

- **Requirements**: JDK 21 (`jvmToolchain(21)`), Android SDK (`platforms;android-35`, `build-tools;35.0.0`).
- **Run unit tests + debug APK build**:
  ```powershell
  .\gradlew.bat testDebugUnitTest assembleDebug --no-daemon --console=plain
  ```
- **Latest verified local status**: **`163 / 163`** JVM unit tests passing across 18 suites; signed debug APK built at `app/build/outputs/apk/debug/app-debug.apk` (`debug.keystore` preserved for in-place `adb install -r` upgrades).
- **Release config**: `isMinifyEnabled = true` and `isShrinkResources = true` enabled on `release` build type.

---

## Documentation Index

- [AGENTS.md](AGENTS.md) — Persistent agent/project build contracts & invariants
- [DEXTER_16_SEGMENT_DATABASE_REPORT.md](DEXTER_16_SEGMENT_DATABASE_REPORT.md) — Detailed 16-segment schema, seed metrics, and LLM integration spec
- [docs/segments/README.md](docs/segments/README.md) — Per-segment file & table location index (`01_tasks.md`–`16_audit.md`)
- [DEXTER_APP_FEATURES.md](DEXTER_APP_FEATURES.md) — Current functional feature specification
- [DEXTER_APP_RULES.md](DEXTER_APP_RULES.md) — Architectural, privacy, memory, and contract rules
- [DEXTER_APP_UIUX.md](DEXTER_APP_UIUX.md) & [DESIGN.md](DESIGN.md) — UI structure & Obsidian Graphite design tokens
- [LAUNCH_READINESS_REPORT.md](LAUNCH_READINESS_REPORT.md) & [VOICE_CONTROL_TEST_REPORT.md](VOICE_CONTROL_TEST_REPORT.md) — Verification & test summaries
- [BENCHMARK_RESULTS.md](BENCHMARK_RESULTS.md) — Empirical Termux/Helio P60 model benchmarks
