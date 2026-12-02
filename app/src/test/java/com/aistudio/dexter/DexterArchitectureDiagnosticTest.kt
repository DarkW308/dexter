package com.aistudio.dexter

import android.content.Context
import android.content.ContextWrapper
import com.aistudio.dexter.data.db.DexterDatabaseHelper
import com.aistudio.dexter.data.repository.DexterRepository
import com.aistudio.dexter.engine.ActionContract
import com.aistudio.dexter.engine.DexterActionExecutor
import com.aistudio.dexter.engine.DexterCapabilityMatrix
import com.aistudio.dexter.engine.DexterContractValidator
import com.aistudio.dexter.engine.DexterIntentRouter
import com.aistudio.dexter.engine.Gemma3Engine
import com.aistudio.dexter.engine.Harness2Engine
import com.aistudio.dexter.engine.LayaEngine
import com.aistudio.dexter.engine.ModelDownloadManager
import com.aistudio.dexter.engine.Needle3Engine
import com.aistudio.dexter.engine.SegmentOp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/**
 * Evidence-Based Architecture Diagnostic Stress Test (Audit Only — No Production Edits).
 *
 * Exercises realistic natural-language voice commands across all 16 Dexter segments through
 * the live Harness2Engine (`propose -> probe -> buildActionContract -> executeHarness`),
 * DexterIntentRouter, DexterCapabilityMatrix, DexterContractValidator, ModelDownloadManager,
 * and model engines (LayaEngine, Needle3Engine, Gemma3Engine).
 */
class DexterArchitectureDiagnosticTest {

    private lateinit var tempDir: File
    private lateinit var testContext: Context
    private lateinit var repository: DexterRepository
    private lateinit var actionExecutor: DexterActionExecutor
    private lateinit var harness: Harness2Engine

    private data class ProbeTrace(
        val proposedTier: String,
        val proposedIntent: String,
        val proposedParams: Map<String, Any?>,
        val isSafeToExecute: Boolean,
        val violations: List<String>,
        val contract: ActionContract?,
        val contractValidationError: String?,
        val executeOutcome: String
    )

    private class DiagnosticTestContext(private val rootDir: File) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(rootDir, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(rootDir, "cache").apply { mkdirs() }
        override fun getPackageName(): String = "com.aistudio.dexter.diagnostic"
    }

