package com.aistudio.dexter

import com.aistudio.dexter.data.db.DexterDatabaseHelper
import com.aistudio.dexter.data.model.Priority
import com.aistudio.dexter.engine.ContractValidationError
import com.aistudio.dexter.engine.DexterCapabilityMatrix
import com.aistudio.dexter.engine.DexterContractValidator
import com.aistudio.dexter.engine.DexterIntentRouter
import com.aistudio.dexter.engine.ModelDownloadManager
import com.aistudio.dexter.engine.SegmentOp
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Matrix-Wide Regression Test Suite verifying:
 * - Single source of truth (DexterCapabilityMatrix) across all 16 segments
 * - Auto-generated Needle tools.json & scoped Gemma 3 JSON contract parsing
 * - Stop-word stripped fuzzy entity resolution across all 16 tables
 * - CREATE / COUNT / UPDATE / DELETE routing & validation contracts across all 16 segments
 * - Elimination of silent Morning Briefing fallbacks on missing slots
 * - Model Download >1 MB verification & duplicate-download mutex lock
 */
class DexterCapabilityMatrixTest {

    @Test
    fun `01 all 16 segments declared with valid table displayColumn and supportedOps`() {
        assertEquals(16, DexterCapabilityMatrix.ALL_SEGMENTS.size)
        for (segId in 1..16) {
            val seg = DexterCapabilityMatrix.getSegment(segId)
            assertNotNull("Segment #$segId missing from matrix", seg)
            assertTrue(seg!!.tableName.isNotBlank())
            assertTrue(seg.displayColumn.isNotBlank())
            assertTrue(seg.supportedOps.contains(SegmentOp.COUNT))
            assertTrue(seg.supportedOps.contains(SegmentOp.LIST))
            assertTrue(seg.aliases.isNotEmpty())
        }
    }

    @Test
    fun `02 auto-generated Needle tools json stays synced with matrix`() {
        val raw = DexterCapabilityMatrix.generateNeedleToolsJson()
        val arr = JSONArray(raw)
        val names = (0 until arr.length()).map {
            arr.getJSONObject(it).getJSONObject("function").getString("name")
        }.toSet()
        assertTrue(names.containsAll(setOf("create_task", "log_expense", "create_alarm", "log_journal", "matrix_count", "matrix_list", "matrix_update", "matrix_delete")))
    }

    @Test
    fun `03 scoped Gemma 3 prompt and contract parser normalize enum synonyms cleanly`() {
        val scopedPrompt = DexterCapabilityMatrix.buildScopedPromptContext("make reading book urgent")
        assertTrue(scopedPrompt.contains("\"segment\":1") || scopedPrompt.contains("tasks"))
        assertTrue(scopedPrompt.contains("NEVER invent missing required fields"))

        val modelJson = """
            ```json
            {"segment": 1, "op": "UPDATE", "target_query": "reading book", "fields": {"priority": "urgent"}}
            ```
        """.trimIndent()
        val cmd = DexterCapabilityMatrix.parseStructuredContractJson(modelJson)
        assertNotNull(cmd)
        assertEquals(1, cmd!!.segment)
        assertEquals(SegmentOp.UPDATE, cmd.op)
        assertEquals("reading book", cmd.targetQuery)
        assertEquals("HIGH", cmd.fields["priority"])

        assertNull(DexterCapabilityMatrix.parseStructuredContractJson("""{"op":"NONE"}"""))
    }

    @Test
    fun `04 create high priority task and update task priority match accurately`() {
        val createParsed = DexterIntentRouter.parse("create a high priority task about reading book")
        assertEquals("CREATE_TASK", createParsed.intent)
        assertEquals("Reading book", createParsed.parameters["title"])
        assertEquals(Priority.HIGH, createParsed.parameters["priority"])

        val updateParsed = DexterIntentRouter.parse("make reading book high priority")
        assertEquals("MATRIX_UPDATE", updateParsed.intent)
        assertEquals(1, updateParsed.parameters["segment"])
        assertEquals("reading book", updateParsed.parameters["target_query"])
        @Suppress("UNCHECKED_CAST")
        val fields = updateParsed.parameters["fields"] as Map<String, Any?>
        assertEquals("HIGH", fields["priority"])
    }

