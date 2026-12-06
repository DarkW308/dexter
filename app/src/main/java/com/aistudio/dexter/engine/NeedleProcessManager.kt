package com.aistudio.dexter.engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class NeedleExecOutput(
    val success: Boolean,
    val output: String,
    val error: String?,
    val latencyMs: Long
)

class NeedleProcessManager(private val context: Context) {

    companion object {
        private const val TAG = "NeedleProcessManager"
        private const val BINARY_ASSET_PATH = "needle/needle3"
        private const val BINARY_FILENAME = "needle3"
        const val NATIVE_LIB_FILENAME = "libneedle3.so"
        const val NEEDLE_PORT = 8081
        const val RESET_ENDPOINT = "http://127.0.0.1:$NEEDLE_PORT/reset"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    private var process: Process? = null
    private val isRunning = AtomicBoolean(false)
    private val isStarting = AtomicBoolean(false)
    private var monitorJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    var lastLaunchError: String? = null
        private set

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(1, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    val cactModelFile: File
        get() = File(context.filesDir, "needle/needle3.cact")

    val toolsConfigFile: File
        get() = File(context.filesDir, "needle/tools.json")

    fun hasValidCactModel(): Boolean {
        val f = cactModelFile
        return f.exists() && f.length() > 1024 * 1024L
    }

    /**
     * Unpacks and launches the Needle 3 ARM64 daemon (`--model needle3.cact --tools tools.json --serve --port 8081`).
     */
    fun startDaemon() {
        if ((isRunning.get() && isDaemonActive()) || !isStarting.compareAndSet(false, true)) return

        val isArm64 = android.os.Build.SUPPORTED_ABIS.any { it.contains("arm64") || it.contains("aarch64") }
        if (!isArm64) {
            isStarting.set(false)
            lastLaunchError = "Device architecture is not ARM64."
            Log.i(TAG, "Device architecture is not ARM64. In-process slot extractor active.")
            return
        }

        scope.launch {
            try {
                val binaryFile = prepareBinary()
                if (!hasValidCactModel()) {
                    lastLaunchError = "needle3.cact missing or incomplete at ${cactModelFile.absolutePath}"
                    Log.i(TAG, lastLaunchError!!)
                    return@launch
                }
                if (binaryFile != null && binaryFile.exists()) {
                    ensureToolsJsonExists()
                    launchProcess(binaryFile)
                    if (isRunning.get()) {
                        startHealthMonitor()
                    }
                } else {
                    lastLaunchError = "needle3 binary asset missing."
                }
            } catch (t: Throwable) {
                lastLaunchError = "${t::class.java.simpleName}: ${t.message}"
                Log.e(TAG, "Error starting Needle daemon", t)
            } finally {
                isStarting.set(false)
            }
        }
    }

    val resolvedBinaryPath: String?
        get() = prepareBinary()?.absolutePath

    fun prepareBinary(): File? {
        try {
            val needleDir = File(context.filesDir, "needle")
            if (!needleDir.exists()) needleDir.mkdirs()
            val cactDestination = cactModelFile
            if (!cactDestination.exists()) {
                val list = try { context.assets.list("needle") ?: emptyArray() } catch (_: Throwable) { emptyArray() }
                if (list.contains("needle3.cact")) {
                    context.assets.open("needle/needle3.cact").use { input ->
                        FileOutputStream(cactDestination).use { output ->
                            input.copyTo(output)
                        }
                    }
                    Log.i(TAG, "Unpacked bundled default Needle 3 weights (${cactDestination.length() / (1024 * 1024)} MB)")
                }
            }
            ensureToolsJsonExists()
        } catch (e: Exception) {
            Log.w(TAG, "Needle dir/tools prep notice: ${e.message}")
        }

        // Primary path for Android 8.1 through 16+: packaged under jniLibs/arm64-v8a/libneedle3.so
        // and extracted into read-only nativeLibraryDir (avoids SELinux filesDir W^X Permission denied).
        val nativeDir = try {
            context.applicationInfo?.nativeLibraryDir
        } catch (_: Throwable) {
            null
        }
        if (!nativeDir.isNullOrBlank()) {
            val nativeBin = File(nativeDir, NATIVE_LIB_FILENAME)
            if (nativeBin.exists() && nativeBin.isFile && nativeBin.length() > 0L) {
                return nativeBin
            }
        }

        // Fallback strictly for JVM unit tests or legacy installs where nativeLibraryDir is unavailable
        val destination = File(context.filesDir, BINARY_FILENAME)
        if (destination.exists() && destination.isFile && destination.length() > 0L) {
            return destination
        }
        return try {
            val assetManager = context.assets
            val list = assetManager.list("needle") ?: emptyArray()
            if (!list.contains(BINARY_FILENAME)) {
                return null
            }

            assetManager.open(BINARY_ASSET_PATH).use { input ->
                FileOutputStream(destination).use { output ->
                    input.copyTo(output)
                }
            }

            destination.setReadable(true, false)
            destination.setExecutable(true, false)
            try {
                Runtime.getRuntime().exec(arrayOf("chmod", "755", destination.absolutePath)).waitFor()
            } catch (e: Exception) {
                Log.w(TAG, "chmod failed, fallback to File.setExecutable", e)
            }

            destination
        } catch (e: Exception) {
            Log.w(TAG, "Assets needle binary unpack notice: ${e.message}")
            if (destination.exists()) destination else null
        }
    }

    fun ensureToolsJsonExists() {
        val file = toolsConfigFile
        file.parentFile?.mkdirs()
        val expectedBytes = DexterCapabilityMatrix.generateNeedleToolsJson().toByteArray(Charsets.UTF_8)
        if (!file.exists() || file.length() != expectedBytes.size.toLong() || !file.readBytes().contentEquals(expectedBytes)) {
            file.writeBytes(expectedBytes)
        }
    }

    private fun launchProcess(binary: File) {
        try {
            val threads = DeviceHardwareProfile.getOptimalThreadCount(context)
            val pb = ProcessBuilder(
                binary.absolutePath,
                "--model", cactModelFile.absolutePath,
                "--tools", toolsConfigFile.absolutePath,
                "--threads", threads.toString(),
                "--serve",
                "--port", NEEDLE_PORT.toString()
            )
            pb.directory(context.filesDir)
            pb.redirectErrorStream(true)
            process = pb.start()
            isRunning.set(true)
            lastLaunchError = null
            Log.i(TAG, "Needle 3 daemon launched on 127.0.0.1:$NEEDLE_PORT (threads=$threads)")
        } catch (t: Throwable) {
            isRunning.set(false)
            val msg = t.message ?: t::class.java.simpleName
            lastLaunchError = if (msg.contains("Permission denied", ignoreCase = true) || msg.contains("error=13")) {
                "SELinux/W^X blocked exec from filesDir on Android 10+ ($msg)"
            } else {
                "Process launch failed: $msg"
            }
            Log.e(TAG, lastLaunchError!!, t)
        }
    }

    /**
     * Runs a single bounded `--prompt` pass against `needle3 --model needle3.cact --tools tools.json`.
     * Captures stdout JSON or exact OS/model error for diagnostics and Tier 2.5 fallback.
     */
    fun runOneShotPrompt(prompt: String, maxTokens: Int = 96): NeedleExecOutput {
        val start = System.currentTimeMillis()
        val isArm64 = android.os.Build.SUPPORTED_ABIS.any { it.contains("arm64") || it.contains("aarch64") }
        if (!isArm64) {
            return NeedleExecOutput(false, "", "Non-ARM64 device ABI (${android.os.Build.SUPPORTED_ABIS.firstOrNull()})", System.currentTimeMillis() - start)
        }
        if (!hasValidCactModel()) {
            return NeedleExecOutput(false, "", "needle3.cact missing or <1MB at ${cactModelFile.absolutePath}", System.currentTimeMillis() - start)
        }
        val binary = prepareBinary()
            ?: return NeedleExecOutput(
                false,
                "",
                "libneedle3.so missing from nativeLibraryDir (${context.applicationInfo?.nativeLibraryDir}) and fallback filesDir",
                System.currentTimeMillis() - start
            )

        return try {
            val threads = DeviceHardwareProfile.getOptimalThreadCount(context)
            val pb = ProcessBuilder(
                binary.absolutePath,
                "--model", cactModelFile.absolutePath,
                "--tools", toolsConfigFile.absolutePath,
                "--threads", threads.toString(),
                "--max", maxTokens.toString(),
                "--prompt", prompt
            )
            pb.directory(context.filesDir)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val finished = proc.waitFor(15, TimeUnit.SECONDS)
            val output = proc.inputStream.bufferedReader().readText().trim()
            val elapsed = System.currentTimeMillis() - start

            if (!finished) {
                proc.destroyForcibly()
                NeedleExecOutput(false, output, "needle3 timed out after 15s", elapsed)
            } else if (proc.exitValue() == 0 && output.isNotBlank()) {
                lastLaunchError = null
                NeedleExecOutput(true, output, null, elapsed)
            } else {
                val err = output.ifBlank { "Exit code ${proc.exitValue()}" }
                lastLaunchError = err
                NeedleExecOutput(false, output, err, elapsed)
            }
        } catch (t: Throwable) {
            val msg = t.message ?: t::class.java.simpleName
            val friendly = if (msg.contains("Permission denied", ignoreCase = true) || msg.contains("error=13")) {
                "SELinux W^X blocked filesDir exec on Android 10+ (API ${android.os.Build.VERSION.SDK_INT}): $msg"
            } else {
                msg
            }
            lastLaunchError = friendly
            NeedleExecOutput(false, "", friendly, System.currentTimeMillis() - start)
        }
    }

    private fun startHealthMonitor() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            // Allow needle3 --serve time to mmap weights (~33 MB) and bind 127.0.0.1:8081
            val warmGraceDeadline = System.currentTimeMillis() + 6500L
            delay(1500L)
            var backoffMs = 2000L
            var restartAttempts = 0
            while (isActive) {
                delay(backoffMs)
                val healthy = checkHealth()
                if (!healthy && System.currentTimeMillis() < warmGraceDeadline && isDaemonActive()) {
                    backoffMs = 1000L
                    continue
                }
                if (!healthy && isRunning.get()) {
                    if (restartAttempts >= 2) {
                        val exitMsg = try {
                            process?.inputStream?.bufferedReader()?.readText()?.take(180)
                        } catch (_: Exception) { null }
                        if (!exitMsg.isNullOrBlank()) {
                            lastLaunchError = exitMsg.trim()
                        }
                        Log.w(TAG, "Needle 3 daemon unavailable ($lastLaunchError). Stopping daemon.")
                        stopDaemon()
                        break
                    }
                    restartAttempts++
                    Log.w(TAG, "Needle 3 reset probe failed (attempt $restartAttempts/2). Restarting...")
                    restart()
                    backoffMs = (backoffMs * 2).coerceAtMost(20000L)
                } else if (healthy) {
                    restartAttempts = 0
                    backoffMs = 5000L
                }
            }
        }
    }

