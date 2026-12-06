package com.aistudio.dexter.engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class ModelInfo(
    val id: String,
    val name: String,
    val repoId: String,
    val downloadUrl: String,
    val format: String,
    val targetFile: File,
    val estimatedSizeMb: Double,
    val role: String,
    val compatibilityNote: String,
    val isInstalled: Boolean,
    val installedSizeBytes: Long = 0L,
    val requiresHighRam: Boolean = false,
    val isHardwareSupported: Boolean = true
)

sealed class ModelDownloadState {
    object Idle : ModelDownloadState()
    data class Progress(val modelId: String, val percent: Int, val bytesDownloaded: Long, val totalBytes: Long) : ModelDownloadState()
    data class Success(val modelId: String, val message: String) : ModelDownloadState()
    data class Failure(val modelId: String, val error: String) : ModelDownloadState()
}

/**
 * ModelDownloadManager
 *
 * Manages downloading, updating, and removing on-device Edge AI models from Hugging Face
 * for offline execution across Android 8.1+ devices (Lite and Standard+ RAM tiers).
 * Enables the base APK to remain slim (<40 MB) while downloading real neural weights
 * on first launch into local private storage (100% offline with zero cloud telemetry).
 */
class ModelDownloadManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "ModelDownloadManager"
        const val PREFS_NAME = "dexter_model_prefs"
        const val KEY_ACTIVE_CONVERSATIONAL_MODEL = "active_conversational_gguf"
        const val MODEL_GEMMA3_270M = "gemma3_270m"
        const val MODEL_QWEN25_05B = "qwen25_05b"
        const val MODEL_QWEN25_15B = "qwen25_15b"
        const val MIN_VALID_MODEL_BYTES = 1024L * 1024L
        const val MIN_VALID_TOKENIZER_BYTES = 10L * 1024L

        fun isValidDiskModelFile(file: File, minBytes: Long = MIN_VALID_MODEL_BYTES): Boolean {
            val effectiveMinBytes = if (minBytes == MIN_VALID_MODEL_BYTES && file.name.equals("tokenizer.json", ignoreCase = true)) {
                MIN_VALID_TOKENIZER_BYTES
            } else {
                minBytes
            }
            return file.exists() && file.isFile && file.length() > effectiveMinBytes
        }

        fun tryAcquireDownloadSlot(inFlightSet: MutableSet<String>, modelId: String): Boolean {
            synchronized(inFlightSet) {
                if (inFlightSet.isNotEmpty() || inFlightSet.contains(modelId)) {
                    return false
                }
                inFlightSet.add(modelId)
                return true
            }
        }

        @Volatile
        private var INSTANCE: ModelDownloadManager? = null

        fun getInstance(context: Context): ModelDownloadManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: ModelDownloadManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val _downloadState = MutableStateFlow<ModelDownloadState>(ModelDownloadState.Idle)
    val downloadState: StateFlow<ModelDownloadState> = _downloadState.asStateFlow()

    private var currentDownloadJob: Job? = null
    private val inFlightDownloads: MutableSet<String> = mutableSetOf()

    val gemmaTargetFile: File
        get() = File(context.filesDir, "models/gemma3_270m_q4.gguf")

    val qwenTargetFile: File
        get() = File(context.filesDir, "models/qwen2.5-0.5b-instruct-q4_k_m.gguf")

    val qwen15bTargetFile: File
        get() = File(context.filesDir, "models/qwen2.5-1.5b-instruct-q4_k_m.gguf")

    val layaTargetFile: File
        get() = File(context.filesDir, "models/laya_int8.onnx")

    val tokenizerTargetFile: File
        get() = File(context.filesDir, "models/tokenizer.json")

    val needleTargetFile: File
        get() = File(context.filesDir, "needle/needle3.cact")

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun conversationalModelFiles(): Map<String, File> = linkedMapOf(
        MODEL_QWEN25_15B to qwen15bTargetFile,
        MODEL_QWEN25_05B to qwenTargetFile,
        MODEL_GEMMA3_270M to gemmaTargetFile
    )

    fun isConversationalBrainId(modelId: String): Boolean = modelId in conversationalModelFiles()

    fun getActiveConversationalModelId(): String {
        val saved = prefs.getString(KEY_ACTIVE_CONVERSATIONAL_MODEL, MODEL_GEMMA3_270M) ?: MODEL_GEMMA3_270M
        val isStd = DeviceHardwareProfile.isStandardPlusDevice(context)
        if (saved == MODEL_QWEN25_15B && !isStd) return MODEL_QWEN25_05B
        return if (isConversationalBrainId(saved)) saved else MODEL_GEMMA3_270M
    }

    fun setActiveConversationalModelId(modelId: String) {
        val canonical = when {
            modelId == MODEL_QWEN25_15B && DeviceHardwareProfile.isStandardPlusDevice(context) -> MODEL_QWEN25_15B
            modelId == MODEL_QWEN25_05B -> MODEL_QWEN25_05B
            else -> MODEL_GEMMA3_270M
        }
        prefs.edit().putString(KEY_ACTIVE_CONVERSATIONAL_MODEL, canonical).apply()
        Gemma3Engine.getInstance(context).unloadSession()
    }

    /**
     * Resolves the active conversational GGUF file on disk, honoring the user's brain selector
     * while seamlessly falling back if another downloaded GGUF preset is available (>1 MB).
     */
    fun getActiveConversationalFile(): File {
        val files = conversationalModelFiles()
        val preferredId = getActiveConversationalModelId()
        val preferredFile = files[preferredId] ?: gemmaTargetFile
        if (isValidDiskModelFile(preferredFile, MIN_VALID_MODEL_BYTES)) {
            return preferredFile
        }
        for ((id, candidate) in files) {
            if (id != preferredId && (id != MODEL_QWEN25_15B || DeviceHardwareProfile.isStandardPlusDevice(context))) {
                if (isValidDiskModelFile(candidate, MIN_VALID_MODEL_BYTES)) return candidate
            }
        }
        return preferredFile
    }

    fun isDownloadInProgress(modelId: String? = null): Boolean {
        synchronized(inFlightDownloads) {
            return if (modelId == null) inFlightDownloads.isNotEmpty() else inFlightDownloads.contains(modelId)
        }
    }

    /**
     * Verifies all on-disk model artifacts (including unpacking bundled tokenizer.json if needed)
     * and returns fresh status by path (>10 KB for tokenizer.json, >1 MB for binary weights).
     */
    fun verifyAllModelsOnDisk(): List<ModelInfo> {
        val tokFile = tokenizerTargetFile
        if (!isValidDiskModelFile(tokFile, MIN_VALID_TOKENIZER_BYTES)) {
            try {
                tokFile.parentFile?.mkdirs()
                context.assets.open("models/tokenizer.json").use { input ->
                    FileOutputStream(tokFile).use { output -> input.copyTo(output) }
                }
            } catch (_: Exception) {
                // Handled gracefully if absent
            }
        }
        return getPresetModels()
    }

    fun getPresetModels(): List<ModelInfo> {
        val gemmaFile = gemmaTargetFile
        val qwenFile = qwenTargetFile
        val qwen15bFile = qwen15bTargetFile
        val layaFile = layaTargetFile
        val tokenizerFile = tokenizerTargetFile
        val needleFile = needleTargetFile

        val isStdDevice = DeviceHardwareProfile.isStandardPlusDevice(context)

        // Verification checks: >1 MB for binary weights, >10 KB for tokenizer.json
        val gemmaInstalled = isValidDiskModelFile(gemmaFile, MIN_VALID_MODEL_BYTES)
        val qwenInstalled = isValidDiskModelFile(qwenFile, MIN_VALID_MODEL_BYTES)
        val qwen15bInstalled = isValidDiskModelFile(qwen15bFile, MIN_VALID_MODEL_BYTES)
        val layaInstalled = isValidDiskModelFile(layaFile, MIN_VALID_MODEL_BYTES)
        val tokenizerInstalled = isValidDiskModelFile(tokenizerFile, MIN_VALID_TOKENIZER_BYTES)
        val needleInstalled = isValidDiskModelFile(needleFile, MIN_VALID_MODEL_BYTES)

        val gemmaSize = if (gemmaInstalled) gemmaFile.length() else 0L
        val qwenSize = if (qwenInstalled) qwenFile.length() else 0L
        val qwen15bSize = if (qwen15bInstalled) qwen15bFile.length() else 0L
        val layaSize = if (layaInstalled) layaFile.length() else 0L
        val tokenizerSize = if (tokenizerInstalled) tokenizerFile.length() else 0L
        val needleSize = if (needleInstalled) needleFile.length() else 0L

        return listOf(
            ModelInfo(
                id = MODEL_GEMMA3_270M,
                name = "Gemma 3 270M-IT (Lite / Fast)",
                repoId = "unsloth/gemma-3-270m-it-GGUF",
                downloadUrl = "https://huggingface.co/unsloth/gemma-3-270m-it-GGUF/resolve/main/gemma-3-270m-it-Q4_K_M.gguf",
                format = "GGUF INT4",
                targetFile = gemmaFile,
                estimatedSizeMb = 241.0,
                role = "Lite / Fast Conversational Brain (<6 GB RAM · 1024 ctx)",
                compatibilityNote = "SmolLM llama.cpp JNI · Low RAM footprint · Token streaming",
                isInstalled = gemmaInstalled,
                installedSizeBytes = gemmaSize
            ),
            ModelInfo(
                id = MODEL_QWEN25_05B,
                name = "Qwen 2.5 0.5B Instruct (Balanced)",
                repoId = "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
                downloadUrl = "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf",
                format = "GGUF Q4_K_M",
                targetFile = qwenFile,
                estimatedSizeMb = 398.0,
                role = "Balanced Jarvis Conversational Brain (1024/2048 adaptive ctx)",
                compatibilityNote = "SmolLM llama.cpp JNI · Higher instruction IQ · Token streaming",
                isInstalled = qwenInstalled,
                installedSizeBytes = qwenSize
            ),
            ModelInfo(
                id = MODEL_QWEN25_15B,
                name = "Qwen 2.5 1.5B Instruct (Pro Tier)",
                repoId = "Qwen/Qwen2.5-1.5B-Instruct-GGUF",
                downloadUrl = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
                format = "GGUF Q4_K_M",
                targetFile = qwen15bFile,
                estimatedSizeMb = 986.0,
                role = "Pro Jarvis Synthesizer (Moto Edge 20 Fusion+ · 2048 ctx)",
                compatibilityNote = if (isStdDevice) "6GB+ RAM verified · Rich deep reasoning & RAG synthesis" else "Requires 6GB+ RAM",
                isInstalled = qwen15bInstalled,
                installedSizeBytes = qwen15bSize,
                requiresHighRam = true,
                isHardwareSupported = isStdDevice
            ),
            ModelInfo(
                id = "needle3",
                name = "Needle 3 (121M Cactus · Primary Tool-Caller)",
                repoId = "Cactus-Compute/needle3",
                downloadUrl = "https://huggingface.co/Cactus-Compute/needle3/resolve/main/needle3.cact",
                format = "Cactus LSAN",
                targetFile = needleFile,
                estimatedSizeMb = 33.8,
                role = "Primary Neural Tool-Caller & Function Router (~71 MB RAM)",
                compatibilityNote = "Native AArch64 libneedle3.so (jniLibs) + scoped segments",
                isInstalled = needleInstalled,
                installedSizeBytes = needleSize
            ),
            ModelInfo(
                id = "laya",
                name = "Laya ModernBERT INT8 (Optional / Legacy)",
                repoId = "techtheist/laya-onnx",
                downloadUrl = "https://huggingface.co/techtheist/laya-onnx/resolve/main/en/model_int8.onnx",
                format = "ONNX INT8",
                targetFile = layaFile,
                estimatedSizeMb = 554.0,
                role = "Optional Legacy Intent Classifier (Not required for voice path)",
                compatibilityNote = "Retired from critical path · Download only for Voice Lab benchmarks",
                isInstalled = layaInstalled,
                installedSizeBytes = layaSize
            ),
            ModelInfo(
                id = "tokenizer",
                name = "Laya Shared Tokenizer (Optional / Legacy)",
                repoId = "techtheist/laya-onnx",
                downloadUrl = "https://huggingface.co/techtheist/laya-onnx/resolve/main/en/tokenizer.json",
                format = "HF JSON",
                targetFile = tokenizerFile,
                estimatedSizeMb = 3.7,
                role = "Optional Vocabulary for Legacy Laya & ONNX Embedder",
                compatibilityNote = "Bundled locally & verified on disk (> 10 KB)",
                isInstalled = tokenizerInstalled,
                installedSizeBytes = tokenizerSize
            )
        )
    }

    fun hasAnyModelInstalled(): Boolean {
        return getPresetModels().any { it.isInstalled }
    }

    /**
     * Resolves a friendly Hugging Face URL into a direct binary resolve endpoint.
     * e.g. "https://huggingface.co/user/repo/blob/main/file.onnx" -> "https://huggingface.co/user/repo/resolve/main/file.onnx"
     */
    fun normalizeHuggingFaceUrl(rawUrl: String): String {
        var url = rawUrl.trim()
        if (url.startsWith("huggingface.co/")) {
            url = "https://$url"
        }
        if (url.contains("huggingface.co/") && url.contains("/blob/")) {
            url = url.replace("/blob/", "/resolve/")
        }
        // Redirect legacy / 404 convaiinnovations URL to verified working ONNX repository
        if (url.contains("convaiinnovations/laya") && (url.endsWith(".onnx") || url.contains("model_int8"))) {
            url = "https://huggingface.co/techtheist/laya-onnx/resolve/main/en/model_int8.onnx"
        }
        return url
    }

    /**
     * Downloads model weights from Hugging Face with live streaming progress updates.
     */
    fun startDownload(
        modelId: String,
        customUrl: String? = null,
        onProgress: ((percent: Int, bytesDownloaded: Long, totalBytes: Long) -> Unit)? = null,
        onResult: ((success: Boolean, message: String) -> Unit)? = null
    ) {
        val model = getPresetModels().find { it.id == modelId }
        val targetFile = model?.targetFile ?: File(context.filesDir, "models/${modelId}.bin")
        val primaryUrl = normalizeHuggingFaceUrl(customUrl ?: model?.downloadUrl ?: "")

        if (primaryUrl.isBlank()) {
            val err = "Download URL cannot be empty."
            _downloadState.value = ModelDownloadState.Failure(modelId, err)
            onResult?.invoke(false, err)
            return
        }

        // Multi-mirror fallback list for Laya to ensure resilient zero-404 downloads
        val candidateUrls = if (modelId == "laya" && (customUrl == null || customUrl.contains("convaiinnovations/laya") || customUrl.contains("techtheist"))) {
            listOf(
                primaryUrl,
                "https://huggingface.co/bgoldfarb93/laya-int8/resolve/main/laya.onnx",
                "https://huggingface.co/techtheist/laya-onnx/resolve/main/en/model_int4.onnx"
            ).distinct()
        } else {
            listOf(primaryUrl)
        }

        if (!tryAcquireDownloadSlot(inFlightDownloads, modelId)) {
            val active = synchronized(inFlightDownloads) { inFlightDownloads.joinToString(", ") }
            val err = "Download already in progress ($active). Wait for it to finish before starting another."
            Log.w(TAG, err)
            onResult?.invoke(false, err)
            return
        }

        currentDownloadJob = scope.launch {
            try {
            _downloadState.value = ModelDownloadState.Progress(modelId, 0, 0, 0)
            targetFile.parentFile?.mkdirs()
            val tempFile = File(targetFile.parentFile, "${targetFile.name}.tmp")

            var downloadSuccess = false
            var lastException: Exception? = null

            for ((attemptIndex, downloadUrl) in candidateUrls.withIndex()) {
                if (downloadSuccess) break
                try {
                    Log.i(TAG, "Starting download for $modelId (attempt ${attemptIndex + 1}/${candidateUrls.size}) from: $downloadUrl")
                    val request = Request.Builder()
                        .url(downloadUrl)
                        .addHeader("User-Agent", "Dexter-Edge-AI/1.0 (Android; ARM64)")
                        .build()

                    val response = httpClient.newCall(request).execute()
                    if (!response.isSuccessful) {
                        response.close()
                        throw IllegalStateException("HTTP ${response.code}: ${response.message}")
                    }

                    val body = response.body ?: throw IllegalStateException("Empty response body from server.")
                    val totalLength = body.contentLength()

                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            val buffer = ByteArray(65536) // 64 KB streaming buffer for high-throughput edge download
                            var bytesRead: Int
                            var downloadedSoFar = 0L
                            var lastReportedPercent = -1

                            while (input.read(buffer).also { bytesRead = it } != -1) {
                                output.write(buffer, 0, bytesRead)
                                downloadedSoFar += bytesRead

                                val percent = if (totalLength > 0) {
                                    ((downloadedSoFar * 100) / totalLength).toInt().coerceIn(0, 100)
                                } else {
                                    -1
                                }

                                if (percent != lastReportedPercent) {
                                    lastReportedPercent = percent
                                    _downloadState.value = ModelDownloadState.Progress(
                                        modelId, percent, downloadedSoFar, totalLength
                                    )
                                    withContext(Dispatchers.Main) {
                                        onProgress?.invoke(percent, downloadedSoFar, totalLength)
                                    }
                                }
                            }
                        }
                    }

                    // Atomic rename
                    if (targetFile.exists()) targetFile.delete()
                    if (!tempFile.renameTo(targetFile)) {
                        tempFile.copyTo(targetFile, overwrite = true)
                        tempFile.delete()
                    }

                    // If needle binary, ensure executable permissions
                    if (modelId == "needle3") {
                        targetFile.setReadable(true, false)
                        targetFile.setExecutable(true, false)
                    }

                    // If Laya ONNX, reload session; if conversational GGUF, activate or reload
                    if (modelId == "laya") {
                        LayaEngine.getInstance(context).reload()
                    } else if (isConversationalBrainId(modelId)) {
                        setActiveConversationalModelId(modelId)
                    }

                    val successMsg = "Successfully installed ${model?.name ?: modelId} (${targetFile.length() / (1024 * 1024)} MB). Active offline."
                    Log.i(TAG, successMsg)
                    downloadSuccess = true
                    _downloadState.value = ModelDownloadState.Success(modelId, successMsg)
                    withContext(Dispatchers.Main) {
                        onResult?.invoke(true, successMsg)
                    }
                    break

                } catch (e: Exception) {
                    if (tempFile.exists()) tempFile.delete()
                    lastException = e
                    if (e is CancellationException) {
                        Log.i(TAG, "Download cancelled by user.")
                        break
                    }
                    Log.w(TAG, "Download attempt ${attemptIndex + 1} failed for $modelId from $downloadUrl: ${e.message}")
                }
            }

            if (!downloadSuccess) {
                if (tempFile.exists()) tempFile.delete()
                val e = lastException
                val errorMsg = if (e is CancellationException) "Download cancelled." else "Download failed: ${e?.message ?: "Unknown error"}"
                Log.e(TAG, errorMsg, e)
                _downloadState.value = ModelDownloadState.Failure(modelId, errorMsg)
                withContext(Dispatchers.Main) {
                    onResult?.invoke(false, errorMsg)
                }
            }
            } finally {
                synchronized(inFlightDownloads) {
                    inFlightDownloads.remove(modelId)
                }
            }
        }
    }

    fun cancelDownload() {
        currentDownloadJob?.cancel()
        currentDownloadJob = null
        synchronized(inFlightDownloads) {
            inFlightDownloads.clear()
        }
        _downloadState.value = ModelDownloadState.Idle
    }

    fun deleteModel(modelId: String): Boolean {
        if (isDownloadInProgress(modelId)) return false
        val model = getPresetModels().find { it.id == modelId } ?: return false
        if (model.targetFile.exists()) {
            val deleted = model.targetFile.delete()
            if (modelId == "laya") {
                LayaEngine.getInstance(context).reload()
            } else if (isConversationalBrainId(modelId)) {
                Gemma3Engine.getInstance(context).unloadSession()
            }
            return deleted
        }
        return false
    }
}
