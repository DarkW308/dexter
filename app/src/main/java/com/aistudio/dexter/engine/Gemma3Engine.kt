package com.aistudio.dexter.engine

import ai.onnxruntime.*
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.util.Log
import com.aistudio.dexter.data.repository.DexterRepository
import io.shubham0204.smollm.SmolLM
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Model 3: Gemma 3 270M-it (System-2 On-Device Synthesizer)
 *
 * Executes real autoregressive token generation from `gemma3_270m_q4.gguf` via SmolLM (llama.cpp JNI).
 * Strictly constrained to MAX_NEW_TOKENS = 96, scales threads via DeviceHardwareProfile,
 * and unloads after 45s/180s idle or Android onTrimMemory to protect mobile RAM.
 */
class Gemma3Engine private constructor(private val context: Context) {

    companion object {
        private const val TAG = "Gemma3Engine"
        private const val MODEL_FILENAME = "gemma3_270m_q4.gguf"
        private const val ONNX_MODEL_FILENAME = "gemma3_270m.onnx"
        const val MAX_NEW_TOKENS = 96
        const val SCHEMA_MAX_TOKENS = 48

        @Volatile
        private var INSTANCE: Gemma3Engine? = null

        fun getInstance(context: Context): Gemma3Engine {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Gemma3Engine(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val inferenceMutex = Mutex()
    private var smolLm: SmolLM? = null
    private var loadedModelPath: String? = null
    private var ortEnv: OrtEnvironment? = null
    private var ortSession: OrtSession? = null
    private val isModelLoaded = AtomicBoolean(false)
    @Volatile
    private var lastLoadError: String? = null
    private var idleJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    val modelFile: File
        get() {
            val activeGguf = try {
                ModelDownloadManager.getInstance(context).getActiveConversationalFile()
            } catch (_: Throwable) {
                File(context.filesDir, "models/$MODEL_FILENAME")
            }
            if (activeGguf.exists() && activeGguf.length() > 1024 * 1024L) return activeGguf
            val onnx = File(context.filesDir, "models/$ONNX_MODEL_FILENAME")
            if (onnx.exists() && onnx.length() > 1024 * 1024L) return onnx
            return activeGguf
        }

    fun getActiveBrainLabel(): String {
        val name = modelFile.name.lowercase()
        return when {
            name.contains("1.5b") -> "Qwen 2.5 1.5B Instruct (Pro Jarvis)"
            name.contains("qwen") -> "Qwen 2.5 0.5B Instruct (Smart Jarvis)"
            else -> "Gemma 3 270M-IT (Lite / Fast)"
        }
    }

    init {
        registerMemoryTrimCallbacks()
    }

    private fun registerMemoryTrimCallbacks() {
        try {
            (context.applicationContext as? android.app.Application)?.registerComponentCallbacks(
                object : ComponentCallbacks2 {
                    override fun onTrimMemory(level: Int) {
                        if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
                            Log.i(TAG, "Android onTrimMemory(level=$level) received. Reclaiming Gemma 3 session immediately.")
                            unloadSession()
                        }
                    }

                    override fun onConfigurationChanged(newConfig: Configuration) {}

                    override fun onLowMemory() {
                        Log.w(TAG, "Android onLowMemory critical event. Forcing Gemma 3 session purge.")
                        unloadSession()
                    }
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "Notice registering memory trim callbacks: ${e.message}")
        }
    }

    fun isInstalled(): Boolean {
        val f = modelFile
        return f.exists() && f.length() > 1024 * 1024L
    }

    fun isLoadedInMemory(): Boolean = smolLm != null

    @Volatile
    var lastExtractDiagnostic: String = ""
        private set

    private fun resetIdleTimer() {
        idleJob?.cancel()
        val timeoutMs = DeviceHardwareProfile.getAdaptiveGemmaTimeoutMs(context)
        idleJob = scope.launch {
            delay(timeoutMs)
            unloadSession()
        }
    }

    private suspend fun openSmolLmInstance(file: File): SmolLM {
        val optimalThreads = DeviceHardwareProfile.getOptimalThreadCount(context)
        val adaptiveContextSize = DeviceHardwareProfile.getOptimalContextSize(context)
        val instance = SmolLM()
        instance.load(
            file.absolutePath,
            SmolLM.InferenceParams(
                minP = 0.05f,
                temperature = 0.4f,
                storeChats = false,
                contextSize = adaptiveContextSize,
                chatTemplate = null, // Read official GGUF Jinja chat template
                numThreads = optimalThreads,
                useMmap = true,
                useMlock = false
            )
        )
        instance.addSystemPrompt("You are Dexter, an offline Jarvis personal productivity assistant. Answer directly in 1-2 brief spoken sentences using strictly the provided records and rules.")
        return instance
    }

    private suspend fun ensureLoaded(): Boolean = inferenceMutex.withLock {
        resetIdleTimer()
        val f = modelFile
        if (!isInstalled()) {
            lastLoadError = "Model file missing or incomplete at ${f.absolutePath}"
            isModelLoaded.set(false)
            return@withLock false
        }

        if (isModelLoaded.get() && loadedModelPath == f.absolutePath && (smolLm != null || ortSession != null)) {
            return@withLock true
        }

        return@withLock try {
            if (f.name.endsWith(".gguf", ignoreCase = true)) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                    lastLoadError = "GGUF llama.cpp runtime requires Android 8.0+ (API 26+)"
                    isModelLoaded.set(false)
                    return@withLock false
                }
                closeNativeLocked()
                smolLm = openSmolLmInstance(f)
                loadedModelPath = f.absolutePath
                isModelLoaded.set(true)
                lastLoadError = null
                Log.i(TAG, "Gemma 3 270M GGUF loaded via SmolLM (maxNewTokens=$MAX_NEW_TOKENS)")
                true
            } else {
                closeNativeLocked()
                if (ortEnv == null) {
                    ortEnv = OrtEnvironment.getEnvironment("Gemma3Runtime")
                }
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(DeviceHardwareProfile.getOptimalThreadCount(context))
                    setInterOpNumThreads(1)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                }
                ortSession = ortEnv?.createSession(f.absolutePath, opts)
                loadedModelPath = f.absolutePath
                isModelLoaded.set(true)
                lastLoadError = null
                Log.i(TAG, "Gemma 3 ONNX session loaded at ${f.absolutePath}")
                true
            }
        } catch (t: Throwable) {
            lastLoadError = "${t::class.java.simpleName}: ${t.message ?: "Unknown load error"}"
            Log.e(TAG, "Failed loading Gemma 3 runtime: $lastLoadError", t)
            closeNativeLocked()
            isModelLoaded.set(false)
            false
        }
    }

