package com.aistudio.dexter.engine

import ai.onnxruntime.*
import android.content.Context
import android.util.Log
import com.aistudio.dexter.data.model.Priority
import kotlinx.coroutines.*
import java.io.File
import java.io.FileInputStream
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

data class LayaDecisionResult(
    val intent: String,
    val confidence: Float,
    val slots: Map<String, Any?> = emptyMap(),
    val isLongFormPlanning: Boolean = false,
    val targetSegment: Int = 1,
    val explanation: String = "",
    val topSegments: List<Int> = listOf(targetSegment),
    val intentMode: String = "DIRECT_ACTION", // DIRECT_ACTION vs SYNTHESIZE_REPLY
    val riskLevel: String = "SAFE",           // SAFE vs DESTRUCTIVE
    val isModelBacked: Boolean = false
)

/**
 * Laya Decision & Intent Engine (convaiinnovations/laya)
 *
 * Implements non-autoregressive "System 1" decision classification and calibrated
 * slot-filling on ModernBERT architecture using onnxruntime-android INT8 execution.
 * Configured specifically for MediaTek Helio P60 (2 performance A73 threads, zero Dalvik heap bloat).
 */
class LayaEngine private constructor(private val context: Context?) {

    companion object {
        private const val TAG = "LayaEngine"
        private const val MODEL_SUBDIR = "models"
        private const val MODEL_FILENAME = "laya_int8.onnx"
        private const val PREFS_NAME = "dexter_model_prefs"
        private const val KEY_ENABLE_LEGACY_LAYA = "enable_legacy_laya"
        private const val IDLE_TIMEOUT_MS = 120_000L // 2 minutes auto-unload to protect 120MB budget

        @Volatile
        private var INSTANCE: LayaEngine? = null

        fun getInstance(context: Context): LayaEngine {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: LayaEngine(context.applicationContext).also { INSTANCE = it }
            }
        }

        fun createForTesting(): LayaEngine {
            return LayaEngine(null)
        }

