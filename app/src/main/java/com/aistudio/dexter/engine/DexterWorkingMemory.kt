package com.aistudio.dexter.engine

/**
 * Short-term working memory for Dexter's voice loop (process-scoped + unit-test resettable).
 *
 * Tracks three bounded ephemereal structures:
 * 1. [lastActiveEntity] (3-minute TTL): Most recently created, updated, listed, or searched record,
 *    enabling follow-up pronouns like "make it high priority", "mark that done", or "delete it".
 * 2. [pendingSlotState] (60-second TTL): Stores an incomplete command when `MISSING_SLOT` fires
 *    (e.g. "set an alarm" -> "7 am", or "spent on coffee" -> "50 rupees") so the next reply completes it.
 * 3. [recentTurns] (ring buffer of last 4 turns): Passed into [DexterRagRetriever] for conversational
 *    continuity without blowing the tiny GGUF context budget.
 */
object DexterWorkingMemory {

    const val ACTIVE_ENTITY_TTL_MS = 180_000L // 3 minutes
    const val PENDING_SLOT_TTL_MS = 60_000L   // 60 seconds
    const val MAX_RECENT_TURNS = 4

    data class ActiveEntityRef(
        val segmentId: Int,
        val tableName: String,
        val recordId: Long? = null,
        val displayTitle: String,
        val updatedAtMs: Long = System.currentTimeMillis()
    )

