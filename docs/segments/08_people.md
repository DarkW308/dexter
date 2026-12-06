# Segment 8: People & Relationships (`people`)

## Locations
- **Original Design Doc:** [dexter_database_relationships_v1.md](../../dexter/architecture_docs/dexter_database_relationships_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L154-L165)
- **SQLite Tables (`DexterDatabaseHelper.kt`):**
  - Primary: `relationship_people` (`L233`)
  - Companion Sub-Table: `relationship_interactions` (`L251`, `ON DELETE CASCADE`)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 8`, `L288`, including `SubTableSpec("relationship_interactions")`)
- **Repository:** `DexterRepository.kt`
- **UI Screens:** `SegmentDetailActivity.kt` (`EXTRA_SEGMENT_NUMBER = 8`), `SegmentDetailScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`relationship_people`):** `id`, `name` (`requiredOnCreate`, aliases `person, title`), `relation_type` (`Friend, Family, Colleague, Doctor`), `phone`, `email`, `birthday`, `notes`, `backstory`, `last_contacted_text`, `created_at`, `request_id`.
- **Columns (`relationship_interactions`):** `id`, `person_id`, `interaction_type` (`Call, Meeting, Message, Coffee`), `note` (`requiredOnCreate`, aliases `notes, topic, title, content`), `interaction_date` (`Today`), `created_at`, `request_id`.
- **Seed Baseline:** 2 contacts (`Rahul Verma`, `Dr. Sharma`) + 1 seeded interaction.
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents:** `CREATE_PERSON`, `LOG_INTERACTION`, `LIST_PEOPLE`, `MATRIX_*`.
- **Aliases:** Primary `person, people, contact, contacts, friend, friends, colleague, relationship`; Sub-table `interaction, interactions, call log, meeting log`.

## Summary
Segment 8 acts as an offline personal CRM linking contacts and logged interactions (`LOG_INTERACTION` reuses existing contacts before creating new rows) while feeding birthday alerts to Segment 13.
