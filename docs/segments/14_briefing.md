# Segment 14: Daily Briefings & Summaries (`briefing`)

## Locations
- **Original Design Doc:** [dexter_database_morning_briefing_end_of_day_v1.md](../../dexter/architecture_docs/dexter_database_morning_briefing_end_of_day_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L233-L242)
- **SQLite Table (`DexterDatabaseHelper.kt`):** `briefing_runs` (`L494`)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 14`, `L464`)
- **Repository:** `DexterRepository.kt` (`getDailyBriefing()` populating live `todaySpentMinor`, `nextAlarmLabel`, and millisecond `nextAlarmTime`)
- **UI Screens:** `MainActivity.kt` briefing card, `MorningBriefingScreen.kt`, `SegmentDetailActivity.kt` (`EXTRA_SEGMENT_NUMBER = 14`), `SegmentDetailScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`briefing_runs`):** `id`, `title`, `summary_text` (`summary`), `date_string`, `tasks_count`, `spent_minor`, `weather_text`, `created_at`, `request_id`.
- **Seed Baseline:** 2 historical runs (`Morning Briefing — Oct 17, 2026`, `Morning Briefing — Oct 16, 2026`).
- **Matrix Ops:** **`COUNT, LIST, SEARCH` only (strictly read-only in Matrix CRUD)**. `DexterContractValidator` explicitly rejects `MATRIX_CREATE`, `MATRIX_UPDATE`, and `MATRIX_DELETE` on Segment 14.
- **Voice Intents:** `DAILY_BRIEFING`, `EVENING_SUMMARY`, `MATRIX_COUNT`, `MATRIX_LIST`, `MATRIX_SEARCH`.
- **Aliases:** `briefing, briefings, morning briefing, evening summary`.

## Summary
Segment 14 synthesizes live cross-segment executive summaries while keeping `briefing_runs` strictly read-only for Matrix CRUD and preventing unrecognized commands from falling back to Morning Briefing.
