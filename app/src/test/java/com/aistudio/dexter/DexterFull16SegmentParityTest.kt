package com.aistudio.dexter

import com.aistudio.dexter.data.model.DocumentItem
import com.aistudio.dexter.data.model.RuleItem
import com.aistudio.dexter.engine.ContractValidationError
import com.aistudio.dexter.engine.DexterCapabilityMatrix
import com.aistudio.dexter.engine.DexterContractValidator
import com.aistudio.dexter.engine.DexterIntentRouter
import com.aistudio.dexter.engine.DexterRagRetriever
import com.aistudio.dexter.engine.DexterWorkingMemory
import com.aistudio.dexter.engine.SegmentOp
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Automated 16-Segment Full-Parity Verification Suite against DEXTER_16_SEGMENT_DATABASE_REPORT.md.
 */
class DexterFull16SegmentParityTest {

    @Before
    fun setUp() {
        DexterWorkingMemory.clear()
        DexterRagRetriever.invalidateRulesCache()
    }

    @Test
    fun `01 needle tools json includes matrix_create for 14 writable segments and keeps seg 14 and 16 read-only`() {
        val raw = DexterCapabilityMatrix.generateNeedleToolsJson()
        val arr = JSONArray(raw)
        val toolsByName = (0 until arr.length()).associate { i ->
            val fn = arr.getJSONObject(i).getJSONObject("function")
            fn.getString("name") to fn
        }

        assertTrue(toolsByName.containsKey("matrix_create"))
        assertTrue(toolsByName.containsKey("matrix_count"))
        assertTrue(toolsByName.containsKey("matrix_list"))
        assertTrue(toolsByName.containsKey("matrix_update"))
        assertTrue(toolsByName.containsKey("matrix_delete"))

        val createDesc = toolsByName["matrix_create"]!!.getString("description")
        for (segId in listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 15)) {
            val seg = DexterCapabilityMatrix.getSegment(segId)!!
            assertTrue("Seg $segId missing from matrix_create desc", createDesc.contains("${seg.segmentId}=${seg.segmentKey}"))
            assertTrue("Seg $segId must allow CREATE", SegmentOp.CREATE in seg.supportedOps)
        }

        // Validator maps matrix_create -> MATRIX_CREATE cleanly
        assertEquals("MATRIX_CREATE", DexterContractValidator.normalizeIntent("matrix_create"))

