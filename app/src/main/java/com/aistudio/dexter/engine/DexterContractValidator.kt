package com.aistudio.dexter.engine

import com.aistudio.dexter.data.model.Priority
import com.aistudio.dexter.data.model.RuleItem

open class ContractException(message: String) : Exception(message)
class ContractValidationError(message: String) : ContractException(message)
class ConfidenceTooLowException(message: String) : ContractException(message)
class ConfirmationRequiredException(val prompt: String) : ContractException(prompt)

data class ActionContract(
    val intent: String,
    val parameters: Map<String, Any?> = emptyMap(),
    val actorType: String = "USER",
    val confirmed: Boolean = false,
    val requestId: String? = null
)

data class ValidatedEnvelope(
    val requestId: String,
    val confidence: Double,
    val needsClarification: Boolean,
    val action: ActionContract?,
    val clarificationPrompt: String? = null
)

object DexterContractValidator {

    const val DEFAULT_CONFIDENCE_THRESHOLD = 0.30

    // All Dexter tools across all 16 database segments + Matrix CRUD (both snake_case and UPPER_SNAKE_CASE)
    val TOOL_NAME_TO_INTENT: Map<String, String> = mapOf(
        // Segment 1: Tasks
        "create_task" to "CREATE_TASK",
        "list_pending_tasks" to "LIST_PENDING_TASKS",
        "search_tasks" to "SEARCH_TASKS",
        "complete_task" to "COMPLETE_TASK",
        "complete_task_title" to "COMPLETE_TASK_TITLE",
        "user_report_task_completion" to "USER_REPORT_TASK_COMPLETION",
        "cancel_task" to "CANCEL_TASK",
        "cancel_task_title" to "CANCEL_TASK_TITLE",
        "complete_all_tasks" to "COMPLETE_ALL_TASKS",
        "list_completed_tasks" to "LIST_COMPLETED_TASKS",
        // Segment 2: Projects & Milestones
        "create_project" to "CREATE_PROJECT",
        "list_projects" to "LIST_PROJECTS",
        "create_milestone" to "CREATE_MILESTONE",
        "complete_milestone" to "COMPLETE_MILESTONE",
        "update_project_deadline" to "UPDATE_PROJECT_DEADLINE",
        "get_project_status" to "GET_PROJECT_STATUS",
        // Segment 3: Goals
        "create_goal" to "CREATE_GOAL",
        "list_goals" to "LIST_GOALS",
        // Segment 4: Finance
        "log_expense" to "LOG_EXPENSE",
        "log_transaction" to "LOG_TRANSACTION",
        "summarize_expenses" to "SUMMARIZE_EXPENSES",
        // Segment 5: Journal
        "log_journal" to "LOG_JOURNAL",
        "list_journal" to "LIST_JOURNAL",
        // Segment 6: Alarms
        "create_alarm" to "CREATE_ALARM",
        "set_alarm" to "CREATE_ALARM",
        "create_reminder" to "CREATE_ALARM",
        "list_alarms" to "LIST_ALARMS",
        "cancel_alarms" to "CANCEL_ALARMS",
        "alarm_snooze" to "ALARM_SNOOZE",
        "alarm_dismiss" to "ALARM_DISMISS",
        "alarm_i_am_awake" to "ALARM_I_AM_AWAKE",
        // Segment 7: Schedule
        "create_schedule_block" to "CREATE_SCHEDULE_BLOCK",
        "list_schedule" to "LIST_SCHEDULE",
        // Segment 8: People
        "create_person" to "CREATE_PERSON",
        "log_interaction" to "LOG_INTERACTION",
        "list_people" to "LIST_PEOPLE",
        // Segment 9: Health
        "log_hydration" to "LOG_HYDRATION",
        "get_hydration" to "GET_HYDRATION",
        "log_sleep" to "LOG_SLEEP",
        "list_sleep" to "LIST_SLEEP",
        "log_mood" to "LOG_MOOD",
        "list_moods" to "LIST_MOODS",
        // Segment 10: Habits
        "create_habit" to "CREATE_HABIT",
        "complete_habit" to "COMPLETE_HABIT",
        "list_habits" to "LIST_HABITS",
        // Segment 11: Knowledge Vault
        "save_knowledge" to "SAVE_KNOWLEDGE",
        "query_knowledge" to "QUERY_KNOWLEDGE",
        // Segment 12: Raw Intake
        "capture_intake" to "CAPTURE_INTAKE",
        "list_intake" to "LIST_INTAKE",
        // Segment 13: Attention Feed
        "create_attention" to "CREATE_ATTENTION",
        "list_attention" to "LIST_ATTENTION",
        "acknowledge_attention" to "ACKNOWLEDGE_ATTENTION",
        // Segment 14: Briefings
        "daily_briefing" to "DAILY_BRIEFING",
        "evening_summary" to "EVENING_SUMMARY",
        // Segment 15: Safety Rules
        "create_rule" to "CREATE_RULE",
        "list_rules" to "LIST_RULES",
        // Segment 16: Audit
        "list_audit" to "LIST_AUDIT",
        // Uniform 16-Segment Matrix CRUD & Orchestration
        "matrix_create" to "MATRIX_CREATE",
        "matrix_count" to "MATRIX_COUNT",
        "matrix_list" to "MATRIX_LIST",
        "matrix_search" to "MATRIX_SEARCH",
        "matrix_update" to "MATRIX_UPDATE",
        "matrix_delete" to "MATRIX_DELETE",
        "undo_last_action" to "UNDO_LAST_ACTION",
        "undo" to "UNDO_LAST_ACTION",
        "system_diagnostic_status" to "SYSTEM_DIAGNOSTIC_STATUS",
        "decompose_plan_async" to "DECOMPOSE_PLAN_ASYNC",
        "conversational_reasoning" to "CONVERSATIONAL_REASONING",
        "synthesize_reply" to "SYNTHESIZE_REPLY",
        "general" to "GENERAL",
        "negation_safety" to "NEGATION_SAFETY"
    )

