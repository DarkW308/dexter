# Segment 4: Personal Finance & Ledger (`finance`)

## Locations
- **Original Design Doc:** [dexter_database_finance_v1.md](../../dexter/architecture_docs/dexter_database_finance_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L106-L115)
- **SQLite Tables (`DexterDatabaseHelper.kt`):**
  - Primary: `finance_transactions` (`L582`)
  - Companion Sub-Table: `finance_accounts` (`L573`)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 4`, `L197`, including `SubTableSpec("finance_accounts")`)
- **Repository:** `app/src/main/java/com/aistudio/dexter/data/repository/FinanceRepository.kt`, `DexterRepository.kt`
- **UI Screens:** `FinanceActivity.kt`, `FinanceScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`finance_transactions`):** `id`, `account_id` (default `1`), `amount_minor` (`requiredOnCreate`, paise `1 rupee = 100`, aliases `amount, amountRupees, amountMinor`), `description` (`requiredOnCreate`, aliases `title, merchant, item`), `type` (`DEBIT, CREDIT`, default `DEBIT`), `category` (`Food & Dining, Travel & Fuel, Bills & Utilities, Shopping, Personal`), `payment_mode` (default `UPI`), `reference_id`, `notes`, `created_at`, `actor_type`, `request_id`.
- **Columns (`finance_accounts`):** `id`, `name` (`requiredOnCreate`, aliases `account, title`), `balance_minor` (paise, aliases `balance, balanceMinor, amount_minor`), `currency` (`INR`), `created_at`.
- **Seed Baseline:** 1 primary account (`Primary Account`, ₹45,000 / `4500000` minor) + 4 transactions.
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents & Tools:** `LOG_EXPENSE`, `LOG_TRANSACTION`, `SUMMARIZE_EXPENSES`, `MATRIX_LIST` on `finance_accounts` (for *"what is my account balance?"*), Needle tool `log_expense`.
- **Guardrails:** `DexterContractValidator` rejects amounts `<= 0` or `> 1,000,000`.

## Summary
Segment 4 manages zero-cloud personal income, expenses, and account balances in exact integer paise, feeding live daily spend metrics into RAG packets and morning briefings.
