# Segment 5: Personal Diary & Journal (`journal`)

## Locations
- **Original Design Doc:** [dexter_database_journal_v1.md](../../dexter/architecture_docs/dexter_database_journal_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L118-L127)
- **SQLite Tables (`DexterDatabaseHelper.kt`):**
  - Primary: `journal_entries` (`L724`)
  - FTS5 Index: `journal_fts` (`L614`, synced via `journal_ai`, `journal_ad`, `journal_au`)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 5`, `L232`)
- **Repository:** `app/src/main/java/com/aistudio/dexter/data/repository/JournalRepository.kt`, `DexterRepository.kt`
- **UI Screens:** `JournalActivity.kt`, `JournalScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`journal_entries`):** `id`, `content` (`requiredOnCreate`, aliases `text, body, note`), `source` (`VOICE` or `TEXT`, default `VOICE`), `title` (`heading`), `mood` (`Calm, Energized, Focused, Happy, Stressed, Reflective`, default `Reflective`), `category` (`Reflections, Personal, Ideas, Gratitude`, default `Reflections`), `created_at`, `actor_type`, `request_id`.
- **Seed Baseline:** 3 seeded journal entries (`Breakthrough on Dexter Architecture`, `Evening Calm & Gratitude`, `Clarity on Personal Goals`). Supports up to `5,000` chars on `LOG_JOURNAL`.
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents & Tools:** `LOG_JOURNAL`, `LIST_JOURNAL`, `MATRIX_*`, Needle tool `log_journal`.
- **Aliases:** `journal, journals, diary, journal entry, journal entries, diary entry, diary entries, journal note, diary note, note, notes`.

## Summary
Segment 5 stores encrypted offline reflections, mood tags, and personal notes with cross-segment update/delete fallback across Segments 5, 11, and 12 and explicit disambiguation away from credential lookups in Segment 11.
