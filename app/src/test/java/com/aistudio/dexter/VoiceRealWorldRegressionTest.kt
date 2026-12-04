package com.aistudio.dexter

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import com.aistudio.dexter.data.db.DexterDatabaseHelper
import com.aistudio.dexter.data.model.RuleItem
import com.aistudio.dexter.engine.ContractValidationError
import com.aistudio.dexter.engine.DexterCapabilityMatrix
import com.aistudio.dexter.engine.DexterContractValidator
import com.aistudio.dexter.engine.DexterIntentRouter
import com.aistudio.dexter.engine.DexterRagRetriever
import com.aistudio.dexter.engine.DexterWorkingMemory
import com.aistudio.dexter.engine.Gemma3Engine
import com.aistudio.dexter.engine.LayaEngine
import com.aistudio.dexter.engine.ModelDownloadManager
import com.aistudio.dexter.engine.ModelHealthReport
import com.aistudio.dexter.engine.Needle3Engine
import com.aistudio.dexter.engine.NeedleHttpClient
import com.aistudio.dexter.engine.NeedleProcessManager
import com.aistudio.dexter.engine.SegmentOp
import com.aistudio.dexter.engine.VoiceDebugTraceStore
import com.aistudio.dexter.engine.VoiceExecutionTrace
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Permanent Real-World Natural-Speech Regression Suite across all 16 Dexter segments,
 * spoken number normalization, explicit command precedence, zero-dummy slot extraction,
 * destructive confirmation gating, and VoiceDebugTraceStore diagnostic tracing.
 */
class VoiceRealWorldRegressionTest {

    private lateinit var laya: LayaEngine
    private lateinit var needle: Needle3Engine

    @Before
    fun setUp() {
        laya = LayaEngine.createForTesting()
        needle = Needle3Engine.createForTesting()
        VoiceDebugTraceStore.clear()
        DexterWorkingMemory.clear()
        DexterRagRetriever.invalidateRulesCache()
    }

    // ---------------------------------------------------------------
    // Core Target Repros from User Report
    // ---------------------------------------------------------------

    @Test
    fun `01 regression - create a task about reading book resolves CREATE_TASK cleanly`() {
        val parsed = DexterIntentRouter.parse("create a task about reading book")
        assertEquals("CREATE_TASK", parsed.intent)
        assertFalse("Should not treat as clarification", parsed.isNegationOrClarification)
        val title = parsed.parameters["title"] as? String ?: ""
        assertTrue("Expected title containing 'reading book', got '$title'", title.equals("Reading book", ignoreCase = true))

        val layaRes = laya.classify("create a task about reading book")
        assertEquals("CREATE_TASK", layaRes.intent)
        assertEquals("Reading book", layaRes.slots["title"] as? String)
    }

    @Test
    fun `02 regression - I bought groceries for 200 resolves LOG_EXPENSE with 200`() {
        val parsed = DexterIntentRouter.parse("I bought groceries for 200")
        assertEquals("LOG_EXPENSE", parsed.intent)
        val amount = (parsed.parameters["amountRupees"] as? Number)?.toDouble() ?: 0.0
        assertEquals(200.0, amount, 0.01)
        val desc = (parsed.parameters["description"] as? String ?: "").lowercase()
        assertTrue("Expected description containing 'groceries', got '$desc'", desc.contains("groceries"))
    }

    @Test
    fun `03 regression - spent fifty rupees on tea converts spoken number and logs 50`() {
        val parsed = DexterIntentRouter.parse("spent fifty rupees on tea")
        assertEquals("LOG_EXPENSE", parsed.intent)
        val amount = (parsed.parameters["amountRupees"] as? Number)?.toDouble() ?: 0.0
        assertEquals(50.0, amount, 0.01)
        val desc = (parsed.parameters["description"] as? String ?: "").lowercase()
        assertTrue("Expected description mentioning 'tea', got '$desc'", desc.contains("tea"))
    }

