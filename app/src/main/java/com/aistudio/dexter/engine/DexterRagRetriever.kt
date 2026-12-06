package com.aistudio.dexter.engine

import android.content.Context
import android.util.Log
import com.aistudio.dexter.data.db.DexterDatabaseHelper
import com.aistudio.dexter.data.repository.DexterRepository

enum class RagCluster(val label: String, val segmentTargets: List<Pair<Int, String>>) {
    MONEY_GOALS("Money & Goals", listOf(4 to "finance_accounts", 4 to "finance_transactions", 3 to "goals")),
    WORK_SCHEDULE("Day, Work & Schedule", listOf(1 to "tasks", 2 to "projects", 2 to "project_milestones", 6 to "alarms", 7 to "schedule_blocks")),
    PEOPLE_ALERTS("People & Alerts", listOf(8 to "relationship_people", 8 to "relationship_interactions", 13 to "attention_events")),
    HEALTH_HABITS("Health & Habits", listOf(9 to "wellbeing_mood", 9 to "wellbeing_hydration", 9 to "wellbeing_sleep", 10 to "wellbeing_habits")),
    MEMORY_NOTES("Memory & Notes", listOf(11 to "knowledge_documents", 5 to "journal_entries", 12 to "capture_events")),
    BRIEFING_SYSTEM("Briefings & System", listOf(14 to "briefing_runs", 16 to "audit"))
}

/**
 * 3-Layer Intent-Scoped Dynamic RAG with Adaptive Hardware Context Budget:
 * - Lite devices (< 6 GB RAM): <= 1,200 chars (`1024` ctx).
 * - Standard+ devices (>= 6 GB RAM): <= 2,200 chars (`2048` ctx).
 *
 * Layer 1: Always-On Core (cached on rulesRevision + currentRevision): Strict rules, condensed Core Memory facts, 1-line pulse.
 * Layer 2: Intent-Scoped Dynamic Retrieval across 1-3 matching segment clusters (3-5 compact rows per cluster).
 * Layer 3: Working Memory: Active entity + last 2-4 turns from DexterWorkingMemory.
 */
object DexterRagRetriever {

    private const val TAG = "DexterRagRetriever"
    const val MAX_PACKET_CHARS = 800
    const val LITE_MAX_PACKET_CHARS = DeviceHardwareProfile.RAG_BUDGET_LITE_CHARS
    const val STANDARD_MAX_PACKET_CHARS = DeviceHardwareProfile.RAG_BUDGET_STANDARD_CHARS
    private const val MAX_RECENT_TURNS = 4

    @Volatile
    private var cachedCoreKey: String = ""

    @Volatile
    private var cachedCoreHeader: Pair<String, String> = "" to "" // coreMemoryLine to rulesLine

    data class ScopedRagPacket(
        val text: String,
        val matchedRecordCount: Int,
        val candidateSegments: List<Int>,
        val latencyMs: Long,
        val matchedClusters: List<RagCluster> = emptyList()
    )

    internal data class ScoredRecord(
        val segmentId: Int,
        val segmentTitle: String,
        val line: String,
        val score: Double,
        val rowId: Long
    )

    private val CLUSTER_KEYWORDS: Map<RagCluster, List<String>> = mapOf(
        RagCluster.MONEY_GOALS to listOf("money", "spend", "spent", "expense", "expenses", "finance", "budget", "balance", "bank", "account", "afford", "rupee", "rs", "₹", "salary", "income", "credit", "debit", "goal", "goals", "saving", "savings", "target"),
        RagCluster.WORK_SCHEDULE to listOf("task", "tasks", "todo", "pending", "deadline", "project", "projects", "milestone", "work", "focus", "day", "today", "tomorrow", "schedule", "timetable", "calendar", "meeting", "block", "alarm", "alarms", "reminder", "reminders", "wake"),
        RagCluster.PEOPLE_ALERTS to listOf("who", "person", "people", "friend", "family", "colleague", "doctor", "client", "call", "called", "met", "interaction", "birthday", "contact", "alert", "alerts", "attention", "urgent", "notification", "due", "overdue"),
        RagCluster.HEALTH_HABITS to listOf("health", "water", "hydrate", "hydration", "drink", "drank", "ml", "sleep", "slept", "bedtime", "wake", "mood", "energy", "feeling", "stress", "habit", "habits", "streak", "routine", "meditation", "workout"),
        RagCluster.MEMORY_NOTES to listOf("remember", "note", "notes", "diary", "journal", "vault", "knowledge", "fact", "preference", "shift", "password", "pin", "thought", "idea", "capture", "intake", "wrote", "written"),
        RagCluster.BRIEFING_SYSTEM to listOf("briefing", "summary", "overview", "evening", "morning", "audit", "system", "ram", "memory", "battery", "device", "model", "status", "diagnostic", "history", "performance")
    )

