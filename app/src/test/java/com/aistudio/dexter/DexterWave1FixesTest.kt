package com.aistudio.dexter

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import com.aistudio.dexter.data.db.DexterDatabaseHelper
import com.aistudio.dexter.data.model.AlarmItem
import com.aistudio.dexter.data.model.Priority
import com.aistudio.dexter.data.model.TaskItem
import com.aistudio.dexter.data.repository.AlarmRepository
import com.aistudio.dexter.data.repository.AuditRepository
import com.aistudio.dexter.data.repository.DexterRepository
import com.aistudio.dexter.data.repository.FinanceRepository
import com.aistudio.dexter.data.repository.JournalRepository
import com.aistudio.dexter.data.repository.TaskRepository
import com.aistudio.dexter.engine.ActionContract
import com.aistudio.dexter.engine.DexterActionExecutor
import com.aistudio.dexter.engine.Harness2Engine
import com.aistudio.dexter.receiver.DexterAlarmReceiver
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DexterWave1FixesTest {

    private lateinit var tempDir: File
    private lateinit var testContext: Context

    private class Wave1TestContext(private val rootDir: File) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(rootDir, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(rootDir, "cache").apply { mkdirs() }
        override fun getPackageName(): String = "com.aistudio.dexter.wave1test"
    }

    @Before
    fun setUp() {
        if (java.security.Security.getProvider("AndroidKeyStore") == null) {
            java.security.Security.addProvider(object : java.security.Provider("AndroidKeyStore", 1.0, "JVM Test KeyStore Stub") {
                init {
                    put("KeyStore.AndroidKeyStore", DexterArchitectureDiagnosticTest.JvmKeyStoreSpi::class.java.name)
                }
            })
        }
        tempDir = Files.createTempDirectory("dexter_wave1_test").toFile()
        testContext = Wave1TestContext(tempDir)
    }

    @After
    fun tearDown() {
        DexterAlarmReceiver.testAlarmScheduler = null
        DexterAlarmReceiver.testAlarmCanceller = null
        DexterAlarmReceiver.testBootAlarmsProvider = null
        tempDir.deleteRecursively()
    }

    @Test
    fun `scheduleExactAlarm and BOOT_COMPLETED keep triggerMillis in milliseconds without x1000`() {
        val nowMs = System.currentTimeMillis()
        val futureMorningMs = nowMs + 3_600_000L
        val directCalls = mutableListOf<Triple<Long, String, Long>>()
        DexterAlarmReceiver.testAlarmScheduler = { id, label, triggerMs ->
            directCalls.add(Triple(id, label, triggerMs))
        }

        DexterAlarmReceiver.scheduleExactAlarm(testContext, 42L, "Morning Standup", futureMorningMs)
        assertEquals(1, directCalls.size)
        assertEquals(Triple(42L, "Morning Standup", futureMorningMs), directCalls.single())

        val bootCalls = mutableListOf<Triple<Long, String, Long>>()
        DexterAlarmReceiver.testAlarmScheduler = { id, label, triggerMs ->
            bootCalls.add(Triple(id, label, triggerMs))
        }
        DexterAlarmReceiver.testBootAlarmsProvider = {
            listOf(
                AlarmItem(id = 1L, alarmTime = futureMorningMs, label = "Wake Up", isEnabled = true),
                AlarmItem(id = 2L, alarmTime = nowMs - 60_000L, label = "Expired", isEnabled = true),
                AlarmItem(id = 3L, alarmTime = nowMs + 7_200_000L, label = "Disabled", isEnabled = false)
            )
        }

        val bootIntent = object : Intent(Intent.ACTION_BOOT_COMPLETED) {
            override fun getAction(): String = Intent.ACTION_BOOT_COMPLETED
        }
        DexterAlarmReceiver().onReceive(testContext, bootIntent)

        assertEquals(1, bootCalls.size)
        assertEquals(1L, bootCalls[0].first)
        assertEquals("Wake Up", bootCalls[0].second)
        assertEquals(futureMorningMs, bootCalls[0].third)
    }

    @Test
    fun `CANCEL_ALARMS captures active alarm IDs before disabling and CREATE_ALARM schedules exact ms`() = runBlocking {
        val events = mutableListOf<String>()
        val nowMs = System.currentTimeMillis() + 600_000L
        val storedAlarms = mutableListOf(
            AlarmItem(id = 101L, alarmTime = nowMs, label = "Gym", isEnabled = true),
            AlarmItem(id = 102L, alarmTime = nowMs + 60_000L, label = "Muted", isEnabled = false),
            AlarmItem(id = 103L, alarmTime = nowMs + 120_000L, label = "Standup", isEnabled = true)
        )
        val dbHelper = DexterDatabaseHelper.getInstance(testContext)
        val fakeAlarmRepo = object : AlarmRepository(dbHelper) {
            override fun listAlarms(limit: Int): List<AlarmItem> {
                events.add("list")
                return storedAlarms.toList()
            }

            override fun cancelAlarms(actorType: String): Int {
                events.add("disable_db")
                var disabled = 0
                for (i in storedAlarms.indices) {
                    if (storedAlarms[i].isEnabled) {
                        storedAlarms[i] = storedAlarms[i].copy(isEnabled = false)
                        disabled++
                    }
                }
                return disabled
            }

            override fun createAlarm(alarmTime: Long, label: String, repeatDays: String, requestId: String): AlarmItem {
                return AlarmItem(id = 205L, alarmTime = alarmTime, label = label, repeatDays = repeatDays, isEnabled = true)
            }
        }
        DexterAlarmReceiver.testAlarmCanceller = { alarmId ->
            events.add("cancel_receiver:$alarmId")
        }
        val scheduled = mutableListOf<Triple<Long, String, Long>>()
        DexterAlarmReceiver.testAlarmScheduler = { alarmId, label, triggerMs ->
            scheduled.add(Triple(alarmId, label, triggerMs))
        }

        val repo = DexterRepository(testContext)
        val executor = DexterActionExecutor(
            taskRepo = TaskRepository(dbHelper),
            financeRepo = FinanceRepository(dbHelper),
            alarmRepo = fakeAlarmRepo,
            journalRepo = JournalRepository(dbHelper),
            auditRepo = AuditRepository(dbHelper),
            repository = repo,
            context = testContext
        )

        val cancelResult = executor.executeContract(ActionContract(intent = "CANCEL_ALARMS", confirmed = true))
        assertTrue(cancelResult.success)
        assertEquals(2, cancelResult.data["count"])
        assertEquals(listOf("list", "disable_db", "cancel_receiver:101", "cancel_receiver:103"), events)

        val createResult = executor.executeContract(
            ActionContract(
                intent = "CREATE_ALARM",
                parameters = mapOf("alarm_time" to nowMs, "label" to "Tea"),
                confirmed = true
            )
        )
        assertTrue(createResult.success)
        assertEquals(listOf(Triple(205L, "Tea", nowMs)), scheduled)
    }

    @Test
    fun `compound utterance emits distinct per-item request_ids for same-table inserts`() = runBlocking {
        val dbHelper = DexterDatabaseHelper.getInstance(testContext)
        val insertedTasks = mutableListOf<Pair<String, String>>()
        var nextId = 1L
        val fakeTaskRepo = object : TaskRepository(dbHelper) {
            override fun createTask(
                title: String,
                priority: Priority,
                projectId: Long?,
                dueAt: Long?,
                scheduledStart: Long?,
                scheduledEnd: Long?,
                durationSeconds: Long?,
                actorType: String,
                notes: String,
                category: String,
                requestId: String
            ): TaskItem {
                insertedTasks.add(title to requestId)
                return TaskItem(id = nextId++, title = title, priority = priority)
            }
        }

        val repo = DexterRepository(testContext)
        val executor = DexterActionExecutor(
            taskRepo = fakeTaskRepo,
            financeRepo = FinanceRepository(dbHelper),
            alarmRepo = AlarmRepository(dbHelper),
            journalRepo = JournalRepository(dbHelper),
            auditRepo = AuditRepository(dbHelper),
            repository = repo,
            context = testContext
        )
        val harness = Harness2Engine(testContext, repo, executor)

        val result = harness.executeHarness("create task buy milk and create task call mom")

        assertTrue("Expected compound utterance to succeed: ${result.summaryText}", result.success)
        assertEquals(2, insertedTasks.size)
        assertEquals("buy milk", insertedTasks[0].first.lowercase())
        assertEquals("call mom", insertedTasks[1].first.lowercase())

        val reqId0 = insertedTasks[0].second
        val reqId1 = insertedTasks[1].second
        assertTrue("First sub-action request_id must not be blank", reqId0.isNotBlank())
        assertTrue("Second sub-action request_id must not be blank", reqId1.isNotBlank())
        assertNotEquals("Same-table compound inserts must have distinct request_ids", reqId0, reqId1)
        assertTrue(reqId0.endsWith("_0"))
        assertTrue(reqId1.endsWith("_1"))
    }

    @Test
    fun `hasPlaintextSqliteHeader distinguishes legacy plaintext sqlite header from ciphertext`() {
        val plainFile = File(tempDir, "plain.db").apply {
            writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(64))
        }
        val cipherFile = File(tempDir, "cipher.db").apply {
            writeBytes(ByteArray(80) { (it + 17).toByte() })
        }
        val missingFile = File(tempDir, "missing.db")

        assertTrue(DexterDatabaseHelper.hasPlaintextSqliteHeader(plainFile))
        assertFalse(DexterDatabaseHelper.hasPlaintextSqliteHeader(cipherFile))
        assertFalse(DexterDatabaseHelper.hasPlaintextSqliteHeader(missingFile))
    }
}
