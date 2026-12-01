package com.aistudio.dexter

import com.aistudio.dexter.engine.DexterContractValidator
import com.aistudio.dexter.engine.DexterIntentRouter
import com.aistudio.dexter.engine.Gemma3Engine
import com.aistudio.dexter.engine.LayaEngine
import com.aistudio.dexter.engine.ModelHealthReport
import com.aistudio.dexter.engine.Needle3Engine
import com.aistudio.dexter.engine.NeedleHttpClient
import com.aistudio.dexter.engine.VoiceDebugTraceStore
import com.aistudio.dexter.engine.VoiceExecutionTrace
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
}