    fun getMaxPacketChars(context: Context?): Int = DeviceHardwareProfile.getRagBudgetChars(context)

    fun invalidateRulesCache() {
        cachedCoreKey = ""
        cachedCoreHeader = "" to ""
    }

    fun classifyRetrievalClusters(query: String, maxClusters: Int = 3): List<RagCluster> {
        val lower = DexterIntentRouter.normalizeSpokenText(query).lowercase()
        val scored = RagCluster.entries.mapNotNull { cluster ->
            val hits = CLUSTER_KEYWORDS[cluster].orEmpty().count { kw ->
                Regex("\\b${Regex.escape(kw)}\\b").containsMatchIn(lower)
            }
            if (hits > 0) cluster to hits else null
        }.sortedByDescending { it.second }.map { it.first }

        return if (scored.isNotEmpty()) {
            scored.take(maxClusters)
        } else {
            listOf(RagCluster.WORK_SCHEDULE, RagCluster.MONEY_GOALS, RagCluster.HEALTH_HABITS).take(maxClusters)
        }
    }

    internal fun formatCoreMemorySummary(docs: List<com.aistudio.dexter.data.model.DocumentItem>): String {
        val coreDocs = docs.filter { it.isCoreMemory }
        if (coreDocs.isEmpty()) return ""
        val joined = coreDocs.take(4).joinToString("; ") { doc ->
            val snippet = doc.content.ifBlank { doc.excerpt }.replace("\n", " ").replace(Regex("\\s+"), " ").trim()
            "${doc.title.trim().take(28)}: ${snippet.take(56)}"
        }
        return "CoreMemory: ${joined.take(220)}"
    }

    internal fun formatRulesSummary(rules: List<com.aistudio.dexter.data.model.RuleItem>): String {
        val activeRules = rules
            .filter { it.isEnabled }
            .sortedByDescending { it.enforcementLevel.equals("Strict", ignoreCase = true) }
        return if (activeRules.isEmpty()) {
            "Rules: default offline privacy rules."
        } else {
            val joined = activeRules.take(4).joinToString("; ") {
                "[${it.enforcementLevel}] ${it.ruleText.trim().take(60)}"
            }
            "Rules: ${joined.take(190)}"
        }
    }

    private fun getCachedCoreSections(repository: DexterRepository): Pair<String, String> {
        val key = "${DexterRepository.rulesRevision}:${DexterRepository.currentRevision}"
        if (cachedCoreKey == key && (cachedCoreHeader.first.isNotEmpty() || cachedCoreHeader.second.isNotEmpty())) {
            return cachedCoreHeader
        }
        val coreLine = try {
            formatCoreMemorySummary(repository.listDocuments(query = "", categoryFilter = "CORE_MEMORY"))
        } catch (_: Exception) { "" }
        val rulesLine = try {
            formatRulesSummary(repository.listRules())
        } catch (_: Exception) { "Rules: default offline privacy rules." }
        return (coreLine to rulesLine).also {
            cachedCoreHeader = it
            cachedCoreKey = key
        }
    }

    fun getCoreMemorySummary(repository: DexterRepository): String = getCachedCoreSections(repository).first
    fun getActiveRulesSummary(repository: DexterRepository): String = getCachedCoreSections(repository).second