    val ALLOWED_INTENTS: Set<String> = TOOL_NAME_TO_INTENT.values.toSet()

    val DESTRUCTIVE_INTENTS: Set<String> = setOf(
        "COMPLETE_TASK",
        "CANCEL_TASK",
        "COMPLETE_ALL_TASKS",
        "CANCEL_ALARMS"
    )

    val ALLOWED_ACTORS: Set<String> = setOf("USER", "DEXTER", "SYSTEM", "AUTOMATION")

    fun normalizeIntent(name: String): String {
        val trimmed = name.trim()
        val lower = trimmed.lowercase()
        return TOOL_NAME_TO_INTENT[lower] ?: trimmed.uppercase()
    }

    fun isDestructive(intent: String): Boolean {
        return DESTRUCTIVE_INTENTS.contains(normalizeIntent(intent))
    }

    fun isFinanceDeletion(action: ActionContract): Boolean {
        val norm = normalizeIntent(action.intent)
        if (norm == "DELETE_TRANSACTION") return true
        if (norm == "MATRIX_DELETE") {
            val segId = (action.parameters["segment"] as? Number)?.toInt()
            val tbl = (action.parameters["table"] as? String)?.trim()?.lowercase()
            return segId == 4 || tbl == "finance_transactions" || tbl == "finance_accounts"
        }
        return false
    }

