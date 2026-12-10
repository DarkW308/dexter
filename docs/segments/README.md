# Dexter 16-Segment Folder & Location Map

This folder gives every database segment (`1..16`) its own dedicated markdown file along with exact codebase, SQLCipher SQLite table, Matrix schema, UI screen, and original design doc locations.

> **Consolidated Reference:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md)  
> **Master SQLite Overview:** [dexter_final_sqlite_architecture_v1.md](../../dexter/architecture_docs/dexter_final_sqlite_architecture_v1.md)

---

## Segment 1–16 Directory & File Location Index

| # | Key | Segment Doc (This Folder) | Original Design Doc (`dexter/architecture_docs/`) | SQLite Tables (`DexterDatabaseHelper.kt`) | Capability Matrix (`DexterCapabilityMatrix.kt`) | Repository & UI Location |
|---|---|---|---|---|---|---|
| 1 | `tasks` | [01_tasks.md](01_tasks.md) | [dexter_database_task_architecture_v1.md](../../dexter/architecture_docs/dexter_database_task_architecture_v1.md) | `tasks` (`L666`), `task_occurrences` (`L684`), `tasks_fts` (`L576`) | `L113` | `TaskRepository.kt`, `TasksActivity.kt`, `TaskManagerScreen.kt` |
| 2 | `projects` | [02_projects.md](02_projects.md) | [dexter_database_goals_projects_v1.md](../../dexter/architecture_docs/dexter_database_goals_projects_v1.md) | `projects` (`L257`), `project_milestones` (`L274`) | `L138` | `DexterRepository.kt`, `SegmentDetailActivity.kt`, `SegmentDetailScreen.kt` |
| 3 | `goals` | [03_goals.md](03_goals.md) | [dexter_database_goals_projects_v1.md](../../dexter/architecture_docs/dexter_database_goals_projects_v1.md) | `goals` (`L286`) | `L174` | `DexterRepository.kt`, `SegmentDetailActivity.kt`, `SegmentDetailScreen.kt` |
| 4 | `finance` | [04_finance.md](04_finance.md) | [dexter_database_finance_v1.md](../../dexter/architecture_docs/dexter_database_finance_v1.md) | `finance_transactions` (`L707`), `finance_accounts` (`L698`) | `L197` | `FinanceRepository.kt`, `FinanceActivity.kt`, `FinanceScreen.kt` |
| 5 | `journal` | [05_journal.md](05_journal.md) | [dexter_database_journal_v1.md](../../dexter/architecture_docs/dexter_database_journal_v1.md) | `journal_entries` (`L724`), `journal_fts` (`L614`) | `L232` | `JournalRepository.kt`, `JournalActivity.kt`, `JournalScreen.kt` |
| 6 | `alarms` | [06_alarms.md](06_alarms.md) | [dexter_database_notifications_alarms_briefings_v1.md](../../dexter/architecture_docs/dexter_database_notifications_alarms_briefings_v1.md) | `alarms` (`L320`) | `L252` | `AlarmRepository.kt`, `DexterAlarmReceiver.kt`, `SegmentDetailActivity.kt`, `SegmentDetailScreen.kt` |
| 7 | `schedule` | [07_schedule.md](07_schedule.md) | [dexter_database_time_schedule_architecture_v1.md](../../dexter/architecture_docs/dexter_database_time_schedule_architecture_v1.md) | `schedule_blocks` (`L334`) | `L271` | `DexterRepository.kt`, `SegmentDetailActivity.kt`, `SegmentDetailScreen.kt` |
| 8 | `people` | [08_people.md](08_people.md) | [dexter_database_relationships_v1.md](../../dexter/architecture_docs/dexter_database_relationships_v1.md) | `relationship_people` (`L348`), `relationship_interactions` (`L366`) | `L290` | `DexterRepository.kt`, `SegmentDetailActivity.kt`, `SegmentDetailScreen.kt` |
| 9 | `health` | [09_health.md](09_health.md) | [dexter_database_wellbeing_v1.md](../../dexter/architecture_docs/dexter_database_wellbeing_v1.md) | `wellbeing_mood` (`L404`), `wellbeing_hydration` (`L379`), `wellbeing_sleep` (`L387`) | `L325` | `DexterRepository.kt`, `SegmentDetailActivity.kt`, `SegmentDetailScreen.kt` |
| 10 | `habits` | [10_habits.md](10_habits.md) | [dexter_database_wellbeing_v1.md](../../dexter/architecture_docs/dexter_database_wellbeing_v1.md) | `wellbeing_habits` (`L417`) | `L366` | `DexterRepository.kt`, `SegmentDetailActivity.kt`, `SegmentDetailScreen.kt` |
| 11 | `knowledge` | [11_knowledge.md](11_knowledge.md) | [dexter_database_documents_rag_v1.md](../../dexter/architecture_docs/dexter_database_documents_rag_v1.md) | `knowledge_documents` (`L436`), `knowledge_fts` (`L595`) | `L387` | `DexterRepository.kt`, `DexterRagRetriever.kt`, `SegmentDetailScreen.kt` |
| 12 | `intake` | [12_intake.md](12_intake.md) | [dexter_database_daily_capture_data_gathering_v1.md](../../dexter/architecture_docs/dexter_database_daily_capture_data_gathering_v1.md) | `capture_events` (`L453`), `intake_schedules` (`L467`) | `L407` | `DexterRepository.kt`, `SegmentDetailActivity.kt`, `SegmentDetailScreen.kt` |
| 13 | `attention` | [13_attention.md](13_attention.md) | [dexter_database_alerts_attention_v1.md](../../dexter/architecture_docs/dexter_database_alerts_attention_v1.md) | `attention_events` (`L479`) | `L443` | `DexterRepository.kt`, `SegmentDetailActivity.kt`, `SegmentDetailScreen.kt` |
| 14 | `briefing` | [14_briefing.md](14_briefing.md) | [dexter_database_morning_briefing_end_of_day_v1.md](../../dexter/architecture_docs/dexter_database_morning_briefing_end_of_day_v1.md) | `briefing_runs` (`L494`) | `L464` | `DexterRepository.kt`, `MainActivity.kt`, `MorningBriefingScreen.kt`, `SegmentDetailScreen.kt` |
| 15 | `rules` | [15_rules.md](15_rules.md) | [dexter_database_logging_audit_v1.md](../../dexter/architecture_docs/dexter_database_logging_audit_v1.md) | `system_rules` (`L508`) | `L481` | `DexterRepository.kt`, `DexterRagRetriever.kt`, `SegmentDetailScreen.kt` |
| 16 | `audit` | [16_audit.md](16_audit.md) | [dexter_database_logging_audit_v1.md](../../dexter/architecture_docs/dexter_database_logging_audit_v1.md) | `audit` (`L519`), `voice_debug_log` (`L545`), `undo_log` (`L530`) | `L499` | `AuditRepository.kt`, `SegmentDetailActivity.kt`, `SegmentDetailScreen.kt` |