    @Test
    fun `05 fuzzy resolver strips stop words and scores matches across segments`() {
        val tokens = DexterDatabaseHelper.extractEntityQueryTokens("make the reading book high priority")
        assertEquals(listOf("reading", "book"), tokens)

        val exactScore = DexterDatabaseHelper.scoreEntityCandidate("make the reading book high priority", "Reading book")
        assertTrue("Expected high score >= 0.90, got $exactScore", exactScore >= 0.90)

        val habitScore = DexterDatabaseHelper.scoreEntityCandidate("complete my meditation habit", "10-minute Meditation")
        assertTrue("Expected habit match >= 0.45, got $habitScore", habitScore >= 0.45)

        val nonMatchScore = DexterDatabaseHelper.scoreEntityCandidate("reading book", "Pay electricity bill")
        assertTrue("Non-matching row must score < 0.45, got $nonMatchScore", nonMatchScore < 0.45)
    }

    @Test
    fun `06 how many tasks pending and all 16 segment count queries route to MATRIX_COUNT`() {
        val countPending = DexterIntentRouter.parse("how many tasks are pending")
        assertEquals("MATRIX_COUNT", countPending.intent)
        assertEquals(1, countPending.parameters["segment"])
        assertEquals("PENDING", countPending.parameters["filter_status"])

        val countSamples = mapOf(
            1 to "how many tasks do i have",
            2 to "count my projects",
            3 to "how many goals are active",
            4 to "how many expenses this month",
            5 to "count journal entries",
            6 to "how many alarms are enabled",
            7 to "how many schedule blocks today",
            8 to "how many contacts do i have",
            9 to "count mood entries",
            10 to "how many habits do i track",
            11 to "how many knowledge vault documents",
            12 to "how many intake notes are pending",
            13 to "how many alerts in attention feed",
            14 to "count daily briefings",
            15 to "how many safety rules are active",
            16 to "count audit logs"
        )
        for ((expectedSeg, phrase) in countSamples) {
            val parsed = DexterIntentRouter.parse(phrase)
            assertEquals("Failed MATRIX_COUNT for '$phrase'", "MATRIX_COUNT", parsed.intent)
            assertEquals("Wrong segment for '$phrase'", expectedSeg, parsed.parameters["segment"])
        }
    }

    @Test
    fun `07 set an alarm without time returns explicit MISSING_SLOT and never Morning Briefing`() {
        val parsed = DexterIntentRouter.parse("set an alarm")
        assertEquals("MISSING_SLOT", parsed.intent)
        assertTrue(parsed.isNegationOrClarification)
        val prompt = parsed.confirmationPrompt ?: ""
        assertTrue("Expected time clarification prompt, got '$prompt'", prompt.contains("what time", ignoreCase = true))
        assertFalse(prompt.contains("Morning Briefing", ignoreCase = true))

        // Contract validator must also reject missing alarm_time rather than inventing +60s
        var threw = false
        try {
            DexterContractValidator.parseAndValidateAction(
                mapOf("intent" to "create_alarm", "parameters" to mapOf("label" to "Wake up"))
            )
        } catch (e: ContractValidationError) {
            threw = true
            assertTrue(e.message!!.contains("what time", ignoreCase = true))
        }
        assertTrue("Expected ContractValidationError when alarm_time is missing", threw)
    }