    /**
     * Enforces enabled `Strict` Segment 15 rules inside the contract validator & T1 executor.
     */
    fun enforceSystemRules(action: ActionContract, activeRules: List<RuleItem>) {
        if (activeRules.isEmpty() || action.confirmed) return
        val norm = normalizeIntent(action.intent)
        val isAnyDelete = norm in setOf("CANCEL_TASK", "CANCEL_TASK_TITLE", "CANCEL_ALARMS", "MATRIX_DELETE", "DELETE_TRANSACTION")
        if (!isAnyDelete) return

        val financeDel = isFinanceDeletion(action)
        for (rule in activeRules) {
            if (!rule.isEnabled || !rule.enforcementLevel.equals("Strict", ignoreCase = true)) continue
            val lower = rule.ruleText.lowercase()
            val asksConfirm = lower.contains("confirm") || lower.contains("pin") || lower.contains("approval") || lower.contains("verify")
            if (!asksConfirm) continue
            val matchesFinance = lower.contains("finance") || lower.contains("expense") || lower.contains("transaction") || lower.contains("money") || lower.contains("spend")
            val matchesGeneralDelete = !matchesFinance && lower.contains("delete")
            if ((financeDel && matchesFinance) || matchesGeneralDelete) {
                val actionLabel = if (financeDel) "deleting finance records" else "deleting this record"
                throw ConfirmationRequiredException("Strict rule active (${rule.ruleText.trim()}): Confirm before $actionLabel?")
            }
        }
    }

    /**
     * Port of validate_envelope from qwen_contract.py.
     */
    fun validateEnvelope(
        envelope: Map<String, Any?>,
        confidenceThreshold: Double = DEFAULT_CONFIDENCE_THRESHOLD
    ): ValidatedEnvelope {
        val requestId = (envelope["request_id"] as? String)?.trim() ?: "req_local"
        val confidence = (envelope["confidence"] as? Number)?.toDouble() ?: 1.0
        val needsClarification = (envelope["needs_clarification"] as? Boolean) ?: false

        // Rule: confidence < 0.30 -> reject/clarify
        if (confidence < confidenceThreshold) {
            return ValidatedEnvelope(
                requestId = requestId,
                confidence = confidence,
                needsClarification = true,
                action = null,
                clarificationPrompt = "I'm not quite confident in that request. Could you please clarify?"
            )
        }

        if (needsClarification) {
            val prompt = (envelope["clarification_prompt"] as? String)?.trim()
                ?: "I need some clarification to execute that."
            return ValidatedEnvelope(
                requestId = requestId,
                confidence = confidence,
                needsClarification = true,
                action = null,
                clarificationPrompt = prompt
            )
        }

        @Suppress("UNCHECKED_CAST")
        val rawAction = envelope["action"] as? Map<String, Any?>
            ?: throw ContractValidationError("Missing 'action' object in proposal envelope.")

        val action = parseAndValidateAction(rawAction, requestId)

        return ValidatedEnvelope(
            requestId = requestId,
            confidence = confidence,
            needsClarification = false,
            action = action
        )
    }

    /**
     * Parses, sanitizes, and checks anti-hallucination constraints on action payload.
     */
    fun parseAndValidateAction(
        rawAction: Map<String, Any?>,
        requestId: String? = null,
        activeRules: List<RuleItem> = emptyList()
    ): ActionContract {
        val rawName = (rawAction["intent"] as? String)
            ?: (rawAction["name"] as? String)
            ?: throw ContractValidationError("Action 'intent' or tool 'name' is required.")

        val intent = normalizeIntent(rawName)
        if (!ALLOWED_INTENTS.contains(intent)) {
            throw ContractValidationError("Unsupported action or tool intent: $rawName")
        }

        val actorType = (rawAction["actor_type"] as? String)?.trim()?.uppercase() ?: "USER"
        if (!ALLOWED_ACTORS.contains(actorType)) {
            throw ContractValidationError("Unsupported actor type: $actorType")
        }

        val confirmed = (rawAction["confirmed"] as? Boolean) ?: false

        @Suppress("UNCHECKED_CAST")
        val rawParams = (rawAction["parameters"] as? Map<String, Any?>) ?: emptyMap()
        val sanitizedParams = sanitizeParameters(intent, rawParams)

        val contract = ActionContract(
            intent = intent,
            parameters = sanitizedParams,
            actorType = actorType,
            confirmed = confirmed,
            requestId = requestId ?: (rawAction["request_id"] as? String)
        )
        enforceSystemRules(contract, activeRules)
        return contract
    }

