package com.aistudio.dexter.engine

import java.io.Serializable

data class PipelineToken(
    val raw: String,
    val normalized: String,
    val languageTag: String, // e.g. "English (US/UK)", "Chinese (中文)", "Russian (Русский)", "Hindi (हिन्दी)", "Hinglish / Accent"
    val accentNote: String = "Clean Speech"
) : Serializable

data class ExtractedSlot(
    val key: String,
    val value: String,
    val slotType: String // e.g. "METRIC", "CURRENCY", "TEMPORAL", "ENTITY", "ACTION"
) : Serializable

data class DatabaseRowTrace(
    val tableName: String,
    val segmentNumber: Int,
    val segmentTitle: String,
    val operation: String, // "INSERT", "UPDATE", "BATCH"
    val rowData: Map<String, String>
) : Serializable

data class VoicePipelineTrace(
    val query: String,
    val tokenTrace: PipelineToken,
    val intent: String,
    val confidence: Float,
    val targetSegment: Int,
    val segmentName: String,
    val slots: List<ExtractedSlot>,
    val dbTraces: List<DatabaseRowTrace>,
    val responseText: String,
    val executionTimeMs: Long,
    val isSuccess: Boolean
) : Serializable

/**
 * Structured live execution trace recorded for every voice command through Harness².
 * Stored in an in-memory ring buffer and persisted to SQLite (voice_debug_log)
 * so misrouted commands can be diagnosed in one tap.
 */
data class VoiceExecutionTrace(
    val id: Long = System.currentTimeMillis(),
    val rawTranscript: String,
    val normalizedText: String,
    val tierUsed: String,
    val matchedRuleOrModel: String,
    val extractedSlots: Map<String, String>,
    val validatorStatus: String,
    val finalIntent: String,
    val success: Boolean,
    val summaryText: String,
    val latencyMs: Long,
    val timestampMs: Long = System.currentTimeMillis(),
    val isFlagged: Boolean = false,
    val tierHistory: List<String> = emptyList(),
    val activeEntitySummary: String = "none",
    val pendingSlotSummary: String = "none"
) {
    fun formatReport(): String {
        val slotsStr = if (extractedSlots.isEmpty()) "{}" else extractedSlots.entries.joinToString(", ", "{", "}") { "${it.key}=${it.value}" }
        val historyStr = if (tierHistory.isEmpty()) tierUsed else tierHistory.joinToString(" | ")
        return buildString {
            append("=== DEXTER VOICE TRACE ===\n")
            append("Raw Transcript: \"$rawTranscript\"\n")
            append("Normalized:     \"$normalizedText\"\n")
            append("Tier Used:      $tierUsed\n")
            append("Tier History:   $historyStr\n")
            append("Active Entity:  $activeEntitySummary\n")
            append("Pending Slot:   $pendingSlotSummary\n")
            append("Matched Rule:   $matchedRuleOrModel\n")
            append("Final Intent:   $finalIntent\n")
            append("Extracted Slots:$slotsStr\n")
            append("Validator:      $validatorStatus\n")
            append("Success:        $success (${latencyMs}ms)\n")
            append("Response:       \"$summaryText\"\n")
            append("Flagged:        $isFlagged\n")
        }
    }
}

object VoiceDebugTraceStore {
    private const val MAX_RING_SIZE = 50
    private val ringBuffer = ArrayDeque<VoiceExecutionTrace>(MAX_RING_SIZE)

    @Synchronized
    fun record(trace: VoiceExecutionTrace, dbHelper: com.aistudio.dexter.data.db.DexterDatabaseHelper? = null): VoiceExecutionTrace {
        if (ringBuffer.size >= MAX_RING_SIZE) {
            ringBuffer.removeFirst()
        }
        ringBuffer.addLast(trace)
        dbHelper?.insertVoiceDebugTrace(trace)
        return trace
    }

    @Synchronized
    fun getLatest(): VoiceExecutionTrace? = ringBuffer.lastOrNull()

    @Synchronized
    fun getAll(): List<VoiceExecutionTrace> = ringBuffer.toList().asReversed()

    @Synchronized
    fun markLatestFlagged(dbHelper: com.aistudio.dexter.data.db.DexterDatabaseHelper? = null): VoiceExecutionTrace? {
        val last = ringBuffer.removeLastOrNull() ?: return null
        val flagged = last.copy(isFlagged = true)
        ringBuffer.addLast(flagged)
        dbHelper?.flagLatestVoiceDebugTrace()
        return flagged
    }

    @Synchronized
    fun clear() {
        ringBuffer.clear()
    }
}

/**
 * Live diagnostic result for an individual on-device model (Laya, Needle 3, Gemma 3 270M).
 */
data class ModelHealthReport(
    val modelName: String,
    val filePath: String,
    val fileSizeBytes: Long,
    val fileFound: Boolean,
    val loadPassed: Boolean,
    val isNeuralInference: Boolean,
    val errorMessage: String? = null,
    val latencyMs: Long = 0L,
    val sampleOutput: String = ""
) {
    val fileStatusLabel: String
        get() = if (fileFound) {
            val mb = fileSizeBytes / (1024.0 * 1024.0)
            String.format(java.util.Locale.US, "FOUND (%.1f MB)", mb)
        } else {
            "MISSING"
        }

    val loadStatusLabel: String
        get() = if (loadPassed) "PASS" else "FAIL"
}