        fun createForTesting(context: Context): LayaEngine {
            return LayaEngine(context)
        }
    }

    private var ortEnv: OrtEnvironment? = null
    private var session: OrtSession? = null
    private val isModelLoaded = AtomicBoolean(false)
    @Volatile
    private var lastInitError: String? = null
    @Volatile
    var lastDiagnosticNote: String = ""
        private set
    private var idleJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    val isAvailable: Boolean
        get() = isModelLoaded.get()

    /**
     * Initializes the ONNX session with Helio P60 CPU thread-pinning and zero-copy mmap.
     */
    @Synchronized
    fun initialize() {
        resetIdleTimer()
        if (isModelLoaded.get() && session != null) return

        try {
            val modelFile = getModelFile()
            if (!modelFile.exists() && context != null) {
                try {
                    val assetList = context.assets.list(MODEL_SUBDIR) ?: emptyArray()
                    if (assetList.contains(MODEL_FILENAME)) {
                        modelFile.parentFile?.mkdirs()
                        context.assets.open("$MODEL_SUBDIR/$MODEL_FILENAME").use { input ->
                            java.io.FileOutputStream(modelFile).use { output ->
                                input.copyTo(output)
                            }
                        }
                        Log.i(TAG, "Unpacked bundled default Laya ONNX model from APK assets (${modelFile.length() / (1024 * 1024)} MB)")
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Notice reading assets: ${e.message}")
                }
            }

            if (!isValidModelFile(modelFile)) {
                lastInitError = if (!modelFile.exists()) {
                    "Model missing at ${modelFile.absolutePath}"
                } else {
                    "Incomplete or placeholder ONNX file (${modelFile.length()} bytes) at ${modelFile.absolutePath}"
                }
                Log.i(TAG, "Laya ONNX model absent, incomplete, or corrupted at ${modelFile.absolutePath}. Active semantic tokenizer fallback ready.")
                return
            }

            if (ortEnv == null) {
                ortEnv = OrtEnvironment.getEnvironment("LayaRuntime")
            }

            val opts = OrtSession.SessionOptions().apply {
                val optimalThreads = DeviceHardwareProfile.getOptimalThreadCount(context)
                setIntraOpNumThreads(optimalThreads)
                setInterOpNumThreads(1)
                setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                addConfigEntry("session.load_model_format", "ONNX")
                // Zero-copy virtual memory mapping
                addConfigEntry("session.use_device_allocator_for_initializers", "1")
            }

            session = ortEnv?.createSession(modelFile.absolutePath, opts)
            isModelLoaded.set(true)
            lastInitError = null
            Log.i(TAG, "Laya INT8 ONNX Session loaded successfully via mmap (${modelFile.length() / (1024 * 1024)} MB)")
        } catch (e: Throwable) {
            lastInitError = "${e::class.java.simpleName}: ${e.message ?: "Unknown ONNX init error"}"
            Log.w(TAG, "Laya ONNX session init notice: ${e.message}. Using calibrated fallback.", e)
            isModelLoaded.set(false)
        }
    }

    /**
     * Classifies an utterance into an actionable intent and extracts structured database slots.
     */
    fun classify(rawInput: String): LayaDecisionResult {
        resetIdleTimer()
        val text = DexterIntentRouter.normalizeSpokenText(rawInput)
        val lower = text.lowercase()

        // 1. Long-Form Planning & Generative Task Decomposition Check
        if (isLongFormPlanning(lower)) {
            return extractLongFormPlanning(text, lower)
        }

        // Lazy-initialize ONNX session if model file is physically present
        if (!isModelLoaded.get() && hasPhysicalModel()) {
            initialize()
        }

        // 2. If ONNX Session is resident, evaluate via 5-input Laya neural decision head
        //    (strictly gated so un-finetuned logits cannot overwrite intents or run with missing slots)
        var onnxSkipReason: String? = null
        if (isModelLoaded.get() && session != null) {
            try {
                val onnxResult = runOnnxInference(text, lower)
                if (onnxResult != null) {
                    lastDiagnosticNote = "PASS ONNX (${onnxResult.intent} conf=${String.format(java.util.Locale.US, "%.2f", onnxResult.confidence)})"
                    return onnxResult
                }
                onnxSkipReason = "ONNX rejected/low-conf"
            } catch (e: Exception) {
                onnxSkipReason = "ONNX err: ${e.message}"
                Log.w(TAG, "ONNX inference error, switching to calibrated rule evaluator", e)
            }
        } else {
            onnxSkipReason = lastInitError ?: "weights missing"
        }

        // 3. Calibrated Slot-Filling Heuristic (ModernBERT calibrated proxy)
        val fallbackRes = runCalibratedSlotFilling(text, lower)
        lastDiagnosticNote = if (fallbackRes.intent == "UNKNOWN" || fallbackRes.confidence < 0.50f) {
            "SKIP/MISS ($onnxSkipReason; rule=${fallbackRes.intent})"
        } else {
            "PASS RULES (${fallbackRes.intent})"
        }
        return fallbackRes
    }

    /**
     * Detects if the utterance requires generative multi-step planning (Needle 3 task).
     */
    fun isLongFormPlanning(lower: String): Boolean {
        val planningTriggers = listOf(
            "plan my", "plan a", "plan the",
            "break down", "breakdown",
            "decompose", "structure a",
            "create a roadmap", "create roadmap",
            "generate schedule for", "design a schedule",
            "build a plan", "make a 4-week", "make a 3-week", "make a 2-week",
            "gym routine", "workout routine", "workout split",
            "study plan", "semester plan", "seminar project", "exam schedule"
        )
        return planningTriggers.any { lower.contains(it) }
    }

    private fun extractLongFormPlanning(text: String, lower: String): LayaDecisionResult {
        var planTopic = text
        val prefixes = listOf(
            "plan my", "plan a", "plan the", "break down my", "break down",
            "decompose my", "decompose", "create a roadmap for", "create a plan for",
            "design a schedule for", "build a plan for"
        )
        for (p in prefixes) {
            if (lower.startsWith(p)) {
                planTopic = text.substring(p.length).trim()
                break
            }
        }

        val slots = mapOf(
            "topic" to planTopic.replaceFirstChar { it.uppercase() },
            "original_prompt" to text,
            "estimated_phases" to 4,
            "priority" to Priority.HIGH
        )

        return LayaDecisionResult(
            intent = "DECOMPOSE_PLAN_ASYNC",
            confidence = 0.94f,
            slots = slots,
            isLongFormPlanning = true,
            targetSegment = 2, // Segment 2: Projects & Milestones
            explanation = "Asynchronous multi-step planning delegated to Needle 3"
        )
    }

    private data class LayaChoiceOption(
        val key: String,
        val description: String,
        val intent: String,
        val segment: Int
    )

    private fun runRawChoiceForward(
        text: String,
        options: List<LayaChoiceOption>,
        maxLen: Int
    ): FloatArray? {
        val sess = session ?: return null
        val env = ortEnv ?: return null
        ensureVocabLoaded()

        val (inputIds, markerPositions) = buildChoiceSequence(text, options, maxLen = maxLen)
        if (markerPositions.size != options.size) return null

        val seqShape = longArrayOf(1, inputIds.size.toLong())
        val attentionMask = LongArray(inputIds.size) { 1L }
        val markerPosArray = LongArray(markerPositions.size) { markerPositions[it].toLong() }
        val markerShape = longArrayOf(1, markerPosArray.size.toLong())
        val markerMask = Array(1) { BooleanArray(markerPosArray.size) { true } }
        val qtypeArray = longArrayOf(0L) // 0 = "choice" question type
        val qtypeShape = longArrayOf(1)

        // STRICT LEAK-FREE TENSOR MANAGEMENT: Guarantee all 5 native input tensors and results are closed
        return OnnxTensor.createTensor(env, LongBuffer.wrap(inputIds), seqShape).use { inputTensor ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(attentionMask), seqShape).use { maskTensor ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(markerPosArray), markerShape).use { markerPosTensor ->
                    OnnxTensor.createTensor(env, markerMask).use { markerMaskTensor ->
                        OnnxTensor.createTensor(env, LongBuffer.wrap(qtypeArray), qtypeShape).use { qtypeTensor ->
                            val inputs = mapOf(
                                "input_ids" to inputTensor,
                                "attention_mask" to maskTensor,
                                "marker_pos" to markerPosTensor,
                                "marker_mask" to markerMaskTensor,
                                "qtype" to qtypeTensor
                            )
                            sess.run(inputs).use { results ->
                                val outTensor = ((results.firstOrNull()?.value as? OnnxTensor) ?: (results[0] as? OnnxTensor)) ?: return@use null
                                val fb = outTensor.floatBuffer ?: return@use null
                                val raw = FloatArray(fb.remaining())
                                fb.get(raw)
                                raw
                            }
                        }
                    }
                }
            }
        }
    }

    private fun runOnnxInference(text: String, lower: String): LayaDecisionResult? {
        val options = listOf(
            LayaChoiceOption("create_task", "add a todo task or action item", "CREATE_TASK", 1),
            LayaChoiceOption("log_expense", "record money spent or earned", "LOG_EXPENSE", 4),
            LayaChoiceOption("create_alarm", "set a timed alarm or reminder", "CREATE_ALARM", 6),
            LayaChoiceOption("log_journal", "write a diary reflection or personal note", "LOG_JOURNAL", 5),
            LayaChoiceOption("list_tasks", "check or search pending tasks", "LIST_PENDING_TASKS", 1),
            LayaChoiceOption("summarize_expenses", "check spending or budget totals", "SUMMARIZE_EXPENSES", 4),
            LayaChoiceOption("daily_briefing", "get daily briefing or schedule", "DAILY_BRIEFING", 14),
            LayaChoiceOption("create_goal", "set a target or personal goal", "CREATE_GOAL", 3),
            LayaChoiceOption("log_interaction", "log a call or meeting with a person", "LOG_INTERACTION", 8),
            LayaChoiceOption("synthesize_reply", "ask a general question or request advice", "SYNTHESIZE_REPLY", 1)
        )

        val raw = runRawChoiceForward(text, options, maxLen = 256) ?: return null
        val count = minOf(options.size, raw.size)
        if (count <= 0) return null

        val logits = raw.copyOfRange(0, count)
        val (bestIdx, confidence) = scoreChoiceLogits(logits)
        val chosen = options[bestIdx]

        // Strict Neural Routing Gate:
        // Reject low-confidence or un-finetuned intent overrides when required slots do not match.
        if (confidence < 0.65f) {
            Log.d(TAG, "Laya ONNX confidence $confidence < 0.65 for ${chosen.intent}; deferring to calibrated rules.")
            return null
        }

        val validatedSlots = extractValidatedSlotsForChoice(text, lower, chosen)
            ?: run {
                Log.d(TAG, "Laya ONNX predicted ${chosen.intent}, but required slots did not validate; rejecting neural override.")
                return null
            }

        val isDestructive = lower.contains("delete all") || lower.contains("clear all") ||
                lower.contains("cancel all alarms") || lower.contains("wipe")
        val targetRisk = if (isDestructive) "DESTRUCTIVE" else "SAFE"
        val mode = if (chosen.intent == "SYNTHESIZE_REPLY") "SYNTHESIZE_REPLY" else "DIRECT_ACTION"

        return LayaDecisionResult(
            intent = chosen.intent,
            confidence = confidence,
            slots = validatedSlots,
            targetSegment = chosen.segment,
            topSegments = listOf(chosen.segment),
            intentMode = mode,
            riskLevel = targetRisk,
            explanation = "Laya 5-tensor choice decision (${chosen.key})",
            isModelBacked = true
        )
    }

    /**
     * Extracts and validates required database slots specifically for the ONNX-chosen intent.
     * Prevents mismatched intent/slot execution or fabricated dummy fields.
     */
    private fun extractValidatedSlotsForChoice(
        text: String,
        lower: String,
        chosen: LayaChoiceOption
    ): Map<String, Any?>? {
        // First check calibrated rules ONLY if rule intent agrees with the ONNX-chosen intent
        val ruleResult = runCalibratedSlotFilling(text, lower)
        if (ruleResult.intent == chosen.intent && ruleResult.slots.isNotEmpty()) {
            return ruleResult.slots
        }

        // Next try Needle3 structured extraction specifically for chosen.segment
        val ctx = context
        if (ctx != null) {
            val needleResult = Needle3Engine.getInstance(ctx).extractStructuredSlots(text, chosen.segment)
            if (needleResult.missingFields.isEmpty() && needleResult.intent == chosen.intent && hasRequiredSlots(chosen.intent, needleResult.parameters)) {
                return needleResult.parameters
            }
        }

        // Parameter-less read/summary/briefing/reply intents are valid only if utterance is actually a query/question
        return when (chosen.intent) {
            "LIST_PENDING_TASKS", "SUMMARIZE_EXPENSES", "DAILY_BRIEFING" -> {
                if (DexterIntentRouter.isInterrogativeQuery(text) || lower.contains("briefing") || lower.contains("summary")) emptyMap() else null
            }
            "SYNTHESIZE_REPLY" -> {
                if (DexterIntentRouter.isInterrogativeQuery(text) || DexterIntentRouter.isConversationalNeedleQuery(lower)) {
                    mapOf("query" to text)
                } else null
            }
            else -> null
        }
    }

    private fun hasRequiredSlots(intent: String, params: Map<String, Any?>): Boolean {
        return when (intent) {
            "CREATE_TASK", "CREATE_GOAL" -> !(params["title"] as? String).isNullOrBlank()
            "LOG_EXPENSE" -> ((params["amount"] as? Number)?.toDouble() ?: 0.0) > 0.0
            "CREATE_ALARM" -> !(params["label"] as? String).isNullOrBlank() &&
                ((params["alarmTime"] as? Number)?.toLong() ?: (params["alarm_time"] as? Number)?.toLong() ?: 0L) > 0L
            "LOG_JOURNAL" -> !(params["content"] as? String).isNullOrBlank()
            "LOG_INTERACTION" -> !(params["person"] as? String).isNullOrBlank()
            else -> true
        }
    }

    private fun scoreChoiceLogits(logits: FloatArray): Pair<Int, Float> {
        var maxIdx = 0
        var maxVal = Float.NEGATIVE_INFINITY
        for (i in logits.indices) {
            if (logits[i] > maxVal) {
                maxVal = logits[i]
                maxIdx = i
            }
        }
        var sumExp = 0.0
        val probs = DoubleArray(logits.size)
        for (i in logits.indices) {
            val e = kotlin.math.exp((logits[i] - maxVal).toDouble())
            probs[i] = e
            sumExp += e
        }
        var entropy = 0.0
        if (sumExp > 0.0) {
            for (i in probs.indices) {
                val p = (probs[i] / sumExp).coerceAtLeast(1e-12)
                entropy -= p * kotlin.math.ln(p)
            }
        }
        val normConf = if (logits.size > 1) {
            (1.0 - entropy / kotlin.math.ln(logits.size.toDouble())).toFloat().coerceIn(0f, 1f)
        } else 1f
        return maxIdx to maxOf(normConf, (probs[maxIdx] / sumExp.coerceAtLeast(1e-9)).toFloat())
    }

    private fun buildChoiceSequence(
        utterance: String,
        options: List<LayaChoiceOption>,
        maxLen: Int
    ): Pair<LongArray, List<Int>> {
        val clsId = vocabMap["[CLS]"] ?: vocabMap["<s>"] ?: 50281L
        val sepId = vocabMap["[SEP]"] ?: vocabMap["</s>"] ?: 50282L
        val maskId = vocabMap["[MASK]"] ?: 50284L

        val ids = ArrayList<Long>(maxLen)
        val markers = ArrayList<Int>(options.size)

        ids.add(clsId)
        ids.addAll(encodeTokens("choice question: Which personal assistant action does this command request?"))
        ids.add(sepId)

        for (opt in options) {
            if (ids.size >= maxLen - 8) break
            markers.add(ids.size)
            ids.add(maskId)
            ids.addAll(encodeTokens(" ${opt.key}: ${opt.description}").take(24))
        }
        ids.add(sepId)

        val remaining = (maxLen - ids.size - 1).coerceAtLeast(0)
        if (remaining > 0) {
            ids.addAll(encodeTokens(utterance).take(remaining))
        }
        ids.add(sepId)

        return ids.take(maxLen).toLongArray() to markers.filter { it < maxLen }
    }

    private fun runCalibratedSlotFilling(text: String, lower: String): LayaDecisionResult {
        // 0. Interrogative Query Guard: Questions must NEVER be turned into created tasks
        val queryIntent = DexterIntentRouter.interrogativeQueryGuard(lower, text)
        if (queryIntent != null) {
            return LayaDecisionResult(
                intent = queryIntent.intent,
                confidence = 0.95f,
                slots = queryIntent.parameters,
                targetSegment = intentToSegment(queryIntent.intent),
                explanation = "Deterministic read query preserved by Interrogative Guard"
            )
        }

        // Casual slang financial spending: "chuck 250 into petrol", "paid 80 for auto"
        val casualSpendPattern = Pattern.compile("(?:chuck|put|spent|paid|gave|drop)\\s+(?:rs\\.?|inr|₹)?\\s*(\\d+(?:\\.\\d+)?)\\s*(?:bucks|rupees)?\\s*(?:for|in|into|on|towards)\\s+(.+)", Pattern.CASE_INSENSITIVE)
        val mCasual = casualSpendPattern.matcher(text)
        if (mCasual.find()) {
            val amt = mCasual.group(1)?.toDoubleOrNull() ?: 50.0
            val desc = mCasual.group(2)?.trim() ?: "Expense"
            val category = inferExpenseCategory(desc)
            return LayaDecisionResult(
                intent = "LOG_EXPENSE",
                confidence = 0.92f,
                slots = mapOf(
                    "amount" to amt,
                    "amountMinor" to (amt * 100).toLong(),
                    "description" to desc.replaceFirstChar { it.uppercase() },
                    "category" to category,
                    "type" to "DEBIT"
                ),
                targetSegment = 4
            )
        }

        // Finance / Expense Slot Extraction (Multilingual & Global)
        val financeMatch = DexterIntentRouter.extractFinance(text)
        if (financeMatch != null) {
            return LayaDecisionResult(
                intent = "LOG_EXPENSE",
                confidence = 0.96f,
                slots = mapOf(
                    "amount" to financeMatch.amountRupees,
                    "amountMinor" to financeMatch.amountMinor,
                    "description" to financeMatch.description,
                    "category" to if (financeMatch.category == "Transportation") "Travel & Fuel" else financeMatch.category,
                    "type" to financeMatch.type
                ),
                targetSegment = 4
            )
        }

        // Reminders & Alarms (must check before generic task/call fallback)
        val reminderMatch = DexterIntentRouter.extractReminderPublic(text)
        if (reminderMatch != null) {
            return LayaDecisionResult(
                intent = "CREATE_ALARM",
                confidence = 0.94f,
                slots = mapOf(
                    "label" to reminderMatch.first,
                    "alarmTime" to reminderMatch.second,
                    "alarm_time" to reminderMatch.second
                ),
                targetSegment = 6
            )
        }

        // Relationship interaction: "talked to Dr. Mehta about headache", "met with Rahul"
        val meetPattern = Pattern.compile("^(?:talked to|spoke with|met with|called|had a call with)\\s+([^,]+?)(?:\\s+(?:about|regarding|for)\\s+(.+))?$", Pattern.CASE_INSENSITIVE)
        val mMeet = meetPattern.matcher(text)
        if (mMeet.find()) {
            val person = mMeet.group(1)?.trim() ?: "Contact"
            val topic = mMeet.group(2)?.trim() ?: "Conversation"
            return LayaDecisionResult(
                intent = "LOG_INTERACTION",
                confidence = 0.89f,
                slots = mapOf(
                    "person" to person.replaceFirstChar { it.uppercase() },
                    "topic" to topic,
                    "interactionType" to if (lower.contains("called") || lower.contains("call")) "Call" else "Meeting"
                ),
                targetSegment = 8
            )
        }

        // Diary reflection with nuanced mood: "felt drained after demo", "super excited about tomorrow"
        if (lower.contains("felt") || lower.contains("feeling") || lower.contains("today was") || lower.contains("grateful for")) {
            val mood = when {
                lower.contains("drained") || lower.contains("exhausted") || lower.contains("tired") -> "Tired"
                lower.contains("excited") || lower.contains("energized") || lower.contains("hyped") -> "Energized"
                lower.contains("calm") || lower.contains("peaceful") || lower.contains("relaxed") -> "Calm"
                lower.contains("stressed") || lower.contains("anxious") || lower.contains("worried") -> "Stressed"
                lower.contains("grateful") || lower.contains("thankful") -> "Grateful"
                else -> "Reflective"
            }
            val title = DexterIntentRouter.generateJournalTitle(text)
            val category = DexterIntentRouter.inferJournalCategory(text)
            return LayaDecisionResult(
                intent = "LOG_JOURNAL",
                confidence = 0.88f,
                slots = mapOf(
                    "content" to text,
                    "title" to title,
                    "mood" to mood,
                    "category" to category
                ),
                targetSegment = 5
            )
        }

        // Ambiguous command / Task candidate with priority inference
        var priority = Priority.NORMAL
        if (lower.contains("urgent") || lower.contains("asap") || lower.contains("critical")) priority = Priority.CRITICAL
        else if (lower.contains("important") || lower.contains("first thing")) priority = Priority.HIGH
        else if (lower.contains("whenever") || lower.contains("later")) priority = Priority.LOW

        if (DexterIntentRouter.isInterrogativeQuery(text) || text.trim().endsWith("?")) {
            return LayaDecisionResult(
                intent = "LIST_PENDING_TASKS",
                confidence = 0.90f,
                slots = emptyMap(),
                targetSegment = 1,
                explanation = "Interrogative task query routed to read operation"
            )
        }

        // 1. Explicit Actionable Imperative Check
        val explicitTaskMatch = Regex("^(?:create|add|ad|crate|new|make)\\s+(?:a\\s+|an\\s+|new\\s+)?(?:task|to-?do|todo)(?:\\s+(?:about|for|to|on|regarding|called|named|titled|:))?\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)
        if (explicitTaskMatch != null) {
            val cleanTitle = explicitTaskMatch.groupValues[1]
                .replace(Regex("(?i)\\b(urgent|critical|important|asap)\\b"), "")
                .trim()
            if (cleanTitle.isNotBlank()) {
                return LayaDecisionResult(
                    intent = "CREATE_TASK",
                    confidence = 0.90f,
                    slots = mapOf(
                        "title" to cleanTitle.replaceFirstChar { it.uppercase() },
                        "priority" to priority
                    ),
                    targetSegment = 1
                )
            }
        }
        if (DexterIntentRouter.isActionableImperative(lower) ||
            lower.startsWith("remind me to") || lower.startsWith("need to") || lower.startsWith("have to")) {
            val cleanTitle = text.replace(Regex("(?i)^(?:create\\s+task|add\\s+task|new\\s+task|remind\\s+me\\s+to|i\\s+need\\s+to|need\\s+to|have\\s+to)\\s*:?\\s*"), "")
                .replace(Regex("(?i)\\b(urgent|critical|important|asap)\\b"), "").trim()
            if (cleanTitle.isNotBlank()) {
                return LayaDecisionResult(
                    intent = "CREATE_TASK",
                    confidence = 0.85f,
                    slots = mapOf(
                        "title" to cleanTitle.replaceFirstChar { it.uppercase() },
                        "priority" to priority
                    ),
                    targetSegment = 1
                )
            }
        }

        // 2. Safe Fallback: UNKNOWN / CLARIFY (Never turn random unrecognized speech into tasks!)
        return LayaDecisionResult(
            intent = "UNKNOWN",
            confidence = 0.20f,
            slots = mapOf("query" to text),
            targetSegment = 1,
            explanation = "Utterance did not match recognized intent schema; avoided task bucket fallback"
        )
    }

    private fun inferExpenseCategory(desc: String): String {
        val lower = desc.lowercase()
        return when {
            lower.contains(Regex("\\b(petrol|fuel|diesel|cab|uber|ola|auto|metro|bus|train|flight|travel|commute)\\b")) -> "Travel & Fuel"
            lower.contains(Regex("\\b(tea|chai|coffee|food|lunch|dinner|breakfast|snack|burger|pizza|swiggy|zomato|grocery|groceries|milk|vegetables)\\b")) -> "Food & Dining"
            lower.contains(Regex("\\b(rent|electricity|water|wifi|broadband|recharge|bill|gas|maintenance)\\b")) -> "Bills & Utilities"
            lower.contains(Regex("\\b(doctor|medicine|meds|pharmacy|hospital|clinic|test|checkup)\\b")) -> "Health & Medical"
            lower.contains(Regex("\\b(amazon|flipkart|clothes|shoes|shopping|electronics|gadget)\\b")) -> "Shopping"
            else -> "Personal"
        }
    }

    private val vocabMap = mutableMapOf<String, Long>()
    private val isVocabLoaded = AtomicBoolean(false)

    private fun isValidModelFile(file: File): Boolean {
        if (!file.exists() || file.length() < 1024 * 1024L) return false
        return try {
            FileInputStream(file).use { input ->
                val header = ByteArray(8)
                val read = input.read(header)
                read >= 2 && header[0] == 0x08.toByte() // Protobuf magic tag for ir_version
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun ensureVocabLoaded() {
        if (isVocabLoaded.get()) return
        synchronized(vocabMap) {
            if (isVocabLoaded.get()) return
            try {
                // 1. Try vocab.txt first (line-by-line format)
                val vocabFile = File(context?.filesDir, "models/vocab.txt")
                if (vocabFile.exists()) {
                    vocabFile.bufferedReader().useLines { lines ->
                        var id = 0L
                        lines.forEach { line ->
                            val t = line.trim()
                            if (t.isNotEmpty()) vocabMap[t] = id++
                        }
                    }
                    isVocabLoaded.set(true)
                    Log.i(TAG, "Loaded ${vocabMap.size} tokens from vocab.txt")
                    return
                }

                // 2. Stream tokenizer.json
                val jsonStream = when {
                    File(context?.filesDir, "models/tokenizer.json").exists() ->
                        FileInputStream(File(context?.filesDir, "models/tokenizer.json"))
                    context != null -> {
                        try { context.assets.open("models/tokenizer.json") } catch (e: Exception) { null }
                    }
                    else -> null
                }

                if (jsonStream != null) {
                    jsonStream.bufferedReader().use { reader ->
                        val jsonReader = android.util.JsonReader(reader)
                        loadVocabFromJsonReader(jsonReader)
                    }
                    isVocabLoaded.set(true)
                    Log.i(TAG, "Loaded ${vocabMap.size} tokens from tokenizer.json")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Notice loading tokenizer vocab: ${e.message}")
            }
        }
    }

    private fun loadVocabFromJsonReader(reader: android.util.JsonReader) {
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "model" -> {
                    reader.beginObject()
                    while (reader.hasNext()) {
                        if (reader.nextName() == "vocab") {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                val token = reader.nextName()
                                val id = reader.nextLong()
                                vocabMap[token] = id
                            }
                            reader.endObject()
                        } else {
                            reader.skipValue()
                        }
                    }
                    reader.endObject()
                }
                "vocab" -> {
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val token = reader.nextName()
                        val id = reader.nextLong()
                        vocabMap[token] = id
                    }
                    reader.endObject()
                }
                "added_tokens" -> {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        reader.beginObject()
                        var tokenContent: String? = null
                        var tokenId: Long? = null
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "id" -> tokenId = reader.nextLong()
                                "content" -> tokenContent = reader.nextString()
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                        if (!tokenContent.isNullOrEmpty() && tokenId != null) {
                            vocabMap[tokenContent] = tokenId
                        }
                    }
                    reader.endArray()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
    }

    private fun encodeTokens(text: String): List<Long> {
        ensureVocabLoaded()
        if (vocabMap.isEmpty()) {
            return text.split(Regex("\\s+")).filter { it.isNotBlank() }.map { w ->
                (w.hashCode().toLong() and 0x7FFFFFFF) % 30000L + 2L
            }
        }
        val unkId = vocabMap["[UNK]"] ?: vocabMap["<unk>"] ?: 50280L
        val out = ArrayList<Long>()
        // Split words while separating trailing/inline punctuation so "question:" becomes ["question", ":"]
        val spaced = text.replace(Regex("([:.,!?()\\[\\]])"), " $1 ")
        val words = spaced.split(Regex("\\s+")).filter { it.isNotBlank() }
        for (i in words.indices) {
            val word = words[i]
            val isPunct = word.length == 1 && word[0] in ":.,!?()[]"
            val tokenWithSpace = "Ġ$word"
            val candidate = if (!isPunct && (i > 0 || text.startsWith(" "))) tokenWithSpace else word
            if (vocabMap.containsKey(candidate)) {
                out.add(vocabMap[candidate]!!)
                continue
            } else if (vocabMap.containsKey(word)) {
                out.add(vocabMap[word]!!)
                continue
            }
            var start = 0
            while (start < candidate.length) {
                var end = candidate.length
                var matched = false
                while (end > start) {
                    val sub = candidate.substring(start, end)
                    if (vocabMap.containsKey(sub)) {
                        out.add(vocabMap[sub]!!)
                        start = end
                        matched = true
                        break
                    }
                    end--
                }
                if (!matched) {
                    out.add(unkId)
                    start++
                }
            }
        }
        return out
    }

    fun tokenizeText(text: String, maxLen: Int): LongArray {
        ensureVocabLoaded()
        val padId = vocabMap["[PAD]"] ?: vocabMap["<|padding|>"] ?: 1L
        val clsId = vocabMap["[CLS]"] ?: vocabMap["<s>"] ?: 50281L
        val sepId = vocabMap["[SEP]"] ?: vocabMap["</s>"] ?: 50282L

        val tokens = LongArray(maxLen) { padId }
        if (maxLen <= 0) return tokens
        tokens[0] = clsId
        if (maxLen == 1) return tokens

        val encoded = encodeTokens(text)
        var tokenIdx = 1
        for (id in encoded) {
            if (tokenIdx >= maxLen - 1) break
            tokens[tokenIdx++] = id
        }
        if (tokenIdx < maxLen) {
            tokens[tokenIdx] = sepId
        }
        return tokens
    }

    private fun decodeLogitsToIntent(logits: FloatArray): String {
        var maxIdx = 0
        var maxVal = Float.NEGATIVE_INFINITY
        for (i in logits.indices) {
            if (logits[i] > maxVal) {
                maxVal = logits[i]
                maxIdx = i
            }
        }
        return when (maxIdx) {
            0 -> "CREATE_TASK"
            1 -> "LOG_EXPENSE"
            2 -> "CREATE_ALARM"
            3 -> "LOG_JOURNAL"
            4 -> "LIST_PENDING_TASKS"
            5 -> "SUMMARIZE_EXPENSES"
            6 -> "DAILY_BRIEFING"
            else -> "UNKNOWN"
        }
    }

    private fun intentToSegment(intent: String): Int {
        return when (intent) {
            "CREATE_TASK", "LIST_PENDING_TASKS", "COMPLETE_TASK" -> 1
            "CREATE_PROJECT", "LIST_PROJECTS", "DECOMPOSE_PLAN_ASYNC" -> 2
            "CREATE_GOAL", "LIST_GOALS" -> 3
            "LOG_EXPENSE", "SUMMARIZE_EXPENSES" -> 4
            "LOG_JOURNAL", "LIST_JOURNAL" -> 5
            "CREATE_ALARM", "LIST_ALARMS" -> 6
            "LOG_INTERACTION" -> 8
            else -> 1
        }
    }

    private fun resetIdleTimer() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            release()
        }
    }

    @Synchronized
    fun release() {
        if (!isModelLoaded.get()) return
        try {
            session?.close()
            session = null
            isModelLoaded.set(false)
            Log.i(TAG, "Laya ONNX session unloaded. Memory reclaimed.")
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing session", e)
        }
    }

    fun reload() {
        release()
        initialize()
    }

    fun hasPhysicalModel(): Boolean {
        if (getModelFile().exists()) return true
        val ctx = context ?: return false
        return try {
            val list = ctx.assets.list(MODEL_SUBDIR) ?: emptyArray()
            list.contains(MODEL_FILENAME)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Legacy Laya (554 MB ModernBERT ONNX) is disabled by default so optional downloads on disk
     * never add ~1.1s latency to the critical voice pipeline unless explicitly opted in.
     */
    fun isLegacyLayaEnabled(): Boolean {
        val ctx = context ?: return false
        return try {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs?.getBoolean(KEY_ENABLE_LEGACY_LAYA, false) ?: false
        } catch (_: Throwable) {
            false
        }
    }

    fun setLegacyLayaEnabled(enabled: Boolean) {
        val ctx = context ?: return
        try {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()
                ?.putBoolean(KEY_ENABLE_LEGACY_LAYA, enabled)
                ?.apply()
        } catch (_: Throwable) {
            // No-op if preferences unavailable
        }
    }

    fun getModelFile(): File {
        val baseDir = context?.filesDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        val dir = File(baseDir, MODEL_SUBDIR)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, MODEL_FILENAME)
    }

    /**
     * Inspects acoustic tokens, Laya slot extraction, and target SQLite segments
     * for visual diagnostics in the Voice & Pipeline Lab.
     */
    fun analyzePipeline(query: String): VoicePipelineTrace {
        val startNs = System.nanoTime()
        val clean = DexterIntentRouter.stripWakeWord(query).trim()
        val lower = clean.lowercase()

        // 1. Language & Accent Detection
        val languageTag = when {
            Regex("[\\u4e00-\\u9fa5]").containsMatchIn(clean) -> "Chinese (中文)"
            Regex("[\\u0400-\\u04FF]").containsMatchIn(clean) -> "Russian (Русский)"
            Regex("[\\u0900-\\u097F]").containsMatchIn(clean) -> "Hindi (हिन्दी)"
            lower.contains(Regex("\\b(kharcha|rupaye|banao|karo|likho|chai|nashta|diye)\\b")) -> "Hindi / Hinglish"
            lower.contains(Regex("\\b(spen|bucks|drop|chuck|blew|boba|alram|crate task|ad task)\\b")) -> "Colloquial / Accented English"
            else -> "Standard English"
        }

        val accentNote = when {
            languageTag.contains("Accented") -> "Phonetic / Slang Accent Tolerated"
            languageTag.contains("Chinese") -> "Hanzi Character Slot Extraction"
            languageTag.contains("Russian") -> "Cyrillic Case & Conjugation Normalized"
            languageTag.contains("Hindi") -> "Transliterated / Hinglish Mapping"
            else -> "Clean Semantic Match"
        }

        val tokenTrace = PipelineToken(
            raw = query,
            normalized = clean,
            languageTag = languageTag,
            accentNote = accentNote
        )

        // 2. Intent Routing & Laya Classification
        val parsed = DexterIntentRouter.parse(clean)
        val slots = mutableListOf<ExtractedSlot>()
        val dbTraces = mutableListOf<DatabaseRowTrace>()

        var targetSegment = 1
        var segmentName = "Tasks & Execution"
        var responseText = "Action completed."

        when (parsed.intent) {
            "CHAINED_MULTI_COMMAND" -> {
                targetSegment = 1
                segmentName = "Multi-Domain Compound Pipeline"
                @Suppress("UNCHECKED_CAST")
                val subIntents = parsed.parameters["subIntents"] as? List<ParsedIntent> ?: emptyList()
                val subMessages = mutableListOf<String>()

                subIntents.forEachIndexed { index, sub ->
                    slots.add(ExtractedSlot("sub_action_$index", sub.intent, "ACTION"))
                    when (sub.intent) {
                        "CREATE_TASK" -> {
                            val title = sub.parameters["title"]?.toString() ?: "Task"
                            slots.add(ExtractedSlot("task_title", title, "ENTITY"))
                            dbTraces.add(DatabaseRowTrace(
                                tableName = "tasks",
                                segmentNumber = 1,
                                segmentTitle = "Tasks & Execution",
                                operation = "INSERT",
                                rowData = mapOf("title" to title, "status" to "PENDING", "priority" to "NORMAL")
                            ))
                            subMessages.add("Created task '$title'")
                        }
                        "LOG_EXPENSE", "LOG_TRANSACTION" -> {
                            val amt = sub.parameters["amountRupees"]?.toString() ?: "0.0"
                            val desc = sub.parameters["description"]?.toString() ?: "Expense"
                            val cat = sub.parameters["category"]?.toString() ?: "General"
                            slots.add(ExtractedSlot("expense_amount", amt, "METRIC"))
                            slots.add(ExtractedSlot("expense_category", cat, "CATEGORY"))
                            dbTraces.add(DatabaseRowTrace(
                                tableName = "finance_transactions",
                                segmentNumber = 4,
                                segmentTitle = "Personal Finance & Ledger",
                                operation = "INSERT",
                                rowData = mapOf("amount" to amt, "desc" to desc, "category" to cat, "type" to "DEBIT")
                            ))
                            subMessages.add("Logged expense of $amt for $desc ($cat)")
                        }
                        "CREATE_ALARM" -> {
                            val label = sub.parameters["label"]?.toString() ?: "Alarm"
                            slots.add(ExtractedSlot("alarm_label", label, "TEMPORAL"))
                            dbTraces.add(DatabaseRowTrace(
                                tableName = "alarms",
                                segmentNumber = 6,
                                segmentTitle = "Alarms & Reminders",
                                operation = "INSERT",
                                rowData = mapOf("label" to label, "is_enabled" to "1")
                            ))
                            subMessages.add("Set alarm for '$label'")
                        }
                        else -> {
                            subMessages.add("Executed ${sub.intent}")
                        }
                    }
                }
                responseText = subMessages.joinToString(" and ")
            }
            "CREATE_TASK" -> {
                targetSegment = 1
                segmentName = "Tasks & Execution"
                val title = parsed.parameters["title"]?.toString() ?: clean
                val priority = parsed.parameters["priority"]?.toString() ?: "NORMAL"
                slots.add(ExtractedSlot("title", title, "ENTITY"))
                slots.add(ExtractedSlot("priority", priority, "PRIORITY"))
                dbTraces.add(DatabaseRowTrace(
                    tableName = "tasks",
                    segmentNumber = 1,
                    segmentTitle = "Tasks & Execution",
                    operation = "INSERT",
                    rowData = mapOf("title" to title, "status" to "PENDING", "priority" to priority)
                ))
                responseText = "Added task '$title' to your execution sprint."
            }
            "LOG_EXPENSE", "LOG_TRANSACTION" -> {
                targetSegment = 4
                segmentName = "Personal Finance & Ledger"
                val amt = parsed.parameters["amountRupees"]?.toString() ?: "0.0"
                val desc = parsed.parameters["description"]?.toString() ?: "Expense"
                val cat = parsed.parameters["category"]?.toString() ?: "General"
                val type = parsed.parameters["type"]?.toString() ?: "DEBIT"
                slots.add(ExtractedSlot("amount", amt, "METRIC"))
                slots.add(ExtractedSlot("description", desc, "ENTITY"))
                slots.add(ExtractedSlot("category", cat, "CATEGORY"))
                slots.add(ExtractedSlot("type", type, "ACTION"))
                dbTraces.add(DatabaseRowTrace(
                    tableName = "finance_transactions",
                    segmentNumber = 4,
                    segmentTitle = "Personal Finance & Ledger",
                    operation = "INSERT",
                    rowData = mapOf("amount_minor" to ((amt.toDoubleOrNull() ?: 0.0) * 100).toLong().toString(), "description" to desc, "category" to cat, "type" to type)
                ))
                responseText = if (type == "CREDIT") "Recorded income of $amt for $desc." else "Logged expense of $amt for $desc under $cat."
            }
            "CREATE_ALARM" -> {
                targetSegment = 6
                segmentName = "Alarms & Timed Reminders"
                val label = parsed.parameters["label"]?.toString() ?: "Alarm"
                slots.add(ExtractedSlot("label", label, "TEMPORAL"))
                dbTraces.add(DatabaseRowTrace(
                    tableName = "alarms",
                    segmentNumber = 6,
                    segmentTitle = "Alarms & Timed Reminders",
                    operation = "INSERT",
                    rowData = mapOf("label" to label, "is_enabled" to "1")
                ))
                responseText = "Alarm set for '$label'."
            }
            "CREATE_GOAL" -> {
                targetSegment = 3
                segmentName = "Goals & Long-Term Targets"
                val title = parsed.parameters["title"]?.toString() ?: clean
                val cat = parsed.parameters["category"]?.toString() ?: "Personal"
                val amt = parsed.parameters["target_amount"]?.toString() ?: "0.0"
                val unit = parsed.parameters["metric_unit"]?.toString() ?: ""
                slots.add(ExtractedSlot("title", title, "ENTITY"))
                slots.add(ExtractedSlot("category", cat, "CATEGORY"))
                if (amt != "0.0") slots.add(ExtractedSlot("target_amount", "$amt $unit", "METRIC"))
                dbTraces.add(DatabaseRowTrace(
                    tableName = "goals",
                    segmentNumber = 3,
                    segmentTitle = "Goals & Long-Term Targets",
                    operation = "INSERT",
                    rowData = mapOf("title" to title, "category" to cat, "target_amount" to amt, "metric_unit" to unit, "status" to "ACTIVE")
                ))
                responseText = "Created goal '$title' in $cat."
            }
            "LOG_JOURNAL" -> {
                targetSegment = 5
                segmentName = "Personal Diary & Notes"
                val title = parsed.parameters["title"]?.toString() ?: "Note"
                val mood = parsed.parameters["mood"]?.toString() ?: "Reflective"
                val cat = parsed.parameters["category"]?.toString() ?: "Personal"
                slots.add(ExtractedSlot("title", title, "ENTITY"))
                slots.add(ExtractedSlot("mood", mood, "STATE"))
                slots.add(ExtractedSlot("category", cat, "CATEGORY"))
                dbTraces.add(DatabaseRowTrace(
                    tableName = "journal_entries",
                    segmentNumber = 5,
                    segmentTitle = "Personal Diary & Notes",
                    operation = "INSERT",
                    rowData = mapOf("title" to title, "mood" to mood, "category" to cat)
                ))
                responseText = "Saved journal entry: '$title' ($mood)."
            }
            "CONVERSATIONAL_REASONING" -> {
                targetSegment = 1
                segmentName = "Cross-Segment Needle Reasoning"
                val q = parsed.parameters["query"]?.toString() ?: clean
                val needleResult = NeedleConversationalEngine.synthesizeResponse(q, null)
                slots.add(ExtractedSlot("query", q, "QUERY"))
                slots.add(ExtractedSlot("persona_tone", needleResult.personaTone, "PERSONA"))
                slots.add(ExtractedSlot("accessed_segments", needleResult.accessedSegments.joinToString(), "METRIC"))
                needleResult.accessedSegments.forEach { seg ->
                    val tbl = when (seg) {
                        1 -> "tasks"
                        4 -> "finance_transactions"
                        3 -> "goals"
                        5 -> "journal_entries"
                        8 -> "contacts"
                        else -> "database_segment_$seg"
                    }
                    dbTraces.add(DatabaseRowTrace(
                        tableName = tbl,
                        segmentNumber = seg,
                        segmentTitle = "Segment #$seg",
                        operation = "READ_SYNTHESIS",
                        rowData = mapOf("query" to q, "read_mode" to "NEEDLE_SCAN")
                    ))
                }
                responseText = needleResult.answer
            }
            else -> {
                slots.add(ExtractedSlot("raw_phrase", clean, "ENTITY"))
                targetSegment = intentToSegment(parsed.intent)
                segmentName = "Segment #$targetSegment"
                responseText = "Processed '${parsed.intent}'."
            }
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        return VoicePipelineTrace(
            query = query,
            tokenTrace = tokenTrace,
            intent = parsed.intent,
            confidence = parsed.confidence,
            targetSegment = targetSegment,
            segmentName = segmentName,
            slots = slots,
            dbTraces = dbTraces,
            responseText = responseText,
            executionTimeMs = elapsedMs.coerceAtLeast(1L),
            isSuccess = parsed.intent != "UNKNOWN" && parsed.intent != "EMPTY"
        )
    }

    /**
     * Independent live health check for VoiceLabActivity 3-Model Diagnostic Panel.
     * Directly exercises the ONNX ModernBERT session without masking failures behind rule fallback.
     */
    fun diagnoseHealth(): ModelHealthReport {
        val modelFile = getModelFile()
        val hasRealFile = isValidModelFile(modelFile)
        val size = if (modelFile.exists()) modelFile.length() else 0L
        val start = System.currentTimeMillis()

        if (!hasRealFile) {
            return ModelHealthReport(
                modelName = "Laya (ModernBERT INT8 ONNX)",
                filePath = modelFile.absolutePath,
                fileSizeBytes = size,
                fileFound = false,
                loadPassed = false,
                isNeuralInference = false,
                errorMessage = if (!modelFile.exists()) {
                    "Model missing at ${modelFile.absolutePath}"
                } else {
                    "Placeholder or incomplete ONNX file (${size} bytes). Download Laya from Settings/Profile."
                },
                latencyMs = System.currentTimeMillis() - start,
                sampleOutput = ""
            )
        }

        if (!isModelLoaded.get()) {
            initialize()
        }

        val sess = session
        val env = ortEnv
        if (!isModelLoaded.get() || sess == null || env == null) {
            return ModelHealthReport(
                modelName = "Laya (ModernBERT INT8 ONNX)",
                filePath = modelFile.absolutePath,
                fileSizeBytes = size,
                fileFound = true,
                loadPassed = false,
                isNeuralInference = false,
                errorMessage = lastInitError ?: "ONNX Runtime failed to initialize session.",
                latencyMs = System.currentTimeMillis() - start,
                sampleOutput = ""
            )
        }

        return try {
            val options = listOf(
                LayaChoiceOption("create_task", "add a todo task or action item", "CREATE_TASK", 1),
                LayaChoiceOption("log_expense", "record money spent or earned", "LOG_EXPENSE", 4),
                LayaChoiceOption("create_alarm", "set a timed alarm or reminder", "CREATE_ALARM", 6),
                LayaChoiceOption("synthesize_reply", "ask a general question or request advice", "SYNTHESIZE_REPLY", 1)
            )
            val raw = runRawChoiceForward("create a task about reading book", options, maxLen = 128)
            val sampleText = if (raw != null && raw.isNotEmpty()) {
                val logits = raw.copyOfRange(0, minOf(options.size, raw.size))
                val (bestIdx, conf) = scoreChoiceLogits(logits)
                "ORT choice=${options[bestIdx].intent} conf=${String.format(java.util.Locale.US, "%.2f", conf)} (${raw.size} logits)"
            } else {
                "ORT executed (empty logits output)"
            }

            ModelHealthReport(
                modelName = "Laya (ModernBERT INT8 ONNX)",
                filePath = modelFile.absolutePath,
                fileSizeBytes = size,
                fileFound = true,
                loadPassed = raw != null && raw.isNotEmpty(),
                isNeuralInference = raw != null && raw.isNotEmpty(),
                errorMessage = if (raw == null || raw.isEmpty()) "ONNX forward pass returned no logits" else null,
                latencyMs = System.currentTimeMillis() - start,
                sampleOutput = sampleText
            )
        } catch (t: Throwable) {
            ModelHealthReport(
                modelName = "Laya (ModernBERT INT8 ONNX)",
                filePath = modelFile.absolutePath,
                fileSizeBytes = size,
                fileFound = true,
                loadPassed = false,
                isNeuralInference = false,
                errorMessage = "${t::class.java.simpleName}: ${t.message}",
                latencyMs = System.currentTimeMillis() - start,
                sampleOutput = ""
            )
        }
    }
}