    @Test
    fun `04 regression - remind me tomorrow morning to call mom resolves CREATE_ALARM in future`() {
        val now = System.currentTimeMillis()
        val parsed = DexterIntentRouter.parse("remind me tomorrow morning to call mom")
        assertEquals("CREATE_ALARM", parsed.intent)
        val label = (parsed.parameters["label"] as? String ?: "").lowercase()
        assertTrue("Expected alarm label containing 'call mom', got '$label'", label.contains("call mom"))
        val triggerMs = (parsed.parameters["alarmTime"] as? Number)?.toLong()
            ?: (parsed.parameters["alarm_time"] as? Number)?.toLong()
            ?: 0L
        assertTrue("Expected future alarmTime, got $triggerMs (now=$now)", triggerMs > now)
    }

    // ---------------------------------------------------------------
    // Spoken Number Normalization & Precedence Tests
    // ---------------------------------------------------------------

    @Test
    fun `05 normalization - compound spoken numbers convert accurately without breaking plain text`() {
        assertEquals("25", DexterIntentRouter.replaceSpokenNumbers("twenty five"))
        assertEquals("250", DexterIntentRouter.replaceSpokenNumbers("two hundred and fifty"))
        assertEquals("spent 1500 rupees", DexterIntentRouter.replaceSpokenNumbers("spent one thousand five hundred rupees"))
        val chapterText = DexterIntentRouter.normalizeSpokenText("create a task to read chapter one and two")
        assertTrue("Should convert standalone numbers without corrupting structure: $chapterText", chapterText.contains("1") && chapterText.contains("2"))
    }

    @Test
    fun `06 precedence - explicit create task overrides incidental nouns like book or call`() {
        val bookTask = DexterIntentRouter.parse("add a new task for reading book tonight")
        assertEquals("CREATE_TASK", bookTask.intent)

        val callTask = DexterIntentRouter.parse("create task regarding call with mentor")
        assertEquals("CREATE_TASK", callTask.intent)
    }

    // ---------------------------------------------------------------
    // All 16 Segments Coverage (Natural Spoken Phrasing)
    // ---------------------------------------------------------------

    @Test
    fun `07 segment 1 tasks - natural create and list tasks`() {
        val create = DexterIntentRouter.parse("please add a task to submit tax forms")
        assertEquals("CREATE_TASK", create.intent)

        val list = DexterIntentRouter.parse("what are my pending tasks")
        assertEquals("LIST_PENDING_TASKS", list.intent)
    }

    @Test
    fun `08 segment 2 projects - natural project creation`() {
        val parsed = DexterIntentRouter.parse("create project Dexter Voice Upgrade")
        assertEquals("CREATE_PROJECT", parsed.intent)
    }

    @Test
    fun `09 segment 3 goals - natural goal creation`() {
        val parsed = DexterIntentRouter.parse("set a goal to run ten kilometers")
        assertEquals("CREATE_GOAL", parsed.intent)
    }

    @Test
    fun `10 segment 4 finance - Indian English income and expense phrasings`() {
        val expense = DexterIntentRouter.parse("paid two hundred rupees for auto rickshaw")
        assertEquals("LOG_EXPENSE", expense.intent)
        assertEquals(200.0, (expense.parameters["amountRupees"] as Number).toDouble(), 0.01)

        val credit = DexterIntentRouter.parse("received 5000 rupees salary")
        assertEquals("LOG_TRANSACTION", credit.intent)
    }

    @Test
    fun `11 segment 5 journal - diary entry phrasing`() {
        val parsed = DexterIntentRouter.parse("journal today was very focused and calm")
        assertEquals("LOG_JOURNAL", parsed.intent)
    }

    @Test
    fun `12 segment 6 alarms - evening and tonight natural phrasing`() {
        val parsed = DexterIntentRouter.parse("remind me tonight to take vitamins")
        assertEquals("CREATE_ALARM", parsed.intent)
        val label = (parsed.parameters["label"] as? String ?: "").lowercase()
        assertTrue("Expected 'vitamins' in alarm label, got '$label'", label.contains("vitamins"))
    }

    @Test
    fun `13 segment 7 schedule blocks - time range extraction`() {
        val parsed = DexterIntentRouter.parse("schedule deep work from 9 am to 11 am")
        assertEquals("CREATE_SCHEDULE_BLOCK", parsed.intent)
    }

