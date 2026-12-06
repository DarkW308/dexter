package com.aistudio.dexter.engine

import org.json.JSONArray
import org.json.JSONObject

enum class SegmentOp {
    CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE
}

data class FieldSchema(
    val columnName: String,
    val paramAliases: List<String> = emptyList(),
    val type: String = "string", // "string", "integer", "number", "boolean", "enum"
    val requiredOnCreate: Boolean = false,
    val description: String = "",
    val enumSynonyms: Map<String, String> = emptyMap()
)

data class SubTableSpec(
    val tableName: String,
    val displayColumn: String,
    val secondaryTextColumn: String? = null,
    val statusColumn: String? = null,
    val defaultPendingFilter: String? = null,
    val defaultCompletedFilter: String? = null,
    val fieldSchemas: List<FieldSchema> = emptyList(),
    val aliases: List<String> = emptyList()
)

data class SegmentCapability(
    val segmentId: Int,
    val segmentKey: String,
    val segmentTitle: String,
    val tableName: String,
    val displayColumn: String,
    val secondaryTextColumn: String? = null,
    val statusColumn: String? = null,
    val defaultPendingFilter: String? = null,
    val defaultCompletedFilter: String? = null,
    val priorityColumn: String? = null,
    val ftsTable: String? = null,
    val ftsColumns: List<String> = emptyList(),
    val supportedOps: Set<SegmentOp>,
    val fieldSchemas: List<FieldSchema>,
    val aliases: List<String>,
    val subTables: List<SubTableSpec> = emptyList()
)

data class ResolvedMatrixTarget(
    val segment: SegmentCapability,
    val tableName: String,
    val displayColumn: String,
    val secondaryTextColumn: String? = null,
    val statusColumn: String? = null,
    val defaultPendingFilter: String? = null,
    val defaultCompletedFilter: String? = null,
    val priorityColumn: String? = null,
    val ftsTable: String? = null,
    val fieldSchemas: List<FieldSchema>,
    val subTable: SubTableSpec? = null
)

data class StructuredMatrixCommand(
    val segment: Int,
    val op: SegmentOp,
    val targetQuery: String? = null,
    val fields: Map<String, Any?> = emptyMap(),
    val tableName: String? = null
)

/**
 * Single Source of Truth mapping all 16 Dexter SQLite segments, their exact table/column schemas,
 * enum synonyms, stop-words, Needle tools.json export, and scoped Gemma 3 JSON contract prompts.
 */
object DexterCapabilityMatrix {

    private val PRIORITY_SYNONYMS = mapOf(
        "critical" to "CRITICAL", "asap" to "CRITICAL", "p0" to "CRITICAL", "emergency" to "CRITICAL",
        "high" to "HIGH", "urgent" to "HIGH", "important" to "HIGH", "top" to "HIGH", "p1" to "HIGH",
        "normal" to "NORMAL", "medium" to "NORMAL", "regular" to "NORMAL", "default" to "NORMAL",
        "low" to "LOW", "minor" to "LOW",
        "someday" to "SOMEDAY", "later" to "SOMEDAY"
    )

    private val TASK_STATUS_SYNONYMS = mapOf(
        "pending" to "PENDING", "open" to "PENDING", "todo" to "PENDING", "active" to "PENDING",
        "in progress" to "IN_PROGRESS", "in_progress" to "IN_PROGRESS", "working" to "IN_PROGRESS",
        "done" to "COMPLETED", "complete" to "COMPLETED", "completed" to "COMPLETED", "finished" to "COMPLETED",
        "cancel" to "CANCELLED", "cancelled" to "CANCELLED", "canceled" to "CANCELLED"
    )

    private val BOOL_INT_SYNONYMS = mapOf(
        "true" to "1", "yes" to "1", "on" to "1", "enable" to "1", "enabled" to "1", "active" to "1",
        "done" to "1", "complete" to "1", "completed" to "1", "finished" to "1", "acknowledged" to "1", "1" to "1",
        "false" to "0", "no" to "0", "off" to "0", "disable" to "0", "disabled" to "0", "inactive" to "0", "0" to "0"
    )

    val GENERIC_STOP_WORDS: Set<String> = setOf(
        "the", "my", "a", "an", "this", "that", "to", "for", "of", "on", "in", "at", "about", "regarding",
        "with", "from", "as", "is", "are", "was", "were", "please", "can", "you", "me", "i",
        "task", "tasks", "todo", "item", "record", "entry", "note", "notes", "alarm", "alarms", "reminder", "reminders",
        "habit", "habits", "goal", "goals", "project", "projects", "milestone", "milestones", "rule", "rules", "alert", "alerts", "contact", "person",
        "expense", "transaction", "schedule", "block", "sleep", "mood", "hydration", "intake", "vault", "knowledge", "document", "documents",
        "make", "set", "change", "update", "edit", "modify", "mark", "rename", "move", "put",
        "delete", "remove", "cancel", "clear", "drop",
        "high", "urgent", "critical", "low", "normal", "medium", "someday", "priority", "status", "enabled", "disabled",
        "done", "complete", "completed", "pending", "active", "strict", "warn"
    )