    /**
     * Single canonical adapter mapping router/model parameter aliases
     * (e.g. taskId, amountRupees, amountMinor, alarmTime) to canonical contract keys.
     */
    fun normalizeActionParameters(rawParams: Map<String, Any?>): MutableMap<String, Any?> {
        val out = mutableMapOf<String, Any?>()
        rawParams.forEach { (k, v) ->
            when (k) {
                "taskId" -> if (!out.containsKey("task_id")) out["task_id"] = v
                "amountRupees" -> out["amount"] = v
                "amountMinor" -> {
                    out["amountMinor"] = v
                    if (!out.containsKey("amount") && !rawParams.containsKey("amount") && !rawParams.containsKey("amountRupees")) {
                        val minorNum = when (v) {
                            is Number -> v.toDouble()
                            is String -> v.toDoubleOrNull()
                            else -> null
                        }
                        if (minorNum != null) out["amount"] = minorNum / 100.0
                    }
                }
                "alarmTime", "time_millis" -> {
                    out[k] = v
                    if (!out.containsKey("alarm_time")) out["alarm_time"] = v
                }
                else -> out[k] = v
            }
        }
        return out
    }

    private fun sanitizeParameters(
        intent: String,
        rawParams: Map<String, Any?>
    ): Map<String, Any?> {
        val params = normalizeActionParameters(rawParams)
        val sanitized = params.toMutableMap()

        when (intent) {
            "CREATE_TASK" -> {
                // ID Safety: The AI model must NEVER invent or supply a task ID on creation
                if (params.containsKey("id") || params.containsKey("task_id")) {
                    throw ContractValidationError("Model hallucination detected: AI cannot invent database IDs during task creation.")
                }

                val title = requireText(params, "title", maxLen = 500)
                sanitized["title"] = title

                val rawPriority = params["priority"]
                val priority = when (rawPriority) {
                    is Priority -> rawPriority
                    is String -> {
                        val s = rawPriority.trim().uppercase().ifBlank { "NORMAL" }
                        try {
                            Priority.valueOf(s)
                        } catch (_: Exception) {
                            throw ContractValidationError("Invalid task priority: $s")
                        }
                    }
                    null -> Priority.NORMAL
                    else -> throw ContractValidationError("Invalid task priority: $rawPriority")
                }
                sanitized["priority"] = priority

                params["project_id"]?.let {
                    sanitized["project_id"] = requirePositiveLong(it, "project_id")
                }
                for (key in listOf("due_at", "scheduled_start", "scheduled_end", "estimated_duration_seconds")) {
                    params[key]?.let {
                        sanitized[key] = requirePositiveLong(it, key)
                    }
                }
            }

            "COMPLETE_TASK", "USER_REPORT_TASK_COMPLETION", "CANCEL_TASK" -> {
                val rawId = params["task_id"] ?: params["id"]
                    ?: throw ContractValidationError("Parameter 'task_id' is required for $intent.")
                val taskId = requirePositiveLong(rawId, "task_id")
                sanitized["task_id"] = taskId
            }

            "LOG_EXPENSE", "LOG_TRANSACTION" -> {
                val amountRaw = params["amount"] ?: params["amountRupees"] ?: (params["amountMinor"] as? Number)?.let { it.toDouble() / 100.0 }
                    ?: throw ContractValidationError("Expense amount must be greater than zero.")
                val amountDouble = when (amountRaw) {
                    is Number -> amountRaw.toDouble()
                    is String -> amountRaw.toDoubleOrNull()
                        ?: throw ContractValidationError("Invalid financial amount: $amountRaw")
                    else -> throw ContractValidationError("Parameter 'amount' must be numeric.")
                }
                if (amountDouble <= 0.0) {
                    throw ContractValidationError("Expense amount must be greater than zero.")
                }
                val minorLong = (params["amountMinor"] as? Number)?.toLong() ?: (amountDouble * 100.0).toLong()
                if (amountDouble > 1_000_000.0 || minorLong > 100_000_000L) {
                    throw ContractValidationError("Expense amount exceeds single transaction safety threshold (₹1,000,000).")
                }
                sanitized["amount"] = amountDouble
                sanitized["amountMinor"] = minorLong
                sanitized["description"] = requireText(params, "description", maxLen = 500)
                sanitized["category"] = (params["category"] as? String)?.trim()?.ifBlank { null } ?: "General"
                sanitized["type"] = (params["type"] as? String)?.trim()?.uppercase() ?: if (intent == "LOG_EXPENSE") "DEBIT" else "CREDIT"
                sanitized["payment_mode"] = (params["payment_mode"] as? String)?.trim()?.ifBlank { null } ?: "UPI"
            }

            "LOG_JOURNAL" -> {
                sanitized["content"] = requireText(params, "content", maxLen = 5000)
                params["title"]?.let { sanitized["title"] = it.toString().trim() }
                params["mood"]?.let { sanitized["mood"] = it.toString().trim() }
                params["category"]?.let { sanitized["category"] = it.toString().trim() }
            }

            "CREATE_GOAL" -> {
                if (params.containsKey("id") || params.containsKey("goal_id")) {
                    throw ContractValidationError("Model hallucination detected: AI cannot invent goal IDs.")
                }
                val title = (params["title"] as? String)?.trim()?.ifBlank { null }
                    ?: (params["name"] as? String)?.trim()?.ifBlank { null }
                    ?: throw ContractValidationError("Parameter 'title' is required.")
                sanitized["title"] = title
                sanitized["name"] = title
            }

            "CREATE_PROJECT" -> {
                if (params.containsKey("id") || params.containsKey("project_id")) {
                    throw ContractValidationError("Model hallucination detected: AI cannot invent project IDs.")
                }
                sanitized["name"] = requireText(params, "name", maxLen = 500)
            }

            "CREATE_ATTENTION" -> {
                sanitized["title"] = requireText(params, "title", maxLen = 500)
                sanitized["urgency"] = (params["urgency"] as? String)?.trim()?.ifBlank { null } ?: "Normal"
            }

            "CREATE_ALARM" -> {
                if (params.containsKey("id") || params.containsKey("alarm_id")) {
                    throw ContractValidationError("Model hallucination detected: AI cannot invent alarm IDs.")
                }
                val rawTime = params["alarmTime"] ?: params["alarm_time"] ?: params["time_millis"]
                val parsedTime = when (rawTime) {
                    is Number -> rawTime.toLong()
                    is String -> rawTime.toLongOrNull()
                    else -> null
                } ?: throw ContractValidationError("Couldn't set alarm — what time should it ring?")
                if (parsedTime <= 0L) {
                    throw ContractValidationError("Couldn't set alarm — what time should it ring?")
                }
                sanitized["alarm_time"] = parsedTime
                sanitized["alarmTime"] = parsedTime
                sanitized["label"] = (params["label"] as? String)?.trim()?.ifBlank { null } ?: "Reminder"
                sanitized["repeat_days"] = (params["repeat_days"] as? String)?.trim() ?: ""
            }

            "MATRIX_CREATE", "MATRIX_COUNT", "MATRIX_LIST", "MATRIX_SEARCH", "MATRIX_UPDATE", "MATRIX_DELETE" -> {
                val rawSeg = params["segment"] ?: params["segment_id"]
                val segId = (rawSeg as? Number)?.toInt() ?: rawSeg?.toString()?.toIntOrNull()
                    ?: throw ContractValidationError("Parameter 'segment' (1..16) is required for $intent.")
                val explicitTable = (params["table"] as? String)?.trim()?.ifBlank { null }
                if (explicitTable != null && !DexterCapabilityMatrix.isValidTableForSegment(segId, explicitTable)) {
                    throw ContractValidationError("Unknown or hallucinated table '$explicitTable' for segment #$segId.")
                }
                val target = DexterCapabilityMatrix.resolveTarget(segId, explicitTable)
                    ?: throw ContractValidationError("Unknown segment #$segId for $intent.")
                val seg = target.segment
                sanitized["segment"] = segId
                target.subTable?.let { sanitized["table"] = it.tableName }

                val requiredOp = when (intent) {
                    "MATRIX_CREATE" -> SegmentOp.CREATE
                    "MATRIX_COUNT" -> SegmentOp.COUNT
                    "MATRIX_LIST" -> SegmentOp.LIST
                    "MATRIX_SEARCH" -> SegmentOp.SEARCH
                    "MATRIX_UPDATE" -> SegmentOp.UPDATE
                    else -> SegmentOp.DELETE
                }
                if (!seg.supportedOps.contains(requiredOp)) {
                    throw ContractValidationError("Segment '${seg.segmentTitle}' does not support ${requiredOp.name}.")
                }

                params["filter_status"]?.let { sanitized["filter_status"] = it.toString().trim() }
                val targetQuery = (params["target_query"] as? String)?.trim()
                if ((intent == "MATRIX_UPDATE" || intent == "MATRIX_DELETE") && targetQuery.isNullOrBlank()) {
                    throw ContractValidationError("Please specify which record in ${seg.segmentTitle} you want to ${requiredOp.name.lowercase()}.")
                }
                if (!targetQuery.isNullOrBlank()) {
                    sanitized["target_query"] = targetQuery
                }
                @Suppress("UNCHECKED_CAST")
                val fields = (params["fields"] as? Map<String, Any?>) ?: emptyMap()
                if (intent == "MATRIX_UPDATE" && fields.isEmpty()) {
                    throw ContractValidationError("Please specify what field or value to update in ${seg.segmentTitle}.")
                }
                if (intent == "MATRIX_CREATE") {
                    for (fs in target.fieldSchemas.filter { it.requiredOnCreate }) {
                        val present = fields.entries.any { (k, v) ->
                            v != null && v.toString().isNotBlank() &&
                                (k.equals(fs.columnName, true) || fs.paramAliases.any { it.equals(k, true) })
                        }
                        if (!present) {
                            throw ContractValidationError("Missing required field '${fs.columnName}' for ${seg.segmentTitle}.")
                        }
                    }
                }
                sanitized["fields"] = fields
                if (intent == "MATRIX_CREATE" && segId == 4 && target.tableName == "finance_transactions") {
                    val minorAmt = (fields["amount_minor"] as? Number)?.toLong()
                        ?: ((fields["amount"] as? Number)?.toDouble()?.times(100.0))?.toLong()
                        ?: 0L
                    if (minorAmt <= 0L) throw ContractValidationError("Finance amount_minor must be > 0.")
                    if (minorAmt > 100_000_000L) throw ContractValidationError("Expense amount exceeds single transaction safety threshold (₹1,000,000).")
                }
                if (params["is_bulk"] == true || targetQuery.equals("ALL", ignoreCase = true)) {
                    sanitized["is_bulk"] = true
                }
            }
        }

        return sanitized
    }

    private fun requireText(params: Map<String, Any?>, name: String, maxLen: Int): String {
        val value = params[name]
        if (value !is String || value.trim().isEmpty()) {
            throw ContractValidationError("Parameter '$name' is required.")
        }
        val trimmed = value.trim()
        if (trimmed.length > maxLen) {
            throw ContractValidationError("Parameter '$name' exceeds maximum length of $maxLen characters.")
        }
        return trimmed
    }

    private fun requirePositiveLong(value: Any?, name: String): Long {
        if (value == null) {
            throw ContractValidationError("Parameter '$name' is required.")
        }
        val num = when (value) {
            is Number -> value.toLong()
            is String -> value.toLongOrNull()
                ?: throw ContractValidationError("Parameter '$name' must be an integer.")
            else -> throw ContractValidationError("Parameter '$name' must be an integer.")
        }
        if (num <= 0) {
            throw ContractValidationError("Parameter '$name' must be a valid positive integer > 0.")
        }
        return num
    }
}
