package com.aistudio.dexter.data.db

import android.content.Context
import android.util.Log
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper
import java.io.File
import java.io.FileInputStream

class DexterDatabaseHelper(val context: Context) : SQLiteOpenHelper(
    context,
    DATABASE_NAME,
    prepareKeyAndMigrateIfNeeded(context),
    null,
    DATABASE_VERSION,
    0,
    null,
    null,
    true
) {

    companion object {
        const val DATABASE_NAME = "dexter.db"
        const val DATABASE_VERSION = 6
        const val UNDO_WINDOW_MS = 120_000L
        private const val TAG = "DexterDatabaseHelper"
        private val SQLITE_PLAINTEXT_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        private val migrationLock = Any()

        fun hasPlaintextSqliteHeader(file: File): Boolean {
            if (!file.exists() || !file.isFile || file.length() < SQLITE_PLAINTEXT_HEADER.size) return false
            return try {
                val header = ByteArray(SQLITE_PLAINTEXT_HEADER.size)
                FileInputStream(file).use { it.read(header) == SQLITE_PLAINTEXT_HEADER.size } &&
                    header.contentEquals(SQLITE_PLAINTEXT_HEADER)
            } catch (_: Exception) {
                false
            }
        }

        private fun prepareKeyAndMigrateIfNeeded(context: Context): ByteArray {
            val ks = com.aistudio.dexter.data.security.DexterKeyStoreManager.getInstance(context)
            // Skip KeyStore and migration when native libsqlcipher.so is absent (host JVM unit tests).
            if (!ks.initializeSqlCipher()) return ByteArray(0)
            val hexKey = ks.getOrCreateHexPassphrase()
            val keyBytes = hexKey.toByteArray(Charsets.UTF_8)
            migratePlaintextToSqlCipherIfNeeded(context, hexKey, keyBytes)
            return keyBytes
        }

        /**
         * Safely upgrades an existing unencrypted SQLite dexter.db to SQLCipher AES-256 once
         * via `sqlcipher_export`, keeping a rollback backup until the encrypted file is verified.
         */
        fun migratePlaintextToSqlCipherIfNeeded(context: Context, hexKey: String, keyBytes: ByteArray) {
            synchronized(migrationLock) {
                val dbFile = try { context.getDatabasePath(DATABASE_NAME) } catch (_: Throwable) { null } ?: return
                if (!hasPlaintextSqliteHeader(dbFile)) return
                val parent = dbFile.parentFile ?: return
                val tmpFile = File(parent, "${dbFile.name}.sqlcipher.tmp")
                val bakFile = File(parent, "${dbFile.name}.plain.bak")
                tmpFile.delete()
                bakFile.delete()
                val plainDb = SQLiteDatabase.openDatabase(
                    dbFile.absolutePath, ByteArray(0), null, SQLiteDatabase.OPEN_READWRITE, null, null
                )
                try {
                    plainDb.rawQuery("PRAGMA wal_checkpoint(TRUNCATE);", null as Array<String>?)?.close()
                    val oldVer = plainDb.version
                    val escapedTmp = tmpFile.absolutePath.replace("'", "''")
                    plainDb.rawExecSQL("ATTACH DATABASE '$escapedTmp' AS encrypted KEY '$hexKey';")
                    plainDb.rawQuery("SELECT sqlcipher_export('encrypted');", null as Array<String>?)?.close()
                    if (oldVer > 0) {
                        plainDb.rawExecSQL("PRAGMA encrypted.user_version = $oldVer;")
                    }
                    plainDb.rawExecSQL("DETACH DATABASE encrypted;")
                } finally {
                    plainDb.close()
                }
                val verifyDb = SQLiteDatabase.openDatabase(
                    tmpFile.absolutePath, keyBytes, null, SQLiteDatabase.OPEN_READONLY, null, null
                )
                try {
                    verifyDb.rawQuery("SELECT count(*) FROM sqlite_master;", null as Array<String>?)?.use { it.moveToFirst() }
                } finally {
                    verifyDb.close()
                }
                if (hasPlaintextSqliteHeader(tmpFile)) {
                    tmpFile.delete()
                    throw IllegalStateException("SQLCipher migration verification failed: output remains plaintext")
                }
                if (!dbFile.renameTo(bakFile)) {
                    tmpFile.delete()
                    throw IllegalStateException("Failed backing up plaintext dexter.db before encrypted swap")
                }
                File("${dbFile.absolutePath}-wal").delete()
                File("${dbFile.absolutePath}-shm").delete()
                File("${dbFile.absolutePath}-journal").delete()
                if (!tmpFile.renameTo(dbFile)) {
                    bakFile.renameTo(dbFile)
                    throw IllegalStateException("Failed promoting encrypted dexter.db into place")
                }
                bakFile.delete()
                Log.i(TAG, "Migrated existing plaintext dexter.db to SQLCipher AES-256.")
            }
        }
        fun startOfLocalDayMillis(nowMs: Long = System.currentTimeMillis()): Long {
            val cal = java.util.Calendar.getInstance()
            cal.timeInMillis = nowMs
            cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
            cal.set(java.util.Calendar.MINUTE, 0)
            cal.set(java.util.Calendar.SECOND, 0)
            cal.set(java.util.Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }

        fun isHabitRolloverNeeded(isDoneToday: Boolean, lastCompletedAt: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
            return isDoneToday && lastCompletedAt > 0L && lastCompletedAt < startOfLocalDayMillis(nowMs)
        }

        fun computeFinanceAccountDelta(txType: String?, amountMinor: Long, revert: Boolean = false): Long {
            if (amountMinor <= 0L) return 0L
            val sign = if (txType.equals("CREDIT", ignoreCase = true)) 1L else -1L
            return if (revert) -sign * amountMinor else sign * amountMinor
        }

        fun companionTablesWithRequestId(): List<String> = listOf(
            "tasks", "projects", "project_milestones", "goals",
            "finance_transactions", "finance_accounts",
            "journal_entries", "alarms", "schedule_blocks",
            "relationship_people", "relationship_interactions",
            "wellbeing_hydration", "wellbeing_sleep", "wellbeing_mood", "wellbeing_habits",
            "knowledge_documents", "capture_events", "intake_schedules",
            "attention_events", "briefing_runs", "system_rules", "audit"
        )

        @Volatile
        private var instance: DexterDatabaseHelper? = null

        fun getInstance(context: Context): DexterDatabaseHelper {
            return instance ?: synchronized(this) {
                instance ?: DexterDatabaseHelper(context.applicationContext).also { instance = it }
            }
        }

        /**
         * Sanitizes user input for safe SQLite FTS5 MATCH queries.
         * Strips dangerous operators like ", *, -, :, ^, (, ), +, ~, {, }, [, ]
         * to prevent SQLite syntax exceptions, and formats terms for prefix matching.
         */
        fun sanitizeFtsQuery(query: String): String {
            val cleaned = query.replace(Regex("[\"*\\-:\\^\\(\\)\\+\\~\\{\\}\\[\\]]"), " ")
            val tokens = cleaned.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            if (tokens.isEmpty()) return ""
            return tokens.joinToString(" ") { "$it*" }
        }

        /**
         * Strips command/modifier stop-words before fuzzy matching entities across all 16 tables.
         */
        fun extractEntityQueryTokens(rawTarget: String): List<String> {
            val allWords = rawTarget.lowercase()
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotBlank() }
            if (allWords.isEmpty()) return emptyList()
            val stripped = allWords.filter { it !in com.aistudio.dexter.engine.DexterCapabilityMatrix.GENERIC_STOP_WORDS }
            return if (stripped.isNotEmpty()) stripped else allWords
        }

        /**
         * Scores how closely a candidate DB row matches a natural-language entity target.
         * Returns a value in [0.0, 1.0]. Values >= 0.45 indicate a confident match.
         */
        fun scoreEntityCandidate(rawQuery: String, candidateDisplay: String, candidateSecondary: String = ""): Double {
            val queryTokens = extractEntityQueryTokens(rawQuery)
            if (queryTokens.isEmpty()) return 0.0
            val cleanPhrase = queryTokens.joinToString(" ")
            val dispLower = candidateDisplay.lowercase().trim()
            val secLower = candidateSecondary.lowercase().trim()
            if (dispLower.isBlank() && secLower.isBlank()) return 0.0

            if (dispLower == cleanPhrase) return 1.0
            if (dispLower.contains(cleanPhrase)) {
                val ratio = cleanPhrase.length.toDouble() / dispLower.length.coerceAtLeast(1)
                return (0.85 + 0.15 * ratio).coerceAtMost(0.99)
            }
            if (cleanPhrase.contains(dispLower) && dispLower.length >= 3) {
                return 0.86
            }

            val dispWords = dispLower.replace(Regex("[^a-z0-9\\s]"), " ").split(Regex("\\s+")).filter { it.isNotBlank() }
            val secWords = secLower.replace(Regex("[^a-z0-9\\s]"), " ").split(Regex("\\s+")).filter { it.isNotBlank() }

            var hitScore = 0.0
            for (qt in queryTokens) {
                when {
                    dispWords.any { it == qt } -> hitScore += 1.0
                    dispWords.any { it.startsWith(qt) || qt.startsWith(it) || it.contains(qt) } -> hitScore += 0.78
                    secWords.any { it == qt } -> hitScore += 0.65
                    secWords.any { it.contains(qt) } -> hitScore += 0.45
                }
            }
            val normalized = hitScore / queryTokens.size.toDouble()
            return normalized.coerceIn(0.0, 0.98)
        }
    }

    data class ResolvedEntityRow(
        val segmentId: Int,
        val tableName: String,
        val recordId: Long,
        val displayValue: String,
        val score: Double,
        val rowData: Map<String, Any?>
    )

    private val keyStoreManager = com.aistudio.dexter.data.security.DexterKeyStoreManager.getInstance(context)

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
        try {
            // PRAGMAs that return rows must be executed via rawQuery to avoid SQLite crashes
            db.rawQuery("PRAGMA synchronous = NORMAL;", null as Array<String>?)?.close()
            db.rawQuery("PRAGMA busy_timeout = 3000;", null as Array<String>?)?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Notice setting PRAGMAs: ${e.message}")
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        ensureSchemaIntegrity(db)
    }

    private fun ensureSchemaIntegrity(db: SQLiteDatabase) {
        try {
            // Segment 1: Tasks & Occurrences
            ensureColumn(db, "tasks", "project_id", "INTEGER")
            ensureColumn(db, "tasks", "due_at", "INTEGER")
            ensureColumn(db, "tasks", "scheduled_start", "INTEGER")
            ensureColumn(db, "tasks", "scheduled_end", "INTEGER")
            ensureColumn(db, "tasks", "estimated_duration_seconds", "INTEGER")
            ensureColumn(db, "tasks", "completion_source", "TEXT")
            ensureColumn(db, "tasks", "notes", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "tasks", "category", "TEXT NOT NULL DEFAULT 'General'")

            ensureColumn(db, "task_occurrences", "scheduled_start", "INTEGER NOT NULL DEFAULT 0")
            ensureColumn(db, "task_occurrences", "scheduled_end", "INTEGER NOT NULL DEFAULT 0")
            ensureColumn(db, "task_occurrences", "completed_at", "INTEGER")

            // Segment 2: Projects & Milestones
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS projects (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    title TEXT NOT NULL DEFAULT '',
                    description TEXT NOT NULL DEFAULT '',
                    deadline TEXT NOT NULL DEFAULT '',
                    color_hex TEXT NOT NULL DEFAULT '#4FC3F7',
                    progress_percent INTEGER NOT NULL DEFAULT 0,
                    task_count INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'ACTIVE',
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)
            ensureColumn(db, "projects", "deadline", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "projects", "progress_percent", "INTEGER NOT NULL DEFAULT 0")

            db.execSQL("""
                CREATE TABLE IF NOT EXISTS project_milestones (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    project_id INTEGER NOT NULL,
                    title TEXT NOT NULL,
                    is_completed INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000),
                    FOREIGN KEY (project_id) REFERENCES projects(id) ON DELETE CASCADE
                )
            """)

            // Segment 3: Goals
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS goals (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL,
                    name TEXT NOT NULL DEFAULT '',
                    category TEXT NOT NULL DEFAULT 'Personal',
                    target_date TEXT NOT NULL DEFAULT '',
                    target_amount REAL NOT NULL DEFAULT 0.0,
                    current_amount REAL NOT NULL DEFAULT 0.0,
                    metric_unit TEXT NOT NULL DEFAULT '₹',
                    progress_percent INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'ACTIVE',
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)
            ensureColumn(db, "goals", "category", "TEXT NOT NULL DEFAULT 'Personal'")
            ensureColumn(db, "goals", "target_date", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "goals", "target_amount", "REAL NOT NULL DEFAULT 0.0")
            ensureColumn(db, "goals", "current_amount", "REAL NOT NULL DEFAULT 0.0")
            ensureColumn(db, "goals", "metric_unit", "TEXT NOT NULL DEFAULT '₹'")

            // Segment 4: Personal Finance
            ensureColumn(db, "finance_transactions", "payment_mode", "TEXT NOT NULL DEFAULT 'UPI'")
            ensureColumn(db, "finance_transactions", "reference_id", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "finance_transactions", "notes", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "finance_transactions", "actor_type", "TEXT NOT NULL DEFAULT 'USER'")

            // Segment 5: Personal Diary & Journal
            ensureColumn(db, "journal_entries", "title", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "journal_entries", "mood", "TEXT NOT NULL DEFAULT 'Reflective'")
            ensureColumn(db, "journal_entries", "category", "TEXT NOT NULL DEFAULT 'Reflections'")
            ensureColumn(db, "journal_entries", "actor_type", "TEXT NOT NULL DEFAULT 'USER'")

            // Segment 6: Alarms & Timed Reminders
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS alarms (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    alarm_time INTEGER NOT NULL,
                    label TEXT NOT NULL,
                    is_enabled INTEGER NOT NULL DEFAULT 1,
                    repeat_days TEXT NOT NULL DEFAULT 'DAILY',
                    vibrate INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)
            ensureColumn(db, "alarms", "vibrate", "INTEGER NOT NULL DEFAULT 1")

            // Segment 7: Time & Schedule (Daily Timetable)
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS schedule_blocks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL,
                    start_time TEXT NOT NULL,
                    end_time TEXT NOT NULL,
                    category TEXT NOT NULL DEFAULT 'Deep Work',
                    color_hex TEXT NOT NULL DEFAULT '#4FC3F7',
                    location TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)

            // Segment 8: People & Relationships
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS relationship_people (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    relation_type TEXT NOT NULL DEFAULT 'Friend',
                    phone TEXT NOT NULL DEFAULT '',
                    email TEXT NOT NULL DEFAULT '',
                    birthday TEXT NOT NULL DEFAULT '',
                    notes TEXT NOT NULL DEFAULT '',
                    backstory TEXT NOT NULL DEFAULT '',
                    last_contacted_text TEXT NOT NULL DEFAULT 'Recently',
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)
            ensureColumn(db, "relationship_people", "notes", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "relationship_people", "backstory", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "relationship_people", "last_contacted_text", "TEXT NOT NULL DEFAULT 'Recently'")

            db.execSQL("""
                CREATE TABLE IF NOT EXISTS relationship_interactions (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    person_id INTEGER NOT NULL,
                    interaction_type TEXT NOT NULL DEFAULT 'Meeting',
                    note TEXT NOT NULL,
                    interaction_date TEXT NOT NULL DEFAULT 'Today',
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000),
                    FOREIGN KEY (person_id) REFERENCES relationship_people(id) ON DELETE CASCADE
                )
            """)

            // Segment 9: Health & Wellbeing (Hydration, Sleep & Mood)
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS wellbeing_hydration (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    amount_ml INTEGER NOT NULL DEFAULT 250,
                    logged_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)

            db.execSQL("""
                CREATE TABLE IF NOT EXISTS wellbeing_sleep (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    bedtime TEXT NOT NULL,
                    waketime TEXT NOT NULL,
                    duration_text TEXT NOT NULL DEFAULT '7h 30m',
                    quality_rating INTEGER NOT NULL DEFAULT 4,
                    quality_label TEXT NOT NULL DEFAULT 'Restful',
                    notes TEXT NOT NULL DEFAULT '',
                    logged_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)
            ensureColumn(db, "wellbeing_sleep", "notes", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "wellbeing_sleep", "duration_text", "TEXT NOT NULL DEFAULT '7h 30m'")
            ensureColumn(db, "wellbeing_sleep", "quality_rating", "INTEGER NOT NULL DEFAULT 4")
            ensureColumn(db, "wellbeing_sleep", "quality_label", "TEXT NOT NULL DEFAULT 'Restful'")

            db.execSQL("""
                CREATE TABLE IF NOT EXISTS wellbeing_mood (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    mood TEXT NOT NULL,
                    energy_level TEXT NOT NULL DEFAULT 'Medium',
                    note TEXT NOT NULL DEFAULT '',
                    logged_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)
            ensureColumn(db, "wellbeing_mood", "note", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "wellbeing_mood", "energy_level", "TEXT NOT NULL DEFAULT 'Medium'")

            // Segment 10: Habits & Streaks
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS wellbeing_habits (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    frequency TEXT NOT NULL DEFAULT 'Daily',
                    reminder_time TEXT NOT NULL DEFAULT '08:00 AM',
                    streak_count INTEGER NOT NULL DEFAULT 0,
                    is_done_today INTEGER NOT NULL DEFAULT 0,
                    last_completed_at INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)
            ensureColumn(db, "wellbeing_habits", "last_completed_at", "INTEGER NOT NULL DEFAULT 0")
            ensureColumn(db, "wellbeing_habits", "reminder_time", "TEXT NOT NULL DEFAULT '08:00 AM'")
            ensureColumn(db, "wellbeing_habits", "habit_type", "TEXT NOT NULL DEFAULT 'BUILD'")
            ensureColumn(db, "wellbeing_habits", "category", "TEXT NOT NULL DEFAULT 'Health'")
            ensureColumn(db, "wellbeing_habits", "quit_reason", "TEXT NOT NULL DEFAULT ''")

            // Segment 11: Reading & Knowledge Vault (Local RAG / Notes)
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS knowledge_documents (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL,
                    source TEXT NOT NULL DEFAULT 'Manual',
                    file_type TEXT NOT NULL DEFAULT 'DOC',
                    excerpt TEXT NOT NULL DEFAULT '',
                    chunk_count INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)
            ensureColumn(db, "knowledge_documents", "content", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "knowledge_documents", "category", "TEXT NOT NULL DEFAULT 'Personal Profile'")
            ensureColumn(db, "knowledge_documents", "is_core_memory", "INTEGER NOT NULL DEFAULT 0")
            ensureColumn(db, "knowledge_documents", "tags", "TEXT NOT NULL DEFAULT ''")

            // Segment 12: Data Gathering & Raw Intake Hub
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS capture_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    note_text TEXT NOT NULL,
                    status TEXT NOT NULL DEFAULT 'UNPROCESSED',
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)
            ensureColumn(db, "capture_events", "source_type", "TEXT NOT NULL DEFAULT 'TEXT'")
            ensureColumn(db, "capture_events", "category_tag", "TEXT NOT NULL DEFAULT 'General'")
            ensureColumn(db, "capture_events", "scheduled_window", "TEXT NOT NULL DEFAULT 'Ad-hoc'")
            ensureColumn(db, "capture_events", "routed_to", "TEXT NOT NULL DEFAULT ''")

            // Scheduled Intake Windows configuration
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS intake_schedules (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    scheduled_time TEXT NOT NULL DEFAULT '07:30 AM',
                    target_type TEXT NOT NULL DEFAULT 'MORNING_BRIEFING',
                    is_enabled INTEGER NOT NULL DEFAULT 1,
                    prompt_question TEXT NOT NULL DEFAULT ''
                )
            """)

            // Segment 13: Attention & Priority Feed
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS attention_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL,
                    urgency TEXT NOT NULL DEFAULT 'Normal',
                    is_acknowledged INTEGER NOT NULL DEFAULT 0,
                    snoozed_until INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)
            ensureColumn(db, "attention_events", "category", "TEXT NOT NULL DEFAULT 'SYSTEM'")
            ensureColumn(db, "attention_events", "detail", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(db, "attention_events", "action_target", "TEXT NOT NULL DEFAULT ''")

            // Segment 14: Daily Briefings & Summaries
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS briefing_runs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL,
                    summary_text TEXT NOT NULL,
                    date_string TEXT NOT NULL,
                    tasks_count INTEGER NOT NULL DEFAULT 0,
                    spent_minor INTEGER NOT NULL DEFAULT 0,
                    weather_text TEXT NOT NULL DEFAULT 'Offline (no weather)',
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)

            // Segment 15: Safety & System Rules
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS system_rules (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    rule_text TEXT NOT NULL,
                    enforcement_level TEXT NOT NULL DEFAULT 'Strict',
                    is_enabled INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)

            // Segment 16: Audit
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS audit (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    action TEXT NOT NULL,
                    details TEXT NOT NULL DEFAULT '',
                    timestamp INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000),
                    actor_type TEXT NOT NULL DEFAULT 'USER'
                )
            """)

            // Infrastructure: Undo Log Table (for 5-second hands-free voice rollback)
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS undo_log (
                    undo_id TEXT PRIMARY KEY,
                    request_id TEXT NOT NULL,
                    segment_id INTEGER NOT NULL,
                    table_name TEXT NOT NULL,
                    record_id INTEGER NOT NULL,
                    action_type TEXT NOT NULL,
                    snapshot_json TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL
                )
            """)

            // Infrastructure: Voice Debug Trace Table (for Future-Bug Diagnostic system)
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS voice_debug_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    raw_transcript TEXT NOT NULL,
                    normalized_text TEXT NOT NULL,
                    tier_used TEXT NOT NULL,
                    matched_rule_or_model TEXT NOT NULL,
                    extracted_slots TEXT NOT NULL DEFAULT '{}',
                    validator_status TEXT NOT NULL DEFAULT 'OK',
                    final_intent TEXT NOT NULL DEFAULT 'UNKNOWN',
                    success INTEGER NOT NULL DEFAULT 0,
                    summary_text TEXT NOT NULL DEFAULT '',
                    latency_ms INTEGER NOT NULL DEFAULT 0,
                    is_flagged INTEGER NOT NULL DEFAULT 0,
                    timestamp_ms INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000)
                )
            """)

            // Infrastructure: Request ID Idempotency Columns across all 16 segments & companion sub-tables
            for (table in companionTablesWithRequestId()) {
                ensureColumn(db, table, "request_id", "TEXT NOT NULL DEFAULT ''")
                try {
                    db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_${table}_request_id ON $table(request_id) WHERE request_id != ''")
                } catch (e: Exception) {
                    Log.w(TAG, "Notice creating unique request_id index on $table: ${e.message}")
                }
            }
            ensureColumn(db, "voice_debug_log", "tier_history", "TEXT NOT NULL DEFAULT ''")

            // Infrastructure: FTS5 Virtual Tables & Synchronization Triggers
            try {
                // Segment 1 Tasks FTS5
                db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS tasks_fts USING fts5(title, notes, content='tasks', content_rowid='id')")
                db.execSQL("""
                    CREATE TRIGGER IF NOT EXISTS tasks_ai AFTER INSERT ON tasks BEGIN
                        INSERT INTO tasks_fts(rowid, title, notes) VALUES (new.id, new.title, new.notes);
                    END
                """)
                db.execSQL("""
                    CREATE TRIGGER IF NOT EXISTS tasks_ad AFTER DELETE ON tasks BEGIN
                        INSERT INTO tasks_fts(tasks_fts, rowid, title, notes) VALUES ('delete', old.id, old.title, old.notes);
                    END
                """)
                db.execSQL("""
                    CREATE TRIGGER IF NOT EXISTS tasks_au AFTER UPDATE ON tasks BEGIN
                        INSERT INTO tasks_fts(tasks_fts, rowid, title, notes) VALUES ('delete', old.id, old.title, old.notes);
                        INSERT INTO tasks_fts(rowid, title, notes) VALUES (new.id, new.title, new.notes);
                    END
                """)

                // Segment 11 Knowledge Documents FTS5
                db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS knowledge_fts USING fts5(title, content, excerpt, content='knowledge_documents', content_rowid='id')")
                db.execSQL("""
                    CREATE TRIGGER IF NOT EXISTS knowledge_ai AFTER INSERT ON knowledge_documents BEGIN
                        INSERT INTO knowledge_fts(rowid, title, content, excerpt) VALUES (new.id, new.title, new.content, new.excerpt);
                    END
                """)
                db.execSQL("""
                    CREATE TRIGGER IF NOT EXISTS knowledge_ad AFTER DELETE ON knowledge_documents BEGIN
                        INSERT INTO knowledge_fts(knowledge_fts, rowid, title, content, excerpt) VALUES ('delete', old.id, old.title, old.content, old.excerpt);
                    END
                """)
                db.execSQL("""
                    CREATE TRIGGER IF NOT EXISTS knowledge_au AFTER UPDATE ON knowledge_documents BEGIN
                        INSERT INTO knowledge_fts(knowledge_fts, rowid, title, content, excerpt) VALUES ('delete', old.id, old.title, old.content, old.excerpt);
                        INSERT INTO knowledge_fts(rowid, title, content, excerpt) VALUES (new.id, new.title, new.content, new.excerpt);
                    END
                """)

                // Segment 5 Journal Entries FTS5
                db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS journal_fts USING fts5(title, content, mood, category, content='journal_entries', content_rowid='id')")
                db.execSQL("""
                    CREATE TRIGGER IF NOT EXISTS journal_ai AFTER INSERT ON journal_entries BEGIN
                        INSERT INTO journal_fts(rowid, title, content, mood, category) VALUES (new.id, new.title, new.content, new.mood, new.category);
                    END
                """)
                db.execSQL("""
                    CREATE TRIGGER IF NOT EXISTS journal_ad AFTER DELETE ON journal_entries BEGIN
                        INSERT INTO journal_fts(journal_fts, rowid, title, content, mood, category) VALUES ('delete', old.id, old.title, old.content, old.mood, old.category);
                    END
                """)
                db.execSQL("""
                    CREATE TRIGGER IF NOT EXISTS journal_au AFTER UPDATE ON journal_entries BEGIN
                        INSERT INTO journal_fts(journal_fts, rowid, title, content, mood, category) VALUES ('delete', old.id, old.title, old.content, old.mood, old.category);
                        INSERT INTO journal_fts(rowid, title, content, mood, category) VALUES (new.id, new.title, new.content, new.mood, new.category);
                    END
                """)
            } catch (e: Exception) {
                Log.w(TAG, "Notice setting up FTS5 tables and sync triggers: ${e.message}")
            }

            // Baseline clean account + stale habit rollover + minimal production baseline
            seedBaselineProductionData(db)
            rolloverStaleHabitsIfNeeded(db)
        } catch (e: Exception) {
            Log.e(TAG, "Error checking/migrating schema in onOpen: ${e.message}")
        }
    }

    private fun ensureColumn(db: SQLiteDatabase, table: String, column: String, definition: String) {
        try {
            val cursor = db.rawQuery("PRAGMA table_info($table)", null)
            val columns = mutableListOf<String>()
            cursor.use {
                while (it.moveToNext()) {
                    val nameIdx = it.getColumnIndex("name")
                    if (nameIdx != -1) columns.add(it.getString(nameIdx))
                }
            }
            if (!columns.contains(column)) {
                db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Notice adding column $column to $table: ${e.message}")
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            // Segment 1: Tasks & Occurrences
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS tasks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL,
                    priority TEXT NOT NULL DEFAULT 'NORMAL',
                    project_id INTEGER,
                    status TEXT NOT NULL DEFAULT 'PENDING',
                    due_at INTEGER,
                    scheduled_start INTEGER,
                    scheduled_end INTEGER,
                    estimated_duration_seconds INTEGER,
                    completion_source TEXT,
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000),
                    notes TEXT NOT NULL DEFAULT '',
                    category TEXT NOT NULL DEFAULT 'General'
                )
            """)

            db.execSQL("""
                CREATE TABLE IF NOT EXISTS task_occurrences (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    task_id INTEGER NOT NULL,
                    status TEXT NOT NULL DEFAULT 'SCHEDULED',
                    scheduled_start INTEGER NOT NULL DEFAULT 0,
                    scheduled_end INTEGER NOT NULL DEFAULT 0,
                    completed_at INTEGER,
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000),
                    FOREIGN KEY (task_id) REFERENCES tasks(id) ON DELETE CASCADE
                )
            """)

            // Segment 4: Finance
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS finance_accounts (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    balance_minor INTEGER NOT NULL DEFAULT 0,
                    currency TEXT NOT NULL DEFAULT 'INR'
                )
            """)

            db.execSQL("""
                CREATE TABLE IF NOT EXISTS finance_transactions (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    account_id INTEGER NOT NULL DEFAULT 1,
                    amount_minor INTEGER NOT NULL,
                    description TEXT NOT NULL,
                    type TEXT NOT NULL DEFAULT 'DEBIT',
                    category TEXT NOT NULL DEFAULT 'General',
                    payment_mode TEXT NOT NULL DEFAULT 'UPI',
                    reference_id TEXT NOT NULL DEFAULT '',
                    notes TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000),
                    actor_type TEXT NOT NULL DEFAULT 'USER'
                )
            """)

            // Segment 5: Journal & Diary
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS journal_entries (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    content TEXT NOT NULL,
                    source TEXT NOT NULL DEFAULT 'VOICE',
                    title TEXT NOT NULL DEFAULT '',
                    mood TEXT NOT NULL DEFAULT 'Reflective',
                    category TEXT NOT NULL DEFAULT 'Reflections',
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s', 'now') * 1000),
                    actor_type TEXT NOT NULL DEFAULT 'USER'
                )
            """)

            ensureSchemaIntegrity(db)
            seedBaselineProductionData(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        ensureSchemaIntegrity(db)
        if (oldVersion < 6) {
            try {
                db.execSQL("INSERT INTO journal_fts(journal_fts) VALUES('rebuild')")
            } catch (e: Exception) {
                Log.w(TAG, "Notice rebuilding journal_fts during upgrade v$oldVersion->v$newVersion: ${e.message}")
            }
        }
    }

    fun rolloverStaleHabitsIfNeeded(db: SQLiteDatabase = writableDatabase) {
        try {
            val todayStart = startOfLocalDayMillis()
            db.execSQL(
                "UPDATE wellbeing_habits SET is_done_today = 0 WHERE is_done_today = 1 AND last_completed_at > 0 AND last_completed_at < ?",
                arrayOf(todayStart.toString())
            )
        } catch (e: Exception) {
            Log.w(TAG, "Notice rolling over stale habits: ${e.message}")
        }
    }

    private fun applyFinanceAccountDelta(
        db: SQLiteDatabase,
        accountId: Long,
        txType: String?,
        amountMinor: Long,
        revert: Boolean = false
    ) {
        val delta = computeFinanceAccountDelta(txType, amountMinor, revert)
        if (delta == 0L) return
        val effectiveAccountId = if (accountId > 0L) accountId else 1L
        db.execSQL("UPDATE finance_accounts SET balance_minor = balance_minor + ? WHERE id = ?", arrayOf(delta, effectiveAccountId))
    }

    private fun countRows(db: SQLiteDatabase, table: String): Int = try {
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
    } catch (_: Exception) { 0 }

    private fun insertLiveSystemInitAudit(db: SQLiteDatabase) {
        val telemetry = com.aistudio.dexter.engine.DeviceHardwareProfile.getLiveDeviceTelemetry(context)
        val storageNote = if (telemetry.totalStorageMb > 0L) " · Storage ${telemetry.availStorageMb}/${telemetry.totalStorageMb} MB free" else ""
        val details = "${telemetry.deviceName} · ${telemetry.osAndAbi} · ${telemetry.socOrHardware} · WAL active$storageNote"
        val cv = android.content.ContentValues().apply {
            put("action", "SYSTEM_INIT")
            put("details", details)
            put("timestamp", System.currentTimeMillis())
            put("actor_type", "SYSTEM")
        }
        db.insert("audit", null, cv)
    }

    /**
     * Clean production baseline (fresh installs & resets):
     * 1. Primary Account in finance_accounts initialized to ₹0 balance.
     * 2. Three default Segment 15 system_rules guardrails.
     * 3. Single live SYSTEM_INIT audit row with real runtime device telemetry.
     */
    fun seedBaselineProductionData(db: SQLiteDatabase = writableDatabase) {
        val now = System.currentTimeMillis()
        db.execSQL("INSERT OR IGNORE INTO finance_accounts (id, name, balance_minor, currency) VALUES (1, 'Primary Account', 0, 'INR')")

        if (countRows(db, "system_rules") == 0) {
            db.execSQL("INSERT INTO system_rules (id, rule_text, enforcement_level, is_enabled, created_at) VALUES (1, 'Require manual PIN or confirmation before deleting finance records.', 'Strict', 1, $now)")
            db.execSQL("INSERT INTO system_rules (id, rule_text, enforcement_level, is_enabled, created_at) VALUES (2, 'Maximum daily notification limit: 5.', 'Strict', 1, $now)")
            db.execSQL("INSERT INTO system_rules (id, rule_text, enforcement_level, is_enabled, created_at) VALUES (3, 'Do not execute network calls when on cellular data.', 'Warn', 1, $now)")
        }

        if (countRows(db, "audit") == 0) {
            insertLiveSystemInitAudit(db)
        }
    }

    fun clearUserAndDemoData(): Boolean {
        val db = writableDatabase
        val tablesToClear = listOf(
            "task_occurrences", "tasks",
            "project_milestones", "projects",
            "goals",
            "finance_transactions", "finance_accounts",
            "journal_entries",
            "alarms",
            "schedule_blocks",
            "relationship_interactions", "relationship_people",
            "wellbeing_hydration", "wellbeing_sleep", "wellbeing_mood",
            "wellbeing_habits",
            "knowledge_documents",
            "capture_events", "intake_schedules",
            "attention_events",
            "briefing_runs",
            "audit",
            "undo_log", "voice_debug_log"
        )
        db.beginTransaction()
        return try {
            for (tbl in tablesToClear) {
                try { db.delete(tbl, null, null) } catch (_: Exception) { }
            }
            seedBaselineProductionData(db)
            for (fts in listOf("tasks_fts", "knowledge_fts", "journal_fts")) {
                try { db.execSQL("INSERT INTO $fts($fts) VALUES('rebuild')") } catch (_: Exception) { }
            }
            db.setTransactionSuccessful()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed clearing demo/user data: ${e.message}", e)
            false
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Debug-only showcase data loader invoked manually from VoiceLabActivity.
     * Never called automatically on fresh installs.
     */
    fun loadDemoData(): Boolean {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        val todayLabel = java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.getDefault()).format(java.util.Date(now))
        db.beginTransaction()
        return try {
            seedBaselineProductionData(db)
            if (countRows(db, "tasks") == 0) {
                db.execSQL("INSERT INTO tasks (title, priority, status, category, created_at) VALUES ('Review project milestones and sprint queue', 'HIGH', 'PENDING', 'Work', $now)")
                db.execSQL("INSERT INTO tasks (title, priority, status, category, created_at) VALUES ('Verify weekly expenses and savings target', 'NORMAL', 'PENDING', 'Finance', $now)")
            }
            if (countRows(db, "projects") == 0) {
                db.execSQL("INSERT INTO projects (id, name, title, description, deadline, progress_percent, task_count, status, created_at) VALUES (1, 'Offline Personal Assistant Setup', 'Offline Personal Assistant Setup', 'Local on-device voice + SQLite setup', 'Next Month', 50, 2, 'ACTIVE', $now)")
                db.execSQL("INSERT INTO project_milestones (project_id, title, is_completed, created_at) VALUES (1, 'Configure local GGUF synthesizer', 1, $now)")
                db.execSQL("INSERT INTO project_milestones (project_id, title, is_completed, created_at) VALUES (1, 'Verify voice backup restore flow', 0, $now)")
            }
            if (countRows(db, "goals") == 0) {
                db.execSQL("INSERT INTO goals (title, name, category, target_amount, current_amount, metric_unit, progress_percent, status, created_at) VALUES ('Build Emergency Savings Buffer', 'Build Emergency Savings Buffer', 'Financial', 50000.0, 15000.0, '₹', 30, 'ACTIVE', $now)")
            }
            if (countRows(db, "finance_transactions") == 0) {
                db.execSQL("UPDATE finance_accounts SET balance_minor = 1000000 WHERE id = 1")
                db.execSQL("INSERT INTO finance_transactions (account_id, amount_minor, description, type, category, payment_mode, reference_id, created_at) VALUES (1, 1200000, 'Sample Monthly Allowance', 'CREDIT', 'Income', 'Net Banking', 'DEMO-CR-1', ${now - 86400000})")
                db.execSQL("INSERT INTO finance_transactions (account_id, amount_minor, description, type, category, payment_mode, reference_id, created_at) VALUES (1, 200000, 'Sample Weekly Groceries', 'DEBIT', 'Groceries', 'UPI', 'DEMO-DR-1', $now)")
            }
            if (countRows(db, "journal_entries") == 0) {
                db.execSQL("INSERT INTO journal_entries (content, source, title, mood, category, created_at) VALUES ('Focused work block went well today with local task tracking.', 'TEXT', 'Demo Reflection Note', 'Focused', 'Reflections', $now)")
            }
            if (countRows(db, "schedule_blocks") == 0) {
                db.execSQL("INSERT INTO schedule_blocks (title, start_time, end_time, category, location, created_at) VALUES ('Morning Focus Block', '09:00 AM', '11:30 AM', 'Deep Work', 'Desk', $now)")
            }
            if (countRows(db, "relationship_people") == 0) {
                db.execSQL("INSERT INTO relationship_people (id, name, relation_type, notes, last_contacted_text, created_at) VALUES (1, 'Alex Carter', 'Colleague', 'Syncing on Q3 architecture notes.', '2 days ago', $now)")
                db.execSQL("INSERT INTO relationship_interactions (person_id, interaction_type, note, interaction_date, created_at) VALUES (1, 'Call', 'Reviewed checklist and sprint scope.', '2 days ago', $now)")
            }
            if (countRows(db, "wellbeing_hydration") == 0) {
                db.execSQL("INSERT INTO wellbeing_hydration (amount_ml, logged_at) VALUES (500, $now)")
            }
            if (countRows(db, "wellbeing_sleep") == 0) {
                db.execSQL("INSERT INTO wellbeing_sleep (bedtime, waketime, duration_text, quality_rating, quality_label, notes, logged_at) VALUES ('11:15 PM', '06:45 AM', '7h 30m', 4, 'Restful', 'Sample sleep log entry.', $now)")
            }
            if (countRows(db, "wellbeing_habits") == 0) {
                db.execSQL("INSERT INTO wellbeing_habits (name, frequency, reminder_time, streak_count, is_done_today, last_completed_at, created_at) VALUES ('Daily Reading (15 mins)', 'Daily', '09:00 PM', 5, 1, $now, $now)")
            }
            if (countRows(db, "briefing_runs") == 0) {
                db.execSQL("INSERT INTO briefing_runs (title, summary_text, date_string, tasks_count, spent_minor, weather_text, created_at) VALUES ('Morning Briefing — $todayLabel', '2 tasks open today. Sample demo dataset loaded.', '$todayLabel', 2, 200000, 'Offline (no weather)', $now)")
            }
            db.setTransactionSuccessful()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error loading demo data: ${e.message}", e)
            false
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Executes an idempotent database insertion with automatic rollback snapshot recording.
     * Enforces UNIQUE(request_id) deduplication so duplicate speech callbacks are ignored.
     */
    fun insertWithIdempotencyAndUndo(
        tableName: String,
        segmentId: Int,
        requestId: String,
        values: android.content.ContentValues
    ): Long {
        val db = writableDatabase
        db.beginTransaction()
        return try {
            if (requestId.isNotBlank()) {
                values.put("request_id", requestId)
            }
            val rowId = db.insertWithOnConflict(tableName, null, values, SQLiteDatabase.CONFLICT_IGNORE)
            if (rowId > 0 && tableName == "finance_transactions") {
                val accId = values.getAsLong("account_id") ?: 1L
                val txType = values.getAsString("type") ?: "DEBIT"
                val amtMinor = values.getAsLong("amount_minor") ?: 0L
                applyFinanceAccountDelta(db, accId, txType, amtMinor, revert = false)
            }
            if (rowId > 0 && requestId.isNotBlank()) {
                // Record undo pre-image with 5-second lifetime
                val snapshot = org.json.JSONObject()
                for (key in values.keySet()) {
                    snapshot.put(key, values.get(key))
                }
                val now = System.currentTimeMillis()
                val undoValues = android.content.ContentValues().apply {
                    put("undo_id", java.util.UUID.randomUUID().toString())
                    put("request_id", requestId)
                    put("segment_id", segmentId)
                    put("table_name", tableName)
                    put("record_id", rowId)
                    put("action_type", "INSERT")
                    put("snapshot_json", snapshot.toString())
                    put("created_at", now)
                    put("expires_at", now + UNDO_WINDOW_MS) // 2-minute undo window
                }
                db.insert("undo_log", null, undoValues)
            }
            db.setTransactionSuccessful()
            rowId
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Rolls back the most recent reversible action (or batch) within its 2-minute expiration window.
     */
    fun rollbackLastAction(): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        return try {
            val now = System.currentTimeMillis()
            val topCursor = db.rawQuery(
                "SELECT request_id, undo_id FROM undo_log WHERE expires_at >= ? ORDER BY created_at DESC, rowid DESC LIMIT 1",
                arrayOf(now.toString())
            )
            val (topReqId, topUndoId) = topCursor.use {
                if (it.moveToFirst()) (it.getString(0) ?: "") to it.getString(1) else return false
            }
            val batchCursor = if (topReqId.startsWith("undo_batch_")) {
                db.rawQuery(
                    "SELECT * FROM undo_log WHERE expires_at >= ? AND request_id = ? ORDER BY rowid DESC",
                    arrayOf(now.toString(), topReqId)
                )
            } else {
                db.rawQuery(
                    "SELECT * FROM undo_log WHERE undo_id = ? LIMIT 1",
                    arrayOf(topUndoId)
                )
            }
            var rolledBackAny = false
            batchCursor.use {
                while (it.moveToNext()) {
                    val undoId = it.getString(it.getColumnIndexOrThrow("undo_id"))
                    val tableName = it.getString(it.getColumnIndexOrThrow("table_name"))
                    val recordId = it.getLong(it.getColumnIndexOrThrow("record_id"))
                    val actionType = it.getString(it.getColumnIndexOrThrow("action_type"))

                    val snapshotJson = if (it.getColumnIndex("snapshot_json") >= 0) it.getString(it.getColumnIndexOrThrow("snapshot_json")) else "{}"
                    if (actionType == "INSERT") {
                        if (tableName == "finance_transactions") {
                            val snap = org.json.JSONObject(snapshotJson)
                            applyFinanceAccountDelta(
                                db,
                                snap.optLong("account_id", 1L),
                                snap.optString("type", "DEBIT"),
                                snap.optLong("amount_minor", 0L),
                                revert = true
                            )
                        }
                        db.delete(tableName, "id = ?", arrayOf(recordId.toString()))
                    } else if (actionType == "UPDATE") {
                        val cv = jsonSnapshotToContentValues(org.json.JSONObject(snapshotJson), excludeId = true)
                        if (cv.size() > 0) {
                            db.update(tableName, cv, "id = ?", arrayOf(recordId.toString()))
                        }
                    } else if (actionType == "DELETE") {
                        val snap = org.json.JSONObject(snapshotJson)
                        val cv = jsonSnapshotToContentValues(snap, excludeId = false)
                        if (cv.size() > 0) {
                            db.insertWithOnConflict(tableName, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                            if (tableName == "finance_transactions") {
                                applyFinanceAccountDelta(
                                    db,
                                    snap.optLong("account_id", 1L),
                                    snap.optString("type", "DEBIT"),
                                    snap.optLong("amount_minor", 0L),
                                    revert = false
                                )
                            }
                        }
                    }
                    db.delete("undo_log", "undo_id = ?", arrayOf(undoId))
                    rolledBackAny = true
                }
            }
            if (rolledBackAny) {
                db.setTransactionSuccessful()
            }
            rolledBackAny
        } finally {
            db.endTransaction()
        }
    }

    private fun jsonSnapshotToContentValues(json: org.json.JSONObject, excludeId: Boolean): android.content.ContentValues {
        val cv = android.content.ContentValues()
        val keys = json.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (excludeId && k == "id") continue
            val v = json.get(k)
            when (v) {
                org.json.JSONObject.NULL -> cv.putNull(k)
                is Boolean -> cv.put(k, if (v) 1 else 0)
                is Int -> cv.put(k, v)
                is Long -> cv.put(k, v)
                is Double -> cv.put(k, v)
                else -> cv.put(k, v.toString())
            }
        }
        return cv
    }

    fun readRowById(db: SQLiteDatabase, tableName: String, id: Long): Map<String, Any?>? {
        db.rawQuery("SELECT * FROM $tableName WHERE id = ? LIMIT 1", arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return null
            return cursorRowToMap(c)
        }
    }

    private fun cursorRowToMap(c: android.database.Cursor): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        for (i in 0 until c.columnCount) {
            val col = c.getColumnName(i)
            val v: Any? = when (c.getType(i)) {
                android.database.Cursor.FIELD_TYPE_NULL -> null
                android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                android.database.Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                android.database.Cursor.FIELD_TYPE_STRING -> c.getString(i)
                else -> c.getString(i)
            }
            map[col] = v
        }
        return map
    }

    fun recordUndoSnapshot(
        db: SQLiteDatabase,
        segmentId: Int,
        tableName: String,
        recordId: Long,
        actionType: String,
        rowMap: Map<String, Any?>,
        requestId: String = ""
    ) {
        val snapshot = org.json.JSONObject()
        for ((k, v) in rowMap) {
            snapshot.put(k, v ?: org.json.JSONObject.NULL)
        }
        val now = System.currentTimeMillis()
        val undoValues = android.content.ContentValues().apply {
            put("undo_id", java.util.UUID.randomUUID().toString())
            put("request_id", requestId.ifBlank { "undo_${now}_$recordId" })
            put("segment_id", segmentId)
            put("table_name", tableName)
            put("record_id", recordId)
            put("action_type", actionType)
            put("snapshot_json", snapshot.toString())
            put("created_at", now)
            put("expires_at", now + UNDO_WINDOW_MS)
        }
        db.insert("undo_log", null, undoValues)
    }

    /**
     * Executes an UPDATE on matching rows while recording a 2-minute undo_log pre-image.
     */
    fun updateWhereWithUndo(
        tableName: String,
        segmentId: Int,
        values: android.content.ContentValues,
        whereClause: String?,
        whereArgs: Array<String>?,
        requestId: String = ""
    ): Int {
        val db = writableDatabase
        db.beginTransaction()
        return try {
            val whereSql = if (whereClause.isNullOrBlank()) "" else " WHERE $whereClause"
            val batchKey = requestId.ifBlank { "undo_batch_${System.nanoTime()}" }
            db.rawQuery("SELECT * FROM $tableName$whereSql", whereArgs).use { c ->
                while (c.moveToNext()) {
                    val row = cursorRowToMap(c)
                    val id = (row["id"] as? Number)?.toLong() ?: continue
                    recordUndoSnapshot(db, segmentId, tableName, id, "UPDATE", row, batchKey)
                }
            }
            val rows = db.update(tableName, values, whereClause, whereArgs)
            db.setTransactionSuccessful()
            rows
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Executes a DELETE on matching rows while recording a 5-second undo_log pre-image.
     */
    fun deleteWhereWithUndo(
        tableName: String,
        segmentId: Int,
        whereClause: String?,
        whereArgs: Array<String>?,
        requestId: String = ""
    ): Int {
        val db = writableDatabase
        db.beginTransaction()
        return try {
            val whereSql = if (whereClause.isNullOrBlank()) "" else " WHERE $whereClause"
            val batchKey = requestId.ifBlank { "undo_batch_${System.nanoTime()}" }
            val deletedFinanceRows = mutableListOf<Map<String, Any?>>()
            db.rawQuery("SELECT * FROM $tableName$whereSql", whereArgs).use { c ->
                while (c.moveToNext()) {
                    val row = cursorRowToMap(c)
                    val id = (row["id"] as? Number)?.toLong() ?: continue
                    recordUndoSnapshot(db, segmentId, tableName, id, "DELETE", row, batchKey)
                    if (tableName == "finance_transactions") deletedFinanceRows.add(row)
                }
            }
            val rows = db.delete(tableName, whereClause, whereArgs)
            if (rows > 0 && tableName == "finance_transactions") {
                for (r in deletedFinanceRows) {
                    applyFinanceAccountDelta(
                        db,
                        (r["account_id"] as? Number)?.toLong() ?: 1L,
                        r["type"]?.toString(),
                        (r["amount_minor"] as? Number)?.toLong() ?: 0L,
                        revert = true
                    )
                }
            }
            db.setTransactionSuccessful()
            rows
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Generic 16-segment (and sub-table) fuzzy entity resolver.
     * 1) Strips command/modifier stop-words,
     * 2) Queries FTS5 (tasks_fts / knowledge_fts) when available,
     * 3) Falls back to case-insensitive token-overlap scoring across displayColumn & secondaryTextColumn.
     */
    fun resolveEntity(segmentId: Int, rawTarget: String, tableName: String? = null): ResolvedEntityRow? {
        val target = com.aistudio.dexter.engine.DexterCapabilityMatrix.resolveTarget(segmentId, tableName, rawTarget) ?: return null
        val tokens = extractEntityQueryTokens(rawTarget)
        if (tokens.isEmpty()) return null

        val db = readableDatabase
        val candidateRows = mutableListOf<Map<String, Any?>>()

        // 1. Try FTS5 pre-filter when configured for the target
        if (target.ftsTable != null) {
            val ftsQuery = sanitizeFtsQuery(tokens.joinToString(" "))
            if (ftsQuery.isNotBlank()) {
                try {
                    db.rawQuery(
                        "SELECT t.* FROM ${target.tableName} t JOIN ${target.ftsTable} f ON t.id = f.rowid WHERE ${target.ftsTable} MATCH ? LIMIT 25",
                        arrayOf(ftsQuery)
                    ).use { c ->
                        while (c.moveToNext()) candidateRows.add(cursorRowToMap(c))
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "FTS5 resolveEntity fallback for ${target.tableName}: ${e.message}")
                }
            }
        }

        // 2. Always include recent rows if FTS5 yielded none (handles partial typos / completed tasks / sub-tables)
        if (candidateRows.isEmpty()) {
            val whereClause = if (target.tableName == "tasks") "WHERE status != 'CANCELLED' " else ""
            db.rawQuery("SELECT * FROM ${target.tableName} ${whereClause}ORDER BY id DESC LIMIT 200", null).use { c ->
                while (c.moveToNext()) candidateRows.add(cursorRowToMap(c))
            }
        }

        var best: ResolvedEntityRow? = null
        var bestEffectiveScore = 0.0

        for (row in candidateRows) {
            val id = (row["id"] as? Number)?.toLong() ?: continue
            val disp = row[target.displayColumn]?.toString()?.takeIf { it.isNotBlank() }
                ?: target.secondaryTextColumn?.let { row[it]?.toString() }
                ?: ""
            val sec = target.secondaryTextColumn?.let { row[it]?.toString() } ?: ""
            val rawScore = scoreEntityCandidate(rawTarget, disp, sec)
            if (rawScore < 0.45) continue

            val isActive = when (target.statusColumn) {
                "status" -> row["status"]?.toString()?.uppercase() in setOf("PENDING", "ACTIVE", "IN_PROGRESS", "UNPROCESSED")
                "is_enabled" -> (row["is_enabled"] as? Number)?.toInt() == 1
                "is_done_today" -> (row["is_done_today"] as? Number)?.toInt() == 0
                "is_acknowledged" -> (row["is_acknowledged"] as? Number)?.toInt() == 0
                "is_completed" -> (row["is_completed"] as? Number)?.toInt() == 0
                else -> false
            }
            val effectiveScore = rawScore + if (isActive) 0.02 else 0.0
            if (effectiveScore > bestEffectiveScore) {
                bestEffectiveScore = effectiveScore
                best = ResolvedEntityRow(segmentId, target.tableName, id, disp, rawScore, row)
            }
        }
        return best
    }

    fun countSegment(segmentId: Int, filterStatus: String? = null, tableName: String? = null): Int {
        val target = com.aistudio.dexter.engine.DexterCapabilityMatrix.resolveTarget(segmentId, tableName) ?: return 0
        if (segmentId == 10) rolloverStaleHabitsIfNeeded()
        val db = readableDatabase
        val filterUpper = filterStatus?.trim()?.uppercase()
        val whereClause = when {
            filterUpper in setOf("PENDING", "ACTIVE", "OPEN", "UNPROCESSED", "ENABLED") && target.defaultPendingFilter != null ->
                "WHERE ${target.defaultPendingFilter}"
            filterUpper in setOf("COMPLETED", "DONE", "FINISHED", "PROCESSED", "DISABLED") && target.defaultCompletedFilter != null ->
                "WHERE ${target.defaultCompletedFilter}"
            filterUpper == "ALL" || filterUpper.isNullOrBlank() ->
                if (target.tableName == "tasks") "WHERE status != 'CANCELLED'" else ""
            else -> ""
        }
        return try {
            db.rawQuery("SELECT COUNT(*) FROM ${target.tableName} $whereClause", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        } catch (e: Exception) {
            Log.w(TAG, "countSegment notice for ${target.tableName}: ${e.message}")
            0
        }
    }

    fun listSegment(segmentId: Int, filterStatus: String? = null, searchQuery: String? = null, limit: Int = 10, tableName: String? = null): List<Map<String, Any?>> {
        val target = com.aistudio.dexter.engine.DexterCapabilityMatrix.resolveTarget(segmentId, tableName, searchQuery) ?: return emptyList()
        if (segmentId == 10) rolloverStaleHabitsIfNeeded()
        val db = readableDatabase
        if (!searchQuery.isNullOrBlank()) {
            val tokens = extractEntityQueryTokens(searchQuery)
            val hits = mutableListOf<Pair<Double, Map<String, Any?>>>()
            if (target.ftsTable != null && tokens.isNotEmpty()) {
                val ftsQuery = sanitizeFtsQuery(tokens.joinToString(" "))
                if (ftsQuery.isNotBlank()) {
                    try {
                        db.rawQuery(
                            "SELECT t.* FROM ${target.tableName} t JOIN ${target.ftsTable} f ON t.id = f.rowid WHERE ${target.ftsTable} MATCH ? LIMIT ?",
                            arrayOf(ftsQuery, (limit * 3).coerceAtLeast(15).toString())
                        ).use { c ->
                            while (c.moveToNext()) {
                                val row = cursorRowToMap(c)
                                val disp = row[target.displayColumn]?.toString().orEmpty()
                                val sec = target.secondaryTextColumn?.let { row[it]?.toString() }.orEmpty()
                                val score = scoreEntityCandidate(searchQuery, disp, sec).coerceAtLeast(0.55)
                                hits.add(score to row)
                            }
                        }
                    } catch (_: Exception) { }
                }
            }
            if (hits.isEmpty()) {
                val whereClause = if (target.tableName == "tasks") "WHERE status != 'CANCELLED' " else ""
                db.rawQuery("SELECT * FROM ${target.tableName} ${whereClause}ORDER BY id DESC LIMIT 200", null).use { c ->
                    while (c.moveToNext()) {
                        val row = cursorRowToMap(c)
                        val disp = row[target.displayColumn]?.toString()?.takeIf { it.isNotBlank() }
                            ?: target.secondaryTextColumn?.let { row[it]?.toString() }
                            ?: ""
                        val sec = target.secondaryTextColumn?.let { row[it]?.toString() } ?: ""
                        val score = scoreEntityCandidate(searchQuery, disp, sec)
                        if (score >= 0.45) hits.add(score to row)
                    }
                }
            }
            return hits.sortedByDescending { it.first }.take(limit).map { it.second }
        }
        val filterUpper = filterStatus?.trim()?.uppercase()
        val whereClause = when {
            filterUpper in setOf("PENDING", "ACTIVE", "OPEN", "UNPROCESSED", "ENABLED") && target.defaultPendingFilter != null ->
                "WHERE ${target.defaultPendingFilter}"
            filterUpper in setOf("COMPLETED", "DONE", "FINISHED", "PROCESSED", "DISABLED") && target.defaultCompletedFilter != null ->
                "WHERE ${target.defaultCompletedFilter}"
            target.tableName == "tasks" -> "WHERE status != 'CANCELLED'"
            else -> ""
        }
        val out = mutableListOf<Map<String, Any?>>()
        try {
            db.rawQuery("SELECT * FROM ${target.tableName} $whereClause ORDER BY id DESC LIMIT ?", arrayOf(limit.toString())).use { c ->
                while (c.moveToNext()) out.add(cursorRowToMap(c))
            }
        } catch (e: Exception) {
            Log.w(TAG, "listSegment notice for ${target.tableName}: ${e.message}")
        }
        return out
    }

    fun createSegmentRecord(segmentId: Int, fields: Map<String, Any?>, requestId: String = "", tableName: String? = null): Long {
        val effectiveTable = tableName ?: when {
            segmentId == 9 && (fields.containsKey("amount_ml") || fields.containsKey("amountMl")) -> "wellbeing_hydration"
            segmentId == 9 && (fields.containsKey("bedtime") || fields.containsKey("waketime")) -> "wellbeing_sleep"
            segmentId == 2 && (fields.containsKey("project_id") || fields.containsKey("projectId")) -> "project_milestones"
            else -> null
        }
        val target = com.aistudio.dexter.engine.DexterCapabilityMatrix.resolveTarget(segmentId, effectiveTable) ?: return -1L
        val cv = android.content.ContentValues()
        for ((k, v) in fields) {
            val norm = com.aistudio.dexter.engine.DexterCapabilityMatrix.normalizeFieldValue(segmentId, k, v, target.tableName)
            val col = norm?.first ?: k
            val value = norm?.second ?: v ?: continue
            putContentValue(cv, col, value)
        }
        // Sync dual-title/name columns present on projects & goals
        if (target.tableName == "projects") {
            cv.getAsString("name")?.let { if (!cv.containsKey("title")) cv.put("title", it) }
        } else if (target.tableName == "goals") {
            cv.getAsString("title")?.let { if (!cv.containsKey("name")) cv.put("name", it) }
        }
        val now = System.currentTimeMillis()
        when (target.tableName) {
            "wellbeing_mood", "wellbeing_sleep", "wellbeing_hydration" -> if (!cv.containsKey("logged_at")) cv.put("logged_at", now)
            "audit" -> if (!cv.containsKey("timestamp")) cv.put("timestamp", now)
            else -> if (!cv.containsKey("created_at")) cv.put("created_at", now)
        }
        return insertWithIdempotencyAndUndo(target.tableName, segmentId, requestId, cv)
    }

    fun updateSegmentRecord(
        segmentId: Int,
        rawTarget: String,
        updates: Map<String, Any?>,
        requestId: String = "",
        tableName: String? = null
    ): Pair<ResolvedEntityRow?, Int> {
        val target = com.aistudio.dexter.engine.DexterCapabilityMatrix.resolveTarget(segmentId, tableName, rawTarget) ?: return null to 0
        val resolved = resolveEntity(segmentId, rawTarget, target.tableName) ?: return null to 0

        val cv = android.content.ContentValues()
        for ((k, v) in updates) {
            val norm = com.aistudio.dexter.engine.DexterCapabilityMatrix.normalizeFieldValue(segmentId, k, v, resolved.tableName)
            val col = norm?.first ?: k
            val value = norm?.second ?: v ?: continue
            putContentValue(cv, col, value)
        }
        if (resolved.tableName == "projects" && cv.containsKey("name")) cv.put("title", cv.getAsString("name"))
        if (resolved.tableName == "goals" && cv.containsKey("title")) cv.put("name", cv.getAsString("title"))
        if (resolved.tableName == "wellbeing_habits" && (cv.getAsInteger("is_done_today") == 1)) {
            cv.put("last_completed_at", System.currentTimeMillis())
        }
        if (cv.size() == 0) return resolved to 0

        val db = writableDatabase
        db.beginTransaction()
        return try {
            val preImage = readRowById(db, resolved.tableName, resolved.recordId) ?: resolved.rowData
            recordUndoSnapshot(db, segmentId, resolved.tableName, resolved.recordId, "UPDATE", preImage, requestId)
            val rows = db.update(resolved.tableName, cv, "id = ?", arrayOf(resolved.recordId.toString()))
            if (rows > 0 && resolved.tableName == "tasks" && cv.containsKey("status")) {
                val st = cv.getAsString("status")
                val occCv = android.content.ContentValues().apply {
                    put("status", if (st == "PENDING") "SCHEDULED" else st)
                    if (st == "COMPLETED") put("completed_at", System.currentTimeMillis())
                }
                db.update("task_occurrences", occCv, "task_id = ?", arrayOf(resolved.recordId.toString()))
            }
            db.setTransactionSuccessful()
            resolved to rows
        } finally {
            db.endTransaction()
        }
    }

    fun deleteSegmentRecord(segmentId: Int, rawTarget: String, requestId: String = "", tableName: String? = null): ResolvedEntityRow? {
        val target = com.aistudio.dexter.engine.DexterCapabilityMatrix.resolveTarget(segmentId, tableName, rawTarget) ?: return null
        val resolved = resolveEntity(segmentId, rawTarget, target.tableName) ?: return null
        val db = writableDatabase
        db.beginTransaction()
        return try {
            val preImage = readRowById(db, resolved.tableName, resolved.recordId) ?: resolved.rowData
            recordUndoSnapshot(db, segmentId, resolved.tableName, resolved.recordId, "DELETE", preImage, requestId)
            if (resolved.tableName == "tasks") {
                db.delete("task_occurrences", "task_id = ?", arrayOf(resolved.recordId.toString()))
            }
            val rows = db.delete(resolved.tableName, "id = ?", arrayOf(resolved.recordId.toString()))
            if (rows > 0 && resolved.tableName == "finance_transactions") {
                applyFinanceAccountDelta(
                    db,
                    (preImage["account_id"] as? Number)?.toLong() ?: 1L,
                    preImage["type"]?.toString(),
                    (preImage["amount_minor"] as? Number)?.toLong() ?: 0L,
                    revert = true
                )
            }
            db.setTransactionSuccessful()
            if (rows > 0) resolved else null
        } finally {
            db.endTransaction()
        }
    }

    private fun putContentValue(cv: android.content.ContentValues, key: String, value: Any) {
        when (value) {
            is String -> cv.put(key, value)
            is Int -> cv.put(key, value)
            is Long -> cv.put(key, value)
            is Float -> cv.put(key, value)
            is Double -> cv.put(key, value)
            is Boolean -> cv.put(key, if (value) 1 else 0)
            else -> cv.put(key, value.toString())
        }
    }

    fun insertVoiceDebugTrace(trace: com.aistudio.dexter.engine.VoiceExecutionTrace) {
        try {
            val db = writableDatabase
            val slotsJson = org.json.JSONObject(trace.extractedSlots).toString()
            val cv = android.content.ContentValues().apply {
                put("raw_transcript", trace.rawTranscript)
                put("normalized_text", trace.normalizedText)
                put("tier_used", trace.tierUsed)
                put("matched_rule_or_model", trace.matchedRuleOrModel)
                put("extracted_slots", slotsJson)
                put("validator_status", trace.validatorStatus)
                put("final_intent", trace.finalIntent)
                put("success", if (trace.success) 1 else 0)
                put("summary_text", trace.summaryText)
                put("latency_ms", trace.latencyMs)
                put("is_flagged", if (trace.isFlagged) 1 else 0)
                put("timestamp_ms", trace.timestampMs)
                put("tier_history", trace.tierHistory.joinToString(" | "))
            }
            db.insert("voice_debug_log", null, cv)
            db.execSQL("DELETE FROM voice_debug_log WHERE id NOT IN (SELECT id FROM voice_debug_log ORDER BY id DESC LIMIT 100)")
        } catch (e: Throwable) {
            Log.w(TAG, "Notice logging voice_debug_log: ${e.message}")
        }
    }

    fun flagLatestVoiceDebugTrace() {
        try {
            writableDatabase.execSQL(
                "UPDATE voice_debug_log SET is_flagged = 1 WHERE id = (SELECT MAX(id) FROM voice_debug_log)"
            )
        } catch (e: Throwable) {
            Log.w(TAG, "Notice flagging voice_debug_log: ${e.message}")
        }
    }
}
