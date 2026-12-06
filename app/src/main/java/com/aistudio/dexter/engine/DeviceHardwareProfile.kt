package com.aistudio.dexter.engine

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.StatFs
import com.aistudio.dexter.data.db.DexterDatabaseHelper
import java.io.File

data class LiveDeviceTelemetry(
    val deviceName: String,
    val osAndAbi: String,
    val socOrHardware: String,
    val appRamMb: Int,
    val availRamMb: Int,
    val totalRamMb: Int,
    val ramBudgetMb: Int,
    val batteryPercent: Int,
    val isCharging: Boolean,
    val availStorageMb: Long,
    val totalStorageMb: Long,
    val dbSizeKb: Long
)

/**
 * Adaptive Multi-Device Hardware Scaling & Live Telemetry Profile.
 * Scales CPU thread allocation, GGUF context window, RAG budgets, and session TTL
 * dynamically from runtime RAM, Android API level, battery, and internal storage.
 */
object DeviceHardwareProfile {

    // 5.18 GiB floor captures marketed 6 GB Android devices after kernel/GPU reserve
    const val STANDARD_RAM_THRESHOLD_BYTES = 5_300L * 1024L * 1024L
    const val CONTEXT_SIZE_LITE = 1024L
    const val CONTEXT_SIZE_STANDARD = 2048L
    const val RAG_BUDGET_LITE_CHARS = 1200
    const val RAG_BUDGET_STANDARD_CHARS = 2200

    fun isStandardPlusRam(totalRamBytes: Long): Boolean = totalRamBytes >= STANDARD_RAM_THRESHOLD_BYTES

    fun isStandardPlusDevice(context: Context?): Boolean = isStandardPlusRam(getTotalRamBytes(context))

    fun getOptimalContextSizeForRam(totalRamBytes: Long): Long =
        if (isStandardPlusRam(totalRamBytes)) CONTEXT_SIZE_STANDARD else CONTEXT_SIZE_LITE

    fun getOptimalContextSize(context: Context?): Long =
        getOptimalContextSizeForRam(getTotalRamBytes(context))

    fun getRagBudgetCharsForRam(totalRamBytes: Long): Int =
        if (isStandardPlusRam(totalRamBytes)) RAG_BUDGET_STANDARD_CHARS else RAG_BUDGET_LITE_CHARS

    fun getRagBudgetChars(context: Context?): Int =
        getRagBudgetCharsForRam(getTotalRamBytes(context))