    data class PendingSlotState(
        val incompleteIntent: String,
        val segmentId: Int,
        val tableName: String? = null,
        val partialSlots: Map<String, Any?> = emptyMap(),
        val missingSlotName: String,
        val promptText: String,
        val originalUtterance: String,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    data class TurnRecord(
        val userText: String,
        val dexterReply: String,
        val intent: String,
        val segmentId: Int,
        val timestampMs: Long = System.currentTimeMillis()
    )

    private var lastActiveEntity: ActiveEntityRef? = null
    private var pendingSlotState: PendingSlotState? = null
    private val recentTurns = ArrayDeque<TurnRecord>(MAX_RECENT_TURNS)

    private val REFERENTIAL_PRONOUN_REGEX = Regex(
        "\\b(?:it|that|that one|this one|the same)\\b",
        RegexOption.IGNORE_CASE
    )

    private val NEGATIVE_CANCEL_REGEX = Regex(
        "^(?:cancel|never mind|nevermind|stop|forget it|no|nothing)$",
        RegexOption.IGNORE_CASE
    )

    private val EXPLICIT_SEGMENT_NOUN_REGEX = Regex(
        "\\b(?:task|tasks|todo|goal|goals|project|projects|milestone|milestones|habit|habits|" +
            "alarm|alarms|reminder|reminders|note|notes|journal|expense|expenses|transaction|" +
            "spending|sleep|hydration|water|mood|contact|person|people|interaction|account|" +
            "alert|alerts|rule|rules|schedule|intake|capture)\\b",
        RegexOption.IGNORE_CASE
    )

    @Synchronized
    fun recordActiveEntity(
        segmentId: Int,
        tableName: String,
        recordId: Long?,
        displayTitle: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val cleanTitle = displayTitle.trim()
        if (cleanTitle.isBlank()) return
        lastActiveEntity = ActiveEntityRef(
            segmentId = segmentId,
            tableName = tableName,
            recordId = recordId,
            displayTitle = cleanTitle,
            updatedAtMs = nowMs
        )
    }

    @Synchronized
    fun getActiveEntity(nowMs: Long = System.currentTimeMillis()): ActiveEntityRef? {
        val current = lastActiveEntity ?: return null
        if (nowMs - current.updatedAtMs > ACTIVE_ENTITY_TTL_MS) {
            lastActiveEntity = null
            return null
        }
        return current
    }

    @Synchronized
    fun setPendingSlot(state: PendingSlotState) {
        pendingSlotState = state
    }

    @Synchronized
    fun getPendingSlot(nowMs: Long = System.currentTimeMillis()): PendingSlotState? {
        val current = pendingSlotState ?: return null
        if (nowMs - current.createdAtMs > PENDING_SLOT_TTL_MS) {
            pendingSlotState = null
            return null
        }
        return current
    }

    @Synchronized
    fun clearPendingSlot() {
        pendingSlotState = null
    }

    /**
     * Attempts to merge a short slot-answering follow-up (like "7 am" or "50 rupees")
     * with the saved [pendingSlotState]. Returns the merged command string if applicable,
     * consuming [pendingSlotState]. Returns null if the user starts a fresh full command
     * or no active pending slot exists.
     */
    @Synchronized
    fun tryCompletePendingSlot(
        followUpText: String,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        val pending = getPendingSlot(nowMs) ?: return null
        val cleanFollowUp = followUpText.trim()
        if (cleanFollowUp.isBlank()) return null

        if (NEGATIVE_CANCEL_REGEX.matches(cleanFollowUp)) {
            pendingSlotState = null
            return null
        }

        // If user moved on to an unrelated multi-word verb command, let it route normally
        val lower = cleanFollowUp.lowercase()
        val startsNewFullCommand = lower.matches(
            Regex("^(?:create|add|set|log|list|show|count|how many|delete|remove|cancel|mark|complete|undo)\\b.*")
        ) && cleanFollowUp.split(Regex("\\s+")).size >= 3
        if (startsNewFullCommand) {
            pendingSlotState = null
            return null
        }

        val merged: String? = when (pending.incompleteIntent) {
            "CREATE_ALARM" -> {
                val looksLikeTime = Regex(
                    "\\b(?:\\d{1,2}(?::\\d{2})?\\s*(?:am|pm|a\\.m\\.|p\\.m\\.)?|morning|evening|tonight|tomorrow|noon|midnight)\\b",
                    RegexOption.IGNORE_CASE
                ).containsMatchIn(cleanFollowUp) || Regex("^\\d{1,2}(?::\\d{2})?$").matches(cleanFollowUp)
                if (!looksLikeTime) null
                else {
                    val base = pending.originalUtterance.trim()
                    if (base.contains(" for ", ignoreCase = true) || base.contains(" to ", ignoreCase = true)) {
                        "$base at $cleanFollowUp"
                    } else {
                        "$base for $cleanFollowUp"
                    }
                }
            }
            "LOG_EXPENSE", "LOG_TRANSACTION" -> {
                val hasAmount = Regex("\\d").containsMatchIn(cleanFollowUp)
                if (!hasAmount) null
                else {
                    val baseLower = pending.originalUtterance.trim().lowercase()
                    val onMatch = Regex("^(?:i\\s+)?(?:spent|paid|bought|log|record|add)\\s+(?:an?\\s+)?(?:expense|transaction|spending)?\\s*(?:on|for)?\\s*(.+)$")
                        .find(baseLower)
                    val subject = onMatch?.groupValues?.getOrNull(1)?.trim()
                        ?.takeIf { it.isNotBlank() && it !in setOf("expense", "transaction", "spending", "on", "for") }
                    if (!subject.isNullOrBlank()) {
                        "spent $cleanFollowUp on $subject"
                    } else {
                        "spent $cleanFollowUp"
                    }
                }
            }
            else -> "${pending.originalUtterance.trim()} $cleanFollowUp"
        }

        return if (merged != null) {
            pendingSlotState = null
            merged
        } else {
            null
        }
    }

    /**
     * Rewrites referential pronouns ("make it high priority", "delete that", "mark it done")
     * using [lastActiveEntity] when no explicit entity noun is named in the utterance.
     */
    @Synchronized
    fun resolveReferentialPronouns(
        normalizedInput: String,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val active = getActiveEntity(nowMs) ?: return normalizedInput
        val lower = normalizedInput.lowercase().trim()
        if (!REFERENTIAL_PRONOUN_REGEX.containsMatchIn(lower)) return normalizedInput

        // Never rewrite "undo that" (it maps to 2-minute DB rollback!) or conversational greetings
        if (lower == "undo" || lower == "undo that" || lower.startsWith("undo ")) return normalizedInput
        if (lower.startsWith("how many") || lower.startsWith("what is") || lower.startsWith("who ")) {
            return normalizedInput
        }

        // Only rewrite when the user is clearly referring back to the active entity
        val isActionFollowUp = lower.matches(
            Regex("^(?:make|set|change|update|edit|mark|complete|finish|close|done|delete|remove|cancel|rename)\\b.*")
        )
        if (!isActionFollowUp) return normalizedInput

        // Skip if the speaker already named an explicit domain noun ("delete that alarm")
        if (EXPLICIT_SEGMENT_NOUN_REGEX.containsMatchIn(lower)) return normalizedInput

        val entityNoun = singularNounFor(active.segmentId, active.tableName)
        val replacement = "$entityNoun ${active.displayTitle}".trim()
        return normalizedInput.replace(
            Regex("\\b(?:that one|this one|the same|that|it)\\b", RegexOption.IGNORE_CASE),
            replacement
        ).replace(Regex("\\s+"), " ").trim()
    }

    @Synchronized
    fun recordTurn(
        userText: String,
        dexterReply: String,
        intent: String,
        segmentId: Int,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (userText.isBlank()) return
        if (recentTurns.size >= MAX_RECENT_TURNS) {
            recentTurns.removeFirst()
        }
        recentTurns.addLast(
            TurnRecord(
                userText = userText.trim(),
                dexterReply = dexterReply.trim(),
                intent = intent,
                segmentId = segmentId,
                timestampMs = nowMs
            )
        )
    }

    @Synchronized
    fun getRecentTurns(limit: Int = MAX_RECENT_TURNS): List<TurnRecord> {
        if (limit <= 0) return emptyList()
        return recentTurns.toList().takeLast(limit)
    }

    @Synchronized
    fun describeActiveEntity(): String {
        val e = getActiveEntity() ?: return "none"
        return "seg=${e.segmentId}/${e.tableName}:'${e.displayTitle}'"
    }

    @Synchronized
    fun describePendingSlot(): String {
        val p = getPendingSlot() ?: return "none"
        return "${p.incompleteIntent}(missing=${p.missingSlotName})"
    }

    @Synchronized
    fun clear() {
        lastActiveEntity = null
        pendingSlotState = null
        recentTurns.clear()
    }

    private fun singularNounFor(segmentId: Int, tableName: String): String = when (tableName.lowercase()) {
        "tasks" -> "task"
        "projects" -> "project"
        "project_milestones" -> "milestone"
        "goals" -> "goal"
        "finance_transactions", "financial_records" -> "expense"
        "finance_accounts" -> "account"
        "journal_entries" -> "journal"
        "alarms" -> "alarm"
        "schedule_blocks" -> "schedule block"
        "relationship_people" -> "contact"
        "relationship_interactions" -> "interaction"
        "wellbeing_sleep" -> "sleep"
        "wellbeing_hydration" -> "hydration"
        "wellbeing_mood" -> "mood"
        "wellbeing_habits", "habits" -> "habit"
        "knowledge_documents", "knowledge_notes" -> "note"
        "capture_events", "intake_captures" -> "intake"
        "intake_schedules" -> "intake schedule"
        "attention_events" -> "alert"
        "briefing_runs" -> "briefing"
        "system_rules" -> "rule"
        "audit" -> "audit log"
        else -> when (segmentId) {
            1 -> "task"
            2 -> "project"
            3 -> "goal"
            4 -> "expense"
            5 -> "journal"
            6 -> "alarm"
            7 -> "schedule block"
            8 -> "contact"
            9 -> "mood"
            10 -> "habit"
            11 -> "note"
            12 -> "intake"
            13 -> "alert"
            14 -> "briefing"
            15 -> "rule"
            16 -> "audit log"
            else -> "record"
        }
    }
}