    @Test
    fun `14 segment 8 people - contact creation and interaction log`() {
        val person = DexterIntentRouter.parse("add contact Arjun friend 9876543210")
        assertEquals("CREATE_PERSON", person.intent)
    }

    @Test
    fun `15 segment 9 health - hydration sleep and mood`() {
        val water = DexterIntentRouter.parse("drank 500 ml water")
        assertEquals("LOG_HYDRATION", water.intent)

        val mood = DexterIntentRouter.parse("feeling energized and happy")
        assertEquals("LOG_MOOD", mood.intent)
    }

    @Test
    fun `16 segment 10 habits - create habit`() {
        val habit = DexterIntentRouter.parse("create habit morning meditation")
        assertEquals("CREATE_HABIT", habit.intent)
    }

    @Test
    fun `17 segment 11 knowledge vault - remember fact`() {
        val note = DexterIntentRouter.parse("remember that wifi password is dexter42")
        assertEquals("SAVE_KNOWLEDGE", note.intent)
    }

    @Test
    fun `18 segment 12 raw intake - quick capture`() {
        val capture = DexterIntentRouter.parse("capture thought about voice latency")
        assertEquals("CAPTURE_INTAKE", capture.intent)
    }

    @Test
    fun `19 segment 13 14 15 16 - attention briefing rule and audit queries`() {
        assertEquals("LIST_ATTENTION", DexterIntentRouter.parse("show my attention feed").intent)
        assertEquals("DAILY_BRIEFING", DexterIntentRouter.parse("give me my daily briefing").intent)
        assertEquals("CREATE_RULE", DexterIntentRouter.parse("add rule never delete urgent tasks without confirmation").intent)
        assertEquals("LIST_AUDIT", DexterIntentRouter.parse("show audit log").intent)
    }

    // ---------------------------------------------------------------
    // Zero-Dummy Enforcement & ONNX / Tokenization Guards
    // ---------------------------------------------------------------

    @Test
    fun `20 zero dummy discipline - Needle3 returns missingFields instead of fake amounts or alarms`() {
        val incompleteFinance = needle.extractStructuredSlots("I bought groceries", targetSegment = 4)
        assertTrue("Finance without amount must report missingFields", incompleteFinance.missingFields.isNotEmpty())
        assertTrue("Finance must never invent amount=50.0", incompleteFinance.parameters["amount"] == null)

        val incompleteAlarm = needle.extractStructuredSlots("set an alarm please", targetSegment = 6)
        assertTrue("Alarm without time must report missingFields", incompleteAlarm.missingFields.isNotEmpty())
        assertTrue("Alarm must never invent fake time", incompleteAlarm.parameters["alarmTime"] == null)

        val incompleteSchedule = needle.extractStructuredSlots("block my calendar", targetSegment = 7)
        assertTrue("Schedule without start/end must report missingFields", incompleteSchedule.missingFields.isNotEmpty())

        val incompleteSleep = needle.extractStructuredSlots("sleep tracker", targetSegment = 9)
        assertTrue("Sleep without hours/times must report missingFields", incompleteSleep.missingFields.isNotEmpty())
    }

    @Test
    fun `21 tokenization - public tokenizeText signature preserves punctuation splitting without breaking colons`() {
        val tokens = laya.tokenizeText("schedule meeting: 10:30 am", maxLen = 32)
        assertEquals(32, tokens.size)
        val nonPadCount = tokens.count { it != 1L && it != 0L }
        assertTrue("Expected CLS + word tokens + SEP > 4, got $nonPadCount", nonPadCount >= 4)
    }

    // ---------------------------------------------------------------
    // Destructive Confirmation & Future-Bug Trace Diagnostics
    // ---------------------------------------------------------------

