# Segment 1: Tasks & Execution (`tasks`)

## Locations
- **Original Design Doc:** [dexter_database_task_architecture_v1.md](../../dexter/architecture_docs/dexter_database_task_architecture_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L68-L77)
- **SQLite Tables (`DexterDatabaseHelper.kt`):**
  - Primary: `tasks` (`L541`)
  - Companion: `task_occurrences` (`L559`, `ON DELETE CASCADE`)
  - FTS5 Index: `tasks_fts` (`L468`, synced via `tasks_ai`, `tasks_ad`, `tasks_au`)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 1`, `L113`)
- **Repository:** `app/src/main/java/com/aistudio/dexter/data/repository/TaskRepository.kt`, `DexterRepository.kt`
- **UI Screens:** `TasksActivity.kt`, `TasksScreen.kt`, `TaskManagerScreen.kt` (reactive via `TaskManagerViewModel`)

## Database Schema & Contracts
- **Columns (`tasks`):** `id`, `title` (`requiredOnCreate`, aliases `name, task_name`), `priority` (`CRITICAL, HIGH, NORMAL, LOW, SOMEDAY`, default `NORMAL`), `project_id`, `status` (`PENDING, IN_PROGRESS, COMPLETED, CANCELLED`, default `PENDING`), `due_at` (epoch ms), `scheduled_start`, `scheduled_end`, `estimated_duration_seconds`, `completion_source`, `created_at`, `notes`, `category` (default `General`), `request_id`.
- **Seed Baseline & Filters:** 3 seeded tasks + 3 `task_occurrences`; default `COUNT` excludes `CANCELLED`; pending filter `status = 'PENDING'`; completed filter `status = 'COMPLETED'`.
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents & Tools:** `CREATE_TASK`, `LIST_PENDING_TASKS`, `SEARCH_TASKS`, `COMPLETE_TASK`, `COMPLETE_TASK_TITLE`, `USER_REPORT_TASK_COMPLETION`, `CANCEL_TASK`, `CANCEL_TASK_TITLE`, `COMPLETE_ALL_TASKS`, `LIST_COMPLETED_TASKS`, `MATRIX_*`, Needle tool `create_task`.
- **Aliases:** `task, tasks, todo, todos, to-do, action item`.
- **Guardrails:** `DexterContractValidator` blocks AI-supplied `id` or `task_id` on `CREATE_TASK` and requires confirmation on `COMPLETE_TASK`, `CANCEL_TASK`, and `COMPLETE_ALL_TASKS`. `tasks.status` updates sync `task_occurrences`.

## Summary
Segment 1 is Dexter's GTD execution backbone, converting voice requests and scheduled items into prioritized, FTS5-searchable action items with `request_id` deduplication and 2-minute `undo_log` rollback support.