    suspend fun awaitWarmDaemon(maxWaitMs: Long = 3500L): Boolean = withContext(Dispatchers.IO) {
        if (!hasValidCactModel()) return@withContext false
        if (!isDaemonActive() && !isStarting.get() && lastLaunchError == null) {
            startDaemon()
        }
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            if (isDaemonActive() && checkHealth()) return@withContext true
            if (!isStarting.get() && !isDaemonActive()) return@withContext false
            delay(250L)
        }
        isDaemonActive() && checkHealth()
    }

    /**
     * Proves the needle3 HTTP server is alive using its real supported route `POST /reset`.
     */
    suspend fun checkHealth(): Boolean = withContext(Dispatchers.IO) {
        if (!isDaemonActive()) return@withContext false
        try {
            val request = Request.Builder()
                .url(RESET_ENDPOINT)
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(request).execute().use { response ->
                response.isSuccessful
            }
        } catch (_: Exception) {
            false
        }
    }

    fun isDaemonActive(): Boolean {
        val proc = process ?: return false
        if (!isRunning.get()) return false
        return try {
            proc.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun restart() {
        stopDaemon()
        startDaemon()
    }

    fun stopDaemon() {
        monitorJob?.cancel()
        isRunning.set(false)
        try {
            process?.destroy()
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                process?.destroyForcibly()
            }
            process = null
            Log.i(TAG, "Needle 3 daemon stopped successfully.")
        } catch (e: Throwable) {
            Log.e(TAG, "Error stopping process", e)
        }
    }
}
