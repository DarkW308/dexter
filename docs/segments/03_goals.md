# Segment 3: Goals & Long-Term Outcomes (`goals`)

## Locations
- **Original Design Doc:** [dexter_database_goals_projects_v1.md](../../dexter/architecture_docs/dexter_database_goals_projects_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L94-L103)
- **SQLite Table (`DexterDatabaseHelper.kt`):** `goals` (`L286`)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 3`, `L174`)
- **Repository:** `DexterRepository.kt`
- **UI Screens:** `SegmentDetailActivity.kt` (`EXTRA_SEGMENT_NUMBER = 3`), `SegmentDetailScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`goals`):** `id`, `title` (`requiredOnCreate`, aliases `name, goal_name`), `name` (auto-synced with `title`), `category` (`Financial, Health, Career, Personal`), `target_date` (`deadline`), `target_amount` (`REAL`, alias `target`), `current_amount` (`REAL`, aliases `progress_amount, current`), `metric_unit` (default `'₹'`), `progress_percent` (`0..100`), `status` (`ACTIVE, IN_PROGRESS, COMPLETED`, default `ACTIVE`), `created_at`, `request_id`.
- **Seed Baseline & Filters:** 3 active goals (`Save ₹50,000 for emergency fund`, `Run 100 Kilometers this month`, `Read 12 Technical Books this year`). Pending filter: `status IN ('ACTIVE','IN_PROGRESS')`; completed filter: `status = 'COMPLETED'`.
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents:** `CREATE_GOAL`, `LIST_GOALS`, `MATRIX_*`.
- **Aliases:** `goal, goals, objective, target, targets`.

## Summary
Segment 3 tracks quantitative personal objectives with numeric targets, deadlines, and lifecycle states, safely isolated from task-completion precedence so goal updates resolve cleanly via `MATRIX_UPDATE`.