    private fun closeNativeLocked() {
        try {
            smolLm?.close()
        } catch (e: Throwable) {
            Log.w(TAG, "Notice closing SmolLM native handle: ${e.message}")
        } finally {
            smolLm = null
        }
        try {
            ortSession?.close()
        } catch (e: Throwable) {
            Log.w(TAG, "Notice closing Gemma ONNX session: ${e.message}")
        } finally {
            ortSession = null
        }
        loadedModelPath = null
    }

    fun unloadSession() {
        idleJob?.cancel()
        if (!isModelLoaded.get() && smolLm == null && ortSession == null) return
        isModelLoaded.set(false)
        scope.launch {
            inferenceMutex.withLock {
                closeNativeLocked()
            }
            Log.i(TAG, "Gemma 3 270M unloaded after idle or low-memory signal. RAM reclaimed.")
        }
    }

    /**
     * Synthesizes a natural language voice response over retrieved SQLite context rows.
     * Enforces MAX_NEW_TOKENS = 96 ceiling and incorporates live database context.
     */
    suspend fun synthesize(
        query: String,
        contextData: String,
        repository: DexterRepository?,
        onToken: ((String) -> Unit)? = null
    ): String = withContext(Dispatchers.IO) {
        resetIdleTimer()

        val maxPacketChars = DexterRagRetriever.getMaxPacketChars(context)
        val userPrompt = buildString {
            if (contextData.isNotBlank()) {
                append("Scoped Memory & Records:\n")
                append(contextData.trim().take(maxPacketChars))
                append("\n\n")
            }
            append("User Request: ")
            append(query.trim())
            append("\nReply concisely in 1-2 short spoken sentences.")
        }

        if (ensureLoaded()) {
            try {
                val answer = runGenerativeInference(userPrompt, MAX_NEW_TOKENS, onToken)
                if (answer.isNotBlank()) {
                    return@withContext answer
                }
            } catch (t: Throwable) {
                lastLoadError = "${t::class.java.simpleName}: ${t.message}"
                Log.w(TAG, "${getActiveBrainLabel()} execution notice: ${t.message}. Using calibrated fallback.", t)
            }
        }

        // Offline Fallback when model is missing or failed to generate (never inject Morning Briefing text!)
        val fallback = NeedleConversationalEngine.synthesizeResponse(query, repository).spokenAnswer
        if (fallback.isNotBlank()) onToken?.invoke(fallback)
        return@withContext fallback
    }