    @Test
    fun `22 destructive intents always require confirmation`() {
        val completeAll = DexterIntentRouter.parse("mark all pending tasks complete")
        assertEquals("COMPLETE_ALL_TASKS", completeAll.intent)
        assertTrue("Bulk task completion must require confirmation", completeAll.requiresConfirmation)
        assertTrue(DexterContractValidator.isDestructive("COMPLETE_ALL_TASKS"))

        val cancelAlarms = DexterIntentRouter.parse("cancel all alarms")
        assertEquals("CANCEL_ALARMS", cancelAlarms.intent)
        assertTrue("Bulk alarm cancellation must require confirmation", cancelAlarms.requiresConfirmation)
        assertTrue(DexterContractValidator.isDestructive("CANCEL_ALARMS"))

        assertFalse("Creating a task must not be marked destructive", DexterContractValidator.isDestructive("CREATE_TASK"))
    }

    @Test
    fun `23 future-bug trace store - records formats and flags wrong action reports`() {
        val recorded = VoiceDebugTraceStore.record(
            VoiceExecutionTrace(
                rawTranscript = "create a task about reading book",
                normalizedText = "create a task about reading book",
                tierUsed = "TIER1_REGEX",
                matchedRuleOrModel = "DexterIntentRouter.extractTaskCreation",
                extractedSlots = mapOf("title" to "Reading book"),
                validatorStatus = "OK",
                finalIntent = "CREATE_TASK",
                success = true,
                summaryText = "Added task 'Reading book'.",
                latencyMs = 12L
            )
        )
        assertNotNull(VoiceDebugTraceStore.getLatest())
        assertEquals("CREATE_TASK", recorded.finalIntent)

        val flagged = VoiceDebugTraceStore.markLatestFlagged()
        assertNotNull(flagged)
        assertTrue(flagged!!.isFlagged)

        val report = flagged.formatReport()
        assertTrue(report.contains("create a task about reading book"))
        assertTrue(report.contains("CREATE_TASK"))
        assertTrue(report.contains("Flagged:        true"))
    }

    @Test
    fun `24 Laya testing mode classifies natural expenses and tasks consistently`() {
        val expenseRes = laya.classify("spent fifty rupees on tea")
        assertEquals("LOG_EXPENSE", expenseRes.intent)
        val amt = (expenseRes.slots["amount"] as? Number)?.toDouble()
            ?: (expenseRes.slots["amountRupees"] as? Number)?.toDouble()
            ?: 0.0
        assertEquals(50.0, amt, 0.01)

        val alarmRes = laya.classify("remind me tomorrow morning to call mom")
        assertEquals("CREATE_ALARM", alarmRes.intent)
    }

    // ---------------------------------------------------------------
    // Path B: 3-Model Runtime Integration & Diagnostic Health Checks
    // ---------------------------------------------------------------

    @Test
    fun `25 Needle3 parser handles real needle3 ELF function_calls JSON output`() {
        val rawJson = """
            {"text":"","function_calls":[{"name":"create_task","arguments":{"title":"Reading book","priority":"HIGH"}}],"suppressed_calls":[],"reasoning":null,"confidence":0.91,"ttft_ms":42.5}
        """.trimIndent()
        val envMap = NeedleHttpClient.parseNeedleOutputToEnvelope(rawJson)?.toMutableMap()
        assertNotNull(envMap)
        envMap!!["request_id"] = "req_test_needle3"

        val validated = DexterContractValidator.validateEnvelope(envMap)
        assertFalse(validated.needsClarification)
        assertNotNull(validated.action)
        assertEquals("CREATE_TASK", validated.action!!.intent)
        assertEquals("Reading book", validated.action!!.parameters["title"])
    }

    @Test
    fun `26 Laya diagnostic never reports fake neural pass when weights absent`() {
        val health = laya.diagnoseHealth()
        assertFalse("Should report fileFound=false when weights are missing in JVM", health.fileFound)
        assertFalse("Should report loadPassed=false without ONNX weights", health.loadPassed)
        assertFalse("Should not claim neural inference without ONNX session", health.isNeuralInference)
        assertEquals("MISSING", health.fileStatusLabel)
        assertEquals("FAIL", health.loadStatusLabel)
    }

    @Test
    fun `27 Needle3 diagnostic never disguises hash projection as neural pass`() = runBlocking {
        val health = needle.diagnoseHealth()
        assertFalse("Should report loadPassed=false when needle3.cact/.onnx absent", health.loadPassed)
        assertFalse("Must never mark term-frequency hash as neural inference", health.isNeuralInference)
        assertTrue("Expected clear diagnostic error message", !health.errorMessage.isNullOrBlank())
    }

