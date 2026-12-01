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
        const val NEEDLE_PORT = 8081
        const val RESET_ENDPOINT = "http://127.0.0.1:$NEEDLE_PORT/reset"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    private var process: Process? = null
    private val isRunning = AtomicBoolean(false)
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
        if (isRunning.get() && isDaemonActive()) return

        val isArm64 = android.os.Build.SUPPORTED_ABIS.any { it.contains("arm64") || it.contains("aarch64") }
        if (!isArm64) {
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
            }
        }
    }

    fun prepareBinary(): File? {
        val destination = File(context.filesDir, BINARY_FILENAME)
        return try {
            val assetManager = context.assets
            val list = assetManager.list("needle") ?: emptyArray()
            if (!list.contains(BINARY_FILENAME) && !destination.exists()) {
                return null
            }

            if (!destination.exists()) {
                assetManager.open(BINARY_ASSET_PATH).use { input ->
                    FileOutputStream(destination).use { output ->
                        input.copyTo(output)
                    }
                }
            }

            val needleDir = File(context.filesDir, "needle")
            if (!needleDir.exists()) needleDir.mkdirs()
            val cactDestination = cactModelFile
            if (!cactDestination.exists() && list.contains("needle3.cact")) {
                assetManager.open("needle/needle3.cact").use { input ->
                    FileOutputStream(cactDestination).use { output ->
                        input.copyTo(output)
                    }
                }
                Log.i(TAG, "Unpacked bundled default Needle 3 weights (${cactDestination.length() / (1024 * 1024)} MB)")
            }

            ensureToolsJsonExists()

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

    private fun ensureToolsJsonExists() {
        val file = toolsConfigFile
        if (file.exists() && file.length() > 100L) return
        file.parentFile?.mkdirs()
        val toolsJson = """
            [
              {"type":"function","function":{"name":"create_task","description":"Create a new task or todo item","parameters":{"type":"object","properties":{"title":{"type":"string"},"priority":{"type":"string"}},"required":["title"]}}},
              {"type":"function","function":{"name":"log_expense","description":"Log money spent or an expense transaction","parameters":{"type":"object","properties":{"amount":{"type":"number"},"description":{"type":"string"},"category":{"type":"string"}},"required":["amount","description"]}}},
              {"type":"function","function":{"name":"create_alarm","description":"Create an alarm or timed reminder","parameters":{"type":"object","properties":{"label":{"type":"string"},"alarm_time":{"type":"integer"}},"required":["label"]}}},
              {"type":"function","function":{"name":"log_journal","description":"Write a personal journal or diary note","parameters":{"type":"object","properties":{"title":{"type":"string"},"content":{"type":"string"}},"required":["content"]}}},
              {"type":"function","function":{"name":"create_goal","description":"Create a personal target or goal","parameters":{"type":"object","properties":{"title":{"type":"string"}},"required":["title"]}}},
              {"type":"function","function":{"name":"list_pending_tasks","description":"List pending tasks","parameters":{"type":"object","properties":{}}}},
              {"type":"function","function":{"name":"summarize_expenses","description":"Summarize recent spending","parameters":{"type":"object","properties":{}}}},
              {"type":"function","function":{"name":"daily_briefing","description":"Give daily schedule and summary briefing","parameters":{"type":"object","properties":{}}}}
            ]
        """.trimIndent()
        file.writeText(toolsJson)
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
            ?: return NeedleExecOutput(false, "", "needle3 executable missing from assets/needle/needle3", System.currentTimeMillis() - start)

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
            var backoffMs = 2000L
            var restartAttempts = 0
            while (isActive) {
                delay(backoffMs)
                val healthy = checkHealth()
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
