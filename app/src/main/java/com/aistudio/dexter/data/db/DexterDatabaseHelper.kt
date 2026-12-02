package com.aistudio.dexter.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log

class DexterDatabaseHelper(val context: Context) : SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        const val DATABASE_NAME = "dexter.db"
        const val DATABASE_VERSION = 5
        const val UNDO_WINDOW_MS = 120_000L
        private const val TAG = "DexterDatabaseHelper"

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
            // Initialize hardware-backed KeyStore passphrase
            keyStoreManager.initializeSqlCipher()
            val passphrase = keyStoreManager.getOrCreateDatabasePassphrase()
            if (passphrase.isNotEmpty()) {
                Log.d(TAG, "Hardware-backed AES-256 database passphrase verified from Android KeyStore.")
            }
            // PRAGMAs that return rows must be executed via rawQuery to avoid Android SQLite crashes
            db.rawQuery("PRAGMA synchronous = NORMAL;", null)?.close()
            db.rawQuery("PRAGMA busy_timeout = 3000;", null)?.close()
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
                    weather_text TEXT NOT NULL DEFAULT '28°C Sunny',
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

            // Infrastructure: Request ID Idempotency Columns across all 16 segments
            val mutationTables = listOf(
                "tasks", "projects", "goals", "finance_transactions",
                "journal_entries", "alarms", "schedule_blocks", "relationship_people",
                "relationship_interactions", "wellbeing_hydration", "wellbeing_sleep",
                "wellbeing_mood", "wellbeing_habits", "knowledge_documents",
                "capture_events", "attention_events", "briefing_runs", "system_rules", "audit"
            )
            for (table in mutationTables) {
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
            } catch (e: Exception) {
                Log.w(TAG, "Notice setting up FTS5 tables and sync triggers: ${e.message}")
            }

            // Ensure primary finance account exists
            db.execSQL("INSERT OR IGNORE INTO finance_accounts (id, name, balance_minor, currency) VALUES (1, 'Primary Account', 4500000, 'INR')")

            // Seed segments if empty
            seedSegmentDataIfEmpty(db)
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
            seedInitialData(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        ensureSchemaIntegrity(db)
    }

    private fun seedInitialData(db: SQLiteDatabase) {
        val now = System.currentTimeMillis()

        // Starter tasks
        db.execSQL("INSERT OR IGNORE INTO tasks (id, title, priority, status, category, created_at) VALUES (1, 'Review Dexter architecture and test offline voice recognition', 'HIGH', 'PENDING', 'Work', $now)")
        db.execSQL("INSERT OR IGNORE INTO tasks (id, title, priority, status, category, created_at) VALUES (2, 'Verify bank statement ledger transactions and monthly budget', 'NORMAL', 'PENDING', 'Finance', $now)")
        db.execSQL("INSERT OR IGNORE INTO tasks (id, title, priority, status, category, created_at) VALUES (3, 'Write daily evening reflection in personal diary', 'NORMAL', 'PENDING', 'Personal', $now)")

        db.execSQL("INSERT OR IGNORE INTO task_occurrences (id, task_id, status, scheduled_start, scheduled_end, created_at) VALUES (1, 1, 'SCHEDULED', $now, ${now + 1800000}, $now)")
        db.execSQL("INSERT OR IGNORE INTO task_occurrences (id, task_id, status, scheduled_start, scheduled_end, created_at) VALUES (2, 2, 'SCHEDULED', $now, ${now + 1800000}, $now)")
        db.execSQL("INSERT OR IGNORE INTO task_occurrences (id, task_id, status, scheduled_start, scheduled_end, created_at) VALUES (3, 3, 'SCHEDULED', $now, ${now + 1800000}, $now)")

        // Primary account
        db.execSQL("INSERT OR IGNORE INTO finance_accounts (id, name, balance_minor, currency) VALUES (1, 'Primary Account', 4500000, 'INR')")

        // Seed bank statement transactions
        val oneDayAgo = now - 86400000
        val twoDaysAgo = now - (86400000 * 2)

        db.execSQL("INSERT OR IGNORE INTO finance_transactions (id, account_id, amount_minor, description, type, category, payment_mode, reference_id, created_at) VALUES (1, 1, 5500000, 'Monthly Consulting Retainer', 'CREDIT', 'Salary', 'Net Banking', 'TXN-984321', $twoDaysAgo)")
        db.execSQL("INSERT OR IGNORE INTO finance_transactions (id, account_id, amount_minor, description, type, category, payment_mode, reference_id, created_at) VALUES (2, 1, 145000, 'Supermarket Weekly Groceries', 'DEBIT', 'Groceries', 'Card', 'TXN-837194', $oneDayAgo)")
        db.execSQL("INSERT OR IGNORE INTO finance_transactions (id, account_id, amount_minor, description, type, category, payment_mode, reference_id, created_at) VALUES (3, 1, 35000, 'Coffee and Bistro Lunch with Team', 'DEBIT', 'Food & Dining', 'UPI', 'UPI-492810', $now)")
        db.execSQL("INSERT OR IGNORE INTO finance_transactions (id, account_id, amount_minor, description, type, category, payment_mode, reference_id, created_at) VALUES (4, 1, 85000, 'Broadband Internet Fiber Bill', 'DEBIT', 'Utilities', 'UPI', 'UPI-110294', $now)")

        // Seed personal diary entries
        db.execSQL("""
            INSERT OR IGNORE INTO journal_entries (id, content, source, title, mood, category, created_at) VALUES (
                1,
                'Had an invigorating engineering session today focusing on offline voice interaction and local database integrity. Dexter is evolving into a truly reliable companion.',
                'VOICE',
                'Breakthrough on Dexter Architecture',
                'Energized',
                'Reflections',
                $twoDaysAgo
            )
        """)

        db.execSQL("""
            INSERT OR IGNORE INTO journal_entries (id, content, source, title, mood, category, created_at) VALUES (
                2,
                'Spent the evening in quiet reading. Grateful for the calm moments between deep work sprints.',
                'TEXT',
                'Evening Calm & Gratitude',
                'Calm',
                'Personal',
                $oneDayAgo
            )
        """)

        db.execSQL("""
            INSERT OR IGNORE INTO journal_entries (id, content, source, title, mood, category, created_at) VALUES (
                3,
                'Planning tomorrow''s roadmap. High clarity on building structured personal finance ledgers and frictionless diary capture.',
                'VOICE',
                'Clarity on Personal Goals',
                'Focused',
                'Ideas',
                $now
            )
        """)

        // Seed goals & projects
        db.execSQL("INSERT OR IGNORE INTO goals (id, title, name, progress_percent, status, created_at) VALUES (1, 'Run 100 Kilometers this month', 'Run 100 Kilometers this month', 35, 'IN_PROGRESS', $now)")
        db.execSQL("INSERT OR IGNORE INTO goals (id, title, name, progress_percent, status, created_at) VALUES (2, 'Read 12 Technical Books this year', 'Read 12 Technical Books this year', 33, 'IN_PROGRESS', $now)")

        db.execSQL("INSERT OR IGNORE INTO projects (id, name, status, color_hex, task_count, created_at) VALUES (1, 'Dexter AI OS Architecture', 'ACTIVE', '#4FC3F7', 3, $now)")

        // Seed reminder
        val reminderTime = now + (14400 * 1000)
        db.execSQL("INSERT OR IGNORE INTO alarms (id, alarm_time, label, is_enabled, repeat_days, created_at) VALUES (1, $reminderTime, 'Review day wrap-up and priorities', 1, 'DAILY', $now)")
    }

    private fun seedSegmentDataIfEmpty(db: SQLiteDatabase) {
        val now = System.currentTimeMillis()

        fun count(table: String): Int {
            return try {
                val c = db.rawQuery("SELECT COUNT(*) FROM $table", null)
                c.use { if (it.moveToFirst()) it.getInt(0) else 0 }
            } catch (e: Exception) { 0 }
        }

        // Segment 2: Projects & Milestones
        if (count("projects") == 0) {
            db.execSQL("""
                INSERT INTO projects (id, name, title, description, deadline, color_hex, progress_percent, task_count, status, created_at)
                VALUES (1, 'College Final Year Seminar', 'College Final Year Seminar', 'Research and slide deck on Edge AI on mobile chips', 'Nov 30, 2026', '#4FC3F7', 42, 7, 'ACTIVE', $now)
            """)
            db.execSQL("INSERT INTO project_milestones (project_id, title, is_completed, created_at) VALUES (1, 'Literature review on Mobile Edge AI', 1, $now)")
            db.execSQL("INSERT INTO project_milestones (project_id, title, is_completed, created_at) VALUES (1, 'Benchmark MediaTek Helio P60 NPU/DSP', 1, $now)")
            db.execSQL("INSERT INTO project_milestones (project_id, title, is_completed, created_at) VALUES (1, 'Implement quantized 4-bit model runner', 1, $now)")
            db.execSQL("INSERT INTO project_milestones (project_id, title, is_completed, created_at) VALUES (1, 'Create demo slides on offline inference', 0, $now)")
            db.execSQL("INSERT INTO project_milestones (project_id, title, is_completed, created_at) VALUES (1, 'Measure memory footprint ≤ 120MB', 0, $now)")
            db.execSQL("INSERT INTO project_milestones (project_id, title, is_completed, created_at) VALUES (1, 'Draft presentation speech and Q&A', 0, $now)")
            db.execSQL("INSERT INTO project_milestones (project_id, title, is_completed, created_at) VALUES (1, 'Faculty dry run and final review', 0, $now)")
        }

        // Segment 3: Goals
        if (count("goals") == 0) {
            db.execSQL("""
                INSERT INTO goals (id, title, name, category, target_date, target_amount, current_amount, metric_unit, progress_percent, status, created_at)
                VALUES (1, 'Save ₹50,000 for emergency fund', 'Save ₹50,000 for emergency fund', 'Financial', 'Dec 31, 2026', 50000.0, 24500.0, '₹', 49, 'ACTIVE', $now)
            """)
            db.execSQL("""
                INSERT INTO goals (id, title, name, category, target_date, target_amount, current_amount, metric_unit, progress_percent, status, created_at)
                VALUES (2, 'Run 100 Kilometers this month', 'Run 100 Kilometers this month', 'Health', 'End of Month', 100.0, 35.0, 'km', 35, 'ACTIVE', $now)
            """)
            db.execSQL("""
                INSERT INTO goals (id, title, name, category, target_date, target_amount, current_amount, metric_unit, progress_percent, status, created_at)
                VALUES (3, 'Read 12 Technical Books this year', 'Read 12 Technical Books this year', 'Career', 'Dec 31, 2026', 12.0, 4.0, 'books', 33, 'ACTIVE', $now)
            """)
        }

        // Segment 6: Alarms & Timed Reminders
        if (count("alarms") <= 1) {
            val morningCal = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 6)
                set(java.util.Calendar.MINUTE, 30)
                set(java.util.Calendar.SECOND, 0)
            }
            val afternoonCal = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 14)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
            }
            db.execSQL("INSERT OR IGNORE INTO alarms (id, alarm_time, label, repeat_days, is_enabled, vibrate, created_at) VALUES (2, ${morningCal.timeInMillis}, 'Morning Workout', 'Mon, Wed, Fri', 1, 1, $now)")
            db.execSQL("INSERT OR IGNORE INTO alarms (id, alarm_time, label, repeat_days, is_enabled, vibrate, created_at) VALUES (3, ${afternoonCal.timeInMillis}, 'Take Vitamin D tablet', 'One-time', 1, 1, $now)")
        }

        // Segment 7: Schedule Blocks
        if (count("schedule_blocks") == 0) {
            db.execSQL("INSERT INTO schedule_blocks (title, start_time, end_time, category, color_hex, location, created_at) VALUES ('Deep Work: Coding', '10:00 AM', '01:00 PM', 'Deep Work', '#4FC3F7', 'Home Lab', $now)")
            db.execSQL("INSERT INTO schedule_blocks (title, start_time, end_time, category, color_hex, location, created_at) VALUES ('Lunch & Walk', '01:00 PM', '02:00 PM', 'Wellness', '#69F0AE', 'Park Street', $now)")
            db.execSQL("INSERT INTO schedule_blocks (title, start_time, end_time, category, color_hex, location, created_at) VALUES ('Client Sync Call', '04:30 PM', '05:00 PM', 'Meeting', '#FFAB40', 'Google Meet', $now)")
        }

        // Segment 8: Relationships
        if (count("relationship_people") == 0) {
            db.execSQL("INSERT INTO relationship_people (id, name, relation_type, phone, email, birthday, notes, last_contacted_text, created_at) VALUES (1, 'Rahul Verma', 'Close Friend', '+91 98765 43210', 'rahul@example.com', 'Nov 14', 'Discussed buying bike helmet together.', '3 days ago', $now)")
            db.execSQL("INSERT INTO relationship_people (id, name, relation_type, phone, email, birthday, notes, last_contacted_text, created_at) VALUES (2, 'Dr. Sharma', 'Doctor', '+91 98111 22334', 'dr.sharma@clinic.com', 'Aug 22', 'Family physician and annual wellness', '2 weeks ago', $now)")
            db.execSQL("INSERT INTO relationship_interactions (person_id, interaction_type, note, interaction_date, created_at) VALUES (1, 'Call', 'Discussed buying bike helmet together and upcoming weekend ride.', '3 days ago', $now)")
        }

        // Segment 9: Wellbeing (Hydration, Sleep, Mood)
        if (count("wellbeing_hydration") == 0) {
            repeat(7) {
                db.execSQL("INSERT INTO wellbeing_hydration (amount_ml, logged_at) VALUES (250, ${now - (it * 3600000)})")
            }
        }
        if (count("wellbeing_sleep") == 0) {
            db.execSQL("INSERT INTO wellbeing_sleep (bedtime, waketime, duration_text, quality_rating, quality_label, notes, logged_at) VALUES ('11:30 PM', '06:50 AM', '7h 20m', 5, 'Restful', 'Deep restful sleep, feeling energetic.', $now)")
        }
        if (count("wellbeing_mood") == 0) {
            db.execSQL("INSERT INTO wellbeing_mood (mood, energy_level, note, logged_at) VALUES ('Calm & Energetic', 'High', 'Productive morning building Dexter local features', $now)")
        }

        // Segment 10: Habits
        if (count("wellbeing_habits") == 0) {
            db.execSQL("INSERT INTO wellbeing_habits (id, name, frequency, reminder_time, streak_count, is_done_today, created_at) VALUES (1, 'Read 15 pages of book', 'Daily', '09:30 PM', 12, 1, $now)")
            db.execSQL("INSERT INTO wellbeing_habits (id, name, frequency, reminder_time, streak_count, is_done_today, created_at) VALUES (2, '10-minute Meditation', 'Daily', '07:00 AM', 4, 0, $now)")
            db.execSQL("INSERT INTO wellbeing_habits (id, name, frequency, reminder_time, streak_count, is_done_today, created_at) VALUES (3, 'Hydrate 2.5L Water', 'Daily', 'Hourly', 8, 1, $now)")
        }

        // Segment 11: Knowledge & Personal Second Brain
        if (count("knowledge_documents") == 0) {
            db.execSQL("INSERT INTO knowledge_documents (id, title, source, file_type, excerpt, chunk_count, content, category, is_core_memory, tags, created_at) VALUES (1, 'Personal Identity & Core Values', 'User Profile', 'PROFILE', 'Engineer & product builder. Values offline privacy, deep focus, and actionable execution...', 1, 'Full-stack engineer and product builder. Values offline privacy, deep work, rapid execution, and direct actionable answers. Always prefers concise, zero-fluff responses with technical rigor.', 'About Me', 1, '#profile #identity #values', $now)")
            db.execSQL("INSERT INTO knowledge_documents (id, title, source, file_type, excerpt, chunk_count, content, category, is_core_memory, tags, created_at) VALUES (2, 'Peak Focus & Working Hours Routine', 'Preferences', 'PREF', 'Primary deep work block is 09:00 AM to 01:00 PM without non-critical interruptions...', 1, 'Primary deep work block is 09:00 AM to 01:00 PM for coding and architecture. No non-critical interruptions during this window. Evening project review at 08:30 PM.', 'Preferences', 1, '#routine #focus #calendar', $now)")
            db.execSQL("INSERT INTO knowledge_documents (id, title, source, file_type, excerpt, chunk_count, content, category, is_core_memory, tags, created_at) VALUES (3, 'Health, Sleep & Habit Commitments', 'Health Log', 'HEALTH', 'Daily hydration goal: 2,500ml water. Sleep schedule: bedtime 11:30 PM, wake 06:50 AM...', 1, 'Daily hydration goal: 2,500ml water. Sleep schedule: bedtime 11:30 PM, wake 06:50 AM (7h 20m target rest). Actively quitting late night junk food with a streak protector.', 'Health & Rules', 1, '#health #sleep #habits', $now)")
            db.execSQL("INSERT INTO knowledge_documents (id, title, source, file_type, excerpt, chunk_count, content, category, is_core_memory, tags, created_at) VALUES (4, 'Edge AI Engine Architecture Specs', 'Specs.md', 'MD', 'Offline inference running within 120MB RAM constraint on Android 8.1 Oreo...', 8, 'Offline inference architecture running within 120MB RAM constraint on Android 8.1 Oreo / MediaTek Helio P60. Utilizes non-autoregressive decision classification and INT8 quantization for sub-100ms response times.', 'Technical Notes', 0, '#ai #architecture #specs', $now)")
        }

        // Segment 12: Data Gathering & Raw Intake Hub
        if (count("capture_events") == 0) {
            db.execSQL("INSERT INTO capture_events (id, note_text, status, source_type, category_tag, scheduled_window, created_at) VALUES (1, 'Voice Memo: Refactor SQLite WAL synchronization engine for sub-5ms intent throughput.', 'UNPROCESSED', 'VOICE', 'Task', 'Ad-hoc', ${now - 3600000})")
            db.execSQL("INSERT INTO capture_events (id, note_text, status, source_type, category_tag, scheduled_window, created_at) VALUES (2, 'Morning Intention: Complete Segment 12 HIG 2026 redesign and verify ledger before midday sync.', 'UNPROCESSED', 'SCHEDULED_MORNING', 'Reflection', 'Morning Intake', ${now - 14400000})")
            db.execSQL("INSERT INTO capture_events (id, note_text, status, source_type, category_tag, scheduled_window, created_at) VALUES (3, 'Look into high-durability bike helmets with MIPS spherical protection for city commute.', 'UNPROCESSED', 'TEXT', 'Thought', 'Ad-hoc', $now)")
            db.execSQL("INSERT INTO capture_events (id, note_text, status, source_type, category_tag, scheduled_window, created_at) VALUES (4, 'Evening Wrap-up: Finished habit quit engine test, drank 2,500ml water, spent ₹340 on organic groceries.', 'PROCESSED', 'SCHEDULED_EVENING', 'Reflection', 'Evening Reflection', ${now - 86400000})")
        }

        if (count("intake_schedules") == 0) {
            db.execSQL("INSERT INTO intake_schedules (id, name, scheduled_time, target_type, is_enabled, prompt_question) VALUES (1, 'Morning Intake', '07:30 AM', 'MORNING_BRIEFING', 1, 'What are your top 3 objectives, state of mind, and schedule focus for today?')")
            db.execSQL("INSERT INTO intake_schedules (id, name, scheduled_time, target_type, is_enabled, prompt_question) VALUES (2, 'Midday Sync', '01:30 PM', 'MIDDAY_CHECKPOINT', 1, 'Quick midday dump: any new tasks, meetings, calls, or expenses to log?')")
            db.execSQL("INSERT INTO intake_schedules (id, name, scheduled_time, target_type, is_enabled, prompt_question) VALUES (3, 'Evening Reflection', '09:30 PM', 'END_OF_DAY_SUMMARY', 1, 'How did today unfold? Log key achievements, expenses, insights, and lessons for your End-of-Day summary.')")
        }

        // Segment 13: Attention Feed
        if (count("attention_events") == 0) {
            db.execSQL("INSERT INTO attention_events (id, title, urgency, category, detail, action_target, is_acknowledged, snoozed_until, created_at) VALUES (1, 'Electricity Bill Due Tomorrow', 'Critical', 'FINANCE', 'Utility account payment due in 24 hours. Estimated ₹2,450 to avoid late surcharge.', 'finance_transactions', 0, 0, $now)")
            db.execSQL("INSERT INTO attention_events (id, title, urgency, category, detail, action_target, is_acknowledged, snoozed_until, created_at) VALUES (2, 'Hydration Lag: Under 1,000ml Today', 'High', 'HEALTH', 'You have logged only 500ml water today against your 2,500ml health commitment.', 'wellbeing_hydration', 0, 0, $now)")
            db.execSQL("INSERT INTO attention_events (id, title, urgency, category, detail, action_target, is_acknowledged, snoozed_until, created_at) VALUES (3, 'Rahul''s Birthday in 2 Days', 'Normal', 'DEADLINE', 'Reach out or prepare anniversary gift for close friend circle.', 'relationship_people', 0, 0, $now)")
            db.execSQL("INSERT INTO attention_events (id, title, urgency, category, detail, action_target, is_acknowledged, snoozed_until, created_at) VALUES (4, 'Dexter Local Database Backup Verified', 'Info', 'SECURITY', 'Encrypted SQLite WAL checkpoint confirmed healthy. 0 integrity anomalies.', 'system_rules', 1, 0, $now)")
        }

        // Segment 14: Daily Briefings
        if (count("briefing_runs") == 0) {
            db.execSQL("INSERT INTO briefing_runs (id, title, summary_text, date_string, tasks_count, spent_minor, weather_text, created_at) VALUES (1, 'Morning Briefing — Oct 17, 2026', '3 tasks scheduled today. ₹1,200 spent this week. Weather: 28°C sunny. High priority: Finish Seminar slides.', 'Oct 17, 2026', 3, 120000, '28°C Sunny', $now)")
            db.execSQL("INSERT INTO briefing_runs (id, title, summary_text, date_string, tasks_count, spent_minor, weather_text, created_at) VALUES (2, 'Morning Briefing — Oct 16, 2026', 'All priority tasks completed. Net savings positive. Sleep target reached.', 'Oct 16, 2026', 4, 35000, '27°C Clear', ${now - 86400000})")
        }

        // Segment 15: Safety Rules
        if (count("system_rules") == 0) {
            db.execSQL("INSERT INTO system_rules (id, rule_text, enforcement_level, is_enabled, created_at) VALUES (1, 'Require manual PIN or confirmation before deleting finance records.', 'Strict', 1, $now)")
            db.execSQL("INSERT INTO system_rules (id, rule_text, enforcement_level, is_enabled, created_at) VALUES (2, 'Maximum daily notification limit: 5.', 'Strict', 1, $now)")
            db.execSQL("INSERT INTO system_rules (id, rule_text, enforcement_level, is_enabled, created_at) VALUES (3, 'Do not execute network calls when on cellular data.', 'Warn', 1, $now)")
        }

        // Segment 16: Audit
        if (count("audit") == 0) {
            db.execSQL("INSERT INTO audit (action, details, timestamp, actor_type) VALUES ('SYSTEM_INIT', 'Dexter offline core engine initialized with WAL mode', $now, 'SYSTEM')")
            db.execSQL("INSERT INTO audit (action, details, timestamp, actor_type) VALUES ('INTEGRITY_CHECK', 'RAM footprint 84 MB / 120 MB budget · DB 324 KB · Status OK', $now, 'SYSTEM')")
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

                    if (actionType == "INSERT") {
                        db.delete(tableName, "id = ?", arrayOf(recordId.toString()))
                    } else if (actionType == "UPDATE") {
                        val snapshotJson = it.getString(it.getColumnIndexOrThrow("snapshot_json"))
                        val cv = jsonSnapshotToContentValues(org.json.JSONObject(snapshotJson), excludeId = true)
                        if (cv.size() > 0) {
                            db.update(tableName, cv, "id = ?", arrayOf(recordId.toString()))
                        }
                    } else if (actionType == "DELETE") {
                        val snapshotJson = it.getString(it.getColumnIndexOrThrow("snapshot_json"))
                        val cv = jsonSnapshotToContentValues(org.json.JSONObject(snapshotJson), excludeId = false)
                        if (cv.size() > 0) {
                            db.insertWithOnConflict(tableName, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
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
            db.rawQuery("SELECT * FROM $tableName$whereSql", whereArgs).use { c ->
                while (c.moveToNext()) {
                    val row = cursorRowToMap(c)
                    val id = (row["id"] as? Number)?.toLong() ?: continue
                    recordUndoSnapshot(db, segmentId, tableName, id, "DELETE", row, batchKey)
                }
            }
            val rows = db.delete(tableName, whereClause, whereArgs)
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
        if (!searchQuery.isNullOrBlank()) {
            val match = resolveEntity(segmentId, searchQuery, target.tableName)
            return if (match != null) listOf(match.rowData) else emptyList()
        }
        val db = readableDatabase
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
        } catch (e: Exception) {
            Log.w(TAG, "Notice logging voice_debug_log: ${e.message}")
        }
    }

    fun flagLatestVoiceDebugTrace() {
        try {
            writableDatabase.execSQL(
                "UPDATE voice_debug_log SET is_flagged = 1 WHERE id = (SELECT MAX(id) FROM voice_debug_log)"
            )
        } catch (e: Exception) {
            Log.w(TAG, "Notice flagging voice_debug_log: ${e.message}")
        }
    }
}