    @Test
    fun `28 Gemma3 token ceiling and ModelHealthReport status formatting`() {
        assertEquals(96, Gemma3Engine.MAX_NEW_TOKENS)
        val okReport = ModelHealthReport(
            modelName = "Gemma 3 270M",
            filePath = "/data/user/0/com.aistudio.dexter.app/files/models/gemma3_270m_q4.gguf",
            fileSizeBytes = 252_706_816L,
            fileFound = true,
            loadPassed = true,
            isNeuralInference = true,
            latencyMs = 180L,
            sampleOutput = "Dexter offline check passed."
        )
        assertTrue(okReport.fileStatusLabel.startsWith("FOUND ("))
        assertEquals("PASS", okReport.loadStatusLabel)
    }

    // ---------------------------------------------------------------
    // Live Moto Phone Flag Bug Traces (4 Real-World Regressions)
    // ---------------------------------------------------------------

    @Test
    fun `29 moto trace - I had one cup of water logs 250ml at Tier 1 and Gemma empty fields backfills hydration subtable`() {
        val parsed = DexterIntentRouter.parse("I had one cup of water")
        assertEquals("LOG_HYDRATION", parsed.intent)
        assertEquals(250, parsed.parameters["amount_ml"])

        // Also verify Gemma 3 fallback returning segment=9 with empty fields={} resolves wellbeing_hydration, never mood!
        val gemmaCmd = DexterCapabilityMatrix.parseStructuredContractJson(
            """{"segment": 9, "op": "CREATE", "fields": {}}""",
            originalUtterance = "I had 1 cup of water"
        )
        assertNotNull(gemmaCmd)
        assertEquals(9, gemmaCmd!!.segment)
        assertEquals("wellbeing_hydration", gemmaCmd.tableName)
        assertEquals(250L, (gemmaCmd.fields["amount_ml"] as? Number)?.toLong())

        val validated = DexterContractValidator.parseAndValidateAction(
            mapOf(
                "intent" to "MATRIX_CREATE",
                "parameters" to mapOf(
                    "segment" to gemmaCmd.segment,
                    "table" to gemmaCmd.tableName,
                    "fields" to gemmaCmd.fields
                )
            )
        )
        assertEquals("MATRIX_CREATE", validated.intent)
        assertEquals("wellbeing_hydration", validated.parameters["table"])
    }

    @Test
    fun `30 moto trace - ASR homophone project deadline update extracts project and date cleanly`() {
        val parsed = DexterIntentRouter.parse("in project land marketing analysis at a deadline of 1st November 2027")
        assertEquals("UPDATE_PROJECT_DEADLINE", parsed.intent)
        assertEquals("land marketing analysis", parsed.parameters["project_name"])
        assertEquals("1st November 2027", parsed.parameters["deadline"])

        // Confirm fuzzy matcher bridges ASR homophone "land marketing analysis" -> "Learn Marketing Analysis"
        val score = DexterDatabaseHelper.scoreEntityCandidate("land marketing analysis", "Learn Marketing Analysis")
        assertTrue("Expected fuzzy match score >= 0.45, got $score", score >= 0.45)
    }

    @Test
    fun `31 moto trace - system update and diagnostic query routes to SYSTEM_DIAGNOSTIC_STATUS`() {
        val parsed = DexterIntentRouter.parse("give me a system update system Diagnostic update")
        assertEquals("SYSTEM_DIAGNOSTIC_STATUS", parsed.intent)
        assertFalse(parsed.isNegationOrClarification)
    }

