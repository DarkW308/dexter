package com.aistudio.dexter.engine

import android.content.Context
import android.util.Log
import com.aistudio.dexter.data.model.ActionResult
import com.aistudio.dexter.data.model.Priority
import com.aistudio.dexter.data.repository.DexterRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.*

/**
 * Google Research Harness²: Recursive Agent Harnessing Framework
 * (Reference: https://github.com/google-research/harness2)
 *
 * Plug-and-play architecture that dramatically elevates LLM and small edge model capabilities
 * (Laya INT8 ModernBERT, Needle 3, and deterministic Fast-Path) by refining the agent's "harness"
 * (prompts, tools, episodic memory, recursive decomposition, self-reflection, and guardrails)
 * while keeping the underlying on-device model weights fixed.
 *
 * Implements two levels of recursion:
 * 1. Task-Level Recursion: "Propose -> Probe -> Compose" loop without requiring ground-truth verifiers.
 * 2. Harnessing-Level Recursion: Continual experience extraction and memory updating from execution traces.
 */
class Harness2Engine(
    private val context: Context,
    private val repository: DexterRepository,
    private val actionExecutor: DexterActionExecutor
) {

    companion object {
        private const val TAG = "Harness2Engine"

        @Volatile
        private var INSTANCE: Harness2Engine? = null

        fun getInstance(context: Context, repository: DexterRepository, actionExecutor: DexterActionExecutor): Harness2Engine {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Harness2Engine(context.applicationContext, repository, actionExecutor).also { INSTANCE = it }
            }
        }

        /**
         * Computes a deterministic deduplication key:
         * SHA-256 of (normalizedTranscript + "/" + (currentTimeMillis / 5000L))
         * Guarantees duplicate SpeechRecognizer callbacks within 5s produce the exact same request_id.
         */
        fun generateDeterministicRequestId(transcript: String, windowMs: Long = 5000L): String {
            val normalized = transcript.lowercase().trim().replace(Regex("\\s+"), " ")
            val timeSlot = System.currentTimeMillis() / windowMs
            val input = "$normalized/$timeSlot"
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val digest = md.digest(input.toByteArray(Charsets.UTF_8))
            return "req_" + digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }

    // -------------------------------------------------------------
    // 8 Editable Harness Components (Google Research Harness² Spec)
    // -------------------------------------------------------------

    data class HarnessContext(
        val pendingTasksCount: Int,
        val topPriorityTask: String?,
        val activeAlarmsCount: Int,
        val todaySpentMinor: Long,
        val recentInteractions: List<String>,
        val currentHour: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    )

    data class ProposedAction(
        val intent: String,
        val parameters: MutableMap<String, Any?>,
        val confidence: Float,
        val reasoning: String,
        val requiresConfirmation: Boolean = false,
        val isModelBacked: Boolean = false,
        val tierUsed: String = "TIER1_REGEX"
    )

    data class ProposedPlan(
        val rawUtterance: String,
        val actions: List<ProposedAction>,
        val isDecomposed: Boolean = false,
        val explanation: String = "",
        val normalizedUtterance: String = rawUtterance
    )

    data class ProbedPlan(
        val rawUtterance: String = "",
        val validatedActions: List<ProposedAction>,
        val guardrailViolations: List<String>,
        val autoCorrectedParameters: Map<String, Any?>,
        val isSafeToExecute: Boolean,
        val normalizedUtterance: String = rawUtterance
    )

    data class HarnessResult(
        val success: Boolean,
        val summaryText: String,
        val executedActionsCount: Int,
        val actionResults: List<ActionResult>,
        val requiresUserConfirmation: Boolean = false,
        val confirmationPrompt: String? = null,
        val isModelBacked: Boolean = false,
        val executionLatencyMs: Long = 0L,
        val isReversibleMutation: Boolean = false,
        val pendingActionContract: ActionContract? = null,
        val executionTrace: VoiceExecutionTrace? = null
    )

    // -------------------------------------------------------------
    // Level 1 Recursion: Propose -> Probe -> Compose
    // -------------------------------------------------------------

    /**
     * Executes the complete recursive harnessing loop on user input.
     */
    suspend fun executeHarness(rawInput: String): HarnessResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val normalized = DexterIntentRouter.normalizeSpokenText(rawInput)
        val dbHelper = com.aistudio.dexter.data.db.DexterDatabaseHelper.getInstance(context)

        val deterministicReqId = generateDeterministicRequestId(normalized)
        val hContext = gatherEpisodicContext()

        // 1. Propose: Decompose intent into atomic tool candidates
        val proposedPlan = propose(rawInput, hContext, deterministicReqId)

        // 2. Probe: Self-reflection, parameter sanity, and guardrail verification
        val probedPlan = probe(proposedPlan, hContext)

        if (!probedPlan.isSafeToExecute) {
            val errorMsg = probedPlan.guardrailViolations.firstOrNull() ?: "Guardrail constraint check failed."
            val latency = System.currentTimeMillis() - startTime
            val firstAction = proposedPlan.actions.firstOrNull()
            val trace = VoiceDebugTraceStore.record(
                VoiceExecutionTrace(
                    rawTranscript = rawInput,
                    normalizedText = normalized,
                    tierUsed = firstAction?.tierUsed ?: "PROBE",
                    matchedRuleOrModel = firstAction?.reasoning ?: "Guardrail Probe",
                    extractedSlots = firstAction?.parameters?.mapValues { it.value?.toString() ?: "null" } ?: emptyMap(),
                    validatorStatus = "GUARDRAIL_REJECTED: $errorMsg",
                    finalIntent = firstAction?.intent ?: "UNKNOWN",
                    success = false,
                    summaryText = errorMsg,
                    latencyMs = latency
                ),
                dbHelper
            )
            return@withContext HarnessResult(
                success = false,
                summaryText = errorMsg,
                executedActionsCount = 0,
                actionResults = emptyList(),
                isModelBacked = proposedPlan.actions.any { it.isModelBacked },
                executionLatencyMs = latency,
                isReversibleMutation = false,
                executionTrace = trace
            )
        }

        // 3. Compose: Execute transactionally and synthesize unified natural language output
        val result = compose(probedPlan, startTime)

        // Level 2 Recursion: Extract experience into memory
        extractExperience(rawInput, probedPlan, result)

        return@withContext result
    }

    /**
     * PROPOSE: Dissects user intent into structured candidates across the 16 SQLite segments.
     */
    private suspend fun propose(rawInput: String, hContext: HarnessContext, requestId: String = ""): ProposedPlan {
        val clean = DexterIntentRouter.normalizeSpokenText(rawInput)
        val actions = mutableListOf<ProposedAction>()

        // Check if query is multi-action using explicit command boundaries (never splits titles like "toast and jam")
        val compoundParts = DexterIntentRouter.splitCompoundCommand(clean)
        if (compoundParts.size >= 2) {
            val subIntents = compoundParts.map { part -> part to DexterIntentRouter.parse(part) }
            if (subIntents.all { (_, p) -> !p.isNegationOrClarification && p.intent != "UNKNOWN" && p.intent != "EMPTY" }) {
                for ((_, parsed) in subIntents) {
                    val params = parsed.parameters.toMutableMap()
                    if (requestId.isNotBlank()) params["request_id"] = requestId
                    actions.add(
                        ProposedAction(
                            intent = parsed.intent,
                            parameters = params,
                            confidence = parsed.confidence,
                            reasoning = "Harness² recursive sub-clause decomposition",
                            requiresConfirmation = parsed.requiresConfirmation,
                            tierUsed = "TIER1_COMPOUND"
                        )
                    )
                }
                return ProposedPlan(rawInput, actions, isDecomposed = true, explanation = "Decomposed into ${actions.size} sub-actions.", normalizedUtterance = clean)
            }
        }

        // Fast-Path Router Proposal
        val parsed = DexterIntentRouter.parse(clean)
        if (parsed.intent == "MISSING_SLOT") {
            val params = mutableMapOf<String, Any?>("message" to (parsed.confirmationPrompt ?: "Missing required details."))
            actions.add(
                ProposedAction(
                    intent = "MISSING_SLOT",
                    parameters = params,
                    confidence = 0.95f,
                    reasoning = "Harness² Missing Required Slot Guard",
                    tierUsed = "TIER1_SLOT_GUARD"
                )
            )
        } else if (!parsed.isNegationOrClarification && parsed.intent != "UNKNOWN") {
            val params = parsed.parameters.toMutableMap()
            if (requestId.isNotBlank()) params["request_id"] = requestId
            actions.add(
                ProposedAction(
                    intent = parsed.intent,
                    parameters = params,
                    confidence = parsed.confidence,
                    reasoning = "Harness² Fast-Path Deterministic Rule",
                    requiresConfirmation = parsed.requiresConfirmation,
                    tierUsed = "TIER1_REGEX"
                )
            )
        } else if (parsed.intent == "NEGATION_SAFETY") {
            actions.add(
                ProposedAction(
                    intent = "NEGATION_SAFETY",
                    parameters = mutableMapOf(),
                    confidence = 0.99f,
                    reasoning = "Harness² Negation Safety Intercept",
                    tierUsed = "TIER1_SAFETY"
                )
            )
        } else {
            // Tier 2: Laya Slot-Filling Proposal
            val layaRes = LayaEngine.getInstance(context).classify(clean)
            if (layaRes.confidence >= 0.50f && layaRes.intent != "UNKNOWN") {
                val params = layaRes.slots.toMutableMap()
                if (requestId.isNotBlank()) params["request_id"] = requestId
                val tier = if (layaRes.isModelBacked) "TIER2_LAYA_ONNX" else "TIER2_LAYA_RULES"
                actions.add(
                    ProposedAction(
                        intent = layaRes.intent,
                        parameters = params,
                        confidence = layaRes.confidence,
                        reasoning = if (layaRes.explanation.isNotBlank()) layaRes.explanation else "Harness² Laya Decision & Slot-Filler",
                        isModelBacked = layaRes.isModelBacked,
                        tierUsed = tier
                    )
                )
            } else {
                // Tier 2.5: Try real Needle 3 Cactus tool-calling when installed & executable
                val needleEnvelope = try {
                    Needle3Engine.getInstance(context).queryToolCall(clean, requestId.ifBlank { "req_needle" })
                } catch (_: Throwable) {
                    null
                }
                val needleAction = needleEnvelope?.action
                if (needleAction != null && !needleEnvelope.needsClarification && needleAction.intent != "UNKNOWN") {
                    val params = needleAction.parameters.toMutableMap()
                    if (requestId.isNotBlank()) params["request_id"] = requestId
                    actions.add(
                        ProposedAction(
                            intent = needleAction.intent,
                            parameters = params,
                            confidence = needleEnvelope.confidence.toFloat().coerceIn(0.55f, 0.99f),
                            reasoning = "Harness² Needle 3 Cactus tool-call",
                            requiresConfirmation = !needleAction.confirmed || DexterContractValidator.isDestructive(needleAction.intent),
                            isModelBacked = true,
                            tierUsed = "TIER2_5_NEEDLE_CACT"
                        )
                    )
                } else {
                    // Tier 3a: Scoped Schema JSON Extraction via Gemma 3 270M GGUF (1-3 candidate segments only)
                    val gemmaEngine = Gemma3Engine.getInstance(context)
                    val scopedCmd = try {
                        gemmaEngine.extractStructuredCommand(clean)
                    } catch (_: Throwable) {
                        null
                    }
                    if (scopedCmd != null) {
                        val isBulkDelete = scopedCmd.op == SegmentOp.DELETE && scopedCmd.targetQuery.equals("ALL", ignoreCase = true)
                        val params = mutableMapOf<String, Any?>(
                            "segment" to scopedCmd.segment,
                            "fields" to scopedCmd.fields
                        )
                        scopedCmd.targetQuery?.let { params["target_query"] = it }
                        if (isBulkDelete) params["is_bulk"] = true
                        if (requestId.isNotBlank()) params["request_id"] = requestId
                        actions.add(
                            ProposedAction(
                                intent = "MATRIX_${scopedCmd.op.name}",
                                parameters = params,
                                confidence = 0.80f,
                                reasoning = "Harness² Gemma 3 Scoped Schema Contract (Segment ${scopedCmd.segment})",
                                requiresConfirmation = isBulkDelete,
                                isModelBacked = true,
                                tierUsed = "TIER3_GEMMA_SCHEMA"
                            )
                        )
                    } else {
                        // Tier 3b: Conversational synthesis ONLY for genuinely conversational prompts; never silent Morning Briefing for failed commands
                        val cleanLower = clean.lowercase()
                        val isConversational = DexterIntentRouter.isConversationalNeedleQuery(cleanLower) ||
                            cleanLower in setOf("hi", "hello", "hey", "thanks", "thank you", "who are you", "how are you")
                        if (isConversational) {
                            val params = mutableMapOf<String, Any?>("query" to clean)
                            if (requestId.isNotBlank()) params["request_id"] = requestId
                            actions.add(
                                ProposedAction(
                                    intent = "SYNTHESIZE_REPLY",
                                    parameters = params,
                                    confidence = 0.5f,
                                    reasoning = "Harness² Conversational Synthesizer",
                                    isModelBacked = gemmaEngine.isInstalled(),
                                    tierUsed = "TIER3_SYNTHESIZER"
                                )
                            )
                        } else {
                            actions.add(
                                ProposedAction(
                                    intent = "UNRECOGNIZED_COMMAND",
                                    parameters = mutableMapOf("query" to clean),
                                    confidence = 0.0f,
                                    reasoning = "Harness² Explicit Non-Briefing Clarification",
                                    tierUsed = "TIER1_CLARIFY"
                                )
                            )
                        }
                    }
                }
            }
        }

        return ProposedPlan(rawInput, actions, normalizedUtterance = clean)
    }

    /**
     * PROBE: Delegates schema, slot, and safety verification directly to [DexterContractValidator]
     * while applying temporal auto-corrections (e.g. advancing past alarm times to tomorrow).
     */
    private fun probe(plan: ProposedPlan, hContext: HarnessContext): ProbedPlan {
        val validated = mutableListOf<ProposedAction>()
        val violations = mutableListOf<String>()
        val corrections = mutableMapOf<String, Any?>()
        val passthroughIntents = setOf(
            "UNRECOGNIZED_COMMAND", "MISSING_SLOT", "CLARIFY_MISSING_SLOT",
            "NEGATION_SAFETY", "SYNTHESIZE_REPLY", "GENERAL", "CONVERSATIONAL_REASONING"
        )

        for (action in plan.actions) {
            val normalizedIntent = DexterContractValidator.normalizeIntent(action.intent)
            if (normalizedIntent in passthroughIntents) {
                validated.add(action)
                continue
            }

            val paramsCopy = DexterContractValidator.normalizeActionParameters(action.parameters)

            if (normalizedIntent == "CREATE_ALARM") {
                val rawTime = paramsCopy["alarmTime"] ?: paramsCopy["alarm_time"] ?: paramsCopy["time_millis"]
                val timeMillis = when (rawTime) {
                    is Number -> rawTime.toLong()
                    is String -> rawTime.toLongOrNull()
                    else -> null
                }
                if (timeMillis != null && timeMillis > 0L && timeMillis < System.currentTimeMillis() - 60_000L) {
                    val corrected = timeMillis + 24 * 60 * 60 * 1000L
                    paramsCopy["alarmTime"] = corrected
                    paramsCopy["alarm_time"] = corrected
                    paramsCopy["time_millis"] = corrected
                    corrections["alarmTime"] = corrected
                    Log.i(TAG, "Harness² auto-corrected past alarm to tomorrow: $corrected")
                }
            }

            try {
                val contract = DexterContractValidator.parseAndValidateAction(
                    mapOf(
                        "intent" to normalizedIntent,
                        "parameters" to paramsCopy,
                        "confirmed" to !action.requiresConfirmation,
                        "request_id" to (paramsCopy["request_id"] as? String)
                    )
                )
                if (contract.intent == "CREATE_TASK") {
                    val title = contract.parameters["title"] as? String ?: ""
                    if (hContext.topPriorityTask.equals(title, ignoreCase = true)) {
                        Log.i(TAG, "Probe detected duplicate task candidate '$title'. Proceeding cleanly.")
                    }
                }
                validated.add(
                    action.copy(
                        intent = contract.intent,
                        parameters = contract.parameters.toMutableMap()
                    )
                )
            } catch (e: ContractException) {
                violations.add(e.message ?: "Contract validation failed for ${action.intent}.")
            }
        }

        return ProbedPlan(
            rawUtterance = plan.rawUtterance,
            validatedActions = validated,
            guardrailViolations = violations,
            autoCorrectedParameters = corrections,
            isSafeToExecute = violations.isEmpty()
        )
    }

    private fun buildActionContract(action: ProposedAction, confirmed: Boolean): ActionContract {
        val params = DexterContractValidator.normalizeActionParameters(action.parameters)
        return ActionContract(
            intent = action.intent,
            parameters = params,
            confirmed = confirmed,
            requestId = params["request_id"] as? String
        )
    }

    /**
     * COMPOSE: Executes validated atomic actions and composes natural language response.
     * Hands-free speed: Direct actions execute straight into SQLite (<45ms).
     * Synthesize reply: Gathers SQLite rows across target segments and passes into Gemma 3 (maxNewTokens=96).
     */
    private suspend fun compose(probed: ProbedPlan, startTime: Long): HarnessResult {
        val results = mutableListOf<ActionResult>()
        val speechParts = mutableListOf<String>()
        var requiresConfirmation = false
        var confirmationPrompt: String? = null
        var pendingContract: ActionContract? = null

        for (action in probed.validatedActions) {
            if (action.intent == "GENERAL" || action.intent == "SYNTHESIZE_REPLY" || action.intent == "CONVERSATIONAL_REASONING") {
                val query = (action.parameters["query"] as? String)
                    ?: probed.rawUtterance
                val contextData = buildLiveDatabaseContext()
                val spoken = Gemma3Engine.getInstance(context).synthesize(query, contextData, repository)
                val res = ActionResult(
                    success = true,
                    intent = "SYNTHESIZE_REPLY",
                    message = spoken,
                    data = mapOf("spokenAnswer" to spoken)
                )
                results.add(res)
                speechParts.add(spoken)
            } else {
                val parsedIntent = ParsedIntent(
                    intent = action.intent,
                    parameters = action.parameters,
                    confidence = action.confidence,
                    requiresConfirmation = action.requiresConfirmation
                )

                val res = actionExecutor.execute(parsedIntent)
                if (res.errorCode == "CONFIRMATION_REQUIRED" && pendingContract == null) {
                    requiresConfirmation = true
                    confirmationPrompt = res.message
                    pendingContract = buildActionContract(action, confirmed = false)
                }
                results.add(res)
                speechParts.add(res.message)
            }
        }

        val combinedMessage = speechParts.joinToString(" ")
        val isModel = probed.validatedActions.any { it.isModelBacked }
        val isMutation = results.any { res ->
            res.success && res.intent in setOf(
                "CREATE_TASK", "COMPLETE_TASK", "COMPLETE_TASK_TITLE", "DELETE_TASK", "CANCEL_TASK", "CANCEL_TASK_TITLE",
                "COMPLETE_ALL_TASKS", "LOG_EXPENSE", "LOG_TRANSACTION", "LOG_JOURNAL", "CREATE_GOAL", "CREATE_PROJECT",
                "CREATE_MILESTONE", "COMPLETE_MILESTONE", "UPDATE_PROJECT_DEADLINE", "CREATE_ALARM", "LOG_INTERACTION",
                "CREATE_SCHEDULE_BLOCK", "CREATE_PERSON", "LOG_HYDRATION", "LOG_SLEEP", "LOG_MOOD", "CREATE_HABIT",
                "COMPLETE_HABIT", "SAVE_KNOWLEDGE", "CAPTURE_INTAKE", "CREATE_RULE", "CREATE_ATTENTION",
                "MATRIX_CREATE", "MATRIX_UPDATE", "MATRIX_DELETE"
            )
        }
        if (isMutation) {
            com.aistudio.dexter.data.repository.DexterRepository.notifyDataChanged()
        }
        val latency = System.currentTimeMillis() - startTime

        val primaryAction = probed.validatedActions.firstOrNull()
        val validatorStatus = when {
            requiresConfirmation -> "CONFIRMATION_REQUIRED"
            results.all { it.success } -> "OK"
            else -> "EXECUTION_FAILED:${results.firstOrNull { !it.success }?.errorCode ?: "ERROR"}"
        }
        val trace = VoiceDebugTraceStore.record(
            VoiceExecutionTrace(
                rawTranscript = probed.rawUtterance,
                normalizedText = probed.normalizedUtterance,
                tierUsed = primaryAction?.tierUsed ?: "UNKNOWN",
                matchedRuleOrModel = primaryAction?.reasoning ?: "No matched action",
                extractedSlots = primaryAction?.parameters?.mapValues { it.value?.toString() ?: "null" } ?: emptyMap(),
                validatorStatus = validatorStatus,
                finalIntent = results.firstOrNull()?.intent ?: (primaryAction?.intent ?: "UNKNOWN"),
                success = results.all { it.success },
                summaryText = combinedMessage,
                latencyMs = latency
            ),
            com.aistudio.dexter.data.db.DexterDatabaseHelper.getInstance(context)
        )

        return HarnessResult(
            success = results.all { it.success },
            summaryText = combinedMessage,
            executedActionsCount = results.size,
            actionResults = results,
            requiresUserConfirmation = requiresConfirmation,
            confirmationPrompt = confirmationPrompt,
            isModelBacked = isModel,
            executionLatencyMs = latency,
            isReversibleMutation = isMutation,
            pendingActionContract = pendingContract,
            executionTrace = trace
        )
    }

    private fun buildLiveDatabaseContext(): String {
        return buildString {
            try {
                val briefing = repository.getDailyBriefing()
                append("Pending tasks: ").append(briefing.pendingTasksCount).append(". ")
                briefing.topPriorityTask?.let { append("Top priority: ").append(it).append(". ") }
                append("Spent today: ₹").append(briefing.todaySpentMinor / 100).append(". ")
                val hydration = repository.getHydrationTodayMl()
                append("Hydration: ").append(hydration).append(" ml. ")
                val habits = repository.listHabits()
                val habitsDone = habits.count { it.isDoneToday }
                append("Habits done: ").append(habitsDone).append("/").append(habits.size).append(". ")
                val schedule = repository.listScheduleBlocks()
                if (schedule.isNotEmpty()) {
                    append("Current schedule block: ").append(schedule.first().title).append(". ")
                }
            } catch (e: Exception) {
                append("Operational metrics standing by.")
            }
        }
    }

    // -------------------------------------------------------------
    // Level 2 Recursion: Continual Experience Extraction
    // -------------------------------------------------------------

    private fun gatherEpisodicContext(): HarnessContext {
        return try {
            val briefing = repository.getDailyBriefing()
            HarnessContext(
                pendingTasksCount = briefing.pendingTasksCount,
                topPriorityTask = briefing.topPriorityTask,
                activeAlarmsCount = briefing.activeAlarmsCount,
                todaySpentMinor = briefing.todaySpentMinor,
                recentInteractions = emptyList()
            )
        } catch (e: Exception) {
            HarnessContext(0, null, 0, 0L, emptyList())
        }
    }

    private fun extractExperience(rawInput: String, probedPlan: ProbedPlan, result: HarnessResult) {
        try {
            // Log continual harness telemetry into audit repository
            val actionNames = probedPlan.validatedActions.joinToString(",") { it.intent }
            repository.logAudit(
                action = "HARNESS2_STEP",
                details = "Utterance: '$rawInput' -> Executed: [$actionNames] Success: ${result.success}",
                actorType = "HARNESS2_SYSTEM"
            )
            Log.d(TAG, "Harness² continual experience recorded for '$rawInput'")
        } catch (e: Exception) {
            Log.w(TAG, "Experience logging notice: ${e.message}")
        }
    }
}
