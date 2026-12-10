# Segment 7: Daily Timetable & Schedule (`schedule`)

## Locations
- **Original Design Doc:** [dexter_database_time_schedule_architecture_v1.md](../../dexter/architecture_docs/dexter_database_time_schedule_architecture_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L142-L151)
- **SQLite Table (`DexterDatabaseHelper.kt`):** `schedule_blocks` (`L334`)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 7`, `L271`)
- **Repository:** `DexterRepository.kt`
- **UI Screens:** `SegmentDetailActivity.kt` (`EXTRA_SEGMENT_NUMBER = 7`), `SegmentDetailScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`schedule_blocks`):** `id`, `title` (`requiredOnCreate`, alias `name`), `start_time` (`requiredOnCreate`, alias `startTime`), `end_time` (`requiredOnCreate`, alias `endTime`), `category` (`Deep Work, Meeting, Wellness`), `color_hex` (`#4FC3F7`), `location`, `created_at`, `request_id`.
- **Seed Baseline:** 3 seeded blocks (`Deep Work: Coding` 10:00 AM–01:00 PM, `Lunch & Walk` 01:00 PM–02:00 PM, `Client Sync Call` 04:30 PM–05:00 PM).
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents:** `CREATE_SCHEDULE_BLOCK`, `LIST_SCHEDULE`, `MATRIX_*`.
- **Aliases:** `schedule block, schedule blocks, timetable, calendar block, meeting block`.
- **Guardrails:** `start_time` and `end_time` are strictly required and never fabricated by `backfillMatrixAction()` when omitted.

## Summary
Segment 7 blocks out explicit daily calendar spans for focus periods, meetings, and wellness routines without depending on cloud calendar sync.