    @Test
    fun `32 moto trace - VoiceExecutionTrace report preserves full per-tier breadcrumbs`() {
        val trace = VoiceExecutionTrace(
            rawTranscript = "I had 1 cup of water",
            normalizedText = "I had 1 cup of water",
            tierUsed = "TIER1_CLARIFY",
            matchedRuleOrModel = "No matched action",
            extractedSlots = emptyMap(),
            validatorStatus = "EXECUTION_FAILED:ERROR",
            finalIntent = "UNRECOGNIZED_COMMAND",
            success = false,
            summaryText = "Couldn't match an action.",
            latencyMs = 7600L,
            isFlagged = true,
            tierHistory = listOf(
                "T1 Router: MISS (3ms)",
                "T2 Laya: SKIP (weights missing) (15ms)",
                "T2.5 Needle: SKIP (needle3.cact not installed) (12ms)",
                "T3 Gemma: PASS seg=9 raw=\"{\"segment\":9,\"op\":\"CREATE\",\"fields\":{}}\" (7540ms)"
            )
        )
        val report = trace.formatReport()
        assertTrue(report.contains("Tier History:"))
        assertTrue(report.contains("T1 Router: MISS (3ms)"))
        assertTrue(report.contains("T2 Laya: SKIP"))
        assertTrue(report.contains("T2.5 Needle: SKIP"))
        assertTrue(report.contains("T3 Gemma: PASS seg=9"))
        assertTrue(report.contains("7540ms"))
    }

    // ---------------------------------------------------------------
    // Jarvis Working Memory, Scoped RAG, 2-Min Undo & Dual GGUF Tests
    // ---------------------------------------------------------------

    @Test
    fun `33 jarvis memory - pronoun follow-up updates lastActiveEntity cleanly`() {
        val created = DexterIntentRouter.parse("create a task about reading book")
        assertEquals("CREATE_TASK", created.intent)
        val createdTitle = created.parameters["title"] as String

        DexterWorkingMemory.recordActiveEntity(
            segmentId = 1,
            tableName = "tasks",
            recordId = 42L,
            displayTitle = createdTitle
        )

        val rewritten = DexterWorkingMemory.resolveReferentialPronouns("make it high priority")
        assertEquals("make task Reading book high priority", rewritten)

        val followUp = DexterIntentRouter.parse(rewritten)
        assertEquals("MATRIX_UPDATE", followUp.intent)
        assertEquals(1, followUp.parameters["segment"])
        @Suppress("UNCHECKED_CAST")
        val fields = followUp.parameters["fields"] as Map<String, Any?>
        assertEquals("HIGH", fields["priority"])
        val resolvedTarget = DexterDatabaseHelper.extractEntityQueryTokens(followUp.parameters["target_query"] as String)
            .joinToString(" ")
        assertEquals("reading book", resolvedTarget)
    }

    @Test
    fun `34 jarvis memory - pending slot state completes alarm and expense follow-ups`() {
        // Alarm pending slot: "set an alarm" -> "7 am"
        val incompleteAlarm = DexterIntentRouter.parse("set an alarm")
        assertEquals("MISSING_SLOT", incompleteAlarm.intent)
        DexterWorkingMemory.setPendingSlot(
            DexterWorkingMemory.PendingSlotState(
                incompleteIntent = incompleteAlarm.parameters["incomplete_intent"] as? String ?: "CREATE_ALARM",
                segmentId = 6,
                tableName = "alarms",
                missingSlotName = incompleteAlarm.parameters["missing_slot"] as? String ?: "alarm_time",
                promptText = incompleteAlarm.confirmationPrompt ?: "",
                originalUtterance = incompleteAlarm.parameters["original_utterance"] as? String ?: "set an alarm"
            )
        )
        val mergedAlarm = DexterWorkingMemory.tryCompletePendingSlot("7 am")
        assertNotNull("Expected merged alarm command", mergedAlarm)
        val parsedAlarm = DexterIntentRouter.parse(mergedAlarm!!)
        assertEquals("CREATE_ALARM", parsedAlarm.intent)

        // Expense pending slot: "spent on coffee" -> "50 rupees"
        val incompleteExpense = DexterIntentRouter.parse("spent on coffee")
        assertEquals("MISSING_SLOT", incompleteExpense.intent)
        DexterWorkingMemory.setPendingSlot(
            DexterWorkingMemory.PendingSlotState(
                incompleteIntent = incompleteExpense.parameters["incomplete_intent"] as? String ?: "LOG_EXPENSE",
                segmentId = 3,
                tableName = "financial_records",
                missingSlotName = incompleteExpense.parameters["missing_slot"] as? String ?: "amount",
                promptText = incompleteExpense.confirmationPrompt ?: "",
                originalUtterance = incompleteExpense.parameters["original_utterance"] as? String ?: "spent on coffee"
            )
        )
        val mergedExpense = DexterWorkingMemory.tryCompletePendingSlot("50 rupees")
        assertNotNull("Expected merged expense command", mergedExpense)
        val parsedExpense = DexterIntentRouter.parse(mergedExpense!!)
        assertEquals("LOG_EXPENSE", parsedExpense.intent)
        assertEquals(50.0, (parsedExpense.parameters["amountRupees"] as Number).toDouble(), 0.01)
        assertTrue((parsedExpense.parameters["description"] as String).contains("coffee", ignoreCase = true))
    }