    fun getOptimalThreadCount(context: Context?): Int {
        val availableCores = Runtime.getRuntime().availableProcessors()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return 2
        }
        val totalRamBytes = getTotalRamBytes(context)
        val ramGb = totalRamBytes / (1024L * 1024L * 1024L)
        return if (ramGb > 6) {
            (availableCores / 2).coerceIn(2, 4)
        } else {
            2
        }
    }

    fun getTotalRamBytes(context: Context?): Long {
        if (context == null) return 4L * 1024 * 1024 * 1024
        return try {
            val actManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            actManager?.getMemoryInfo(memInfo)
            if (memInfo.totalMem > 0L) memInfo.totalMem else 4L * 1024 * 1024 * 1024
        } catch (_: Exception) {
            4L * 1024 * 1024 * 1024
        }
    }

    fun getAvailableRamBytes(context: Context?): Long {
        if (context == null) return 2L * 1024 * 1024 * 1024
        return try {
            val actManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            actManager?.getMemoryInfo(memInfo)
            if (memInfo.availMem > 0L) memInfo.availMem else 2L * 1024 * 1024 * 1024
        } catch (_: Exception) {
            2L * 1024 * 1024 * 1024
        }
    }

    fun getAdaptiveGemmaTimeoutMs(context: Context?): Long {
        if (context == null) return 45_000L
        return try {
            val actManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            actManager?.getMemoryInfo(memInfo)
            val freeBytes = memInfo.availMem
            val isLowMem = memInfo.lowMemory

            if (!isLowMem && freeBytes >= 2500L * 1024 * 1024) {
                180_000L
            } else {
                45_000L
            }
        } catch (_: Exception) {
            45_000L
        }
    }

    fun getFormattedDeviceName(): String {
        val mfg = Build.MANUFACTURER?.trim().orEmpty().replaceFirstChar { it.uppercase() }
        val model = Build.MODEL?.trim().orEmpty()
        return when {
            mfg.isBlank() && model.isBlank() -> "Android Device"
            mfg.isBlank() -> model
            model.isBlank() -> mfg
            model.startsWith(mfg, ignoreCase = true) -> model.replaceFirstChar { it.uppercase() }
            else -> "$mfg $model"
        }
    }

    fun getOsAndAbiString(): String {
        val release = Build.VERSION.RELEASE?.takeIf { it.isNotBlank() } ?: "unknown"
        val abi = Build.SUPPORTED_ABIS?.firstOrNull()?.takeIf { it.isNotBlank() } ?: "unknown"
        return "Android $release (API ${Build.VERSION.SDK_INT}) · $abi"
    }

    fun getSocOrHardwareName(): String {
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL?.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
        } else {
            null
        }
        return soc ?: Build.HARDWARE?.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) } ?: "ARM64 SoC"
    }

    fun getLiveDeviceTelemetry(context: Context?): LiveDeviceTelemetry {
        val runtime = Runtime.getRuntime()
        val jvmHeapMb = ((runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)).coerceAtLeast(1L)
        val nativeHeapMb = try { Debug.getNativeHeapAllocatedSize() / (1024L * 1024L) } catch (_: Throwable) { 0L }
        val appRamMb = (jvmHeapMb + nativeHeapMb).toInt().coerceAtLeast(1)

        var availRamMb = 0
        var totalRamMb = 0
        if (context != null) {
            try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val memInfo = ActivityManager.MemoryInfo()
                if (am != null) {
                    am.getMemoryInfo(memInfo)
                    availRamMb = (memInfo.availMem / (1024L * 1024L)).toInt()
                    totalRamMb = (memInfo.totalMem / (1024L * 1024L)).toInt()
                }
            } catch (_: Throwable) { }
        }

        var batteryPct = -1
        var isCharging = false
        if (context != null) {
            try {
                val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                if (bm != null) {
                    val cap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    if (cap in 0..100) batteryPct = cap
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        isCharging = bm.isCharging
                    }
                }
                val batIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (batIntent != null) {
                    if (batteryPct < 0) {
                        val level = batIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                        val scale = batIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                        if (level >= 0 && scale > 0) batteryPct = (level * 100) / scale
                    }
                    val st = batIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    if (st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL) {
                        isCharging = true
                    }
                }
            } catch (_: Throwable) { }
        }

        var availStorageMb = 0L
        var totalStorageMb = 0L
        val storagePath: File? = context?.filesDir
        if (storagePath != null && storagePath.exists()) {
            try {
                val stat = StatFs(storagePath.path)
                availStorageMb = stat.availableBytes / (1024L * 1024L)
                totalStorageMb = stat.totalBytes / (1024L * 1024L)
            } catch (_: Throwable) { }
        }

        val dbSizeKb = if (context != null) {
            try {
                val dbFile = context.getDatabasePath(DexterDatabaseHelper.DATABASE_NAME)
                if (dbFile.exists()) dbFile.length() / 1024L else 0L
            } catch (_: Throwable) { 0L }
        } else 0L

        val ramBudgetMb = if (isStandardPlusDevice(context)) 512 else 160

        return LiveDeviceTelemetry(
            deviceName = getFormattedDeviceName(),
            osAndAbi = getOsAndAbiString(),
            socOrHardware = getSocOrHardwareName(),
            appRamMb = appRamMb,
            availRamMb = availRamMb,
            totalRamMb = totalRamMb,
            ramBudgetMb = ramBudgetMb,
            batteryPercent = batteryPct,
            isCharging = isCharging,
            availStorageMb = availStorageMb,
            totalStorageMb = totalStorageMb,
            dbSizeKb = dbSizeKb
        )
    }
}
