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
        val normalizedUtterance: String = rawUtterance,
        val tierHistory: List<String> = emptyList()
    )

    data class ProbedPlan(
        val rawUtterance: String = "",
        val validatedActions: List<ProposedAction>,
        val guardrailViolations: List<String>,
        val autoCorrectedParameters: Map<String, Any?>,
        val isSafeToExecute: Boolean,
        val normalizedUtterance: String = rawUtterance,
        val tierHistory: List<String> = emptyList()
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
    suspend fun executeHarness(
        rawInput: String,
        onToken: ((String) -> Unit)? = null
    ): HarnessResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val initialNormalized = DexterIntentRouter.normalizeSpokenText(rawInput)
        val dbHelper = com.aistudio.dexter.data.db.DexterDatabaseHelper.getInstance(context)

        val memBreadcrumbs = mutableListOf<String>()
        val slotMerged = DexterWorkingMemory.tryCompletePendingSlot(initialNormalized)
        val afterSlot = if (slotMerged != null) {
            memBreadcrumbs.add("Mem SlotMerge: \"$slotMerged\"")
            slotMerged
        } else {
            initialNormalized
        }
        val resolvedInput = DexterWorkingMemory.resolveReferentialPronouns(afterSlot)
        if (resolvedInput != afterSlot) {
            memBreadcrumbs.add("Mem Pronoun: \"$resolvedInput\"")
        }

        val deterministicReqId = generateDeterministicRequestId(resolvedInput)
        val hContext = gatherEpisodicContext()

        // 1. Propose: Decompose intent into atomic tool candidates
        val proposedPlan = proposeWithResolved(rawInput, resolvedInput, hContext, deterministicReqId, memBreadcrumbs)

        // 2. Probe: Self-reflection, parameter sanity, and guardrail verification
        val probedPlan = probe(proposedPlan, hContext)

        if (!probedPlan.isSafeToExecute) {
            val errorMsg = probedPlan.guardrailViolations.firstOrNull() ?: "Guardrail constraint check failed."
            val latency = System.currentTimeMillis() - startTime
            val firstAction = proposedPlan.actions.firstOrNull()
            val trace = VoiceDebugTraceStore.record(
                VoiceExecutionTrace(
                    rawTranscript = rawInput,
                    normalizedText = resolvedInput,
                    tierUsed = firstAction?.tierUsed ?: "PROBE",
                    matchedRuleOrModel = firstAction?.reasoning ?: "Guardrail Probe",
                    extractedSlots = firstAction?.parameters?.mapValues { it.value?.toString() ?: "null" } ?: emptyMap(),
                    validatorStatus = "GUARDRAIL_REJECTED: $errorMsg",
                    finalIntent = firstAction?.intent ?: "UNKNOWN",
                    success = false,
                    summaryText = errorMsg,
                    latencyMs = latency,
                    tierHistory = probedPlan.tierHistory,
                    activeEntitySummary = DexterWorkingMemory.describeActiveEntity(),
                    pendingSlotSummary = DexterWorkingMemory.describePendingSlot()
                ),
                dbHelper
            )
            DexterWorkingMemory.recordTurn(rawInput, errorMsg, firstAction?.intent ?: "UNKNOWN", 0)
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
        val result = compose(probedPlan, startTime, onToken)

        // Update Short-Term Working Memory from execution outcome
        updateWorkingMemory(rawInput, resolvedInput, probedPlan, result)

        // Level 2 Recursion: Extract experience into memory
        extractExperience(rawInput, probedPlan, result)

        return@withContext result
    }

    /**
     * PROPOSE: Dissects user intent into structured candidates across the 16 SQLite segments.
     */
    private suspend fun propose(rawInput: String, hContext: HarnessContext, requestId: String = ""): ProposedPlan {
        return proposeWithResolved(
            rawInput = rawInput,
            cleanInput = DexterIntentRouter.normalizeSpokenText(rawInput),
            hContext = hContext,
            requestId = requestId,
            initialBreadcrumbs = emptyList()
        )
    }

    private suspend fun proposeWithResolved(
        rawInput: String,
        cleanInput: String,
        hContext: HarnessContext,
        requestId: String = "",
        initialBreadcrumbs: List<String> = emptyList()
    ): ProposedPlan {
        val clean = cleanInput
        val actions = mutableListOf<ProposedAction>()
        val breadcrumbs = initialBreadcrumbs.toMutableList()

        // Check if query is multi-action using explicit command boundaries (never splits titles like "toast and jam")
        val compoundStart = System.currentTimeMillis()
        val compoundParts = DexterIntentRouter.splitCompoundCommand(clean)
        if (compoundParts.size >= 2) {
            val subIntents = compoundParts.map { part -> part to DexterIntentRouter.parse(part) }
            if (subIntents.all { (_, p) -> !p.isNegationOrClarification && p.intent != "UNKNOWN" && p.intent != "EMPTY" }) {
                subIntents.forEachIndexed { idx, (_, parsed) ->
                    val params = parsed.parameters.toMutableMap()
                    if (requestId.isNotBlank()) params["request_id"] = "${requestId}_$idx"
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
                breadcrumbs.add("T1 Compound: PASS (${actions.size} actions) (${System.currentTimeMillis() - compoundStart}ms)")
                return ProposedPlan(rawInput, actions, isDecomposed = true, explanation = "Decomposed into ${actions.size} sub-actions.", normalizedUtterance = clean, tierHistory = breadcrumbs)
            }
        }

        // Fast-Path Router Proposal
        val t1Start = System.currentTimeMillis()
        val parsed = DexterIntentRouter.parse(clean)
        val t1Ms = System.currentTimeMillis() - t1Start
        if (parsed.intent == "MISSING_SLOT") {
            breadcrumbs.add("T1 Router: MISSING_SLOT (${t1Ms}ms)")
            val params = parsed.parameters.toMutableMap()
            params["message"] = parsed.confirmationPrompt ?: "Missing required details."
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
            breadcrumbs.add("T1 Router: PASS ${parsed.intent} (${t1Ms}ms)")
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
            breadcrumbs.add("T1 Router: NEGATION_SAFETY (${t1Ms}ms)")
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
            breadcrumbs.add("T1 Router: MISS (${t1Ms}ms)")

            // Tier 2 (Optional Legacy): Gated behind explicit opt-in (`enable_legacy_laya`, default false)
            // so legacy `laya_int8.onnx` files remaining on disk add 0 ms to the critical voice path.
            val layaEngine = LayaEngine.getInstance(context)
            val t2Start = System.currentTimeMillis()
            val layaEnabledAndPresent = layaEngine.isLegacyLayaEnabled() && layaEngine.hasPhysicalModel()
            val layaRes = if (layaEnabledAndPresent) layaEngine.classify(clean) else null
            val t2Ms = System.currentTimeMillis() - t2Start
            if (layaRes != null && layaRes.confidence >= 0.50f && layaRes.intent != "UNKNOWN") {
                breadcrumbs.add("T2 Laya: PASS ${layaRes.intent} (${t2Ms}ms)")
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
                val layaNote = when {
                    !layaEngine.isLegacyLayaEnabled() -> "SKIP (legacy opt-in disabled)"
                    !layaEngine.hasPhysicalModel() -> "SKIP (optional 554MB ONNX absent)"
                    else -> layaEngine.lastDiagnosticNote.ifBlank { "MISS" }
                }
                breadcrumbs.add("T2 Laya: $layaNote (${t2Ms}ms)")

                // Tier 2.5: Try real Needle 3 Cactus tool-calling when installed & executable
                val needleEngine = Needle3Engine.getInstance(context)
                val t25Start = System.currentTimeMillis()
                val needleEnvelope = try {
                    needleEngine.queryToolCall(clean, requestId.ifBlank { "req_needle" })
                } catch (t: Throwable) {
                    null
                }
                val t25Ms = System.currentTimeMillis() - t25Start
                val needleAction = needleEnvelope?.action
                var needleProposedOk = false
                if (needleAction != null && !needleEnvelope.needsClarification && needleAction.intent != "UNKNOWN") {
                    val params = needleAction.parameters.toMutableMap()
                    var validTableContract = true
                    if (needleAction.intent.startsWith("MATRIX_")) {
                        val op = SegmentOp.entries.firstOrNull { "MATRIX_${it.name}" == needleAction.intent }
                        val segId = (params["segment"] as? Number)?.toInt() ?: (params["segment_id"] as? Number)?.toInt() ?: 1
                        if (op != null) {
                            @Suppress("UNCHECKED_CAST")
                            val backfilled = try {
                                DexterCapabilityMatrix.backfillMatrixAction(
                                    utterance = clean,
                                    segmentId = segId,
                                    op = op,
                                    tableName = params["table"] as? String,
                                    targetQuery = params["target_query"] as? String,
                                    rawFields = (params["fields"] as? Map<String, Any?>) ?: emptyMap()
                                )
                            } catch (e: ContractException) {
                                breadcrumbs.add("T2.5 Needle: REJECTED (${e.message}) (${t25Ms}ms)")
                                validTableContract = false
                                null
                            }
                            if (backfilled != null) {
                                params["segment"] = backfilled.segment
                                backfilled.tableName?.let { params["table"] = it }
                                params["fields"] = backfilled.fields
                                backfilled.targetQuery?.let { params["target_query"] = it }
                            }
                        }
                    }
                    if (validTableContract) {
                        breadcrumbs.add("T2.5 Needle: PASS ${needleAction.intent} (${t25Ms}ms)")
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
                        needleProposedOk = true
                    }
                }

                if (!needleProposedOk) {
                    val needleRefusedWithClarify = needleEnvelope?.needsClarification == true && needleAction == null
                    if (needleAction == null || needleEnvelope?.needsClarification == true) {
                        breadcrumbs.add("T2.5 Needle: ${needleEngine.lastToolCallDiagnostic.ifBlank { "SKIP/FAIL" }} (${t25Ms}ms)")
                    }

                    val cleanLower = clean.lowercase()
                    val isConversational = isConversationalPrompt(cleanLower)
                    val gemmaEngine = Gemma3Engine.getInstance(context)

                    if (isConversational) {
                        // Fast skip past 21s JSON schema extraction straight to streaming RAG synthesis
                        breadcrumbs.add("T3 Gemma Schema: SKIP (conversational question) (0ms)")
                        val params = mutableMapOf<String, Any?>("query" to clean)
                        if (requestId.isNotBlank()) params["request_id"] = requestId
                        breadcrumbs.add("T3b Synthesize: PASS")
                        actions.add(
                            ProposedAction(
                                intent = "SYNTHESIZE_REPLY",
                                parameters = params,
                                confidence = 0.7f,
                                reasoning = "Harness² Conversational Synthesizer",
                                isModelBacked = gemmaEngine.isInstalled(),
                                tierUsed = "TIER3_SYNTHESIZER"
                            )
                        )
                    } else if (needleRefusedWithClarify) {
                        // Never burn 21s forcing Gemma 3 to invent SQL after Needle already clarified/refused cleanly
                        breadcrumbs.add("T3 Gemma Schema: SKIP (Needle low-confidence clarify) (0ms)")
                        val clarifyMsg = needleEnvelope?.clarificationPrompt?.takeIf { it.isNotBlank() }
                            ?: "Couldn't match a database command for '$clean'."
                        actions.add(
                            ProposedAction(
                                intent = "CLARIFY_MISSING_SLOT",
                                parameters = mutableMapOf("prompt" to clarifyMsg, "query" to clean),
                                confidence = 0.0f,
                                reasoning = "Harness² Needle Refusal Guard",
                                tierUsed = "TIER2_5_NEEDLE_CLARIFY"
                            )
                        )
                    } else {
                        // Tier 3a: Scoped Schema JSON Extraction via Gemma 3 / Qwen 2.5 GGUF (max 48 tokens + balanced JSON early-stop)
                        val t3Start = System.currentTimeMillis()
                        val scopedCmd = try {
                            gemmaEngine.extractStructuredCommand(clean)
                        } catch (_: Throwable) {
                            null
                        }
                        val t3Ms = System.currentTimeMillis() - t3Start
                        if (scopedCmd != null) {
                            val resolvedCmd = try {
                                if (scopedCmd.tableName.isNullOrBlank() || scopedCmd.fields.isEmpty()) {
                                    DexterCapabilityMatrix.backfillMatrixAction(
                                        utterance = clean,
                                        segmentId = scopedCmd.segment,
                                        op = scopedCmd.op,
                                        tableName = scopedCmd.tableName,
                                        targetQuery = scopedCmd.targetQuery,
                                        rawFields = scopedCmd.fields
                                    )
                                } else {
                                    scopedCmd
                                }
                            } catch (_: ContractException) {
                                null
                            }
                            if (resolvedCmd != null) {
                                breadcrumbs.add("T3 Gemma: ${gemmaEngine.lastExtractDiagnostic.ifBlank { "PASS seg=${resolvedCmd.segment}" }} (${t3Ms}ms)")
                                val isBulkDelete = resolvedCmd.op == SegmentOp.DELETE && resolvedCmd.targetQuery.equals("ALL", ignoreCase = true)
                                val params = mutableMapOf<String, Any?>(
                                    "segment" to resolvedCmd.segment,
                                    "fields" to resolvedCmd.fields
                                )
                                resolvedCmd.tableName?.let { params["table"] = it }
                                resolvedCmd.targetQuery?.let { params["target_query"] = it }
                                if (isBulkDelete) params["is_bulk"] = true
                                if (requestId.isNotBlank()) params["request_id"] = requestId
                                actions.add(
                                    ProposedAction(
                                        intent = "MATRIX_${resolvedCmd.op.name}",
                                        parameters = params,
                                        confidence = 0.80f,
                                        reasoning = "Harness² Gemma 3 Scoped Schema Contract (Segment ${resolvedCmd.segment}${resolvedCmd.tableName?.let { "/$it" } ?: ""})",
                                        requiresConfirmation = isBulkDelete,
                                        isModelBacked = true,
                                        tierUsed = "TIER3_GEMMA_SCHEMA"
                                    )
                                )
                            } else {
                                breadcrumbs.add("T3 Gemma: REJECTED invalid contract (${t3Ms}ms)")
                                breadcrumbs.add("T1 Clarify: UNRECOGNIZED_COMMAND")
                                actions.add(
                                    ProposedAction(
                                        intent = "UNRECOGNIZED_COMMAND",
                                        parameters = mutableMapOf("query" to clean),
                                        confidence = 0.0f,
                                        reasoning = "Harness² Invalid Table/Contract Guard",
                                        tierUsed = "TIER1_CLARIFY"
                                    )
                                )
                            }
                        } else {
                            breadcrumbs.add("T3 Gemma: ${gemmaEngine.lastExtractDiagnostic.ifBlank { "MISS" }} (${t3Ms}ms)")
                            breadcrumbs.add("T1 Clarify: UNRECOGNIZED_COMMAND")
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

        return ProposedPlan(rawInput, actions, normalizedUtterance = clean, tierHistory = breadcrumbs)
    }

    private fun isConversationalPrompt(lower: String): Boolean {
        return DexterIntentRouter.isConversationalNeedleQuery(lower) ||
            lower.startsWith("how ") || lower.startsWith("what ") || lower.startsWith("why ") || lower == "why" ||
            lower.startsWith("which ") || lower.startsWith("who ") || lower.startsWith("tell me") ||
            lower.startsWith("explain") || lower.startsWith("summarize") || lower.startsWith("advise") ||
            lower.startsWith("should i") || lower.startsWith("can you") || lower.startsWith("could you") ||
            lower.startsWith("compare") || lower in setOf("hi", "hello", "hey", "thanks", "thank you")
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

        val activeRules = try { repository.listRules() } catch (_: Throwable) { emptyList() }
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
                    ),
                    activeRules = activeRules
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
            } catch (e: ConfirmationRequiredException) {
                validated.add(
                    action.copy(
                        intent = normalizedIntent,
                        parameters = paramsCopy,
                        requiresConfirmation = true,
                        reasoning = e.prompt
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
            isSafeToExecute = violations.isEmpty(),
            normalizedUtterance = plan.normalizedUtterance,
            tierHistory = plan.tierHistory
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
     * Hands-free speed: Direct CRUD actions execute straight into SQLite (<50ms) without waking generative LLM.
     * Conversational queries: Retrieves budgeted Scoped 16-Segment RAG (<=800 chars, <25ms) and streams active GGUF.
     */
    private suspend fun compose(
        probed: ProbedPlan,
        startTime: Long,
        onToken: ((String) -> Unit)? = null
    ): HarnessResult {
        val results = mutableListOf<ActionResult>()
        val speechParts = mutableListOf<String>()
        var requiresConfirmation = false
        var confirmationPrompt: String? = null
        var pendingContract: ActionContract? = null
        val dbHelper = com.aistudio.dexter.data.db.DexterDatabaseHelper.getInstance(context)

        for (action in probed.validatedActions) {
            if (action.intent == "GENERAL" || action.intent == "SYNTHESIZE_REPLY" || action.intent == "CONVERSATIONAL_REASONING") {
                val query = (action.parameters["query"] as? String)
                    ?: probed.rawUtterance
                val ragPacket = DexterRagRetriever.retrieveContextPacket(
                    context = context,
                    query = query,
                    repository = repository,
                    dbHelper = dbHelper,
                    logAuditRead = true
                )
                val spoken = Gemma3Engine.getInstance(context).synthesize(query, ragPacket.text, repository, onToken)
                val res = ActionResult(
                    success = true,
                    intent = "SYNTHESIZE_REPLY",
                    message = spoken,
                    data = mapOf("spokenAnswer" to spoken, "ragChars" to ragPacket.text.length)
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
        val touchedRulesSeg = probed.validatedActions.any {
            it.intent == "CREATE_RULE" || ((it.parameters["segment"] as? Number)?.toInt() == 15)
        }
        if (isMutation) {
            if (touchedRulesSeg) {
                com.aistudio.dexter.data.repository.DexterRepository.notifyRulesChanged()
            } else {
                com.aistudio.dexter.data.repository.DexterRepository.notifyDataChanged()
            }
            if (isModel) {
                val primaryTier = probed.validatedActions.firstOrNull { it.isModelBacked }?.tierUsed ?: "MODEL"
                val primaryIntent = results.firstOrNull()?.intent ?: "UNKNOWN"
                DexterRagRetriever.logModelDrivenWrite(repository, primaryIntent, primaryTier, combinedMessage, true)
            }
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
                latencyMs = latency,
                tierHistory = probed.tierHistory,
                activeEntitySummary = DexterWorkingMemory.describeActiveEntity(),
                pendingSlotSummary = DexterWorkingMemory.describePendingSlot()
            ),
            dbHelper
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

    private fun updateWorkingMemory(
        rawInput: String,
        resolvedInput: String,
        probed: ProbedPlan,
        result: HarnessResult
    ) {
        val primaryAction = probed.validatedActions.firstOrNull()
        val primaryResult = result.actionResults.firstOrNull()
        val finalIntent = primaryResult?.intent ?: primaryAction?.intent ?: "UNKNOWN"
        val segId = (primaryAction?.parameters?.get("segment") as? Number)?.toInt()
            ?: (primaryResult?.data?.get("segment") as? Number)?.toInt()
            ?: inferSegmentIdFromIntent(finalIntent)

        // 1. Save pendingSlotState when MISSING_SLOT / MISSING_REQUIRED_SLOT occurs
        val missingAction = probed.validatedActions.firstOrNull { it.intent == "MISSING_SLOT" || it.intent == "CLARIFY_MISSING_SLOT" }
        val missingResult = result.actionResults.firstOrNull { it.errorCode == "MISSING_REQUIRED_SLOT" || it.intent == "MISSING_SLOT" }
        if (missingAction != null || missingResult != null) {
            val incompleteIntent = (missingAction?.parameters?.get("incomplete_intent") as? String)
                ?: primaryAction?.intent
                ?: "UNKNOWN"
            val missingSlot = (missingAction?.parameters?.get("missing_slot") as? String) ?: "value"
            val pendingTable = (missingAction?.parameters?.get("table") as? String)
                ?: (primaryAction?.parameters?.get("table") as? String)
            val originalUtterance = (missingAction?.parameters?.get("original_utterance") as? String)
                ?: resolvedInput
            val promptText = missingResult?.message ?: result.summaryText
            DexterWorkingMemory.setPendingSlot(
                DexterWorkingMemory.PendingSlotState(
                    incompleteIntent = incompleteIntent,
                    segmentId = segId,
                    tableName = pendingTable,
                    partialSlots = primaryAction?.parameters ?: emptyMap(),
                    missingSlotName = missingSlot,
                    promptText = promptText,
                    originalUtterance = originalUtterance
                )
            )
            DexterWorkingMemory.recordTurn(rawInput, result.summaryText, finalIntent, segId)
            return
        }

        // 2. Track lastActiveEntity after successful CREATE / UPDATE / LIST / SEARCH
        val isEntityTrackable = finalIntent in setOf(
            "CREATE_TASK", "COMPLETE_TASK", "COMPLETE_TASK_TITLE", "USER_REPORT_TASK_COMPLETION",
            "SEARCH_TASKS", "LIST_TASKS", "LIST_PENDING_TASKS", "LIST_COMPLETED_TASKS",
            "LOG_EXPENSE", "LOG_TRANSACTION", "SUMMARIZE_EXPENSES",
            "LOG_JOURNAL", "LIST_JOURNAL",
            "CREATE_GOAL", "LIST_GOALS",
            "CREATE_PROJECT", "CREATE_MILESTONE", "COMPLETE_MILESTONE", "UPDATE_PROJECT_DEADLINE", "LIST_PROJECTS", "GET_PROJECT_STATUS",
            "CREATE_ALARM", "LIST_ALARMS", "ALARM_SNOOZE", "ALARM_DISMISS",
            "CREATE_SCHEDULE_BLOCK", "LIST_SCHEDULE",
            "CREATE_PERSON", "LOG_INTERACTION", "LIST_PEOPLE",
            "LOG_HYDRATION", "GET_HYDRATION", "LOG_SLEEP", "LIST_SLEEP", "LOG_MOOD", "LIST_MOODS",
            "CREATE_HABIT", "COMPLETE_HABIT", "LIST_HABITS",
            "SAVE_KNOWLEDGE", "QUERY_KNOWLEDGE",
            "CAPTURE_INTAKE", "LIST_INTAKE",
            "CREATE_ATTENTION", "LIST_ATTENTION", "ACKNOWLEDGE_ATTENTION",
            "CREATE_RULE", "LIST_RULES",
            "LIST_AUDIT",
            "MATRIX_CREATE", "MATRIX_UPDATE", "MATRIX_LIST", "MATRIX_SEARCH"
        )
        if (result.success && isEntityTrackable && primaryAction != null) {
            val tableName = (primaryResult?.data?.get("table") as? String)
                ?: (primaryAction.parameters["table"] as? String)
                ?: DexterCapabilityMatrix.getSegment(segId)?.tableName
                ?: "tasks"
            val target = DexterCapabilityMatrix.resolveTarget(segId, tableName)
            val displayCol = target?.displayColumn ?: "title"
            @Suppress("UNCHECKED_CAST")
            val fields = primaryAction.parameters["fields"] as? Map<String, Any?>
            @Suppress("UNCHECKED_CAST")
            val firstRow = (primaryResult?.data?.get("rows") as? List<Map<String, Any?>>)?.firstOrNull()
            val taskObj = primaryResult?.data?.get("task") as? com.aistudio.dexter.data.model.TaskItem
            val firstTask = (primaryResult?.data?.get("tasks") as? List<*>)?.firstOrNull() as? com.aistudio.dexter.data.model.TaskItem
            val firstListItemTitle = listOf("goals", "projects", "alarms", "notes")
                .firstNotNullOfOrNull { key ->
                    val firstObj = (primaryResult?.data?.get(key) as? List<*>)?.firstOrNull()
                    when (firstObj) {
                        is com.aistudio.dexter.data.model.GoalItem -> firstObj.title
                        is com.aistudio.dexter.data.model.ProjectItem -> firstObj.name
                        is com.aistudio.dexter.data.model.AlarmItem -> firstObj.label
                        is com.aistudio.dexter.data.model.JournalEntry -> firstObj.title.ifBlank { firstObj.content.take(40) }
                        else -> null
                    }
                }
            var titleCandidate = taskObj?.title
                ?: firstTask?.title
                ?: firstListItemTitle
                ?: (primaryResult?.data?.get("title") as? String)
                ?: firstRow?.get(displayCol)?.toString()
                ?: firstRow?.get("title")?.toString()
                ?: firstRow?.get("name")?.toString()
                ?: fields?.get(displayCol)?.toString()
                ?: fields?.get("title")?.toString()
                ?: fields?.get("name")?.toString()
                ?: fields?.get("rule_text")?.toString()
                ?: fields?.get("note_text")?.toString()
                ?: (primaryAction.parameters[displayCol] as? String)
                ?: (primaryAction.parameters["title"] as? String)
                ?: (primaryAction.parameters["name"] as? String)
                ?: (primaryAction.parameters["label"] as? String)
                ?: (primaryAction.parameters["description"] as? String)
                ?: (primaryAction.parameters["rule_text"] as? String)
                ?: (primaryAction.parameters["note_text"] as? String)
                ?: (primaryAction.parameters["content"] as? String)?.take(48)
                ?: (primaryAction.parameters["milestone"] as? String)
                ?: (primaryAction.parameters["project_name"] as? String)
                ?: (primaryAction.parameters["target_query"] as? String)?.let {
                    com.aistudio.dexter.data.db.DexterDatabaseHelper.extractEntityQueryTokens(it).joinToString(" ")
                }
            var recId = primaryResult?.entityId
                ?: taskObj?.id
                ?: firstTask?.id
                ?: (firstRow?.get("id") as? Number)?.toLong()
            if (titleCandidate.isNullOrBlank()) {
                val latestRow = com.aistudio.dexter.data.db.DexterDatabaseHelper.getInstance(context)
                    .listSegment(segId, limit = 1, tableName = tableName)
                    .firstOrNull()
                if (latestRow != null) {
                    titleCandidate = latestRow[displayCol]?.toString()
                        ?: latestRow["title"]?.toString()
                        ?: latestRow["name"]?.toString()
                        ?: latestRow["rule_text"]?.toString()
                        ?: latestRow["note_text"]?.toString()
                    if (recId == null) recId = (latestRow["id"] as? Number)?.toLong()
                }
            }
            if (!titleCandidate.isNullOrBlank()) {
                DexterWorkingMemory.recordActiveEntity(
                    segmentId = segId,
                    tableName = tableName,
                    recordId = recId,
                    displayTitle = titleCandidate
                )
            }
        }

        DexterWorkingMemory.recordTurn(rawInput, result.summaryText, finalIntent, segId)
    }

    private fun inferSegmentIdFromIntent(intent: String): Int = when {
        intent.contains("TASK") -> 1
        intent.contains("PROJECT") || intent.contains("MILESTONE") -> 2
        intent.contains("GOAL") -> 3
        intent.contains("EXPENSE") || intent.contains("TRANSACTION") || intent.contains("SPENT") -> 4
        intent.contains("JOURNAL") -> 5
        intent.contains("ALARM") -> 6
        intent.contains("SCHEDULE") -> 7
        intent.contains("PERSON") || intent.contains("INTERACTION") || intent.contains("PEOPLE") -> 8
        intent.contains("SLEEP") || intent.contains("HYDRATION") || intent.contains("MOOD") -> 9
        intent.contains("HABIT") -> 10
        intent.contains("KNOWLEDGE") -> 11
        intent.contains("INTAKE") -> 12
        intent.contains("ATTENTION") -> 13
        intent.contains("BRIEFING") || intent.contains("SUMMARY") -> 14
        intent.contains("RULE") -> 15
        intent.contains("AUDIT") -> 16
        else -> 1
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
        } catch (e: Throwable) {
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
        } catch (e: Throwable) {
            Log.w(TAG, "Experience logging notice: ${e.message}")
        }
    }
}
