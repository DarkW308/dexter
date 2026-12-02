package com.aistudio.dexter.engine

import android.content.Context
import android.util.Log
import com.aistudio.dexter.data.db.DexterDatabaseHelper
import com.aistudio.dexter.data.repository.DexterRepository

/**
 * Fast Scoped 16-Segment RAG Retriever budgeted at <= 800 chars (~200 tokens) in < 25ms.
 *
 * Packet sections:
 * 1. Compact offline identity & cached Segment 15 active `system_rules` (invalidated on revision change).
 * 2. Top-3 scoped matches drawn from the top 1-2 candidate segments returned by
 *    [DexterCapabilityMatrix.findCandidateSegments] (never dumps full tables).
 * 3. Last 3 turns from [DexterWorkingMemory.getRecentTurns].
 * 4. Segment 16 `audit` logging for RAG reads & model-driven writes (always with `requestId = ""`
 *    so audit rows never pollute `undo_log`).
 */
object DexterRagRetriever {

    private const val TAG = "DexterRagRetriever"
    const val MAX_PACKET_CHARS = 800
    private const val MAX_RECORD_CANDIDATES = 3
    private const val MAX_RECENT_TURNS = 3

    @Volatile
    private var cachedRulesRevision: Long = -1L

    @Volatile
    private var cachedRulesSection: String = ""

    @Volatile
    private var cachedCoreMemoryRevision: Long = -1L

    @Volatile
    private var cachedCoreMemorySection: String = ""

    data class ScopedRagPacket(
        val text: String,
        val matchedRecordCount: Int,
        val candidateSegments: List<Int>,
        val latencyMs: Long
    )

    internal data class ScoredRecord(
        val segmentId: Int,
        val segmentTitle: String,
        val line: String,
        val score: Double,
        val rowId: Long
    )

    fun invalidateRulesCache() {
        cachedRulesRevision = -1L
        cachedRulesSection = ""
        cachedCoreMemoryRevision = -1L
        cachedCoreMemorySection = ""
    }

    internal fun formatCoreMemorySummary(docs: List<com.aistudio.dexter.data.model.DocumentItem>): String {
        val coreDocs = docs.filter { it.isCoreMemory }
        if (coreDocs.isEmpty()) return ""
        val joined = coreDocs.take(3).joinToString("; ") { doc ->
            val snippet = doc.content.ifBlank { doc.excerpt }.replace("\n", " ").replace(Regex("\\s+"), " ").trim()
            "${doc.title.trim().take(28)}: ${snippet.take(48)}"
        }
        return "CoreMemory: ${joined.take(185)}"
    }

    fun getCoreMemorySummary(repository: DexterRepository): String {
        val currentRev = DexterRepository.currentRevision
        if (cachedCoreMemoryRevision == currentRev) {
            return cachedCoreMemorySection
        }
        val coreDocs = try {
            repository.listDocuments(query = "", categoryFilter = "CORE_MEMORY")
        } catch (_: Exception) {
            emptyList()
        }
        val summary = formatCoreMemorySummary(coreDocs)
        cachedCoreMemorySection = summary
        cachedCoreMemoryRevision = currentRev
        return summary
    }

    internal fun formatRulesSummary(rules: List<com.aistudio.dexter.data.model.RuleItem>): String {
        val activeRules = rules
            .filter { it.isEnabled }
            .sortedByDescending { it.enforcementLevel.equals("Strict", ignoreCase = true) }
        return if (activeRules.isEmpty()) {
            "Rules: default offline personal assistant rules."
        } else {
            val joined = activeRules.take(4).joinToString("; ") {
                "[${it.enforcementLevel}] ${it.ruleText.trim().take(60)}"
            }
            "Rules: ${joined.take(175)}"
        }
    }

