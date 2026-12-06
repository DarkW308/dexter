package com.aistudio.dexter

import com.aistudio.dexter.data.db.DexterDatabaseHelper
import com.aistudio.dexter.data.model.BriefingItem
import com.aistudio.dexter.data.model.DiagnosticsInfo
import com.aistudio.dexter.data.model.EndOfDaySummaryReport
import com.aistudio.dexter.data.model.RuleItem
import com.aistudio.dexter.engine.ConfirmationRequiredException
import com.aistudio.dexter.engine.ContractValidationError
import com.aistudio.dexter.engine.DeviceHardwareProfile
import com.aistudio.dexter.engine.DexterCapabilityMatrix
import com.aistudio.dexter.engine.DexterContractValidator
import com.aistudio.dexter.engine.DexterIntentRouter
import com.aistudio.dexter.engine.DexterRagRetriever
import com.aistudio.dexter.engine.ModelDownloadManager
import com.aistudio.dexter.engine.RagCluster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DexterPipelineIntegrityAndRagTest {

    @Before
    fun setUp() {
        DexterRagRetriever.invalidateRulesCache()
    }

    @Test
    fun `01 MATRIX_SEARCH validates across all segments and rejects hallucinated table`() {
        assertEquals("MATRIX_SEARCH", DexterContractValidator.normalizeIntent("matrix_search"))
        val ok = DexterContractValidator.parseAndValidateAction(
            mapOf(
                "intent" to "MATRIX_SEARCH",
                "parameters" to mapOf("segment" to 5, "target_query" to "architecture")
            )
        )
        assertEquals("MATRIX_SEARCH", ok.intent)
        assertEquals(5, ok.parameters["segment"])

        var rejected = false
        try {
            DexterContractValidator.parseAndValidateAction(
                mapOf(
                    "intent" to "MATRIX_SEARCH",
                    "parameters" to mapOf("segment" to 16, "table" to "performance", "target_query" to "ram")
                )
            )
        } catch (_: ContractValidationError) {
            rejected = true
        }
        assertTrue("Expected hallucinated table 'performance' to be rejected", rejected)
    }

    @Test
    fun `02 segment 4 accepts 15000 rupees above 1M paise, blocks above 1M rupees, and preserves balance deltas`() {
        val validLargeRupees = DexterContractValidator.parseAndValidateAction(
            mapOf(
                "intent" to "LOG_EXPENSE",
                "parameters" to mapOf("amountMinor" to 1_500_000L, "description" to "Laptop purchase", "type" to "DEBIT")
            )
        )
        assertEquals(15_000.0, validLargeRupees.parameters["amount"] as Double, 0.01)
        assertEquals(1_500_000L, validLargeRupees.parameters["amountMinor"])

        var rejectedOverMillionRupees = false
        try {
            DexterContractValidator.parseAndValidateAction(
                mapOf(
                    "intent" to "LOG_EXPENSE",
                    "parameters" to mapOf("amountMinor" to 100_000_001L, "description" to "Over cap")
                )
            )
        } catch (_: ContractValidationError) {
            rejectedOverMillionRupees = true
        }
        assertTrue("Expected > ₹1,000,000 (100M paise) to be rejected", rejectedOverMillionRupees)

        assertEquals(-150_000L, DexterDatabaseHelper.computeFinanceAccountDelta("DEBIT", 150_000L, revert = false))
        assertEquals(150_000L, DexterDatabaseHelper.computeFinanceAccountDelta("DEBIT", 150_000L, revert = true))
        assertEquals(500_000L, DexterDatabaseHelper.computeFinanceAccountDelta("CREDIT", 500_000L, revert = false))
        assertEquals(-500_000L, DexterDatabaseHelper.computeFinanceAccountDelta("CREDIT", 500_000L, revert = true))
    }

    @Test
    fun `03 segment 10 midnight habit rollover resets previous calendar day without corrupting today`() {
        val now = System.currentTimeMillis()
        val todayStart = DexterDatabaseHelper.startOfLocalDayMillis(now)
        val yesterdayMs = todayStart - 60_000L
        val earlierTodayMs = todayStart + 60_000L

        assertTrue(DexterDatabaseHelper.isHabitRolloverNeeded(isDoneToday = true, lastCompletedAt = yesterdayMs, nowMs = now))
        assertFalse(DexterDatabaseHelper.isHabitRolloverNeeded(isDoneToday = true, lastCompletedAt = earlierTodayMs, nowMs = now))
        assertFalse(DexterDatabaseHelper.isHabitRolloverNeeded(isDoneToday = false, lastCompletedAt = yesterdayMs, nowMs = now))
    }

    @Test
    fun `04 segment 15 Strict rule requires confirmation before deleting finance records on T1 path`() {
        val parsed = DexterIntentRouter.parse("delete expense lunch")
        assertEquals("MATRIX_DELETE", parsed.intent)
        assertEquals(4, parsed.parameters["segment"])

        val strictFinanceRule = listOf(
            RuleItem(1L, "Require manual PIN or confirmation before deleting finance records.", "Strict", isEnabled = true)
        )

        var blockedByRule = false
        try {
            DexterContractValidator.parseAndValidateAction(
                mapOf("intent" to parsed.intent, "parameters" to parsed.parameters, "confirmed" to false),
                activeRules = strictFinanceRule
            )
        } catch (_: ConfirmationRequiredException) {
            blockedByRule = true
        }
        assertTrue("Expected Strict Seg 15 rule to demand confirmation on unconfirmed finance delete", blockedByRule)

        val confirmedOk = DexterContractValidator.parseAndValidateAction(
            mapOf("intent" to parsed.intent, "parameters" to parsed.parameters, "confirmed" to true),
            activeRules = strictFinanceRule
        )
        assertTrue(confirmedOk.confirmed)
    }

    @Test
    fun `05 db v6 migration parity covers journal_fts and companion sub-table request_id`() {
        assertEquals(6, DexterDatabaseHelper.DATABASE_VERSION)
        val tables = DexterDatabaseHelper.companionTablesWithRequestId()
        assertTrue(tables.contains("project_milestones"))
        assertTrue(tables.contains("finance_accounts"))
        assertTrue(tables.contains("intake_schedules"))

        val seg5 = DexterCapabilityMatrix.getSegment(5)!!
        assertEquals("journal_fts", seg5.ftsTable)
    }

    @Test
    fun `06 3-layer dynamic rag routes all 6 clusters and adapts context window by RAM`() {
        assertEquals(1024L, DeviceHardwareProfile.getOptimalContextSizeForRam(4L * 1024 * 1024 * 1024))
        assertEquals(2048L, DeviceHardwareProfile.getOptimalContextSizeForRam(6L * 1024 * 1024 * 1024))
        assertEquals(1200, DeviceHardwareProfile.getRagBudgetCharsForRam(4L * 1024 * 1024 * 1024))
        assertEquals(2200, DeviceHardwareProfile.getRagBudgetCharsForRam(8L * 1024 * 1024 * 1024))

        assertTrue(DexterRagRetriever.classifyRetrievalClusters("can i afford dinner given my bank balance and goals").contains(RagCluster.MONEY_GOALS))
        assertTrue(DexterRagRetriever.classifyRetrievalClusters("what tasks deadlines and schedule blocks do i have today").contains(RagCluster.WORK_SCHEDULE))
        assertTrue(DexterRagRetriever.classifyRetrievalClusters("when did i last call rahul and any urgent alerts").contains(RagCluster.PEOPLE_ALERTS))
        assertTrue(DexterRagRetriever.classifyRetrievalClusters("how is my hydration sleep and habit streak").contains(RagCluster.HEALTH_HABITS))
        assertTrue(DexterRagRetriever.classifyRetrievalClusters("what did i write in my diary journal note").contains(RagCluster.MEMORY_NOTES))
        assertTrue(DexterRagRetriever.classifyRetrievalClusters("give me morning briefing and ram battery status").contains(RagCluster.BRIEFING_SYSTEM))
    }

    @Test
    fun `07 durable personal fact statements route to SAVE_KNOWLEDGE with is_core_memory true`() {
        for (phrase in listOf(
            "remember that I am vegetarian and avoid sugar",
            "my work shift is 9 AM to 6 PM",
            "my preference is concise technical replies"
        )) {
            val parsed = DexterIntentRouter.parse(phrase)
            assertEquals("Failed routing '$phrase'", "SAVE_KNOWLEDGE", parsed.intent)
            assertEquals("Expected is_core_memory=true for '$phrase'", true, parsed.parameters["is_core_memory"])
        }
    }

    @Test
    fun `08 Pro 1_5B model tier is hardware-gated for 6GB+ RAM devices`() {
        assertFalse(DeviceHardwareProfile.isStandardPlusRam(4L * 1024 * 1024 * 1024))
        assertTrue(DeviceHardwareProfile.isStandardPlusRam(6L * 1024 * 1024 * 1024))

        val tmpDir = java.nio.file.Files.createTempDirectory("dexter_pro_tier_test").toFile()
        val ctx = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getFilesDir() = tmpDir
        }
        val models = ModelDownloadManager.getInstance(ctx).getPresetModels()
        val pro = models.first { it.id == ModelDownloadManager.MODEL_QWEN25_15B }
        assertTrue(pro.requiresHighRam)
        assertFalse(pro.isHardwareSupported)
        assertTrue(pro.compatibilityNote.contains("Requires 6GB+ RAM"))
    }

    @Test
    fun `09 live telemetry helper and offline model defaults have zero hardcoded device or demo placeholders`() {
        val telemetry = DeviceHardwareProfile.getLiveDeviceTelemetry(null)
        assertTrue(telemetry.deviceName.isNotBlank())
        assertTrue(telemetry.osAndAbi.startsWith("Android "))
        assertTrue(telemetry.socOrHardware.isNotBlank())
        assertTrue(telemetry.appRamMb >= 1)
        assertFalse(telemetry.deviceName.contains("Vivo", ignoreCase = true))
        assertFalse(telemetry.socOrHardware.contains("Helio", ignoreCase = true))

        val diag = DiagnosticsInfo()
        assertEquals("Android Device", diag.deviceName)
        assertEquals(0, diag.totalRecords)
        assertEquals(0L, diag.dbSizeKb)

        val briefing = BriefingItem()
        assertEquals("Offline (no weather)", briefing.weatherText)

        val summary = EndOfDaySummaryReport()
        assertEquals(0, summary.waterMl)
        assertEquals("No sleep logged", summary.sleepSummary)
        assertEquals("₹0.00", summary.formattedSpent)
        assertEquals(6, DexterDatabaseHelper.DATABASE_VERSION)
    }
}