    @Test
    fun `08 all 16 segments CREATE COUNT UPDATE DELETE pass DexterContractValidator cleanly`() {
        val requiredCreateFieldsBySeg = mapOf(
            1 to mapOf("title" to "Reading book"),
            2 to mapOf("name" to "Dexter Rebuild"),
            3 to mapOf("title" to "Run 50 km"),
            4 to mapOf("amount" to 150.0, "description" to "Tea"),
            5 to mapOf("content" to "Great focus session today"),
            6 to mapOf("label" to "Call Mom", "alarm_time" to System.currentTimeMillis() + 3600_000L),
            7 to mapOf("title" to "Deep Work", "start_time" to "09:00 AM", "end_time" to "11:00 AM"),
            8 to mapOf("name" to "Rahul"),
            9 to mapOf("mood" to "Energized"),
            10 to mapOf("name" to "Meditation"),
            11 to mapOf("content" to "Door code is 4242"),
            12 to mapOf("note_text" to "Idea for offline search"),
            13 to mapOf("title" to "Water lag alert"),
            15 to mapOf("rule_text" to "Confirm bulk deletes")
        )

        for (seg in DexterCapabilityMatrix.ALL_SEGMENTS) {
            // COUNT & LIST valid on all 16 segments
            val countContract = DexterContractValidator.parseAndValidateAction(
                mapOf("intent" to "matrix_count", "parameters" to mapOf("segment" to seg.segmentId))
            )
            assertEquals("MATRIX_COUNT", countContract.intent)

            val listContract = DexterContractValidator.parseAndValidateAction(
                mapOf("intent" to "matrix_list", "parameters" to mapOf("segment" to seg.segmentId))
            )
            assertEquals("MATRIX_LIST", listContract.intent)

            if (SegmentOp.CREATE in seg.supportedOps) {
                val createFields = requiredCreateFieldsBySeg[seg.segmentId]!!
                val createContract = DexterContractValidator.parseAndValidateAction(
                    mapOf("intent" to "matrix_create", "parameters" to mapOf("segment" to seg.segmentId, "fields" to createFields))
                )
                assertEquals("MATRIX_CREATE", createContract.intent)
            }

            if (SegmentOp.UPDATE in seg.supportedOps) {
                val updateContract = DexterContractValidator.parseAndValidateAction(
                    mapOf(
                        "intent" to "matrix_update",
                        "parameters" to mapOf(
                            "segment" to seg.segmentId,
                            "target_query" to "test item",
                            "fields" to mapOf(seg.displayColumn to "Updated Item")
                        )
                    )
                )
                assertEquals("MATRIX_UPDATE", updateContract.intent)
            }

            if (SegmentOp.DELETE in seg.supportedOps) {
                val delContract = DexterContractValidator.parseAndValidateAction(
                    mapOf("intent" to "matrix_delete", "parameters" to mapOf("segment" to seg.segmentId, "target_query" to "test item"))
                )
                assertEquals("MATRIX_DELETE", delContract.intent)
            }
        }
    }

    @Test
    fun `09 non-task delete commands route to MATRIX_DELETE for explicit segments`() {
        val delGoal = DexterIntentRouter.parse("delete goal run 100")
        assertEquals("MATRIX_DELETE", delGoal.intent)
        assertEquals(3, delGoal.parameters["segment"])

        val delHabit = DexterIntentRouter.parse("remove habit morning meditation")
        assertEquals("MATRIX_DELETE", delHabit.intent)
        assertEquals(10, delHabit.parameters["segment"])

        val delRule = DexterIntentRouter.parse("delete rule cellular check")
        assertEquals("MATRIX_DELETE", delRule.intent)
        assertEquals(15, delRule.parameters["segment"])
    }

    @Test
    fun `10 model disk verification rejects 75B stub and mutex prevents duplicate downloads`() {
        val tempDir = java.nio.file.Files.createTempDirectory("dexter_model_test").toFile()
        try {
            val stubFile = File(tempDir, "laya_int8.onnx").apply { writeText("stub-placeholder-75-bytes") }
            assertFalse("75-byte stub must NOT report installed", ModelDownloadManager.isValidDiskModelFile(stubFile))

            val realFile = File(tempDir, "gemma3_270m_q4.gguf").apply {
                writeBytes(ByteArray(1_200_000)) // > 1 MB
            }
            assertTrue(">1MB file must report INSTALLED", ModelDownloadManager.isValidDiskModelFile(realFile))

            val inFlight = mutableSetOf<String>()
            assertTrue("First acquisition must succeed", ModelDownloadManager.tryAcquireDownloadSlot(inFlight, "gemma3_270m"))
            assertFalse("Duplicate tap for same model must be blocked", ModelDownloadManager.tryAcquireDownloadSlot(inFlight, "gemma3_270m"))
            assertFalse("Overlapping second model download must wait for lock", ModelDownloadManager.tryAcquireDownloadSlot(inFlight, "laya"))
            inFlight.remove("gemma3_270m")
            assertTrue("Should allow next download after release", ModelDownloadManager.tryAcquireDownloadSlot(inFlight, "laya"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
