# Segment 13: Attention & Priority Feed (`attention`)

## Locations
- **Original Design Doc:** [dexter_database_alerts_attention_v1.md](../../dexter/architecture_docs/dexter_database_alerts_attention_v1.md) (see also [dexter_database_alerts_attention_v1-1.md](../../dexter/architecture_docs/dexter_database_alerts_attention_v1-1.md))
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L221-L230)
- **SQLite Table (`DexterDatabaseHelper.kt`):** `attention_events` (`L364`)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 13`, `L441`)
- **Repository:** `DexterRepository.kt` (`listAttentionEvents()`)
- **UI Screens:** `SegmentDetailActivity.kt` (`EXTRA_SEGMENT_NUMBER = 13`), `SegmentDetailScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`attention_events`):** `id`, `title` (`requiredOnCreate`), `urgency` (`Critical, High, Normal, Info`, alias `priority`), `category` (`FINANCE, HEALTH, DEADLINE, SECURITY, SYSTEM`), `detail`, `action_target`, `is_acknowledged` (`0/1`, aliases `acknowledged, status`), `snoozed_until`, `created_at`, `request_id`.
- **Seed Baseline & Filters:** 4 alerts (`Electricity Bill Due Tomorrow`, `Hydration Lag`, `Rahul's Birthday in 2 Days`, `Dexter Local Database Backup Verified`). Pending filter `is_acknowledged = 0`.
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents & Tools:** `CREATE_ATTENTION`, `LIST_ATTENTION`, `ACKNOWLEDGE_ATTENTION`, `MATRIX_*`, Needle tool `create_attention`.
- **Aliases:** `attention, alert, alerts, notification, notifications, priority feed`.
- **RAG:** `DexterRagRetriever` includes live `alerts=<unackCount>` in metrics.

## Summary
Segment 13 consolidates prioritized cross-domain warnings and alerts (bills, hydration deficit, birthdays, backup integrity) without notification spam.