    val ALL_SEGMENTS: List<SegmentCapability> = listOf(
        // 1. Tasks
        SegmentCapability(
            segmentId = 1,
            segmentKey = "tasks",
            segmentTitle = "Tasks & Action Items",
            tableName = "tasks",
            displayColumn = "title",
            secondaryTextColumn = "notes",
            statusColumn = "status",
            defaultPendingFilter = "status = 'PENDING'",
            defaultCompletedFilter = "status = 'COMPLETED'",
            priorityColumn = "priority",
            ftsTable = "tasks_fts",
            ftsColumns = listOf("title", "notes"),
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("title", listOf("name", "task_name"), "string", requiredOnCreate = true, description = "Task title"),
                FieldSchema("priority", listOf("urgency"), "enum", description = "CRITICAL, HIGH, NORMAL, LOW, SOMEDAY", enumSynonyms = PRIORITY_SYNONYMS),
                FieldSchema("status", listOf("state"), "enum", description = "PENDING, IN_PROGRESS, COMPLETED, CANCELLED", enumSynonyms = TASK_STATUS_SYNONYMS),
                FieldSchema("category", listOf("tag"), "string", description = "Work, Finance, Personal, General"),
                FieldSchema("notes", listOf("note", "description"), "string", description = "Extra task notes"),
                FieldSchema("due_at", listOf("dueAt", "due"), "integer", description = "Epoch millis due timestamp")
            ),
            aliases = listOf("task", "tasks", "todo", "todos", "to-do", "action item")
        ),
        // 2. Projects
        SegmentCapability(
            segmentId = 2,
            segmentKey = "projects",
            segmentTitle = "Projects & Milestones",
            tableName = "projects",
            displayColumn = "name",
            secondaryTextColumn = "description",
            statusColumn = "status",
            defaultPendingFilter = "status = 'ACTIVE'",
            defaultCompletedFilter = "status = 'COMPLETED'",
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("name", listOf("title", "project_name"), "string", requiredOnCreate = true, description = "Project name"),
                FieldSchema("description", listOf("desc"), "string", description = "Project description"),
                FieldSchema("deadline", listOf("due_date", "target_date"), "string", description = "Target deadline date"),
                FieldSchema("progress_percent", listOf("progress"), "integer", description = "0 to 100 percentage"),
                FieldSchema("status", emptyList(), "enum", description = "ACTIVE, COMPLETED", enumSynonyms = mapOf("done" to "COMPLETED", "complete" to "COMPLETED", "completed" to "COMPLETED", "active" to "ACTIVE"))
            ),
            aliases = listOf("project", "projects", "roadmap"),
            subTables = listOf(
                SubTableSpec(
                    tableName = "project_milestones",
                    displayColumn = "title",
                    statusColumn = "is_completed",
                    defaultPendingFilter = "is_completed = 0",
                    defaultCompletedFilter = "is_completed = 1",
                    fieldSchemas = listOf(
                        FieldSchema("title", listOf("name", "milestone"), "string", requiredOnCreate = true, description = "Milestone title"),
                        FieldSchema("project_id", listOf("projectId"), "integer", description = "Parent project ID"),
                        FieldSchema("is_completed", listOf("completed", "done", "status"), "boolean", description = "0 or 1", enumSynonyms = BOOL_INT_SYNONYMS)
                    ),
                    aliases = listOf("milestone", "milestones")
                )
            )
        ),
        // 3. Goals
        SegmentCapability(
            segmentId = 3,
            segmentKey = "goals",
            segmentTitle = "Goals & Objectives",
            tableName = "goals",
            displayColumn = "title",
            secondaryTextColumn = "category",
            statusColumn = "status",
            defaultPendingFilter = "status IN ('ACTIVE','IN_PROGRESS')",
            defaultCompletedFilter = "status = 'COMPLETED'",
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("title", listOf("name", "goal_name"), "string", requiredOnCreate = true, description = "Goal title"),
                FieldSchema("category", emptyList(), "string", description = "Financial, Health, Career, Personal"),
                FieldSchema("target_amount", listOf("target"), "number", description = "Numeric goal target"),
                FieldSchema("current_amount", listOf("progress_amount", "current"), "number", description = "Current achieved value"),
                FieldSchema("target_date", listOf("deadline"), "string", description = "Target date"),
                FieldSchema("progress_percent", listOf("progress"), "integer", description = "0 to 100"),
                FieldSchema("status", emptyList(), "enum", description = "ACTIVE, IN_PROGRESS, COMPLETED", enumSynonyms = mapOf("done" to "COMPLETED", "complete" to "COMPLETED", "completed" to "COMPLETED", "active" to "ACTIVE"))
            ),
            aliases = listOf("goal", "goals", "objective", "target", "targets")
        ),
        // 4. Personal Finance
        SegmentCapability(
            segmentId = 4,
            segmentKey = "finance",
            segmentTitle = "Personal Finance & Ledger",
            tableName = "finance_transactions",
            displayColumn = "description",
            secondaryTextColumn = "category",
            statusColumn = "type",
            defaultPendingFilter = "type = 'DEBIT'",
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("amount_minor", listOf("amount", "amountRupees", "amountMinor"), "integer", requiredOnCreate = true, description = "Amount in minor units (1 rupee = 100)"),
                FieldSchema("description", listOf("title", "merchant", "item"), "string", requiredOnCreate = true, description = "Transaction item/merchant"),
                FieldSchema("category", emptyList(), "string", description = "Food & Dining, Travel & Fuel, Bills & Utilities, Shopping, Personal"),
                FieldSchema("type", emptyList(), "enum", description = "DEBIT, CREDIT", enumSynonyms = mapOf("expense" to "DEBIT", "spent" to "DEBIT", "debit" to "DEBIT", "income" to "CREDIT", "credit" to "CREDIT", "earned" to "CREDIT")),
                FieldSchema("payment_mode", listOf("mode"), "string", description = "UPI, Card, Cash, Net Banking"),
                FieldSchema("notes", emptyList(), "string", description = "Additional notes")
            ),
            aliases = listOf("expense", "expenses", "transaction", "transactions", "spending", "spend", "spent", "budget", "finance", "money", "rupees"),
            subTables = listOf(
                SubTableSpec(
                    tableName = "finance_accounts",
                    displayColumn = "name",
                    secondaryTextColumn = "balance_minor",
                    statusColumn = "currency",
                    fieldSchemas = listOf(
                        FieldSchema("name", listOf("account", "title"), "string", requiredOnCreate = true, description = "Account name"),
                        FieldSchema("balance_minor", listOf("balance", "balanceMinor", "amount_minor"), "integer", description = "Account balance in paise (1 rupee = 100)"),
                        FieldSchema("currency", emptyList(), "string", description = "Currency code e.g. INR")
                    ),
                    aliases = listOf("account", "accounts", "bank balance", "account balance", "balance")
                )
            )
        ),
        // 5. Personal Diary & Journal
        SegmentCapability(
            segmentId = 5,
            segmentKey = "journal",
            segmentTitle = "Diary & Journal",
            tableName = "journal_entries",
            displayColumn = "title",
            secondaryTextColumn = "content",
            statusColumn = "category",
            ftsTable = "journal_fts",
            ftsColumns = listOf("title", "content", "mood", "category"),
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("content", listOf("text", "body", "note"), "string", requiredOnCreate = true, description = "Journal entry content"),
                FieldSchema("title", listOf("heading"), "string", description = "Short title"),
                FieldSchema("mood", emptyList(), "string", description = "Calm, Energized, Focused, Happy, Stressed, Reflective"),
                FieldSchema("category", emptyList(), "string", description = "Reflections, Personal, Ideas, Gratitude")
            ),
            aliases = listOf("journal", "journals", "diary", "journal entry", "journal entries", "diary entry", "diary entries", "journal note", "diary note", "note", "notes")
        ),
        // 6. Alarms & Reminders
        SegmentCapability(
            segmentId = 6,
            segmentKey = "alarms",
            segmentTitle = "Alarms & Reminders",
            tableName = "alarms",
            displayColumn = "label",
            statusColumn = "is_enabled",
            defaultPendingFilter = "is_enabled = 1",
            defaultCompletedFilter = "is_enabled = 0",
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("label", listOf("title", "name", "message"), "string", requiredOnCreate = true, description = "Reminder label"),
                FieldSchema("alarm_time", listOf("alarmTime", "time", "time_millis"), "integer", requiredOnCreate = true, description = "Epoch millis when alarm fires"),
                FieldSchema("is_enabled", listOf("enabled", "status"), "boolean", description = "1 enabled, 0 disabled", enumSynonyms = BOOL_INT_SYNONYMS),
                FieldSchema("repeat_days", listOf("repeatDays", "repeat"), "string", description = "DAILY, Mon-Fri, One-time")
            ),
            aliases = listOf("alarm", "alarms", "reminder", "reminders", "timer", "timers", "wake up")
        ),
        // 7. Time & Schedule
        SegmentCapability(
            segmentId = 7,
            segmentKey = "schedule",
            segmentTitle = "Daily Timetable & Schedule",
            tableName = "schedule_blocks",
            displayColumn = "title",
            secondaryTextColumn = "location",
            statusColumn = "category",
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("title", listOf("name"), "string", requiredOnCreate = true, description = "Schedule block title"),
                FieldSchema("start_time", listOf("startTime"), "string", requiredOnCreate = true, description = "Start time string e.g. 09:00 AM"),
                FieldSchema("end_time", listOf("endTime"), "string", requiredOnCreate = true, description = "End time string e.g. 11:00 AM"),
                FieldSchema("category", emptyList(), "string", description = "Deep Work, Meeting, Wellness"),
                FieldSchema("location", emptyList(), "string", description = "Location")
            ),
            aliases = listOf("schedule block", "schedule blocks", "timetable", "calendar block", "meeting block")
        ),
        // 8. People & Relationships
        SegmentCapability(
            segmentId = 8,
            segmentKey = "people",
            segmentTitle = "People & Contacts",
            tableName = "relationship_people",
            displayColumn = "name",
            secondaryTextColumn = "notes",
            statusColumn = "relation_type",
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("name", listOf("person", "title"), "string", requiredOnCreate = true, description = "Person name"),
                FieldSchema("relation_type", listOf("relation", "relationType"), "string", description = "Friend, Family, Colleague, Doctor"),
                FieldSchema("phone", emptyList(), "string", description = "Phone number"),
                FieldSchema("email", emptyList(), "string", description = "Email address"),
                FieldSchema("birthday", emptyList(), "string", description = "Birthday date"),
                FieldSchema("notes", listOf("note"), "string", description = "Notes")
            ),
            aliases = listOf("person", "people", "contact", "contacts", "friend", "friends", "colleague", "relationship"),
            subTables = listOf(
                SubTableSpec(
                    tableName = "relationship_interactions",
                    displayColumn = "note",
                    secondaryTextColumn = "interaction_type",
                    statusColumn = "interaction_date",
                    fieldSchemas = listOf(
                        FieldSchema("note", listOf("notes", "topic", "title", "content"), "string", requiredOnCreate = true, description = "Interaction summary or topic"),
                        FieldSchema("interaction_type", listOf("type", "interactionType"), "string", description = "Call, Meeting, Message, Coffee"),
                        FieldSchema("interaction_date", listOf("date"), "string", description = "Date label e.g. Today"),
                        FieldSchema("person_id", listOf("personId"), "integer", description = "Linked contact ID")
                    ),
                    aliases = listOf("interaction", "interactions", "call log", "meeting log")
                )
            )
        ),
        // 9. Health & Wellbeing (Mood primary + hydration & sleep sub-tables)
        SegmentCapability(
            segmentId = 9,
            segmentKey = "health",
            segmentTitle = "Health & Wellbeing",
            tableName = "wellbeing_mood",
            displayColumn = "mood",
            secondaryTextColumn = "note",
            statusColumn = "energy_level",
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("mood", listOf("title", "state"), "string", requiredOnCreate = true, description = "Mood state"),
                FieldSchema("energy_level", listOf("energy", "energyLevel"), "enum", description = "High, Medium, Low", enumSynonyms = mapOf("high" to "High", "medium" to "Medium", "low" to "Low")),
                FieldSchema("note", listOf("notes"), "string", description = "Mood note")
            ),
            aliases = listOf("health", "wellbeing", "mood", "moods", "mood log", "mood logs", "mood entry", "mood entries"),
            subTables = listOf(
                SubTableSpec(
                    tableName = "wellbeing_hydration",
                    displayColumn = "amount_ml",
                    fieldSchemas = listOf(
                        FieldSchema("amount_ml", listOf("amountMl", "amount", "ml"), "integer", requiredOnCreate = true, description = "Water intake in ml")
                    ),
                    aliases = listOf("hydration", "hydration log", "hydration logs", "water", "water log", "water logs", "water intake", "cup of water", "cups of water", "glass of water", "glasses of water", "bottle of water", "bottles of water")
                ),
                SubTableSpec(
                    tableName = "wellbeing_sleep",
                    displayColumn = "duration_text",
                    secondaryTextColumn = "quality_label",
                    statusColumn = "quality_label",
                    fieldSchemas = listOf(
                        FieldSchema("bedtime", emptyList(), "string", requiredOnCreate = true, description = "Sleep bedtime"),
                        FieldSchema("waketime", emptyList(), "string", requiredOnCreate = true, description = "Sleep wake time"),
                        FieldSchema("duration_text", listOf("duration", "durationText"), "string", description = "Sleep duration"),
                        FieldSchema("quality_label", listOf("quality", "qualityLabel", "status"), "string", description = "Restful, Deep, Light, Disturbed"),
                        FieldSchema("notes", listOf("note"), "string", description = "Sleep notes")
                    ),
                    aliases = listOf("sleep", "sleep log", "sleep logs", "sleep session", "sleep sessions")
                )
            )
        ),
        // 10. Habits & Streaks
        SegmentCapability(
            segmentId = 10,
            segmentKey = "habits",
            segmentTitle = "Habits & Streaks",
            tableName = "wellbeing_habits",
            displayColumn = "name",
            statusColumn = "is_done_today",
            defaultPendingFilter = "is_done_today = 0",
            defaultCompletedFilter = "is_done_today = 1",
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("name", listOf("title", "habit_name"), "string", requiredOnCreate = true, description = "Habit name"),
                FieldSchema("frequency", emptyList(), "string", description = "Daily, Weekly"),
                FieldSchema("reminder_time", listOf("reminderTime", "time"), "string", description = "Reminder time string"),
                FieldSchema("is_done_today", listOf("done", "completed", "status"), "boolean", description = "0 or 1", enumSynonyms = BOOL_INT_SYNONYMS),
                FieldSchema("category", emptyList(), "string", description = "Health, Learning, Focus"),
                FieldSchema("streak_count", listOf("streak"), "integer", description = "Current streak count")
            ),
            aliases = listOf("habit", "habits", "streak", "streaks", "routine")
        ),
        // 11. Knowledge Vault
        SegmentCapability(
            segmentId = 11,
            segmentKey = "knowledge",
            segmentTitle = "Knowledge Vault",
            tableName = "knowledge_documents",
            displayColumn = "title",
            secondaryTextColumn = "content",
            statusColumn = "category",
            ftsTable = "knowledge_fts",
            ftsColumns = listOf("title", "content", "excerpt"),
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("title", listOf("name"), "string", description = "Knowledge note title"),
                FieldSchema("content", listOf("text", "body", "note"), "string", requiredOnCreate = true, description = "Knowledge content"),
                FieldSchema("category", emptyList(), "string", description = "About Me, Preferences, Technical Notes, Personal Profile"),
                FieldSchema("tags", emptyList(), "string", description = "Hash tags")
            ),
            aliases = listOf("knowledge", "vault", "memory", "memories", "fact", "facts", "document", "documents", "knowledge document", "vault note", "bike number", "license plate", "wifi password", "door code")
        ),
        // 12. Raw Intake
        SegmentCapability(
            segmentId = 12,
            segmentKey = "intake",
            segmentTitle = "Raw Intake Hub",
            tableName = "capture_events",
            displayColumn = "note_text",
            statusColumn = "status",
            defaultPendingFilter = "status = 'UNPROCESSED'",
            defaultCompletedFilter = "status = 'PROCESSED'",
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("note_text", listOf("noteText", "text", "content"), "string", requiredOnCreate = true, description = "Captured thought or raw note"),
                FieldSchema("category_tag", listOf("categoryTag", "category"), "string", description = "Thought, Task, Reflection, General"),
                FieldSchema("status", emptyList(), "enum", description = "UNPROCESSED, PROCESSED", enumSynonyms = mapOf("done" to "PROCESSED", "processed" to "PROCESSED", "unprocessed" to "UNPROCESSED"))
            ),
            aliases = listOf("intake", "capture", "captures", "thought", "thoughts", "raw note"),
            subTables = listOf(
                SubTableSpec(
                    tableName = "intake_schedules",
                    displayColumn = "name",
                    secondaryTextColumn = "prompt_question",
                    statusColumn = "is_enabled",
                    defaultPendingFilter = "is_enabled = 1",
                    defaultCompletedFilter = "is_enabled = 0",
                    fieldSchemas = listOf(
                        FieldSchema("name", listOf("title"), "string", requiredOnCreate = true, description = "Schedule name"),
                        FieldSchema("scheduled_time", listOf("scheduledTime", "time"), "string", requiredOnCreate = true, description = "Scheduled time e.g. 07:30 AM"),
                        FieldSchema("target_type", listOf("targetType", "type"), "string", description = "MORNING_BRIEFING, MIDDAY_CHECKPOINT, END_OF_DAY_SUMMARY"),
                        FieldSchema("is_enabled", listOf("enabled", "status"), "boolean", description = "0 or 1", enumSynonyms = BOOL_INT_SYNONYMS),
                        FieldSchema("prompt_question", listOf("prompt"), "string", description = "Check-in prompt question")
                    ),
                    aliases = listOf("intake schedule", "intake schedules", "check-in schedule")
                )
            )
        ),
        // 13. Attention Feed
        SegmentCapability(
            segmentId = 13,
            segmentKey = "attention",
            segmentTitle = "Attention & Priority Feed",
            tableName = "attention_events",
            displayColumn = "title",
            secondaryTextColumn = "detail",
            statusColumn = "is_acknowledged",
            defaultPendingFilter = "is_acknowledged = 0",
            defaultCompletedFilter = "is_acknowledged = 1",
            priorityColumn = "urgency",
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("title", emptyList(), "string", requiredOnCreate = true, description = "Alert headline"),
                FieldSchema("urgency", listOf("priority"), "enum", description = "Critical, High, Normal, Info", enumSynonyms = mapOf("critical" to "Critical", "high" to "High", "urgent" to "High", "normal" to "Normal", "info" to "Info")),
                FieldSchema("detail", listOf("notes", "description"), "string", description = "Alert details"),
                FieldSchema("is_acknowledged", listOf("acknowledged", "status"), "boolean", description = "0 or 1", enumSynonyms = BOOL_INT_SYNONYMS)
            ),
            aliases = listOf("attention", "alert", "alerts", "notification", "notifications", "priority feed")
        ),
        // 14. Daily Briefings
        SegmentCapability(
            segmentId = 14,
            segmentKey = "briefing",
            segmentTitle = "Daily Briefings & Summaries",
            tableName = "briefing_runs",
            displayColumn = "title",
            secondaryTextColumn = "summary_text",
            statusColumn = "date_string",
            supportedOps = setOf(SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH),
            fieldSchemas = listOf(
                FieldSchema("title", emptyList(), "string", description = "Briefing title"),
                FieldSchema("summary_text", listOf("summary"), "string", description = "Briefing summary text"),
                FieldSchema("date_string", emptyList(), "string", description = "Briefing date")
            ),
            aliases = listOf("briefing", "briefings", "morning briefing", "evening summary")
        ),
        // 15. Safety & System Rules
        SegmentCapability(
            segmentId = 15,
            segmentKey = "rules",
            segmentTitle = "Safety & System Rules",
            tableName = "system_rules",
            displayColumn = "rule_text",
            statusColumn = "is_enabled",
            defaultPendingFilter = "is_enabled = 1",
            priorityColumn = "enforcement_level",
            supportedOps = setOf(SegmentOp.CREATE, SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH, SegmentOp.UPDATE, SegmentOp.DELETE),
            fieldSchemas = listOf(
                FieldSchema("rule_text", listOf("ruleText", "title", "rule"), "string", requiredOnCreate = true, description = "Safety constraint rule text"),
                FieldSchema("enforcement_level", listOf("enforcementLevel", "level", "priority"), "enum", description = "Strict, Warn", enumSynonyms = mapOf("strict" to "Strict", "hard" to "Strict", "warn" to "Warn", "soft" to "Warn")),
                FieldSchema("is_enabled", listOf("enabled", "status"), "boolean", description = "0 or 1", enumSynonyms = BOOL_INT_SYNONYMS)
            ),
            aliases = listOf("rule", "rules", "safety rule", "safety rules", "system rule", "guardrail")
        ),
        // 16. Audit Log
        SegmentCapability(
            segmentId = 16,
            segmentKey = "audit",
            segmentTitle = "Audit Trail & Action Log",
            tableName = "audit",
            displayColumn = "action",
            secondaryTextColumn = "details",
            statusColumn = "actor_type",
            supportedOps = setOf(SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH),
            fieldSchemas = listOf(
                FieldSchema("action", emptyList(), "string", description = "Recorded action type"),
                FieldSchema("details", emptyList(), "string", description = "Audit details"),
                FieldSchema("actor_type", emptyList(), "string", description = "USER, DEXTER, SYSTEM")
            ),
            aliases = listOf("audit", "audit log", "activity log", "action log", "history log")
        )
    )

    private val BY_ID: Map<Int, SegmentCapability> = ALL_SEGMENTS.associateBy { it.segmentId }
    private val BY_KEY: Map<String, SegmentCapability> = ALL_SEGMENTS.associateBy { it.segmentKey }

    fun getSegment(segmentId: Int): SegmentCapability? = BY_ID[segmentId]

    fun getSegmentByKey(key: String): SegmentCapability? = BY_KEY[key.lowercase().trim()]

    val ALL_KNOWN_TABLES: Set<String> by lazy {
        buildSet {
            for (seg in ALL_SEGMENTS) {
                add(seg.tableName.lowercase())
                for (sub in seg.subTables) {
                    add(sub.tableName.lowercase())
                }
            }
            add("task_occurrences")
        }
    }

    fun isKnownTable(tableName: String?): Boolean {
        val clean = tableName?.trim()?.lowercase() ?: return false
        return clean in ALL_KNOWN_TABLES
    }

    fun isValidTableForSegment(segmentId: Int, tableName: String?): Boolean {
        val seg = BY_ID[segmentId] ?: return false
        val clean = tableName?.trim()?.lowercase() ?: return false
        if (clean == seg.tableName.lowercase()) return true
        return seg.subTables.any { it.tableName.lowercase() == clean }
    }

    private fun toResolvedTarget(seg: SegmentCapability, sub: SubTableSpec? = null): ResolvedMatrixTarget {
        return if (sub != null) {
            ResolvedMatrixTarget(
                segment = seg,
                tableName = sub.tableName,
                displayColumn = sub.displayColumn,
                secondaryTextColumn = sub.secondaryTextColumn,
                statusColumn = sub.statusColumn,
                defaultPendingFilter = sub.defaultPendingFilter,
                defaultCompletedFilter = sub.defaultCompletedFilter,
                priorityColumn = null,
                ftsTable = null,
                fieldSchemas = sub.fieldSchemas,
                subTable = sub
            )
        } else {
            ResolvedMatrixTarget(
                segment = seg,
                tableName = seg.tableName,
                displayColumn = seg.displayColumn,
                secondaryTextColumn = seg.secondaryTextColumn,
                statusColumn = seg.statusColumn,
                defaultPendingFilter = seg.defaultPendingFilter,
                defaultCompletedFilter = seg.defaultCompletedFilter,
                priorityColumn = seg.priorityColumn,
                ftsTable = seg.ftsTable,
                fieldSchemas = seg.fieldSchemas,
                subTable = null
            )
        }
    }

    /**
     * Resolves an explicit segment ID + optional sub-table name (or natural-language text hint)
     * into the exact SQLite table + column specification.
     */
    fun resolveTarget(segmentId: Int, tableName: String? = null, rawText: String? = null): ResolvedMatrixTarget? {
        val seg = BY_ID[segmentId] ?: return null
        if (!tableName.isNullOrBlank()) {
            val cleanTable = tableName.trim()
            if (cleanTable.equals(seg.tableName, ignoreCase = true)) {
                return toResolvedTarget(seg, null)
            }
            val subMatch = seg.subTables.firstOrNull { it.tableName.equals(cleanTable, ignoreCase = true) }
            if (subMatch != null) return toResolvedTarget(seg, subMatch)
        }
        if (!rawText.isNullOrBlank() && seg.subTables.isNotEmpty()) {
            val lower = rawText.lowercase()
            var bestSub: SubTableSpec? = null
            var bestScore = 0
            for (sub in seg.subTables) {
                for (alias in sub.aliases) {
                    if (Regex("\\b${Regex.escape(alias)}\\b").containsMatchIn(lower)) {
                        val score = alias.length + 10
                        if (score > bestScore) {
                            bestScore = score
                            bestSub = sub
                        }
                    }
                }
            }
            if (bestSub != null) return toResolvedTarget(seg, bestSub)
        }
        return toResolvedTarget(seg, null)
    }

    /**
     * Matches any utterance across all 16 primary segments AND their sub-tables,
     * selecting the highest-specificity alias match.
     */
    fun resolveTargetFromText(text: String): ResolvedMatrixTarget? {
        val lower = text.lowercase()
        var bestTarget: ResolvedMatrixTarget? = null
        var bestScore = 0
        for (seg in ALL_SEGMENTS) {
            for (alias in seg.aliases) {
                if (Regex("\\b${Regex.escape(alias)}\\b").containsMatchIn(lower)) {
                    var score = alias.length + 10
                    if (seg.segmentId == 11 && Regex("\\b(number|password|pin|code|plate|passport|address|credential|key)\\b").containsMatchIn(lower) &&
                        !Regex("\\b(journal|diary)\\b").containsMatchIn(lower)
                    ) {
                        score += 8
                    }
                    if (score > bestScore) {
                        bestScore = score
                        bestTarget = toResolvedTarget(seg, null)
                    }
                }
            }
            for (sub in seg.subTables) {
                for (alias in sub.aliases) {
                    if (Regex("\\b${Regex.escape(alias)}\\b").containsMatchIn(lower)) {
                        val score = alias.length + 12
                        if (score > bestScore) {
                            bestScore = score
                            bestTarget = toResolvedTarget(seg, sub)
                        }
                    }
                }
            }
        }
        if (bestTarget?.segment?.segmentId == 5 &&
            Regex("\\b(number|password|pin|code|plate|passport|address|credential|key)\\b").containsMatchIn(lower) &&
            !Regex("\\b(journal|diary)\\b").containsMatchIn(lower)
        ) {
            BY_ID[11]?.let { return toResolvedTarget(it, null) }
        }
        return bestTarget
    }

    /**
     * Identifies candidate segments mentioned in a user query, ordered by alias match specificity
     * across both primary segments and sub-tables.
     */
    fun findCandidateSegments(text: String, maxCount: Int = 3): List<SegmentCapability> {
        val lower = text.lowercase()
        val scored = ALL_SEGMENTS.mapNotNull { seg ->
            var bestScore = 0
            for (alias in seg.aliases) {
                if (Regex("\\b${Regex.escape(alias)}\\b").containsMatchIn(lower)) {
                    bestScore = maxOf(bestScore, alias.length + 10)
                }
            }
            for (sub in seg.subTables) {
                for (alias in sub.aliases) {
                    if (Regex("\\b${Regex.escape(alias)}\\b").containsMatchIn(lower)) {
                        bestScore = maxOf(bestScore, alias.length + 12)
                    }
                }
            }
            if (bestScore > 0) seg to bestScore else null
        }.sortedByDescending { it.second }.map { it.first }

        return if (scored.isNotEmpty()) {
            scored.take(maxCount)
        } else {
            // Default to highest-traffic personal productivity segments when domain keyword omitted
            listOfNotNull(BY_ID[1], BY_ID[6], BY_ID[4])
        }
    }

    /**
     * Resolves any router/model parameter key + raw value into the exact SQLite column name
     * and normalized value using enumSynonyms and type coercions.
     */
    fun normalizeFieldValue(
        segmentId: Int,
        rawKey: String,
        rawValue: Any?,
        tableName: String? = null
    ): Pair<String, Any?>? {
        val target = resolveTarget(segmentId, tableName) ?: return null
        val keyLower = rawKey.trim().lowercase()
        val schema = target.fieldSchemas.firstOrNull { fs ->
            fs.columnName.equals(keyLower, ignoreCase = true) ||
                fs.paramAliases.any { it.equals(keyLower, ignoreCase = true) }
        } ?: return null

        if (rawValue == null) return null

        val normalizedVal: Any? = when (schema.type) {
            "enum" -> {
                val s = rawValue.toString().trim()
                schema.enumSynonyms[s.lowercase()] ?: s.uppercase()
            }
            "boolean" -> {
                val s = rawValue.toString().trim().lowercase()
                val mapped = schema.enumSynonyms[s] ?: if (s == "true" || s == "1") "1" else if (s == "false" || s == "0") "0" else s
                mapped.toIntOrNull() ?: 0
            }
            "integer" -> {
                val num = when (rawValue) {
                    is Number -> rawValue.toDouble()
                    is String -> rawValue.toDoubleOrNull()
                    else -> null
                } ?: return null
                if (schema.columnName == "amount_minor" && (keyLower == "amount" || keyLower == "amountrupees")) {
                    (num * 100.0).toLong()
                } else {
                    num.toLong()
                }
            }
            "number" -> {
                when (rawValue) {
                    is Number -> rawValue.toDouble()
                    is String -> rawValue.toDoubleOrNull()
                    else -> null
                } ?: return null
            }
            else -> rawValue.toString().trim()
        }
        return schema.columnName to normalizedVal
    }

    /**
     * Auto-generates `tools.json` for Needle 3 directly from DexterCapabilityMatrix
     * so Needle 3 tool definitions and SQLite schemas stay permanently in sync.
     */
    fun generateNeedleToolsJson(): String {
        val arr = JSONArray()

        fun addTool(name: String, desc: String, props: JSONObject, required: List<String> = emptyList()) {
            val fn = JSONObject().apply {
                put("name", name)
                put("description", desc)
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", props)
                    if (required.isNotEmpty()) put("required", JSONArray(required))
                })
            }
            arr.put(JSONObject().apply {
                put("type", "function")
                put("function", fn)
            })
        }

        // Core direct creation & ledger tools (preserving backwards compatibility with existing intents)
        addTool("create_task", "Create a new task or todo in Segment 1 (tasks)", JSONObject().apply {
            put("title", JSONObject().put("type", "string"))
            put("priority", JSONObject().put("type", "string").put("description", "CRITICAL, HIGH, NORMAL, LOW, SOMEDAY"))
        }, listOf("title"))

        addTool("log_expense", "Log spending or income transaction in Segment 4 (finance_transactions)", JSONObject().apply {
            put("amount", JSONObject().put("type", "number"))
            put("description", JSONObject().put("type", "string"))
            put("category", JSONObject().put("type", "string"))
        }, listOf("amount", "description"))

        addTool("create_alarm", "Set timed alarm or reminder in Segment 6 (alarms)", JSONObject().apply {
            put("label", JSONObject().put("type", "string"))
            put("alarm_time", JSONObject().put("type", "integer"))
        }, listOf("label", "alarm_time"))

        addTool("log_journal", "Save journal or diary entry in Segment 5 (journal_entries)", JSONObject().apply {
            put("content", JSONObject().put("type", "string"))
            put("title", JSONObject().put("type", "string"))
            put("mood", JSONObject().put("type", "string"))
        }, listOf("content"))

        addTool("create_attention", "Add a priority alert in Segment 13 (attention_events)", JSONObject().apply {
            put("title", JSONObject().put("type", "string"))
            put("urgency", JSONObject().put("type", "string").put("description", "Critical, High, Normal, Info"))
            put("detail", JSONObject().put("type", "string"))
        }, listOf("title"))

        // Uniform 16-segment Matrix CRUD tools generated from ALL_SEGMENTS
        val segIdsDesc = ALL_SEGMENTS.joinToString(", ") { "${it.segmentId}=${it.segmentKey}" }
        val writableCreateSegsDesc = ALL_SEGMENTS
            .filter { SegmentOp.CREATE in it.supportedOps }
            .joinToString(", ") { "${it.segmentId}=${it.segmentKey}" }

        addTool(
            "matrix_create",
            "Create a new record across any writable segment ($writableCreateSegsDesc). Segments 14 (briefing) and 16 (audit) are strictly read-only.",
            JSONObject().apply {
                put("segment", JSONObject().put("type", "integer").put("description", writableCreateSegsDesc))
                put("table", JSONObject().put("type", "string").put("description", "Optional sub-table name e.g. project_milestones, finance_accounts, relationship_interactions, wellbeing_sleep, wellbeing_hydration, intake_schedules"))
                put("target_query", JSONObject().put("type", "string").put("description", "Optional primary title/label phrase"))
                put("fields", JSONObject().put("type", "object").put("description", "Key-value pairs using DB schema column names"))
            },
            listOf("segment", "fields")
        )

        addTool(
            "matrix_count",
            "Count records in any of the 16 segments ($segIdsDesc)",
            JSONObject().apply {
                put("segment", JSONObject().put("type", "integer").put("description", segIdsDesc))
                put("table", JSONObject().put("type", "string").put("description", "Optional sub-table e.g. project_milestones, finance_accounts, relationship_interactions, wellbeing_sleep, wellbeing_hydration, intake_schedules"))
                put("filter_status", JSONObject().put("type", "string").put("description", "Optional pending/completed/active filter"))
            },
            listOf("segment")
        )

        addTool(
            "matrix_list",
            "List or search records in any of the 16 segments ($segIdsDesc)",
            JSONObject().apply {
                put("segment", JSONObject().put("type", "integer").put("description", segIdsDesc))
                put("table", JSONObject().put("type", "string").put("description", "Optional sub-table name"))
                put("target_query", JSONObject().put("type", "string"))
                put("filter_status", JSONObject().put("type", "string"))
            },
            listOf("segment")
        )

        addTool(
            "matrix_update",
            "Update/edit an existing record across any writable segment ($segIdsDesc)",
            JSONObject().apply {
                put("segment", JSONObject().put("type", "integer"))
                put("table", JSONObject().put("type", "string").put("description", "Optional sub-table name"))
                put("target_query", JSONObject().put("type", "string").put("description", "Natural phrase matching the record title/name"))
                put("fields", JSONObject().put("type", "object").put("description", "Key-value pairs using DB schema column names"))
            },
            listOf("segment", "target_query", "fields")
        )

        addTool(
            "matrix_delete",
            "Delete or cancel a record in any writable segment ($segIdsDesc)",
            JSONObject().apply {
                put("segment", JSONObject().put("type", "integer"))
                put("table", JSONObject().put("type", "string").put("description", "Optional sub-table name"))
                put("target_query", JSONObject().put("type", "string"))
            },
            listOf("segment", "target_query")
        )

        return arr.toString(2)
    }

    /**
     * Builds a compact, candidate-scoped JSON schema prompt for Gemma 3 270M when Tier 1/2/2.5 did not resolve.
     */
    fun buildScopedPromptContext(utterance: String): String {
        val candidates = findCandidateSegments(utterance, maxCount = 3)
        val schemaJson = JSONArray()
        for (seg in candidates) {
            val fieldsObj = JSONObject()
            for (f in seg.fieldSchemas) {
                fieldsObj.put(f.columnName, "${f.type}${if (f.requiredOnCreate) " (REQUIRED)" else ""}: ${f.description}")
            }
            val obj = JSONObject().apply {
                put("segment", seg.segmentId)
                put("key", seg.segmentKey)
                put("table", seg.tableName)
                put("display_column", seg.displayColumn)
                put("ops", JSONArray(seg.supportedOps.map { it.name }))
                put("fields", fieldsObj)
            }
            if (seg.subTables.isNotEmpty()) {
                val subs = JSONArray()
                for (sub in seg.subTables) {
                    val subFields = JSONObject()
                    for (sf in sub.fieldSchemas) {
                        subFields.put(sf.columnName, "${sf.type}${if (sf.requiredOnCreate) " (REQUIRED)" else ""}")
                    }
                    subs.put(JSONObject().apply {
                        put("table", sub.tableName)
                        put("display_column", sub.displayColumn)
                        put("fields", subFields)
                    })
                }
                obj.put("sub_tables", subs)
            }
            schemaJson.put(obj)
        }
        return buildString {
            append("You are Dexter's offline database router. If the user request matches a database action below, output ONLY valid JSON matching:\n")
            append("{\"segment\": <int>, \"table\": <optional string>, \"op\": \"CREATE|COUNT|LIST|SEARCH|UPDATE|DELETE\", \"target_query\": <string or null>, \"fields\": {...}}\n")
            append("Rules: NEVER invent missing required fields (e.g., do NOT invent alarm_time or amount). If a required slot is missing or the query is purely conversational, output {\"op\": \"NONE\"}.\n")
            append("Candidate Schemas:\n")
            append(schemaJson.toString())
        }
    }

    /**
     * Parses a Gemma 3 scoped JSON contract response into a strongly typed [StructuredMatrixCommand].
     * When [originalUtterance] is supplied, automatically resolves sub-tables and backfills empty/missing slots.
     */
    fun parseStructuredContractJson(rawModelOutput: String, originalUtterance: String? = null): StructuredMatrixCommand? {
        val cleaned = rawModelOutput
            .replace("```json", "")
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null

        return try {
            val obj = JSONObject(cleaned.substring(start, end + 1))
            val opStr = obj.optString("op", "").trim().uppercase()
            if (opStr.isBlank() || opStr == "NONE") return null
            val op = SegmentOp.entries.firstOrNull { it.name == opStr } ?: return null
            val segId = obj.optInt("segment", -1)
            val seg = BY_ID[segId] ?: return null
            if (!seg.supportedOps.contains(op)) return null

            val explicitTable = if (obj.isNull("table")) null else obj.optString("table", "").trim().ifBlank { null }
            if (explicitTable != null && !isValidTableForSegment(segId, explicitTable)) return null
            val resolved = resolveTarget(segId, explicitTable) ?: return null
            val targetQuery = if (obj.isNull("target_query")) null else obj.optString("target_query", "").trim().ifBlank { null }
            val fieldsMap = mutableMapOf<String, Any?>()
            val fieldsObj = obj.optJSONObject("fields")
            if (fieldsObj != null) {
                val keys = fieldsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = fieldsObj.get(k)
                    if (v != JSONObject.NULL) {
                        val norm = normalizeFieldValue(segId, k, v, resolved.tableName)
                        if (norm != null) {
                            fieldsMap[norm.first] = norm.second
                        } else {
                            fieldsMap[k] = v
                        }
                    }
                }
            }
            val rawCmd = StructuredMatrixCommand(
                segment = segId,
                op = op,
                targetQuery = targetQuery,
                fields = fieldsMap,
                tableName = resolved.subTable?.tableName
            )
            if (!originalUtterance.isNullOrBlank()) {
                backfillMatrixAction(
                    utterance = originalUtterance,
                    segmentId = rawCmd.segment,
                    op = rawCmd.op,
                    tableName = rawCmd.tableName,
                    targetQuery = rawCmd.targetQuery,
                    rawFields = rawCmd.fields
                )
            } else {
                rawCmd
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Resolves exact sub-table and deterministically backfills missing fields when a neural tier
     * (such as Gemma 3 270M or Needle 3) returns a valid `segment` / `op` with missing `table`
     * or empty `fields={}` (e.g. `{"segment":9,"op":"CREATE","fields":{}}` for "I had 1 cup of water").
     */
    fun backfillMatrixAction(
        utterance: String,
        segmentId: Int,
        op: SegmentOp,
        tableName: String? = null,
        targetQuery: String? = null,
        rawFields: Map<String, Any?> = emptyMap()
    ): StructuredMatrixCommand {
        val explicitTable = tableName?.trim()?.ifBlank { null }
        if (explicitTable != null && !isValidTableForSegment(segmentId, explicitTable)) {
            throw ContractValidationError("Hallucinated or unknown table '$explicitTable' rejected for segment #$segmentId.")
        }
        val normText = DexterIntentRouter.normalizeSpokenText(utterance).ifBlank { utterance.trim() }
        val textTarget = resolveTargetFromText(normText)
        val resolvedTarget = if (explicitTable == null && textTarget != null && (textTarget.segment.segmentId == segmentId || segmentId <= 0)) {
            textTarget
        } else {
            resolveTarget(segmentId, explicitTable, normText) ?: textTarget ?: resolveTarget(segmentId)
        }
        val finalSegId = resolvedTarget?.segment?.segmentId ?: segmentId
        val finalTable = resolvedTarget?.subTable?.tableName ?: tableName
        val filledFields = rawFields.toMutableMap()

        if (resolvedTarget != null && (op == SegmentOp.CREATE || op == SegmentOp.UPDATE)) {
            when (resolvedTarget.tableName) {
                "wellbeing_hydration" -> {
                    if (!filledFields.containsKey("amount_ml") && !filledFields.containsKey("amountMl")) {
                        val directHydration = DexterIntentRouter.extractHydration(normText)
                        val amountMl = directHydration?.amountMl ?: run {
                            val m = java.util.regex.Pattern.compile(
                                "(\\d+|a|an)?\\s*(cup|cups|glass|glasses|mug|mugs|bottle|bottles|ml|milliliters?|liters?|l)\\b",
                                java.util.regex.Pattern.CASE_INSENSITIVE
                            ).matcher(normText)
                            if (m.find()) {
                                val rawN = m.group(1)?.lowercase()
                                val n = when (rawN) {
                                    null, "", "a", "an" -> 1.0
                                    else -> rawN.toDoubleOrNull() ?: 1.0
                                }
                                when (m.group(2)?.lowercase() ?: "cup") {
                                    "bottle", "bottles" -> (n * 500).toInt()
                                    "liter", "liters", "l" -> (n * 1000).toInt()
                                    "ml", "milliliter", "milliliters" -> n.toInt()
                                    else -> (n * 250).toInt()
                                }
                            } else 250
                        }
                        filledFields["amount_ml"] = amountMl
                    }
                }
                "wellbeing_sleep" -> {
                    DexterIntentRouter.extractSleep(normText)?.let { s ->
                        filledFields.putIfAbsent("bedtime", s.bedtime)
                        filledFields.putIfAbsent("waketime", s.waketime)
                        filledFields.putIfAbsent("duration_text", s.durationText)
                        filledFields.putIfAbsent("quality_label", s.qualityLabel)
                    }
                }
                "wellbeing_mood" -> {
                    if (!filledFields.containsKey("mood")) {
                        DexterIntentRouter.extractMood(normText)?.let { m ->
                            filledFields["mood"] = m.mood
                            filledFields.putIfAbsent("energy_level", m.energyLevel)
                        }
                    }
                }
                "projects" -> {
                    if (!filledFields.containsKey("deadline")) {
                        val dm = java.util.regex.Pattern.compile("deadline\\s+(?:of|to|for|as|is)\\s+(.+)$", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(normText)
                        if (dm.find()) {
                            dm.group(1)?.trim()?.takeIf { it.isNotBlank() }?.let { filledFields["deadline"] = it }
                        }
                    }
                    if (op == SegmentOp.CREATE && !filledFields.containsKey("name") && !targetQuery.isNullOrBlank()) {
                        filledFields["name"] = targetQuery
                    }
                }
                "tasks" -> {
                    if (op == SegmentOp.CREATE && !filledFields.containsKey("title")) {
                        val candidateTitle = targetQuery?.takeIf { it.isNotBlank() } ?: normText
                        if (candidateTitle.isNotBlank()) {
                            filledFields["title"] = candidateTitle.replaceFirstChar { it.uppercase() }
                        }
                    }
                    if (!filledFields.containsKey("priority")) {
                        val low = normText.lowercase()
                        when {
                            low.contains("critical") || low.contains("asap") -> filledFields["priority"] = "CRITICAL"
                            low.contains("urgent") || low.contains("high priority") -> filledFields["priority"] = "HIGH"
                            low.contains("low priority") -> filledFields["priority"] = "LOW"
                        }
                    }
                }
                "finance_transactions" -> {
                    if (op == SegmentOp.CREATE) {
                        DexterIntentRouter.extractFinance(normText)?.let { f ->
                            filledFields.putIfAbsent("amount_minor", f.amountMinor)
                            filledFields.putIfAbsent("description", f.description)
                            filledFields.putIfAbsent("category", f.category)
                            filledFields.putIfAbsent("type", f.type)
                        }
                    }
                }
                "alarms" -> {
                    if (op == SegmentOp.CREATE) {
                        DexterIntentRouter.extractReminderPublic(normText)?.let { (lbl, ms) ->
                            filledFields.putIfAbsent("label", lbl)
                            filledFields.putIfAbsent("alarm_time", ms)
                        }
                    }
                }
                "goals" -> {
                    if (op == SegmentOp.CREATE && !filledFields.containsKey("title")) {
                        val g = DexterIntentRouter.extractGoal(normText)
                        if (g != null) {
                            filledFields["title"] = g.title
                            filledFields.putIfAbsent("category", g.category)
                        } else if (!targetQuery.isNullOrBlank()) {
                            filledFields["title"] = targetQuery
                        }
                    }
                }
                "project_milestones" -> {
                    if (op == SegmentOp.CREATE && !filledFields.containsKey("title") && !targetQuery.isNullOrBlank()) {
                        filledFields["title"] = targetQuery
                    }
                }
                "finance_accounts" -> {
                    if (op == SegmentOp.CREATE && !filledFields.containsKey("name") && !targetQuery.isNullOrBlank()) {
                        filledFields["name"] = targetQuery
                    }
                }
                "journal_entries" -> {
                    if (op == SegmentOp.CREATE && !filledFields.containsKey("content")) {
                        val j = DexterIntentRouter.extractJournalNote(normText)
                        if (j != null) {
                            filledFields.putIfAbsent("content", j.content)
                            filledFields.putIfAbsent("title", j.title)
                            filledFields.putIfAbsent("mood", j.mood)
                            filledFields.putIfAbsent("category", j.category)
                        } else if (!targetQuery.isNullOrBlank()) {
                            filledFields["content"] = targetQuery
                        }
                    }
                }
                "schedule_blocks" -> {
                    if (op == SegmentOp.CREATE) {
                        DexterIntentRouter.extractScheduleBlock(normText)?.let { sb ->
                            filledFields.putIfAbsent("title", sb.title)
                            filledFields.putIfAbsent("start_time", sb.startTime)
                            filledFields.putIfAbsent("end_time", sb.endTime)
                            filledFields.putIfAbsent("category", sb.category)
                        }
                        if (!filledFields.containsKey("title") && !targetQuery.isNullOrBlank()) {
                            filledFields["title"] = targetQuery
                        }
                    }
                }
                "relationship_people" -> {
                    if (op == SegmentOp.CREATE && !filledFields.containsKey("name")) {
                        val p = DexterIntentRouter.extractPerson(normText)
                        if (p != null) {
                            filledFields.putIfAbsent("name", p.name)
                            filledFields.putIfAbsent("relation_type", p.relationType)
                            if (p.phone.isNotBlank()) filledFields.putIfAbsent("phone", p.phone)
                        } else if (!targetQuery.isNullOrBlank()) {
                            filledFields["name"] = targetQuery
                        }
                    }
                }
                "relationship_interactions" -> {
                    if (op == SegmentOp.CREATE) {
                        val inter = DexterIntentRouter.extractInteraction(normText)
                        if (inter != null) {
                            val (personName, type, topic) = inter
                            val cleanNote = topic.ifBlank { "$type with $personName" }
                            filledFields.putIfAbsent("interaction_type", type)
                            filledFields.putIfAbsent("note", cleanNote)
                            filledFields.putIfAbsent("interaction_date", "Today")
                        } else if (!filledFields.containsKey("note") && !targetQuery.isNullOrBlank()) {
                            filledFields["note"] = targetQuery
                        }
                    }
                }
                "wellbeing_habits" -> {
                    if (op == SegmentOp.CREATE && !filledFields.containsKey("name")) {
                        val h = DexterIntentRouter.extractHabit(normText)
                        if (h != null) {
                            filledFields.putIfAbsent("name", h.name)
                            filledFields.putIfAbsent("frequency", h.frequency)
                            filledFields.putIfAbsent("reminder_time", h.reminderTime)
                            filledFields.putIfAbsent("category", h.category)
                        } else if (!targetQuery.isNullOrBlank()) {
                            filledFields["name"] = targetQuery
                        }
                    }
                }
                "knowledge_documents" -> {
                    if (op == SegmentOp.CREATE && !filledFields.containsKey("content")) {
                        val k = DexterIntentRouter.extractKnowledgeVault(normText)
                        if (k != null) {
                            filledFields.putIfAbsent("title", k.title)
                            filledFields.putIfAbsent("content", k.content)
                            filledFields.putIfAbsent("category", k.category)
                        } else if (!targetQuery.isNullOrBlank()) {
                            filledFields["content"] = targetQuery
                        }
                    }
                }
                "capture_events" -> {
                    if (op == SegmentOp.CREATE && !filledFields.containsKey("note_text")) {
                        val c = DexterIntentRouter.extractIntakeCapture(normText)
                        if (c != null) {
                            filledFields.putIfAbsent("note_text", c.noteText)
                            filledFields.putIfAbsent("category_tag", c.categoryTag)
                        } else if (!targetQuery.isNullOrBlank()) {
                            filledFields["note_text"] = targetQuery
                        }
                    }
                }
                "intake_schedules" -> {
                    if (op == SegmentOp.CREATE && !filledFields.containsKey("name") && !targetQuery.isNullOrBlank()) {
                        filledFields["name"] = targetQuery
                    }
                }
                "attention_events" -> {
                    if (op == SegmentOp.CREATE && !filledFields.containsKey("title")) {
                        val a = DexterIntentRouter.extractAttentionCreate(normText)
                        if (a != null) {
                            filledFields.putIfAbsent("title", a.first)
                            filledFields.putIfAbsent("urgency", a.second)
                        } else if (!targetQuery.isNullOrBlank()) {
                            filledFields["title"] = targetQuery
                        }
                    }
                }
                "system_rules" -> {
                    if (op == SegmentOp.CREATE && !filledFields.containsKey("rule_text")) {
                        val r = DexterIntentRouter.extractSystemRule(normText)
                        if (r != null) {
                            filledFields.putIfAbsent("rule_text", r.ruleText)
                            filledFields.putIfAbsent("enforcement_level", r.enforcementLevel)
                        } else if (!targetQuery.isNullOrBlank()) {
                            filledFields["rule_text"] = targetQuery
                        }
                    }
                }
                else -> {
                    if (op == SegmentOp.CREATE && filledFields.isEmpty() && !targetQuery.isNullOrBlank()) {
                        val reqCol = resolvedTarget.fieldSchemas.firstOrNull { it.requiredOnCreate && it.type == "string" }?.columnName
                            ?: resolvedTarget.displayColumn
                        filledFields[reqCol] = targetQuery
                    }
                }
            }
        }

        // Normalize all backfilled fields against the resolved table schema
        val normalizedOut = mutableMapOf<String, Any?>()
        for ((k, v) in filledFields) {
            if (v == null) continue
            val norm = normalizeFieldValue(finalSegId, k, v, resolvedTarget?.tableName)
            if (norm != null) {
                normalizedOut[norm.first] = norm.second
            } else {
                normalizedOut[k] = v
            }
        }

        return StructuredMatrixCommand(
            segment = finalSegId,
            op = op,
            targetQuery = targetQuery,
            fields = normalizedOut,
            tableName = finalTable
        )
    }
}