---

## Core Shared Architecture Files
- **Database Schema, SQLCipher & Matrix CRUD:** `app/src/main/java/com/aistudio/dexter/data/db/DexterDatabaseHelper.kt`
- **Single Source of Truth Matrix:** `app/src/main/java/com/aistudio/dexter/engine/DexterCapabilityMatrix.kt`
- **Voice NLU & Intent Router:** `app/src/main/java/com/aistudio/dexter/engine/DexterIntentRouter.kt`
- **Action Contract Validator:** `app/src/main/java/com/aistudio/dexter/engine/DexterContractValidator.kt`
- **Action Executor:** `app/src/main/java/com/aistudio/dexter/engine/DexterActionExecutor.kt`
- **Harness² Engine & Working Memory:** `app/src/main/java/com/aistudio/dexter/engine/Harness2Engine.kt`, `DexterWorkingMemory.kt`, `DexterRagRetriever.kt`
- **Segments Hub UI:** `app/src/main/java/com/aistudio/dexter/ui/activity/SegmentsActivity.kt`
- **Cross-Domain & Voice Reliability Plans:** [dexter_cross_domain_architecture_v1.md](../../dexter/architecture_docs/dexter_cross_domain_architecture_v1.md), [dexter_voice_conversational_ai_reliability_draft_v1.md](../../dexter/architecture_docs/dexter_voice_conversational_ai_reliability_draft_v1.md)