        // Read-only Segments 14 (briefing_runs) & 16 (audit) reject CREATE / UPDATE / DELETE
        for (roSeg in listOf(14, 16)) {
            val seg = DexterCapabilityMatrix.getSegment(roSeg)!!
            assertEquals(setOf(SegmentOp.COUNT, SegmentOp.LIST, SegmentOp.SEARCH), seg.supportedOps)
            for (writeOp in listOf("matrix_create", "matrix_update", "matrix_delete")) {
                var rejected = false
                try {
                    DexterContractValidator.parseAndValidateAction(
                        mapOf(
                            "intent" to writeOp,
                            "parameters" to mapOf(
                                "segment" to roSeg,
                                "target_query" to "test",
                                "fields" to mapOf(seg.displayColumn to "MutateAttempt")
                            )
                        )
                    )
                } catch (_: ContractValidationError) {
                    rejected = true
                }
                assertTrue("Expected $writeOp on read-only Seg $roSeg to be rejected", rejected)
            }
        }
    }

    @Test
    fun `02 all 6 sub-tables route accurately and account balance targets finance_accounts`() {
        val cases = listOf(
            Triple(2, "project_milestones", "show my milestones for seminar"),
            Triple(4, "finance_accounts", "what is my account balance?"),
            Triple(8, "relationship_interactions", "list my recent call log interactions"),
            Triple(9, "wellbeing_hydration", "I had 2 glasses of water"),
            Triple(9, "wellbeing_sleep", "log sleep from 11pm to 7am"),
            Triple(12, "intake_schedules", "show my intake schedules")
        )
        for ((expectedSeg, expectedTable, utterance) in cases) {
            val resolved = DexterCapabilityMatrix.resolveTargetFromText(utterance)
            assertNotNull("Failed resolving sub-table for '$utterance'", resolved)
            assertEquals("Wrong segment for '$utterance'", expectedSeg, resolved!!.segment.segmentId)
            assertEquals("Wrong sub-table for '$utterance'", expectedTable, resolved.tableName)
        }

        // Verify voice question "what is my account balance?" routes directly to Seg 4 finance_accounts
        val balanceIntent = DexterIntentRouter.parse("what is my account balance?")
        assertEquals("MATRIX_LIST", balanceIntent.intent)
        assertEquals(4, balanceIntent.parameters["segment"])
        assertEquals("finance_accounts", balanceIntent.parameters["table"])

        // Verify backfill recovers valid slots across Segments 7, 8, 10, 11, 12, 13, 15 without fabricating fake schedule times
        val missingTimeSchedule = DexterCapabilityMatrix.backfillMatrixAction("schedule deep work", segmentId = 7, op = SegmentOp.CREATE)
        assertNull("Must NOT fabricate fake start_time", missingTimeSchedule.fields["start_time"])

        val validSchedule = DexterCapabilityMatrix.backfillMatrixAction("schedule deep work from 9am to 11am", segmentId = 7, op = SegmentOp.CREATE)
        assertEquals("Deep work", validSchedule.fields["title"]?.toString()?.trim())
        assertTrue((validSchedule.fields["start_time"] as? String).orEmpty().isNotBlank())
        assertTrue((validSchedule.fields["end_time"] as? String).orEmpty().isNotBlank())

        val backfilledRule = DexterCapabilityMatrix.backfillMatrixAction("add strict rule confirm before deleting finance", segmentId = 15, op = SegmentOp.CREATE)
        assertTrue((backfilledRule.fields["rule_text"] as? String).orEmpty().isNotBlank())
        assertEquals("Strict", backfilledRule.fields["enforcement_level"])

        val backfilledHabit = DexterCapabilityMatrix.backfillMatrixAction("create habit morning meditation daily at 7am", segmentId = 10, op = SegmentOp.CREATE)
        assertTrue((backfilledHabit.fields["name"] as? String).orEmpty().isNotBlank())

        val backfilledAlert = DexterCapabilityMatrix.backfillMatrixAction("add urgent alert server battery low", segmentId = 13, op = SegmentOp.CREATE)
        assertTrue((backfilledAlert.fields["title"] as? String).orEmpty().isNotBlank())

        val backfilledDoc = DexterCapabilityMatrix.backfillMatrixAction("remember that my wifi password is dexter99", segmentId = 11, op = SegmentOp.CREATE)
        assertTrue((backfilledDoc.fields["content"] as? String).orEmpty().contains("dexter99"))

        val backfilledIntake = DexterCapabilityMatrix.backfillMatrixAction("capture thought build local rag index", segmentId = 12, op = SegmentOp.CREATE)
        assertTrue((backfilledIntake.fields["note_text"] as? String).orEmpty().contains("rag"))

        val backfilledPerson = DexterCapabilityMatrix.backfillMatrixAction("add contact Rohan colleague", segmentId = 8, op = SegmentOp.CREATE)
        assertEquals("Rohan", backfilledPerson.fields["name"])
    }

    @Test
    fun `03 scoped rag embeds Segment 11 core memory and Segment 15 rules within 800 char budget`() {
        val coreDigest = DexterRagRetriever.formatCoreMemorySummary(
            listOf(
                DocumentItem(
                    id = 1L,
                    title = "Identity",
                    content = "Software builder focusing on offline AI assistants and morning deep work.",
                    isCoreMemory = true
                ),
                DocumentItem(
                    id = 2L,
                    title = "Normal Note",
                    content = "Non-core note that should be filtered out.",
                    isCoreMemory = false
                )
            )
        )
        assertTrue(coreDigest.startsWith("CoreMemory:"))
        assertTrue(coreDigest.contains("Identity:"))
        assertFalse(coreDigest.contains("Normal Note"))

        val rulesDigest = DexterRagRetriever.formatRulesSummary(
            listOf(RuleItem(1L, "Never leak personal DB records.", "Strict", isEnabled = true))
        )
        val packet = DexterRagRetriever.assembleBudgetedPacket(
            identityLine = "Dexter (100% offline Jarvis). Status: active.",
            rulesLine = rulesDigest,
            metricsLine = "Metrics: pending=3, spent=Rs200, water=1750ml, habits=2/3, alerts=3.",
            recordLines = listOf("[S1:Tasks & Action Items] Finish specs (PENDING/HIGH)"),
            turnLines = listOf("U: how are my habits? -> D: 2 of 3 habits done today."),
            coreMemoryLine = coreDigest
        )

        assertTrue("RAG packet exceeded 800 chars (${packet.length})", packet.length <= DexterRagRetriever.MAX_PACKET_CHARS)
        assertTrue(packet.contains("CoreMemory:"))
        assertTrue(packet.contains("Identity:"))
        assertTrue(packet.contains("Never leak personal DB records."))
        assertTrue(packet.contains("habits=2/3"))
        assertTrue(packet.contains("alerts=3"))
    }

    @Test
    fun `04 working memory resolves pronouns uniformly across non-task segments`() {
        val scenarios = listOf(
            Triple(2, "projects", "Website Launch") to ("mark it completed" to "MATRIX_UPDATE"),
            Triple(3, "goals", "Save Emergency Fund") to ("mark it completed" to "MATRIX_UPDATE"),
            Triple(10, "wellbeing_habits", "Morning Meditation") to ("delete that" to "MATRIX_DELETE"),
            Triple(13, "attention_events", "Electricity Bill Due") to ("mark it completed" to "MATRIX_UPDATE"),
            Triple(15, "system_rules", "Require Backup PIN") to ("delete that" to "MATRIX_DELETE")
        )

        for ((target, followUp) in scenarios) {
            val (segId, tableName, title) = target
            val (phrase, expectedIntent) = followUp
            DexterWorkingMemory.clear()
            DexterWorkingMemory.recordActiveEntity(
                segmentId = segId,
                tableName = tableName,
                recordId = 99L,
                displayTitle = title
            )
            val rewritten = DexterWorkingMemory.resolveReferentialPronouns(phrase)
            val parsed = DexterIntentRouter.parse(rewritten)
            assertEquals("Failed pronoun intent for Seg $segId ('$rewritten')", expectedIntent, parsed.intent)
            assertEquals("Failed pronoun segment for Seg $segId ('$rewritten')", segId, parsed.parameters["segment"])
        }
    }
}
