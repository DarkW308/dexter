# Segment 9: Health & Wellbeing (`health`)

## Locations
- **Original Design Doc:** [dexter_database_wellbeing_v1.md](../../dexter/architecture_docs/dexter_database_wellbeing_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L168-L180)
- **SQLite Tables (`DexterDatabaseHelper.kt`):**
  - Primary: `wellbeing_mood` (`L289`)
  - Sub-Table 1: `wellbeing_hydration` (`L264`)
  - Sub-Table 2: `wellbeing_sleep` (`L272`)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 9`, `L323`, with `SubTableSpec` for `wellbeing_hydration` and `wellbeing_sleep`)
- **Repository:** `DexterRepository.kt` (`getAllSegments()` sums `wellbeing_hydration + wellbeing_sleep + wellbeing_mood`)
- **UI Screens:** `SegmentDetailActivity.kt` (`EXTRA_SEGMENT_NUMBER = 9`), `SegmentDetailScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`wellbeing_mood`):** `id`, `mood` (`requiredOnCreate`, aliases `title, state`), `energy_level` (`High, Medium, Low`), `note`, `logged_at`, `request_id`.
- **Columns (`wellbeing_hydration`):** `id`, `amount_ml` (`requiredOnCreate`, default `250`), `logged_at`, `request_id`.
- **Columns (`wellbeing_sleep`):** `id`, `bedtime` (`requiredOnCreate`), `waketime` (`requiredOnCreate`), `duration_text`, `quality_rating`, `quality_label`, `notes`, `logged_at`, `request_id`.
- **Seed Baseline:** 1 mood, 7 hydration entries (`1,750 ml`), 1 sleep entry (`7h 20m`, `Restful`).
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents:** `LOG_HYDRATION`, `GET_HYDRATION`, `LOG_SLEEP`, `LIST_SLEEP`, `LOG_MOOD`, `LIST_MOODS`, `MATRIX_*`.
- **Backfill & RAG:** Converts cups/glasses (`250ml`), bottles (`500ml`), and liters (`1000ml`) cleanly in `backfillMatrixAction()`; feeds `water=<ml>` directly into `DexterRagRetriever`.

## Summary
Segment 9 disambiguates mood, hydration, and sleep logs via explicit `SubTableSpec` matching across all 3 physiological tables.
