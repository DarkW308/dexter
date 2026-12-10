# Segment 12: Data Gathering & Raw Intake Hub (`intake`)

## Locations
- **Original Design Doc:** [dexter_database_daily_capture_data_gathering_v1.md](../../dexter/architecture_docs/dexter_database_daily_capture_data_gathering_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L207-L217)
- **SQLite Tables (`DexterDatabaseHelper.kt`):**
  - Primary: `capture_events` (`L453`)
  - Companion Sub-Table: `intake_schedules` (`L467`)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 12`, `L407`, including `SubTableSpec("intake_schedules")`)
- **Repository:** `DexterRepository.kt`
- **UI Screens:** `SegmentDetailActivity.kt` (`EXTRA_SEGMENT_NUMBER = 12`), `SegmentDetailScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`capture_events`):** `id`, `note_text` (`requiredOnCreate`, aliases `noteText, text, content`), `status` (`UNPROCESSED, PROCESSED`), `source_type`, `category_tag`, `scheduled_window`, `routed_to`, `created_at`, `request_id`.
- **Columns (`intake_schedules`):** `id`, `name` (`requiredOnCreate`, alias `title`), `scheduled_time` (`requiredOnCreate`, e.g. `07:30 AM`), `target_type` (`MORNING_BRIEFING, MIDDAY_CHECKPOINT, END_OF_DAY_SUMMARY`), `is_enabled` (`0/1`), `prompt_question`.
- **Seed Baseline & Filters:** 4 `capture_events` (3 `UNPROCESSED`, 1 `PROCESSED`) + 3 `intake_schedules` (`Morning Intake`, `Midday Sync`, `Evening Reflection`).
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents:** `CAPTURE_INTAKE`, `LIST_INTAKE`, `MATRIX_*`.
- **Aliases:** Primary `intake, capture, captures, thought, thoughts, raw note`; Sub-table `intake schedule, intake schedules, check-in schedule`.

## Summary
Segment 12 provides a zero-friction capture inbox for unfiltered thoughts alongside configurable morning/midday/evening check-in schedules (`intake_schedules`).