    fun getActiveRulesSummary(repository: DexterRepository): String {
        val currentRev = DexterRepository.rulesRevision
        if (cachedRulesRevision == currentRev && cachedRulesSection.isNotEmpty()) {
            return cachedRulesSection
        }
        val activeRules = try {
            repository.listRules()
        } catch (_: Exception) {
            emptyList()
        }
        val summary = formatRulesSummary(activeRules)
        cachedRulesSection = summary
        cachedRulesRevision = currentRev
        return summary
    }

    fun retrieveContextPacket(
        context: Context,
        query: String,
        repository: DexterRepository,
        dbHelper: DexterDatabaseHelper = DexterDatabaseHelper.getInstance(context),
        logAuditRead: Boolean = true
    ): ScopedRagPacket {
        val start = System.currentTimeMillis()
        val identityLine = "Dexter (100% offline Jarvis). Status: active."
        val coreMemoryLine = getCoreMemorySummary(repository)
        val rulesLine = getActiveRulesSummary(repository)

        val candidates = DexterCapabilityMatrix.findCandidateSegments(query, maxCount = 2)
        val topRecords = queryTopScopedRecords(dbHelper, query, candidates)
        val recentTurns = DexterWorkingMemory.getRecentTurns(MAX_RECENT_TURNS)

        val metricsLine = try {
            val b = repository.getDailyBriefing()
            val hMl = repository.getHydrationTodayMl()
            val habits = repository.listHabits()
            val habitsDone = habits.count { it.isDoneToday }
            val unackAlerts = repository.listAttentionEvents(includeAcknowledged = false, includeSnoozed = true).size
            "Metrics: pending=${b.pendingTasksCount}, spent=Rs${b.todaySpentMinor / 100}, water=${hMl}ml, habits=$habitsDone/${habits.size}, alerts=$unackAlerts."
        } catch (_: Exception) {
            ""
        }

        val turnsLines = recentTurns.map { turn ->
            "U: ${turn.userText.take(55)} -> D: ${turn.dexterReply.take(70)}"
        }

        val packet = assembleBudgetedPacket(
            identityLine = identityLine,
            rulesLine = rulesLine,
            metricsLine = metricsLine,
            recordLines = topRecords.map { it.line },
            turnLines = turnsLines,
            coreMemoryLine = coreMemoryLine
        )

        val latency = System.currentTimeMillis() - start
        if (logAuditRead) {
            try {
                repository.logAudit(
                    action = "RAG_READ",
                    details = "segs=${candidates.map { it.segmentId }} hits=${topRecords.size} chars=${packet.length} ${latency}ms",
                    actorType = "HARNESS2_RAG",
                    requestId = "" // Never overwrite undo_log
                )
            } catch (e: Exception) {
                Log.w(TAG, "RAG audit read notice: ${e.message}")
            }
        }

        return ScopedRagPacket(
            text = packet,
            matchedRecordCount = topRecords.size,
            candidateSegments = candidates.map { it.segmentId },
            latencyMs = latency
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
                requestId = "" // Preserve user's 2-minute undo_log target
            )
        } catch (e: Exception) {
            Log.w(TAG, "Model write audit notice: ${e.message}")
        }
    }

    internal fun scoreCandidateRows(
        cleanQuery: String,
        candidates: List<SegmentCapability>,
        rowsLoader: (segmentId: Int, tableName: String) -> List<Map<String, Any?>>
    ): List<ScoredRecord> {
        val scored = mutableListOf<ScoredRecord>()
        for ((candIdx, seg) in candidates.withIndex()) {
            val subTablesToCheck = if (seg.subTables.isNotEmpty()) {
                val explicitSub = DexterCapabilityMatrix.resolveTargetFromText(cleanQuery)
                    ?.takeIf { it.segment.segmentId == seg.segmentId }?.subTable
                if (explicitSub != null) listOf(explicitSub.tableName) else seg.subTables.take(2).map { it.tableName }
            } else {
                listOf(seg.tableName)
            }

            for (tbl in subTablesToCheck) {
                val target = DexterCapabilityMatrix.resolveTarget(seg.segmentId, tbl) ?: continue
                val rows = rowsLoader(seg.segmentId, tbl)
                for (row in rows) {
                    val display = (row[target.displayColumn] ?: row["name"] ?: row["title"] ?: row["rule_text"] ?: row["note_text"] ?: row["description"])
                        ?.toString()?.trim().orEmpty()
                    if (display.isBlank()) continue
                    val statusVal = target.statusColumn?.let { row[it]?.toString() }
                    val priVal = target.priorityColumn?.let { row[it]?.toString() }
                    val extra = listOfNotNull(statusVal, priVal).filter { it.isNotBlank() }.joinToString("/")
                    val rowId = (row["id"] as? Number)?.toLong() ?: 0L
                    val semantic = DexterDatabaseHelper.scoreEntityCandidate(cleanQuery, display, extra)
                    val totalScore = semantic + (if (candIdx == 0) 0.12 else 0.04) + (rowId.coerceAtMost(1000) * 0.00001)
                    val formatted = buildString {
                        append("[S${seg.segmentId}:${seg.segmentTitle}] ")
                        append(display.take(64))
                        if (extra.isNotBlank()) append(" ($extra)")
                    }
                    scored.add(
                        ScoredRecord(
                            segmentId = seg.segmentId,
                            segmentTitle = seg.segmentTitle,
                            line = formatted,
                            score = totalScore,
                            rowId = rowId
                        )
                    )
                }
            }
        }

        return scored
            .distinctBy { "${it.segmentId}:${it.rowId}:${it.line}" }
            .sortedWith(compareByDescending<ScoredRecord> { it.score }.thenByDescending { it.rowId })
            .take(MAX_RECORD_CANDIDATES)
    }

    private fun queryTopScopedRecords(
        dbHelper: DexterDatabaseHelper,
        query: String,
        candidates: List<SegmentCapability>
    ): List<ScoredRecord> {
        val cleanQuery = DexterIntentRouter.normalizeSpokenText(query)
        return scoreCandidateRows(cleanQuery, candidates) { segId, tbl ->
            try {
                val ftsRows = dbHelper.listSegment(segId, searchQuery = cleanQuery, limit = 5, tableName = tbl)
                if (ftsRows.isNotEmpty()) ftsRows else dbHelper.listSegment(segId, limit = 5, tableName = tbl)
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    internal fun assembleBudgetedPacket(
        identityLine: String,
        rulesLine: String,
        metricsLine: String,
        recordLines: List<String>,
        turnLines: List<String>,
        coreMemoryLine: String = ""
    ): String {
        val sb = StringBuilder()
        fun tryAppend(section: String) {
            if (section.isBlank()) return
            val sep = if (sb.isEmpty()) "" else "\n"
            val remaining = MAX_PACKET_CHARS - sb.length - sep.length
            if (remaining <= 0) return
            sb.append(sep)
            sb.append(if (section.length <= remaining) section else section.take(remaining))
        }

        tryAppend(identityLine)
        tryAppend(coreMemoryLine)
        tryAppend(rulesLine)
        tryAppend(metricsLine)
        if (recordLines.isNotEmpty()) {
            tryAppend("Top Records:")
            for (r in recordLines) {
                if (sb.length + r.length + 3 <= MAX_PACKET_CHARS) {
                    tryAppend("- $r")
                }
            }
        }
        if (turnLines.isNotEmpty()) {
            val remaining = MAX_PACKET_CHARS - sb.length
            if (remaining > 28) {
                tryAppend("Recent Turns:")
                for (t in turnLines) {
                    if (sb.length + 12 >= MAX_PACKET_CHARS) break
                    tryAppend("- $t")
                }
            }
        }

        return if (sb.length > MAX_PACKET_CHARS) sb.substring(0, MAX_PACKET_CHARS) else sb.toString()
    }
}