    fun retrieveContextPacket(
        context: Context,
        query: String,
        repository: DexterRepository,
        dbHelper: DexterDatabaseHelper = DexterDatabaseHelper.getInstance(context),
        logAuditRead: Boolean = true,
        budgetChars: Int = getMaxPacketChars(context)
    ): ScopedRagPacket {
        val start = System.currentTimeMillis()
        val (coreMemoryLine, rulesLine) = getCachedCoreSections(repository)
        val clusters = classifyRetrievalClusters(query, maxClusters = 3)
        val isStandard = budgetChars >= STANDARD_MAX_PACKET_CHARS

        // Layer 1 Live Pulse (balance, spend_today, pending tasks, water, habits, alerts)
        val metricsLine = try {
            val b = repository.getDailyBriefing()
            val acctBal = dbHelper.listSegment(4, limit = 1, tableName = "finance_accounts")
                .firstOrNull()?.get("balance_minor")?.let { (it as? Number)?.toLong() }
                ?: b.netBalancePaise
            val hMl = repository.getHydrationTodayMl()
            val habits = repository.listHabits()
            val habitsDone = habits.count { it.isDoneToday }
            val unackAlerts = repository.listAttentionEvents(includeAcknowledged = false, includeSnoozed = true).size
            "Pulse: tasks=${b.pendingTasksCount}, bal=Rs${acctBal / 100}, spent=Rs${b.todaySpentMinor / 100}, water=${hMl}ml, habits=$habitsDone/${habits.size}, alerts=$unackAlerts."
        } catch (_: Exception) { "" }

        // Layer 2: Intent-Scoped Dynamic Retrieval (ONLY selected 1-3 clusters)
        val scopedRecords = queryClusters(dbHelper, query, clusters, rowsPerTable = if (isStandard) 4 else 3, maxTotal = if (isStandard) 10 else 5)

        // Layer 3: Working Memory (Active Entity + last 2-4 compressed turns)
        val turnLimit = if (isStandard) MAX_RECENT_TURNS else 2
        val recentTurns = DexterWorkingMemory.getRecentTurns(turnLimit)
        val activeEntity = DexterWorkingMemory.describeActiveEntity().takeIf { it != "none" }
        val turnsLines = buildList {
            activeEntity?.let { add("Active: $it") }
            recentTurns.forEach { t -> add("U: ${t.userText.take(55)} -> D: ${t.dexterReply.take(75)}") }
        }

        val packet = assembleBudgetedPacket(
            identityLine = "Dexter (100% offline Jarvis). Clusters=${clusters.joinToString(",") { it.name }}.",
            rulesLine = rulesLine,
            metricsLine = metricsLine,
            recordLines = scopedRecords.map { it.line },
            turnLines = turnsLines,
            coreMemoryLine = coreMemoryLine,
            maxBudgetChars = budgetChars
        )

        val candidateSegs = clusters.flatMap { c -> c.segmentTargets.map { it.first } }.distinct()
        val latency = System.currentTimeMillis() - start
        if (logAuditRead) {
            try {
                repository.logAudit(
                    action = "RAG_READ",
                    details = "clusters=${clusters.map { it.name }} segs=$candidateSegs hits=${scopedRecords.size} chars=${packet.length}/$budgetChars ${latency}ms",
                    actorType = "HARNESS2_RAG",
                    requestId = ""
                )
            } catch (e: Exception) {
                Log.w(TAG, "RAG audit read notice: ${e.message}")
            }
        }

        return ScopedRagPacket(
            text = packet,
            matchedRecordCount = scopedRecords.size,
            candidateSegments = candidateSegs,
            latencyMs = latency,
            matchedClusters = clusters
        )
    }

    fun logModelDrivenWrite(
        repository: DexterRepository,
        intent: String,
        tierUsed: String,
        summary: String,
        success: Boolean
    ) {
        try {
            repository.logAudit(
                action = "MODEL_WRITE",
                details = "tier=$tierUsed intent=$intent ok=$success: ${summary.take(120)}",
                actorType = "HARNESS2_MODEL",
                requestId = ""
            )
        } catch (e: Exception) {
            Log.w(TAG, "Model write audit notice: ${e.message}")
        }
    }

    private fun queryClusters(
        dbHelper: DexterDatabaseHelper,
        query: String,
        clusters: List<RagCluster>,
        rowsPerTable: Int,
        maxTotal: Int
    ): List<ScoredRecord> {
        val cleanQuery = DexterIntentRouter.normalizeSpokenText(query)
        val out = mutableListOf<ScoredRecord>()
        for ((cIdx, cluster) in clusters.withIndex()) {
            val priorityBoost = (clusters.size - cIdx) * 0.10
            for ((segId, tbl) in cluster.segmentTargets) {
                val target = DexterCapabilityMatrix.resolveTarget(segId, tbl) ?: continue
                val rows = try {
                    val searchHits = if (cleanQuery.isNotBlank()) dbHelper.listSegment(segId, searchQuery = cleanQuery, limit = rowsPerTable, tableName = tbl) else emptyList()
                    searchHits.ifEmpty { dbHelper.listSegment(segId, limit = rowsPerTable, tableName = tbl) }
                } catch (_: Exception) { emptyList() }
                for (row in rows) {
                    formatCompactRow(target, row, priorityBoost)?.let { out.add(it) }
                }
            }
        }
        return out.distinctBy { "${it.segmentId}:${it.rowId}:${it.line}" }
            .sortedWith(compareByDescending<ScoredRecord> { it.score }.thenByDescending { it.rowId })
            .take(maxTotal)
    }

