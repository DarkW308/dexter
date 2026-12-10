# Segment 15: Safety & System Rules (`rules`)

## Locations
- **Original Design Doc:** [dexter_database_logging_audit_v1.md](../../dexter/architecture_docs/dexter_database_logging_audit_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L245-L254)
- **SQLite Table (`DexterDatabaseHelper.kt`):** `system_rules` (`L508`)
- **Capability Matrix & RAG:** `DexterCapabilityMatrix.kt` (`segmentId = 15`, `L481`), `DexterRagRetriever.kt`
- **Repository:** `DexterRepository.kt` (`listRules()`, `createRule()`, `toggleRule()`, `deleteRule()`, `notifyRulesChanged()`)
- **UI Screens:** `SegmentDetailActivity.kt` (`EXTRA_SEGMENT_NUMBER = 15`), `SegmentDetailScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`system_rules`):** `id`, `rule_text` (`requiredOnCreate`, aliases `ruleText, title, rule`), `enforcement_level` (`Strict, Warn`), `is_enabled` (`0/1`, default `1`), `created_at`, `request_id`.
- **Seed Baseline & Filters:** 3 seeded rules (`Require manual PIN or confirmation before deleting finance records.`, `Maximum daily notification limit: 5.`, `Do not execute network calls when on cellular data.`). Active filter `is_enabled = 1`.
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents:** `CREATE_RULE`, `LIST_RULES`, `MATRIX_*`.
- **Aliases:** `rule, rules, safety rule, safety rules, system rule, guardrail`.
- **RAG Integration:** `DexterRagRetriever` caches enabled rules (prioritizing `Strict`) keyed on `DexterRepository.rulesRevision`.

## Summary
Segment 15 enforces user-configured guardrails and operational rules, syncing rule updates directly into every LLM synthesis context window via `rulesRevision`.