    /**
     * Scoped Schema Fallback: Feeds ONLY the candidate segment schemas from [DexterCapabilityMatrix]
     * into Gemma 3 270M so it emits a strict JSON CRUD contract instead of guessing fake defaults.
     */
    suspend fun extractStructuredCommand(utterance: String): StructuredMatrixCommand? = withContext(Dispatchers.IO) {
        if (!isInstalled()) {
            lastExtractDiagnostic = "SKIP (GGUF not installed)"
            return@withContext null
        }
        if (!ensureLoaded()) {
            lastExtractDiagnostic = "FAIL (${lastLoadError ?: "GGUF load failed"})"
            return@withContext null
        }
        val scopedContext = DexterCapabilityMatrix.buildScopedPromptContext(utterance)
        val prompt = "$scopedContext\n\nUser Command: \"${utterance.trim()}\"\nJSON Output:"
        return@withContext try {
            val raw = runGenerativeInference(prompt, SCHEMA_MAX_TOKENS, stopOnBalancedJson = true)
            val snippet = raw.replace("\n", " ").replace(Regex("\\s+"), " ").trim().take(120)
            val parsed = DexterCapabilityMatrix.parseStructuredContractJson(raw, utterance)
            lastExtractDiagnostic = if (parsed != null) {
                "PASS seg=${parsed.segment} op=${parsed.op.name} raw=\"$snippet\""
            } else {
                "MISS raw=\"$snippet\""
            }
            parsed
        } catch (t: Throwable) {
            lastExtractDiagnostic = "FAIL (${t.message})"
            Log.w(TAG, "Gemma 3 scoped schema extraction notice: ${t.message}")
            null
        }
    }

    private class BalancedJsonStopSignal : CancellationException("Balanced JSON captured")