    @Test
    fun `35 scoped rag - packet stays under 800 chars with Seg 15 rules and top 3 records`() {
        val candidates = DexterCapabilityMatrix.findCandidateSegments("status of reading book task", maxCount = 2)
        val mockRows = listOf(
            mapOf("id" to 10L, "title" to "Reading book", "status" to "PENDING", "priority" to "HIGH"),
            mapOf("id" to 11L, "title" to "Book flight", "status" to "PENDING", "priority" to "NORMAL"),
            mapOf("id" to 12L, "title" to "Clean desk", "status" to "COMPLETED", "priority" to "LOW"),
            mapOf("id" to 13L, "title" to "Buy milk", "status" to "PENDING", "priority" to "NORMAL"),
            mapOf("id" to 14L, "title" to "Review Q4 goals", "status" to "PENDING", "priority" to "HIGH")
        )
        val top3 = DexterRagRetriever.scoreCandidateRows("status of reading book task", candidates) { segId, _ ->
            if (segId == 1) mockRows else emptyList()
        }
        assertEquals(3, top3.size)
        assertTrue("Expected top match 'Reading book', got ${top3.first().line}", top3.first().line.contains("Reading book"))

        val rulesLine = DexterRagRetriever.formatRulesSummary(
            listOf(
                RuleItem(1L, "Never expose database abroad", "Strict", isEnabled = true),
                RuleItem(2L, "Respond in crisp Jarvis sentences", "Warn", isEnabled = true)
            )
        )
        val packet = DexterRagRetriever.assembleBudgetedPacket(
            identityLine = "Dexter (100% offline Jarvis). Status: active.",
            rulesLine = rulesLine,
            metricsLine = "Metrics: pending=4, spent=Rs150, water=500ml, alarms=1.",
            recordLines = top3.map { it.line },
            turnLines = (1..3).map { i -> "U: turn $i question -> D: crisp answer $i" }
        )

        assertTrue("RAG packet exceeded 800 chars (${packet.length})", packet.length <= DexterRagRetriever.MAX_PACKET_CHARS)
        assertTrue("RAG packet missing Segment 15 rule", packet.contains("Never expose database abroad"))
        assertTrue("RAG packet missing top record", packet.contains("Reading book"))
    }

    @Test
    fun `36 undo window - database undo log expires at 120000ms 2 minutes`() {
        assertEquals(120_000L, DexterDatabaseHelper.UNDO_WINDOW_MS)
    }

