package com.aistudio.dexter.ui.dialog

import android.app.AlertDialog
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.*
import com.aistudio.dexter.R
import com.aistudio.dexter.engine.LayaEngine
import com.aistudio.dexter.engine.ModelDownloadManager
import com.aistudio.dexter.engine.ModelInfo
import kotlinx.coroutines.*

class ModelManagerDialog(
    private val context: Context,
    private val onModelChanged: () -> Unit = {}
) {

    private val downloadManager = ModelDownloadManager.getInstance(context)
    private val layaEngine = LayaEngine.getInstance(context)
    private val dialogScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var rootContainer: LinearLayout? = null
    private var activeDialog: AlertDialog? = null

    fun show() {
        val builder = AlertDialog.Builder(context)
        builder.setTitle("Edge AI Models & Downloader")

        val scroll = ScrollView(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * context.resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        rootContainer = container
        refresh()
        scroll.addView(container)

        builder.setView(scroll)
        builder.setPositiveButton("Close", null)
        builder.setOnDismissListener {
            rootContainer = null
            activeDialog = null
        }
        activeDialog = builder.show()
    }

    /**
     * Re-verifies all on-disk files (`laya_int8.onnx`, `tokenizer.json`, `needle3.cact`, `gemma3_270m_q4.gguf`)
     * by exact path + >1 MB byte check and re-renders the dialog rows live.
     */
    fun refresh() {
        val container = rootContainer ?: return
        container.removeAllViews()

        val models = downloadManager.verifyAllModelsOnDisk()
        val hasNeedle = ModelDownloadManager.isValidDiskModelFile(downloadManager.needleTargetFile)
        val hasActiveGguf = ModelDownloadManager.isValidDiskModelFile(downloadManager.getActiveConversationalFile())
        val activeBrainId = downloadManager.getActiveConversationalModelId()

        // 1. Architecture Status Header
        container.addView(createStatusCard(hasNeedle, hasActiveGguf, activeBrainId))

        // 2. Section: Available Models
        val sectionTitle = TextView(context).apply {
            text = "PRESET ON-DEVICE MODELS (DISK VERIFIED)"
            textSize = 12f
            setPadding(0, (16 * context.resources.displayMetrics.density).toInt(), 0, (8 * context.resources.displayMetrics.density).toInt())
            setTextColor(0xFF81D4FA.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        container.addView(sectionTitle)

        // Model Rows
        for (model in models) {
            container.addView(createModelRow(model))
        }

        // 3. Custom Hugging Face Download Button
        val customButton = Button(context).apply {
            text = "📥 Download Custom Model from Hugging Face"
            isEnabled = !downloadManager.isDownloadInProgress()
            setOnClickListener {
                showCustomModelInputDialog()
            }
        }
        val btnParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = (16 * context.resources.displayMetrics.density).toInt()
        }
        container.addView(customButton, btnParams)

        // 4. Compatibility Guidelines Card
        container.addView(createGuideCard())
    }

    private fun createStatusCard(hasNeedle: Boolean, hasActiveGguf: Boolean, activeBrainId: String): View {
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (12 * context.resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xFF1E2638.toInt())
        }

        val brainLabel = when (activeBrainId) {
            ModelDownloadManager.MODEL_QWEN25_15B -> "Qwen 2.5 1.5B (Pro Tier)"
            ModelDownloadManager.MODEL_QWEN25_05B -> "Qwen 2.5 0.5B (Balanced)"
            else -> "Gemma 3 270M (Lite / Fast)"
        }

        val title = TextView(context).apply {
            val tierText = when {
                hasNeedle && hasActiveGguf -> "🟢 Full Jarvis Offline Stack (Needle 3 + $brainLabel)"
                hasActiveGguf -> "🟢 Conversational Jarvis Active ($brainLabel)"
                hasNeedle -> "🟢 Needle 3 Tool-Caller Active (71 MB RAM)"
                else -> "🟡 Fast-Path Router & Calibrated Fallback Active"
            }
            text = tierText
            textSize = 14f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(if (hasNeedle || hasActiveGguf) 0xFF69F0AE.toInt() else 0xFFFFD54F.toInt())
        }
        layout.addView(title)

        val desc = TextView(context).apply {
            val needleStatus = if (hasNeedle) "Active (libneedle3.so jniLibs)" else "Not downloaded (optional tool-caller)"
            val ggufStatus = if (hasActiveGguf) "Loaded on demand ($brainLabel)" else "Fallback templates active"
            text = "• Needle 3 Tool-Caller: $needleStatus\n• Conversational GGUF: $ggufStatus\n• Harness² + Scoped RAG: Active (Working Memory + 2-min Undo)\n• Offline Privacy: 100% Local (0 KB telemetry)"
            textSize = 12f
            setPadding(0, 8, 0, 0)
            setTextColor(0xFFCFD8DC.toInt())
        }
        layout.addView(desc)

        return layout
    }

    private fun createModelRow(model: ModelInfo): View {
        val density = context.resources.displayMetrics.density
        val pad = (14 * density).toInt()
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xFF141923.toInt())
        }
        val rowParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = (8 * context.resources.displayMetrics.density).toInt()
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val nameText = TextView(context).apply {
            text = model.name
            textSize = 14f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(0xFFFFFFFF.toInt())
        }
        topRow.addView(nameText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val sizeBadge = TextView(context).apply {
            text = when {
                model.isInstalled -> {
                    val mb = model.installedSizeBytes / (1024.0 * 1024.0)
                    String.format(java.util.Locale.US, "✓ Downloaded (%.1f MB)", mb)
                }
                model.requiresHighRam && !model.isHardwareSupported -> "⚠ Requires 6GB+ RAM"
                else -> "~${model.estimatedSizeMb.toInt()} MB"
            }
            textSize = 11f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(
                when {
                    model.isInstalled -> 0xFF27AE60.toInt()
                    model.requiresHighRam && !model.isHardwareSupported -> 0xFFF2994A.toInt()
                    else -> 0xFF9BA6BC.toInt()
                }
            )
        }
        topRow.addView(sizeBadge)
        row.addView(topRow)

        val repoText = TextView(context).apply {
            text = "File: ${model.targetFile.name} · Repo: ${model.repoId} (${model.format})"
            textSize = 11f
            setTextColor(0xFF81D4FA.toInt())
            setPadding(0, 4, 0, 4)
        }
        row.addView(repoText)

        val roleText = TextView(context).apply {
            text = "${model.role}\n${model.compatibilityNote}"
            textSize = 11f
            setTextColor(0xFFB0BEC5.toInt())
            setPadding(0, 0, 0, 8)
        }
        row.addView(roleText)

        val actionScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val actionLayout = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actionScroll.addView(actionLayout)
        val anyDownloading = downloadManager.isDownloadInProgress()

        val isConversationalBrain = downloadManager.isConversationalBrainId(model.id)
        val isSelectedBrain = isConversationalBrain &&
            downloadManager.getActiveConversationalModelId() == model.id

        if (model.isInstalled) {
            if (isConversationalBrain) {
                val selectBtn = Button(context).apply {
                    text = if (isSelectedBrain) "★ Active Brain" else "★ Use This Brain"
                    textSize = 12f
                    isEnabled = !isSelectedBrain && !anyDownloading
                    setOnClickListener {
                        downloadManager.setActiveConversationalModelId(model.id)
                        Toast.makeText(context, "Active Jarvis brain switched to ${model.name}", Toast.LENGTH_SHORT).show()
                        refresh()
                        onModelChanged()
                    }
                }
                val selParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    rightMargin = (8 * context.resources.displayMetrics.density).toInt()
                }
                actionLayout.addView(selectBtn, selParams)
            }

            val redownloadBtn = Button(context).apply {
                text = if (downloadManager.isDownloadInProgress(model.id)) "⏳ Downloading..." else "↻ Re-download"
                textSize = 12f
                isEnabled = !anyDownloading
                setOnClickListener {
                    confirmRedownloadModel(model)
                }
            }
            actionLayout.addView(redownloadBtn)

            val deleteBtn = Button(context).apply {
                text = "🗑 Delete"
                textSize = 12f
                isEnabled = !downloadManager.isDownloadInProgress(model.id)
                setOnClickListener {
                    confirmDeleteModel(model)
                }
            }
            val delParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = (8 * context.resources.displayMetrics.density).toInt()
            }
            actionLayout.addView(deleteBtn, delParams)
        } else {
            val downloadBtn = Button(context).apply {
                text = when {
                    model.requiresHighRam && !model.isHardwareSupported -> "🔒 Requires 6GB+ RAM"
                    downloadManager.isDownloadInProgress(model.id) -> "⏳ Downloading..."
                    else -> "⬇ Download"
                }
                textSize = 12f
                isEnabled = !anyDownloading && model.isHardwareSupported
                setOnClickListener {
                    startDownloadFlow(model.id, model.name, model.downloadUrl)
                }
            }
            actionLayout.addView(downloadBtn)
        }

        row.addView(actionScroll)
        row.layoutParams = rowParams
        return row
    }

    private fun createGuideCard(): View {
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (12 * context.resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            val margin = (12 * context.resources.displayMetrics.density).toInt()
            setBackgroundColor(0xFF1B2333.toInt())
        }
        val layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = (12 * context.resources.displayMetrics.density).toInt()
        }

        val title = TextView(context).apply {
            text = "💡 How Dexter Uses LLMs & Models on Your Phone"
            textSize = 12f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(0xFFFFCC80.toInt())
        }
        layout.addView(title)

        val body = TextView(context).apply {
            text = """
                • ONNX Runtime: Models like 'techtheist/laya-onnx' run via Microsoft ONNX Runtime Android with INT8 quantization, using zero-copy mmap.
                • Background Daemon: Models like 'Cactus-Compute/needle3' run as an isolated background worker during idle time, freeing RAM immediately after synthesis.
                • Model Compatibility: Choose models sized appropriately for your device RAM in ONNX format or ARM64 native binaries.
                • Zero Data Leakage: Once downloaded, models run 100% locally with no telemetry or internet calls.
            """.trimIndent()
            textSize = 11f
            setPadding(0, 6, 0, 0)
            setTextColor(0xFFCFD8DC.toInt())
        }
        layout.addView(body)
        layout.layoutParams = layoutParams
        return layout
    }

    private fun showCustomModelInputDialog() {
        val builder = AlertDialog.Builder(context)
        builder.setTitle("Download Custom Hugging Face Model")

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * context.resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }

        val hintText = TextView(context).apply {
            text = "Enter a direct Hugging Face URL or repository model file (e.g. 'techtheist/laya-onnx' or full resolve URL):"
            textSize = 12f
            setTextColor(0xFFECEFF1.toInt())
        }
        container.addView(hintText)

        val urlInput = EditText(context).apply {
            hint = "https://huggingface.co/.../model_int8.onnx"
            setText("https://huggingface.co/techtheist/laya-onnx/resolve/main/en/model_int8.onnx")
            textSize = 12f
        }
        container.addView(urlInput)

        val typeLabel = TextView(context).apply {
            text = "Target Model Slot:"
            textSize = 12f
            setPadding(0, 16, 0, 4)
            setTextColor(0xFF81D4FA.toInt())
        }
        container.addView(typeLabel)

        val radioGroup = RadioGroup(context)
        val rbLaya = RadioButton(context).apply {
            text = "Decision & Intent Model (laya_int8.onnx)"
            id = View.generateViewId()
            isChecked = true
        }
        val rbNeedle = RadioButton(context).apply {
            text = "Background Planning Engine (needle3 binary)"
            id = View.generateViewId()
        }
        radioGroup.addView(rbLaya)
        radioGroup.addView(rbNeedle)
        container.addView(radioGroup)

        builder.setView(container)
        builder.setPositiveButton("Download") { _, _ ->
            val inputUrl = urlInput.text.toString().trim()
            val targetId = if (radioGroup.checkedRadioButtonId == rbLaya.id) "laya" else "needle3"
            val targetName = if (targetId == "laya") "Custom Laya ONNX" else "Custom Needle Daemon"
            startDownloadFlow(targetId, targetName, inputUrl)
        }
        builder.setNegativeButton("Cancel", null)
        builder.show()
    }

    private fun startDownloadFlow(modelId: String, modelName: String, url: String) {
        val progressDialog = AlertDialog.Builder(context).create()
        progressDialog.setTitle("Downloading $modelName")
        progressDialog.setCancelable(false)

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * context.resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }

        val statusText = TextView(context).apply {
            text = "Connecting to Hugging Face..."
            textSize = 13f
            setTextColor(0xFFECEFF1.toInt())
        }
        container.addView(statusText)

        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
            setPadding(0, 16, 0, 16)
        }
        container.addView(progressBar)

        val cancelBtn = Button(context).apply {
            text = "Cancel"
            setOnClickListener {
                downloadManager.cancelDownload()
                progressDialog.dismiss()
            }
        }
        container.addView(cancelBtn)
        progressDialog.setView(container)
        progressDialog.show()

        downloadManager.startDownload(
            modelId = modelId,
            customUrl = url,
            onProgress = { percent, downloaded, total ->
                dialogScope.launch {
                    if (percent >= 0) {
                        progressBar.isIndeterminate = false
                        progressBar.progress = percent
                        val mbDownloaded = downloaded / (1024.0 * 1024.0)
                        val mbTotal = total / (1024.0 * 1024.0)
                        statusText.text = String.format("Downloading: %.1f MB / %.1f MB (%d%%)", mbDownloaded, mbTotal, percent)
                    } else {
                        progressBar.isIndeterminate = true
                        val mbDownloaded = downloaded / (1024.0 * 1024.0)
                        statusText.text = String.format("Downloading: %.1f MB received...", mbDownloaded)
                    }
                }
            },
            onResult = { success, message ->
                dialogScope.launch {
                    progressDialog.dismiss()
                    refresh()
                    onModelChanged()
                    val alert = AlertDialog.Builder(context)
                    if (success) {
                        alert.setTitle("Download Complete")
                        alert.setMessage(message)
                        alert.setPositiveButton("OK") { _, _ ->
                            refresh()
                            onModelChanged()
                        }
                    } else {
                        alert.setTitle("Download Failed")
                        alert.setMessage("$message\n\nNote: Dexter's built-in calibrated fast-path and schema generator will continue running offline.")
                        alert.setPositiveButton("OK") { _, _ -> refresh() }
                    }
                    alert.show()
                }
            }
        )
        refresh()
    }

    private fun confirmRedownloadModel(model: ModelInfo) {
        val mb = model.installedSizeBytes / (1024.0 * 1024.0)
        AlertDialog.Builder(context)
            .setTitle("Re-download ${model.name}?")
            .setMessage(String.format(java.util.Locale.US, "This model is already downloaded (%.1f MB) at %s.\n\nDo you want to overwrite it with a fresh download?", mb, model.targetFile.name))
            .setPositiveButton("Re-download") { _, _ ->
                startDownloadFlow(model.id, model.name, model.downloadUrl)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeleteModel(model: ModelInfo) {
        AlertDialog.Builder(context)
            .setTitle("Delete Model?")
            .setMessage("Are you sure you want to delete ${model.name}? This will free ${model.installedSizeBytes / (1024 * 1024)} MB of device storage. Dexter will fall back to its internal calibrated rule engine.")
            .setPositiveButton("Delete") { _, _ ->
                val deleted = downloadManager.deleteModel(model.id)
                if (deleted) {
                    Toast.makeText(context, "${model.name} deleted.", Toast.LENGTH_SHORT).show()
                    refresh()
                    onModelChanged()
                } else {
                    Toast.makeText(context, "Could not delete model file.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