    private fun isBalancedJsonComplete(text: String): Boolean {
        val start = text.indexOf('{')
        if (start < 0) return false
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (c == '\\' && inString) {
                escaped = true
                continue
            }
            if (c == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (c == '{') depth++
                else if (c == '}') {
                    depth--
                    if (depth == 0) return true
                }
            }
        }
        return false
    }

    private suspend fun runGenerativeInference(
        userPrompt: String,
        maxTokens: Int,
        onToken: ((String) -> Unit)? = null,
        stopOnBalancedJson: Boolean = false
    ): String = inferenceMutex.withLock {
        var model = smolLm ?: return@withLock ""
        // Reset session if accumulated prompt history approaches the adaptive context window (72% threshold)
        val refreshThreshold = (DeviceHardwareProfile.getOptimalContextSize(context) * 0.72).toInt()
        if (try { model.getContextLengthUsed() } catch (_: Throwable) { 0 } > refreshThreshold) {
            val f = modelFile
            closeNativeLocked()
            val refreshed = openSmolLmInstance(f)
            smolLm = refreshed
            loadedModelPath = f.absolutePath
            model = refreshed
        }

        val sb = StringBuilder()
        var generatedTokens = 0
        try {
            model.getResponseAsFlow(userPrompt)
                .take(maxTokens.coerceIn(1, MAX_NEW_TOKENS))
                .collect { piece ->
                    sb.append(piece)
                    generatedTokens++
                    val cleanPiece = piece
                        .replace("<end_of_turn>", "")
                        .replace("<eos>", "")
                    if (cleanPiece.isNotEmpty()) {
                        onToken?.invoke(cleanPiece)
                    }
                    if (stopOnBalancedJson && isBalancedJsonComplete(sb.toString())) {
                        throw BalancedJsonStopSignal()
                    }
                }
        } catch (_: BalancedJsonStopSignal) {
            // Stopped early immediately after balanced JSON object closed
        }

        val cleaned = sb.toString()
            .replace("<end_of_turn>", "")
            .replace("<eos>", "")
            .trim()
        Log.d(TAG, "${getActiveBrainLabel()} generated $generatedTokens tokens (${model.getResponseGenerationSpeed()} tok/s)")
        return@withLock cleaned
    }

    /**
     * Independent live health check for VoiceLabActivity 3-Model Diagnostic Panel.
     */
    suspend fun diagnoseHealth(): ModelHealthReport = withContext(Dispatchers.IO) {
        val f = modelFile
        val label = getActiveBrainLabel()
        val exists = isInstalled()
        val size = if (f.exists()) f.length() else 0L
        if (!exists) {
            return@withContext ModelHealthReport(
                modelName = "$label (GGUF / llama.cpp)",
                filePath = f.absolutePath,
                fileSizeBytes = size,
                fileFound = false,
                loadPassed = false,
                isNeuralInference = false,
                errorMessage = "Model missing or incomplete (<1 MB). Download Gemma 3 270M or Qwen 2.5 0.5B from Settings/Profile.",
                latencyMs = 0L,
                sampleOutput = ""
            )
        }

        val start = System.currentTimeMillis()
        val loaded = ensureLoaded()
        if (!loaded) {
            return@withContext ModelHealthReport(
                modelName = "$label (GGUF / llama.cpp)",
                filePath = f.absolutePath,
                fileSizeBytes = size,
                fileFound = true,
                loadPassed = false,
                isNeuralInference = false,
                errorMessage = lastLoadError ?: "Failed to load GGUF/ONNX session.",
                latencyMs = System.currentTimeMillis() - start,
                sampleOutput = ""
            )
        }

        return@withContext try {
            val output = runGenerativeInference("Say in 5 words: Dexter offline check passed.", 24)
            val elapsed = System.currentTimeMillis() - start
            val speed = try { smolLm?.getResponseGenerationSpeed() ?: 0f } catch (_: Throwable) { 0f }
            if (output.isBlank()) {
                ModelHealthReport(
                    modelName = "$label (GGUF / llama.cpp)",
                    filePath = f.absolutePath,
                    fileSizeBytes = size,
                    fileFound = true,
                    loadPassed = false,
                    isNeuralInference = false,
                    errorMessage = lastLoadError ?: "Runtime loaded but generated empty output (likely non-GGUF ONNX without autoregressive head).",
                    latencyMs = elapsed,
                    sampleOutput = ""
                )
            } else {
                val speedNote = if (speed > 0f) String.format(java.util.Locale.US, " [%.1f tok/s]", speed) else ""
                ModelHealthReport(
                    modelName = "$label (GGUF / llama.cpp)",
                    filePath = f.absolutePath,
                    fileSizeBytes = size,
                    fileFound = true,
                    loadPassed = true,
                    isNeuralInference = true,
                    errorMessage = null,
                    latencyMs = elapsed,
                    sampleOutput = "${output.replace("\n", " ").take(90)}$speedNote"
                )
            }
        } catch (t: Throwable) {
            ModelHealthReport(
                modelName = "$label (GGUF / llama.cpp)",
                filePath = f.absolutePath,
                fileSizeBytes = size,
                fileFound = true,
                loadPassed = false,
                isNeuralInference = false,
                errorMessage = "${t::class.java.simpleName}: ${t.message}",
                latencyMs = System.currentTimeMillis() - start,
                sampleOutput = ""
            )
        }
    }
}