    @Suppress("DEPRECATION")
    class JvmKeyStoreSpi : java.security.KeyStoreSpi() {
        override fun engineGetKey(alias: String?, password: CharArray?): java.security.Key? = null
        override fun engineGetCertificateChain(alias: String?): Array<java.security.cert.Certificate>? = null
        override fun engineGetCertificate(alias: String?): java.security.cert.Certificate? = null
        override fun engineGetCreationDate(alias: String?): java.util.Date? = null
        override fun engineSetKeyEntry(alias: String?, key: java.security.Key?, password: CharArray?, chain: Array<out java.security.cert.Certificate>?) {}
        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out java.security.cert.Certificate>?) {}
        override fun engineSetCertificateEntry(alias: String?, cert: java.security.cert.Certificate?) {}
        override fun engineDeleteEntry(alias: String?) {}
        override fun engineAliases(): java.util.Enumeration<String> = java.util.Collections.emptyEnumeration()
        override fun engineContainsAlias(alias: String?): Boolean = false
        override fun engineSize(): Int = 0
        override fun engineIsKeyEntry(alias: String?): Boolean = false
        override fun engineIsCertificateEntry(alias: String?): Boolean = false
        override fun engineGetCertificateAlias(cert: java.security.cert.Certificate?): String? = null
        override fun engineStore(stream: java.io.OutputStream?, password: CharArray?) {}
        override fun engineLoad(stream: java.io.InputStream?, password: CharArray?) {}
    }

    @Suppress("DEPRECATION")
    @Before
    fun setUp() {
        if (java.security.Security.getProvider("AndroidKeyStore") == null) {
            java.security.Security.addProvider(object : java.security.Provider("AndroidKeyStore", 1.0, "JVM Diagnostic KeyStore Stub") {
                init {
                    put("KeyStore.AndroidKeyStore", JvmKeyStoreSpi::class.java.name)
                }
            })
        }
        tempDir = Files.createTempDirectory("dexter_arch_diag").toFile()
        testContext = DiagnosticTestContext(tempDir)
        repository = DexterRepository(testContext)
        actionExecutor = DexterActionExecutor(repository, testContext)
        harness = Harness2Engine(testContext, repository, actionExecutor)
    }

    private suspend fun inspectHarnessPipeline(rawInput: String): ProbeTrace {
        val hCtx = Harness2Engine.HarnessContext(
            pendingTasksCount = 2,
            topPriorityTask = "Existing task",
            activeAlarmsCount = 1,
            todaySpentMinor = 15000L,
            recentInteractions = emptyList()
        )
        val reqId = Harness2Engine.generateDeterministicRequestId(rawInput)

        // Invoke real private propose(rawInput, hContext, reqId) via Kotlin suspend reflection
        val proposeMethod = Harness2Engine::class.java.declaredMethods.first { it.name == "propose" }
        proposeMethod.isAccessible = true
        val proposedPlan = suspendCoroutineReflect<Harness2Engine.ProposedPlan> { cont ->
            proposeMethod.invoke(harness, rawInput, hCtx, reqId, cont)
        }

        // Invoke real private probe(plan, hContext)
        val probeMethod = Harness2Engine::class.java.getDeclaredMethod(
            "probe",
            Harness2Engine.ProposedPlan::class.java,
            Harness2Engine.HarnessContext::class.java
        )
        probeMethod.isAccessible = true
        val probedPlan = probeMethod.invoke(harness, proposedPlan, hCtx) as Harness2Engine.ProbedPlan

        val primary = proposedPlan.actions.firstOrNull()
        val contractMethod = Harness2Engine::class.java.getDeclaredMethod(
            "buildActionContract",
            Harness2Engine.ProposedAction::class.java,
            Boolean::class.javaPrimitiveType
        )
        contractMethod.isAccessible = true
        val contract = primary?.let {
            contractMethod.invoke(harness, it, !it.requiresConfirmation) as ActionContract
        }

        var validationErr: String? = null
        if (contract != null && contract.intent !in setOf("UNRECOGNIZED_COMMAND", "MISSING_SLOT", "NEGATION_SAFETY", "SYNTHESIZE_REPLY")) {
            try {
                DexterContractValidator.parseAndValidateAction(
                    mapOf("intent" to contract.intent, "parameters" to contract.parameters)
                )
            } catch (t: Throwable) {
                validationErr = "${t::class.java.simpleName}: ${t.message}"
            }
        }

        // Also run full executeHarness() to check compose() & JVM SQLite behavior
        val execOutcome = try {
            val res = harness.executeHarness(rawInput)
            "HarnessResult(success=${res.success}, intent=${res.actionResults.firstOrNull()?.intent}, msg=${res.summaryText.take(60)})"
        } catch (t: Throwable) {
            val root = generateSequence(t) { it.cause }.last()
            "THREW ${root::class.java.simpleName}: ${root.message}"
        }

        return ProbeTrace(
            proposedTier = primary?.tierUsed ?: "NONE",
            proposedIntent = primary?.intent ?: "NONE",
            proposedParams = primary?.parameters ?: emptyMap(),
            isSafeToExecute = probedPlan.isSafeToExecute,
            violations = probedPlan.guardrailViolations,
            contract = contract,
            contractValidationError = validationErr,
            executeOutcome = execOutcome
        )
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> suspendCoroutineReflect(block: (Continuation<T>) -> Any?): T =
        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn { cont ->
            val res = block(cont)
            if (res === COROUTINE_SUSPENDED) COROUTINE_SUSPENDED else res as T
        }

    // -----------------------------------------------------------------------
    // 1. Live 16-Segment Stress Matrix via Full Harness2Engine Pipeline
    // -----------------------------------------------------------------------

    private data class SegmentTestVectors(
        val segmentId: Int,
        val name: String,
        val createUtterance: String?,
        val countUtterance: String,
        val listUtterance: String,
        val updateUtterance: String?,
        val deleteUtterance: String?
    )

    @Test
    fun `01 live 16-segment Harness2 pipeline stress matrix`() = runBlocking {
        val vectors = listOf(
            SegmentTestVectors(1, "Tasks", "create a high priority task about reading book", "how many tasks are pending", "show pending tasks", "make reading book urgent", "delete task reading book"),
            SegmentTestVectors(2, "Projects", "create project Dexter Rebuild", "count my projects", "show my projects", "rename project Dexter Rebuild to Orbit", "delete project Dexter Rebuild"),
            SegmentTestVectors(3, "Goals", "create goal run 50 km", "how many goals are active", "list my goals", "mark goal run 50 km completed", "delete goal run 50 km"),
            SegmentTestVectors(4, "Finance", "spent fifty rupees on tea", "how many expenses this month", "how much did i spend", "rename expense tea to green tea", "delete expense tea"),
            SegmentTestVectors(5, "Journal", "journal note finished reading chapter two", "count journal entries", "show my journal notes", "rename note chapter two to chapter three", "delete journal entry chapter two"),
            SegmentTestVectors(6, "Alarms", "remind me tomorrow morning to call mom", "how many alarms are enabled", "show my alarms", "disable alarm call mom", "delete alarm call mom"),
            SegmentTestVectors(7, "Schedule", "schedule deep work from 9am to 11am", "how many schedule blocks today", "show timetable", "rename schedule block deep work to coding", "delete schedule block deep work"),
            SegmentTestVectors(8, "People", "add contact Rahul as friend", "how many contacts do i have", "show contacts", "rename contact Rahul to Rahul Sharma", "delete contact Rahul"),
            SegmentTestVectors(9, "Health", "log mood energized energy high", "count mood entries", "show mood history", "make mood energized low", "delete mood entry energized"),
            SegmentTestVectors(10, "Habits", "create habit morning meditation daily at 7am", "how many habits do i track", "list habits", "disable habit morning meditation", "remove habit morning meditation"),
            SegmentTestVectors(11, "Knowledge", "remember that my bike number is KA01AB1234", "how many knowledge vault documents", "show vault", "rename note bike number to scooter number", "delete knowledge document bike"),
            SegmentTestVectors(12, "Intake", "capture note idea for voice search", "how many intake notes are pending", "list intake notes", "mark intake idea for voice search completed", "delete intake note voice search"),
            SegmentTestVectors(13, "Attention", "add alert battery low", "how many alerts in attention feed", "show alerts", "mark alert battery low completed", "delete alert battery low"),
            SegmentTestVectors(14, "Briefings", null, "count daily briefings", "read my briefing", null, null),
            SegmentTestVectors(15, "Rules", "add rule confirm bulk deletes", "how many safety rules are active", "list safety rules", "disable rule confirm bulk deletes", "delete rule confirm bulk deletes"),
            SegmentTestVectors(16, "Audit", null, "count audit logs", "show audit log", null, null)
        )

        val failures = mutableListOf<String>()
        val report = StringBuilder("\n=== 16-SEGMENT HARNESS2 PIPELINE MATRIX ===\n")

        for (v in vectors) {
            val createCell = if (v.createUtterance == null) {
                "N/A"
            } else {
                val t = inspectHarnessPipeline(v.createUtterance)
                val ok = t.isSafeToExecute &&
                    t.contractValidationError == null &&
                    t.proposedIntent != "UNRECOGNIZED_COMMAND" &&
                    t.proposedIntent != "MISSING_SLOT" &&
                    !(v.segmentId == 13 && t.proposedIntent != "MATRIX_CREATE" && t.proposedIntent != "CREATE_ATTENTION")
                if (!ok) {
                    val reason = "tier=${t.proposedTier}, intent=${t.proposedIntent}, err=${t.contractValidationError ?: t.violations.joinToString()}"
                    failures.add("Seg ${v.segmentId} (${v.name}) CREATE failed for '${v.createUtterance}': $reason")
                    "FAIL($reason)"
                } else {
                    "PASS(${t.proposedIntent})"
                }
            }

            val countTrace = inspectHarnessPipeline(v.countUtterance)
            val countOk = countTrace.isSafeToExecute &&
                countTrace.proposedIntent == "MATRIX_COUNT" &&
                (countTrace.proposedParams["segment"] as? Number)?.toInt() == v.segmentId
            val countCell = if (countOk) "PASS(seg=${v.segmentId})" else {
                val r = "intent=${countTrace.proposedIntent}, seg=${countTrace.proposedParams["segment"]}"
                failures.add("Seg ${v.segmentId} (${v.name}) COUNT failed: $r")
                "FAIL($r)"
            }

            val listTrace = inspectHarnessPipeline(v.listUtterance)
            val listOk = listTrace.isSafeToExecute &&
                listTrace.proposedIntent != "UNRECOGNIZED_COMMAND" &&
                listTrace.proposedIntent != "UNKNOWN"
            val listCell = if (listOk) "PASS(${listTrace.proposedIntent})" else {
                failures.add("Seg ${v.segmentId} (${v.name}) LIST failed: intent=${listTrace.proposedIntent}")
                "FAIL(${listTrace.proposedIntent})"
            }

            val updateCell = if (v.updateUtterance == null) {
                "N/A"
            } else {
                val t = inspectHarnessPipeline(v.updateUtterance)
                val segMatch = (t.proposedParams["segment"] as? Number)?.toInt() == v.segmentId
                val ok = t.isSafeToExecute &&
                    t.proposedIntent == "MATRIX_UPDATE" &&
                    segMatch &&
                    t.contractValidationError == null
                if (!ok) {
                    val r = "intent=${t.proposedIntent}, seg=${t.proposedParams["segment"]}, target=${t.proposedParams["target_query"]}, err=${t.contractValidationError}"
                    failures.add("Seg ${v.segmentId} (${v.name}) UPDATE failed for '${v.updateUtterance}': $r")
                    "FAIL($r)"
                } else {
                    "PASS(MATRIX_UPDATE seg=${v.segmentId})"
                }
            }

            val deleteCell = if (v.deleteUtterance == null) {
                "N/A"
            } else {
                val t = inspectHarnessPipeline(v.deleteUtterance)
                val validSeg1 = v.segmentId == 1 && t.proposedIntent == "CANCEL_TASK_TITLE"
                val validMatrix = t.proposedIntent == "MATRIX_DELETE" &&
                    (t.proposedParams["segment"] as? Number)?.toInt() == v.segmentId
                val ok = t.isSafeToExecute && (validSeg1 || validMatrix) && t.contractValidationError == null
                if (!ok) {
                    val r = "intent=${t.proposedIntent}, seg=${t.proposedParams["segment"]}, target=${t.proposedParams["target_query"]}, err=${t.contractValidationError}"
                    failures.add("Seg ${v.segmentId} (${v.name}) DELETE failed for '${v.deleteUtterance}': $r")
                    "FAIL($r)"
                } else {
                    "PASS(${t.proposedIntent})"
                }
            }

            report.append("Seg ${v.segmentId.toString().padStart(2)} ${v.name.padEnd(10)} | CREATE=$createCell | COUNT=$countCell | LIST=$listCell | UPDATE=$updateCell | DELETE=$deleteCell\n")
        }

        println(report.toString())
        assertTrue(
            "[CRUD_LAYER / HARNESS2_AGENT] ${failures.size} matrix routing/pipeline failures detected:\n${failures.joinToString("\n")}",
            failures.isEmpty()
        )
    }

    // -----------------------------------------------------------------------
    // 2. [HARNESS2_AGENT] Concrete Faults Inside Harness2Engine.kt
    // -----------------------------------------------------------------------

    @Test
    fun `02 HARNESS2_AGENT probe casts amount as Double only and breaks Int or Long amounts`() {
        val hCtx = Harness2Engine.HarnessContext(0, null, 0, 0L, emptyList())
        val probeMethod = Harness2Engine::class.java.getDeclaredMethod(
            "probe",
            Harness2Engine.ProposedPlan::class.java,
            Harness2Engine.HarnessContext::class.java
        )
        probeMethod.isAccessible = true

        // Model/JSON extractors frequently yield Int or Long instead of Double
        val intAmountAction = Harness2Engine.ProposedAction(
            intent = "LOG_EXPENSE",
            parameters = mutableMapOf("amount" to 50, "description" to "Tea"),
            confidence = 0.9f,
            reasoning = "Needle/Laya Int slot test",
            tierUsed = "TIER2_LAYA"
        )
        val plan = Harness2Engine.ProposedPlan("spent 50 on tea", listOf(intAmountAction))
        val probed = probeMethod.invoke(harness, plan, hCtx) as Harness2Engine.ProbedPlan

        assertTrue(
            "[HARNESS2_AGENT] Harness2Engine.probe() rejected valid Int amount=50 because of `as? Double` cast at Harness2Engine.kt:388 (violations=${probed.guardrailViolations})",
            probed.isSafeToExecute
        )
    }

    @Test
    fun `03 HARNESS2_AGENT probe allows CREATE_ALARM without alarmTime and skips LOG_TRANSACTION bounds`() {
        val hCtx = Harness2Engine.HarnessContext(0, null, 0, 0L, emptyList())
        val probeMethod = Harness2Engine::class.java.getDeclaredMethod(
            "probe",
            Harness2Engine.ProposedPlan::class.java,
            Harness2Engine.HarnessContext::class.java
        )
        probeMethod.isAccessible = true

        val brokenAlarm = Harness2Engine.ProposedAction(
            intent = "CREATE_ALARM",
            parameters = mutableMapOf("label" to "Wake up"), // Missing alarmTime!
            confidence = 0.8f,
            reasoning = "Simulated incomplete model output",
            tierUsed = "TIER2_5_NEEDLE_CACT"
        )
        val alarmProbed = probeMethod.invoke(
            harness,
            Harness2Engine.ProposedPlan("set alarm wake up", listOf(brokenAlarm)),
            hCtx
        ) as Harness2Engine.ProbedPlan

        assertFalse(
            "[HARNESS2_AGENT] Harness2Engine.probe() (Harness2Engine.kt:418-432) failed to reject CREATE_ALARM missing alarm_time/alarmTime!",
            alarmProbed.isSafeToExecute
        )
    }

    @Test
    fun `04 HARNESS2_AGENT compound command splitter corrupts titles containing and`() = runBlocking {
        val trace = inspectHarnessPipeline("create a task about toast and jam and add task call mom")
        val firstTitle = trace.proposedParams["title"]?.toString() ?: ""
        assertTrue(
            "[HARNESS2_AGENT] Harness2Engine.propose() (Harness2Engine.kt:216-217) splits blindly on \\s+and\\s+, truncating title to '$firstTitle' instead of preserving 'Toast and jam'",
            firstTitle.contains("toast and jam", ignoreCase = true)
        )
    }

    // -----------------------------------------------------------------------
    // 3. [CRUD_LAYER] Router Collisions, Multi-Table Segment 9 & Undo Gaps
    // -----------------------------------------------------------------------

    @Test
    fun `05 CRUD_LAYER mark goal or alert or pending task collides with COMPLETE_TASK_TITLE`() = runBlocking {
        val goalComplete = inspectHarnessPipeline("mark goal marathon completed")
        assertEquals(
            "[CRUD_LAYER] 'mark goal marathon completed' collided with COMPLETE_TASK_TITLE at DexterIntentRouter.kt:324 instead of MATRIX_UPDATE (Seg 3)",
            "MATRIX_UPDATE",
            goalComplete.proposedIntent
        )

        val resetPending = inspectHarnessPipeline("mark reading book pending")
        assertEquals(
            "[CRUD_LAYER] 'mark reading book pending' collided with COMPLETE_TASK_TITLE at DexterIntentRouter.kt:324 instead of resetting status=PENDING",
            "MATRIX_UPDATE",
            resetPending.proposedIntent
        )
    }

    @Test
    fun `06 CRUD_LAYER segment 9 multi-table collision routes sleep and hydration logs to wrong tables`() = runBlocking {
        val sleepLogShow = inspectHarnessPipeline("show my sleep log")
        assertEquals(
            "[CRUD_LAYER] 'show my sleep log' hit \\blog\\b in journal check (DexterIntentRouter.kt:1270) instead of LIST_SLEEP!",
            "LIST_SLEEP",
            sleepLogShow.proposedIntent
        )

        val moodLogShow = inspectHarnessPipeline("show my mood log")
        assertEquals(
            "[CRUD_LAYER] 'show my mood log' hit \\blog\\b in journal check (DexterIntentRouter.kt:1270) instead of LIST_MOODS!",
            "LIST_MOODS",
            moodLogShow.proposedIntent
        )

        // Segment 9 in DexterCapabilityMatrix only declares table wellbeing_mood, yet includes sleep/hydration aliases
        val seg9Spec = DexterCapabilityMatrix.getSegment(9)!!
        assertEquals("wellbeing_mood", seg9Spec.tableName)
        assertTrue(
            "[CRUD_LAYER] Segment 9 points only to 'wellbeing_mood' while claiming aliases for wellbeing_sleep and wellbeing_hydration -> COUNT/DELETE sleep/hydration operates on wrong SQLite table!",
            !seg9Spec.aliases.contains("sleep") && !seg9Spec.aliases.contains("hydration")
        )
    }

    @Test
    fun `07 CRUD_LAYER Segment 13 Attention lacks voice CREATE and Segment 2 milestones share project table`() = runBlocking {
        val alertCreate = inspectHarnessPipeline("add alert server overheating")
        assertTrue(
            "[CRUD_LAYER] Segment 13 (Attention) has no CREATE extractor in DexterIntentRouter.kt — 'add alert ...' resolved to ${alertCreate.proposedIntent} (${alertCreate.proposedParams})",
            alertCreate.proposedIntent == "MATRIX_CREATE" || alertCreate.proposedIntent == "CREATE_ATTENTION"
        )

        // Segment 2 claims "milestone" aliases while pointing to "projects"
        val seg2 = DexterCapabilityMatrix.getSegment(2)!!
        assertTrue(
            "[CRUD_LAYER] Segment 2 points to '${seg2.tableName}' while aliasing 'milestones' (stored in separate 'project_milestones' table)",
            !seg2.aliases.contains("milestone")
        )
    }

    @Test
    fun `08 CRUD_LAYER legacy delete and complete methods bypass undo_log snapshots`() {
        // Verify source-level contract on TaskRepository / DexterRepository:
        // MATRIX_UPDATE / MATRIX_DELETE call recordUndoSnapshot(), whereas legacy deleteTask / completeTask / deleteGoal / deleteProject / deleteHabit do NOT.
        val taskRepoSrc = File("src/main/java/com/aistudio/dexter/data/repository/TaskRepository.kt")
            .takeIf { it.exists() }
            ?: File("app/src/main/java/com/aistudio/dexter/data/repository/TaskRepository.kt")
        val content = taskRepoSrc.readText()
        val hasUndoOnDelete = content.contains("fun deleteTask") &&
            content.substringAfter("fun deleteTask").substringBefore("override fun searchTasks").contains("recordUndoSnapshot")
        assertTrue(
            "[CRUD_LAYER] TaskRepository.deleteTask() (TaskRepository.kt:213-220) calls db.delete directly without recording undo_log pre-image — 'undo' cannot restore deleted tasks from CANCEL_TASK_TITLE!",
            hasUndoOnDelete
        )
    }

    // -----------------------------------------------------------------------
    // 4. [MODEL_RUNTIME] Thresholds, Unreferenced Paths & Slot Extraction
    // -----------------------------------------------------------------------

    @Test
    fun `09 MODEL_RUNTIME ModelDownloadManager rejects compact sub-1MB tokenizer json`() {
        val compactTokenizer = File(tempDir, "tokenizer.json").apply {
            writeBytes(ByteArray(500 * 1024)) // Realistic 500 KB WordPiece/BPE tokenizer
        }
        assertTrue(
            "[MODEL_RUNTIME] ModelDownloadManager.isValidDiskModelFile (ModelDownloadManager.kt:48) enforces 1 MB minimum, falsely marking valid 500 KB tokenizer.json as MISSING",
            ModelDownloadManager.isValidDiskModelFile(compactTokenizer)
        )
    }

    @Test
    fun `10 MODEL_RUNTIME missing-slot and non-existent-entity guards block unsafe execution cleanly`() = runBlocking {
        val missingAlarm = inspectHarnessPipeline("set an alarm")
        assertEquals("MISSING_SLOT", missingAlarm.proposedIntent)
        assertNotEquals("DAILY_BRIEFING", missingAlarm.proposedIntent)

        val missingAmount = inspectHarnessPipeline("spent on coffee")
        assertEquals("MISSING_SLOT", missingAmount.proposedIntent)

        val missingTaskTitle = inspectHarnessPipeline("create a task")
        assertTrue(
            "Expected UNRECOGNIZED_COMMAND or MISSING_SLOT for blank task, got ${missingTaskTitle.proposedIntent}",
            missingTaskTitle.proposedIntent in setOf("MISSING_SLOT", "UNRECOGNIZED_COMMAND")
        )

        // Needle3Engine calibrated slot extraction works with missingFields (no dummy values!)
        val needle = Needle3Engine.createForTesting()
        val incompleteExpense = needle.extractStructuredSlots("bought groceries", targetSegment = 4)
        assertTrue(
            "Needle3Engine must report missing 'amount' instead of dummy 50.0",
            incompleteExpense.missingFields.contains("amount")
        )
    }
}
