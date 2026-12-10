# Dexter Android App — Feature Specification

**Status:** Active Production Codebase (`DATABASE_VERSION = 6`, Wave 1 Verified)  
**Platform:** Android 5.0+ (`minSdk = 21`, `targetSdk = 34`, `compileSdk = 35`) · Hardware floor: Vivo V11 (Helio P60, 6 GB RAM)  
**Core Identity:** Voice-first, 100% offline 16-segment personal operating system.

---

## 1. Voice Input, Output & Harness² Routing

### 1.1 Voice Input & Text Fallback
- **Active Interaction Mode**: Foreground tap-to-talk via `MainActivity` (`VoiceOrbView` / `VoiceOrbFab` -> `VoiceInteractionDialog` -> `DexterSpeechManager`) plus direct text command bar and sample chips (`spent 45 on travel`, `add task Review design`, `remind me at 5 PM`, `daily briefing`, `summarize expenses`).
- **STT Path**: Android `SpeechRecognizer` using BCP-47 `Locale.getDefault().toLanguageTag()`, with automatic fallback to `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` system dialog and typed command entry.
- **Wake-Word Status**: Background wake-word engine (`DexterAudioEngine` / `DexterVoiceService` / `OnnxWakeWordDetector`) is implemented and paused by default (`cardAlexaMode = View.GONE`) while foreground tap-to-talk reliability is prioritized.
- **TTS Output**: Android `TextToSpeech` with barge-in (`stopSpeaking()` before starting recognition).

### 1.2 Multi-Tier `Harness2Engine` (`Propose -> Probe -> Compose`)
1. **Working Memory (`DexterWorkingMemory`)**:
   - `pendingSlotState` (60s TTL) merges follow-up slot answers (e.g., `"set an alarm"` -> `"7 am"`).
   - `lastActiveEntity` (3-min TTL) resolves pronouns (`"it"`, `"that"`, `"that one"`, `"this one"`).
   - `recentTurns` (4-turn ring buffer) supplies conversational continuity.
2. **Tier 1 — Deterministic Router (`DexterIntentRouter`)**: Splits explicit compound utterances (`splitCompoundCommand`), applies multilingual parsers (English, Chinese Hanzi, Russian Cyrillic, Hindi/Hinglish), and triggers `MISSING_SLOT` / `NEGATION_SAFETY`.
3. **Tier 2 — Opt-In `LayaEngine` (ModernBERT INT8 ONNX)**: Runs 5-tensor ONNX inference only when explicitly enabled and valid `.onnx` weights exist on disk (`hasPhysicalModel()`).
4. **Tier 2.5 — `Needle3Engine` (`libneedle3.so` + `.cact`)**: Localhost daemon (`127.0.0.1:8081` via `org.json` `NeedleHttpClient`) using tools generated from `DexterCapabilityMatrix.generateNeedleToolsJson()`, including uniform `MATRIX_COUNT` / `MATRIX_LIST` / `MATRIX_SEARCH` / `MATRIX_UPDATE` / `MATRIX_DELETE`.
5. **Tier 3 — `Gemma3Engine` (`SmolLM` GGUF) + `DexterRagRetriever`**: Runs schema extraction (`SCHEMA_MAX_TOKENS = 48`) or streams `Gemma 3 270M` / `Qwen 2.5` GGUF answers grounded in a `<= 800`-char scoped RAG packet (`system_rules`, `is_core_memory` knowledge docs, live metrics, and top-3 domain rows).
6. **Guardrails & Undo**: `DexterContractValidator` blocks hallucinated primary IDs on creation, enforces bounds (`amount <= 1,000,000`), and requires confirmation on destructive actions. Mutations support deterministic `request_id` deduplication (with `"_${idx}"` / `"_m$idx"` suffixes for compound commands and milestones) and 2-minute `undo_log` rollback (`UNDO_WINDOW_MS = 120_000L`).

---

## 2. Implemented 16-Segment Capabilities (`DexterCapabilityMatrix`)

All 16 segments share Matrix `COUNT`, `LIST`, and `SEARCH`, with full `CREATE`, `UPDATE`, and `DELETE` on Segments `1`–`13` and `15`:

| # | Segment | Dedicated / Hub UI | Core Capabilities |
|---:|---|---|---|
| 1 | `tasks` | `TasksActivity` (`TaskManagerScreen`) | Create, prioritize (`CRITICAL`..`SOMEDAY`), complete/cancel, `tasks_fts` search, `task_occurrences` sync |
| 2 | `projects` | `SegmentDetailActivity` (`SegmentDetailScreen`) | Projects + cascading `project_milestones`, deadlines, single-query `LEFT JOIN` progress tracking |
| 3 | `goals` | `SegmentDetailActivity` (`SegmentDetailScreen`) | Quantitative targets (`target_amount`, `current_amount`, `metric_unit`), progress %, lifecycle filters |
| 4 | `finance` | `FinanceActivity` (`FinanceScreen`) | Integer paise `finance_transactions` (`DEBIT`/`CREDIT`) + `finance_accounts`, today/month totals |
| 5 | `journal` | `JournalActivity` (`JournalScreen`) | Voice/text diary (`journal_entries`), mood/category tags, `journal_fts` full-text search |
| 6 | `alarms` | `SegmentDetailActivity` (`SegmentDetailScreen`) | Millisecond `DexterAlarmReceiver` exact alarms, `+24h` past rollover, `BOOT_COMPLETED` restore, active cancellation |
| 7 | `schedule` | `SegmentDetailActivity` (`SegmentDetailScreen`) | Bounded daily blocks (`start_time`, `end_time`, category, location) |
| 8 | `people` | `SegmentDetailActivity` (`SegmentDetailScreen`) | Offline personal CRM (`relationship_people`) + cascading `relationship_interactions` |
| 9 | `health` | `SegmentDetailActivity` (`SegmentDetailScreen`) | Sub-table routed mood (`wellbeing_mood`), hydration ml (`wellbeing_hydration`), and sleep (`wellbeing_sleep`) |
| 10 | `habits` | `SegmentDetailActivity` (`SegmentDetailScreen`) | Build/quit habits (`wellbeing_habits`), streak counts, midnight completion rollover |
| 11 | `knowledge` | `SegmentDetailActivity` (`SegmentDetailScreen`) | Vault facts & credentials (`knowledge_documents`), `knowledge_fts`, `is_core_memory` RAG cache |
| 12 | `intake` | `SegmentDetailActivity` (`SegmentDetailScreen`) | Raw capture inbox (`capture_events`) + check-in schedules (`intake_schedules`) |
| 13 | `attention` | `SegmentDetailActivity` (`SegmentDetailScreen`) | Prioritized cross-domain alerts (`attention_events`), acknowledge & snooze |
| 14 | `briefing` | `MainActivity` / `MorningBriefingScreen` / `SegmentDetailActivity` | Live `DailyBriefing` (`todaySpentMinor`, `nextAlarmLabel`, ms `nextAlarmTime`) + read-only `briefing_runs` |
| 15 | `rules` | `SegmentDetailActivity` (`SegmentDetailScreen`) | `Strict`/`Warn` policies (`system_rules`) synced into RAG via `rulesRevision` |
| 16 | `audit` | `SegmentDetailActivity` / `VoiceLabActivity` | Append-only `audit` ledger, `SYSTEM_DIAGNOSTIC_STATUS` RAM/battery check, 100-row `voice_debug_log`, 2-min `undo_log` |

---

## 3. Data Security, Backup & Diagnostics

- **Encrypted On-Device Vault**: `dexter.db` is encrypted via `net.zetetic:sqlcipher-android:4.9.0` with a hardware-backed KeyStore 256-bit passphrase (`DexterKeyStoreManager`) and atomic one-time `sqlcipher_export` migration from legacy plaintext installs.
- **No Cloud Backup**: `android:allowBackup="false"` in `AndroidManifest.xml`; user-controlled JSON export/import and selective domain purge live in `ProfileActivity` via `DexterBackupManager`.
- **Voice Lab (`VoiceLabActivity` / `VoiceLabScreen`)**: Inspects per-turn `VoicePipelineTrace` (`tierHistory`, extracted slots, latency, `🐞 Flag` trace capture).
