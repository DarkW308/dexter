# Segment 11: Reading & Knowledge Vault (`knowledge`)

## Locations
- **Original Design Doc:** [dexter_database_documents_rag_v1.md](../../dexter/architecture_docs/dexter_database_documents_rag_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L195-L204)
- **SQLite Tables (`DexterDatabaseHelper.kt`):**
  - Primary: `knowledge_documents` (`L436`)
  - FTS5 Index: `knowledge_fts` (`L595`, synced via `knowledge_ai`, `knowledge_ad`, `knowledge_au`)
- **Capability Matrix & RAG:** `DexterCapabilityMatrix.kt` (`segmentId = 11`, `L387`), `DexterRagRetriever.kt`
- **Repository:** `DexterRepository.kt` (`listDocuments(categoryFilter = "CORE_MEMORY")`)
- **UI Screens:** `SegmentDetailActivity.kt` (`EXTRA_SEGMENT_NUMBER = 11`), `SegmentDetailScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`knowledge_documents`):** `id`, `title` (`name`), `source`, `file_type`, `excerpt`, `chunk_count`, `content` (`requiredOnCreate`, aliases `text, body, note`), `category` (`About Me, Preferences, Technical Notes, Personal Profile`), `is_core_memory` (`0/1`), `tags`, `created_at`, `request_id`.
- **Seed Baseline:** 4 documents (3 flagged `is_core_memory = 1`: `Personal Identity & Core Values`, `Peak Focus & Working Hours Routine`, `Health, Sleep & Habit Commitments`; plus `Edge AI Engine Architecture Specs`).
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents:** `SAVE_KNOWLEDGE`, `QUERY_KNOWLEDGE`, `MATRIX_*`.
- **RAG Integration:** `DexterRagRetriever` caches `is_core_memory = 1` documents (keyed on `DexterRepository.currentRevision`) inside the `<= 800`-character Jarvis context packet alongside Segment 15 rules.

## Summary
Segment 11 serves as Dexter's persistent personal memory bank and FTS5-indexed second brain, supplying verified identity facts and credentials directly to Jarvis synthesis.