    private fun formatCompactRow(target: ResolvedMatrixTarget, row: Map<String, Any?>, boost: Double): ScoredRecord? {
        val rowId = (row["id"] as? Number)?.toLong() ?: 0L
        val seg = target.segment
        val summary = when (target.tableName) {
            "finance_accounts" -> "${row["name"] ?: "Account"} bal=Rs${((row["balance_minor"] as? Number)?.toLong() ?: 0L) / 100}"
            "finance_transactions" -> "${row["description"] ?: "Txn"} ${row["type"] ?: "DR"} Rs${((row["amount_minor"] as? Number)?.toLong() ?: 0L) / 100} (${row["category"] ?: ""})"
            "wellbeing_hydration" -> "Water ${row["amount_ml"] ?: 0}ml"
            "wellbeing_sleep" -> "Sleep ${row["duration_text"] ?: ""} (${row["bedtime"]}-${row["waketime"]})"
            "wellbeing_habits" -> "${row["name"] ?: "Habit"} streak=${row["streak_count"] ?: 0}d done=${row["is_done_today"] ?: 0}"
            else -> {
                val disp = (row[target.displayColumn] ?: row["name"] ?: row["title"] ?: row["rule_text"] ?: row["note_text"] ?: row["description"])
                    ?.toString()?.trim().orEmpty()
                if (disp.isBlank()) return null
                val extra = listOfNotNull(target.statusColumn?.let { row[it]?.toString() }, target.priorityColumn?.let { row[it]?.toString() })
                    .filter { it.isNotBlank() }.joinToString("/")
                if (extra.isNotBlank()) "${disp.take(64)} ($extra)" else disp.take(68)
            }
        }
        return ScoredRecord(
            segmentId = seg.segmentId,
            segmentTitle = seg.segmentTitle,
            line = "[S${seg.segmentId}:${target.tableName}] $summary",
            score = boost + (rowId.coerceAtMost(500) * 0.0001),
            rowId = rowId
        )
    }

    internal fun scoreCandidateRows(
        cleanQuery: String,
        candidates: List<SegmentCapability>,
        limit: Int = 3,
        rowsLoader: (segmentId: Int, tableName: String) -> List<Map<String, Any?>>
    ): List<ScoredRecord> {
        val scored = mutableListOf<ScoredRecord>()
        for ((candIdx, seg) in candidates.withIndex()) {
            val tables = if (seg.subTables.isNotEmpty()) listOf(seg.tableName) + seg.subTables.take(2).map { it.tableName } else listOf(seg.tableName)
            for (tbl in tables) {
                val target = DexterCapabilityMatrix.resolveTarget(seg.segmentId, tbl) ?: continue
                for (row in rowsLoader(seg.segmentId, tbl)) {
                    val rec = formatCompactRow(target, row, if (candIdx == 0) 0.12 else 0.04) ?: continue
                    val semantic = DexterDatabaseHelper.scoreEntityCandidate(cleanQuery, rec.line)
                    scored.add(rec.copy(score = semantic + rec.score))
                }
            }
        }
        return scored.distinctBy { "${it.segmentId}:${it.rowId}:${it.line}" }
            .sortedWith(compareByDescending<ScoredRecord> { it.score }.thenByDescending { it.rowId })
            .take(limit)
    }

    internal fun assembleBudgetedPacket(
        identityLine: String,
        rulesLine: String,
        metricsLine: String,
        recordLines: List<String>,
        turnLines: List<String>,
        coreMemoryLine: String = "",
        maxBudgetChars: Int = MAX_PACKET_CHARS
    ): String {
        val sb = StringBuilder()
        fun tryAppend(section: String) {
            if (section.isBlank()) return
            val sep = if (sb.isEmpty()) "" else "\n"
            val remaining = maxBudgetChars - sb.length - sep.length
            if (remaining <= 0) return
            sb.append(sep).append(if (section.length <= remaining) section else section.take(remaining))
        }

        tryAppend(identityLine)
        tryAppend(coreMemoryLine)
        tryAppend(rulesLine)
        tryAppend(metricsLine)
        if (recordLines.isNotEmpty()) {
            tryAppend("Scoped Records:")
            for (r in recordLines) {
                if (sb.length + r.length + 3 <= maxBudgetChars) tryAppend("- $r")
            }
        }
        if (turnLines.isNotEmpty() && maxBudgetChars - sb.length > 28) {
            tryAppend("Working Memory:")
            for (t in turnLines) {
                if (sb.length + 12 >= maxBudgetChars) break
                tryAppend("- $t")
            }
        }
        return if (sb.length > maxBudgetChars) sb.substring(0, maxBudgetChars) else sb.toString()
    }
}