    @Test
    fun `37 dual gguf and needle packaging - presets include Gemma and Qwen and jniLibs resolves libneedle3`() {
        val tempRoot = Files.createTempDirectory("dexter_dual_gguf_test").toFile()
        try {
            val filesDir = File(tempRoot, "files").apply { mkdirs() }
            val nativeLibDir = File(tempRoot, "jniLibs/arm64-v8a").apply { mkdirs() }
            val fakeNativeNeedle = File(nativeLibDir, "libneedle3.so").apply {
                writeBytes(ByteArray(2048) { 0x7F })
            }

            val testCtx = object : ContextWrapper(null) {
                private val appInfo = ApplicationInfo().apply {
                    nativeLibraryDir = nativeLibDir.absolutePath
                }

                override fun getApplicationContext(): Context = this
                override fun getFilesDir(): File = filesDir
                override fun getApplicationInfo(): ApplicationInfo = appInfo
            }

            val presets = ModelDownloadManager.getInstance(testCtx).getPresetModels()
            val gemmaPreset = presets.find { it.id == ModelDownloadManager.MODEL_GEMMA3_270M }
            val qwenPreset = presets.find { it.id == ModelDownloadManager.MODEL_QWEN25_05B }
            assertNotNull("Expected Gemma 3 270M preset", gemmaPreset)
            assertNotNull("Expected Qwen 2.5 0.5B preset", qwenPreset)
            assertTrue(qwenPreset!!.targetFile.name.contains("qwen2.5-0.5b", ignoreCase = true))

            val pm = NeedleProcessManager(testCtx)
            val resolved = pm.prepareBinary()
            assertNotNull("Expected NeedleProcessManager to resolve libneedle3.so", resolved)
            assertEquals(fakeNativeNeedle.absolutePath, resolved!!.absolutePath)
            assertEquals(fakeNativeNeedle.absolutePath, pm.resolvedBinaryPath)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `38 moto trace - RAM and battery telemetry query routes to SYSTEM_DIAGNOSTIC_STATUS under 20ms`() {
        DexterIntentRouter.parse("system diagnostic")
        val start = System.currentTimeMillis()
        val parsed = DexterIntentRouter.parse("how about the Ram and battery percentage consume by this")
        val elapsedMs = System.currentTimeMillis() - start

        assertEquals("SYSTEM_DIAGNOSTIC_STATUS", parsed.intent)
        assertFalse(parsed.isNegationOrClarification)
        assertTrue("Expected Tier 1 routing < 20ms, took ${elapsedMs}ms", elapsedMs < 20L)
    }

    @Test
    fun `39 moto trace - MATRIX_SEARCH passes DexterContractValidator and rejects hallucinated table performance`() {
        val valid = DexterContractValidator.parseAndValidateAction(
            mapOf(
                "intent" to "matrix_search",
                "parameters" to mapOf(
                    "segment" to 1,
                    "target_query" to "reading book"
                )
            )
        )
        assertEquals("MATRIX_SEARCH", valid.intent)
        assertEquals(1, valid.parameters["segment"])

        var validatorRejected = false
        try {
            DexterContractValidator.parseAndValidateAction(
                mapOf(
                    "intent" to "matrix_search",
                    "parameters" to mapOf(
                        "segment" to 1,
                        "table" to "performance",
                        "target_query" to "RAM"
                    )
                )
            )
        } catch (_: ContractValidationError) {
            validatorRejected = true
        }
        assertTrue("DexterContractValidator must reject bogus table 'performance'", validatorRejected)

        val gemmaRejected = DexterCapabilityMatrix.parseStructuredContractJson(
            """{"segment":1,"table":"performance","op":"SEARCH","target_query":"RAM"}""",
            "how about the ram"
        )
        assertEquals(null, gemmaRejected)

        var backfillRejected = false
        try {
            DexterCapabilityMatrix.backfillMatrixAction(
                utterance = "search ram",
                segmentId = 1,
                op = SegmentOp.SEARCH,
                tableName = "performance",
                targetQuery = "RAM"
            )
        } catch (_: ContractValidationError) {
            backfillRejected = true
        }
        assertTrue("backfillMatrixAction must reject bogus table 'performance'", backfillRejected)
    }

    @Test
    fun `40 moto trace - legacy Laya ONNX on disk is skipped by default unless explicitly opted in`() {
        val tempRoot = Files.createTempDirectory("dexter_laya_gate_test").toFile()
        try {
            val filesDir = File(tempRoot, "files").apply { mkdirs() }
            val modelsDir = File(filesDir, "models").apply { mkdirs() }
            File(modelsDir, "laya_int8.onnx").writeBytes(ByteArray(1_100_000))

            val testCtx = object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
                override fun getFilesDir(): File = filesDir
            }

            val layaOnDisk = LayaEngine.createForTesting(testCtx)
            assertTrue("Expected dummy laya_int8.onnx on disk to report hasPhysicalModel=true", layaOnDisk.hasPhysicalModel())
            assertFalse("Legacy Laya must be disabled by default (0ms skip)", layaOnDisk.isLegacyLayaEnabled())
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
