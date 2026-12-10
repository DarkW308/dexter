# Segment 2: Projects & Milestones (`projects`)

## Locations
- **Original Design Doc:** [dexter_database_goals_projects_v1.md](../../dexter/architecture_docs/dexter_database_goals_projects_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L80-L91)
- **SQLite Tables (`DexterDatabaseHelper.kt`):**
  - Primary: `projects` (`L257`)
  - Companion Sub-Table: `project_milestones` (`L274`, `ON DELETE CASCADE`)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 2`, `L138`)
- **Repository:** `DexterRepository.kt`
- **UI Screens:** `SegmentDetailActivity.kt` (`EXTRA_SEGMENT_NUMBER = 2`), `SegmentDetailScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`projects`):** `id`, `name` (`requiredOnCreate`, aliases `title, project_name`), `title` (auto-synced with `name`), `description` (`desc`), `deadline` (`due_date, target_date`), `color_hex` (`#4FC3F7`), `progress_percent` (`0..100`), `task_count`, `status` (`ACTIVE, COMPLETED`, default `ACTIVE`), `created_at`, `request_id`.
- **Columns (`project_milestones`):** `id`, `project_id` (`projectId`), `title` (`requiredOnCreate`, aliases `name, milestone`), `is_completed` (`0/1`, aliases `completed, done, status`), `created_at`.
- **Seed Baseline & Filters:** 1 seeded project (`College Final Year Seminar`, 42%) + 7 milestones (3 completed, 4 pending). Pending filter: `status = 'ACTIVE'` / `is_completed = 0`.
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents:** `CREATE_PROJECT`, `LIST_PROJECTS`, `CREATE_MILESTONE`, `COMPLETE_MILESTONE`, `UPDATE_PROJECT_DEADLINE`, `GET_PROJECT_STATUS`, `DECOMPOSE_PLAN_ASYNC`, `MATRIX_*`.
- **Aliases:** Primary `project, projects, roadmap`; Sub-table `milestone, milestones`.

## Summary
Segment 2 organizes multi-step initiatives and milestone checklists, bridging atomic tasks (`Segment 1`) and long-term goals (`Segment 3`) with `SubTableSpec` milestone routing, single-query `LEFT JOIN` milestone progress loading in `DexterRepository.listProjects()`, `"_m$idx"` `request_id` idempotency, and deadline backfill.
