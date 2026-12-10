# Segment 10: Habits & Streaks (`habits`)

## Locations
- **Original Design Doc:** [dexter_database_wellbeing_v1.md](../../dexter/architecture_docs/dexter_database_wellbeing_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L183-L192)
- **SQLite Table (`DexterDatabaseHelper.kt`):** `wellbeing_habits` (`L417`)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 10`, `L366`)
- **Repository:** `DexterRepository.kt`
- **UI Screens:** `SegmentDetailActivity.kt` (`EXTRA_SEGMENT_NUMBER = 10`), `SegmentDetailScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`wellbeing_habits`):** `id`, `name` (`requiredOnCreate`, aliases `title, habit_name`), `frequency` (`Daily, Weekly`), `reminder_time`, `streak_count`, `is_done_today` (`0/1`, aliases `done, completed, status`), `last_completed_at`, `habit_type` (`BUILD` / quit), `category`, `quit_reason`, `created_at`, `request_id`.
- **Seed Baseline & Filters:** 3 seeded habits (`Read 15 pages of book`, `10-minute Meditation`, `Hydrate 2.5L Water`). Pending filter `is_done_today = 0`; completed filter `is_done_today = 1`.
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents:** `CREATE_HABIT`, `COMPLETE_HABIT`, `LIST_HABITS`, `MATRIX_*`.
- **Aliases:** `habit, habits, streak, streaks, routine`.
- **RAG:** `DexterRagRetriever` includes live `habits=<done>/<total>` in every metrics packet.

## Summary
Segment 10 tracks recurring build and quit habits, preserving streak continuity while enabling voice completion via fuzzy matching (`>= 0.45`).
