# Segment 16: System Diagnostics & Integrity (`audit`)

## Locations
- **Original Design Doc:** [dexter_database_logging_audit_v1.md](../../dexter/architecture_docs/dexter_database_logging_audit_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L257-L266)
- **SQLite Tables (`DexterDatabaseHelper.kt`):**
  - Primary: `audit` (`L404`)
  - Infrastructure Siblings: `undo_log` (`L415`, `UNDO_WINDOW_MS = 120_000L`), `voice_debug_log` (`L430`, 100-row ring buffer)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 16`, `L497`)
- **Repository & Executor:** `AuditRepository.kt`, `DexterRepository.kt`, `DexterActionExecutor.kt` (`SYSTEM_DIAGNOSTIC_STATUS`)
- **UI Screens:** `SegmentDetailActivity.kt` (`EXTRA_SEGMENT_NUMBER = 16`), `SegmentDetailScreen.kt` (reactive via `dataRevision`), `VoiceLabActivity.kt`

## Database Schema & Contracts
- **Columns (`audit`):** `id`, `action`, `details`, `timestamp`, `actor_type` (`USER, DEXTER, SYSTEM, HARNESS2_SYSTEM, HARNESS2_RAG, HARNESS2_MODEL`), `request_id`.
- **Seed Baseline:** 2 init records (`SYSTEM_INIT`, `INTEGRITY_CHECK`).
- **Matrix Ops:** **`COUNT, LIST, SEARCH` only (append-only ledger in Matrix CRUD)**. `DexterContractValidator` rejects `MATRIX_CREATE`, `MATRIX_UPDATE`, and `MATRIX_DELETE` on Segment 16.
- **Voice Intents:** `LIST_AUDIT`, `SYSTEM_DIAGNOSTIC_STATUS` (live Android `ActivityManager` RAM + `BatteryManager` capacity + 16-segment counts + model statuses), `MATRIX_COUNT`, `MATRIX_LIST`, `MATRIX_SEARCH`.
- **Undo Invariant:** Internal telemetry (`HARNESS2_STEP`, `RAG_READ`, `MODEL_WRITE`) passes `requestId = ""` so `undo_log` never overwrites user undo targets.

## Summary
Segment 16 provides an immutable audit trail, live RAM/battery diagnostics, 2-minute undo rollback logging, and `🐞 Flag` trace capture across all 16 segments.
