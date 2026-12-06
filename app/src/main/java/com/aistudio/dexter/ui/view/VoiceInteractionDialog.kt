package com.aistudio.dexter.ui.view

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.core.content.ContextCompat
import com.aistudio.dexter.DexterApp
import com.aistudio.dexter.R
import com.aistudio.dexter.databinding.DialogVoiceInteractionBinding
import com.aistudio.dexter.engine.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import java.util.Locale

/**
 * Fullscreen modal voice interaction overlay for Dexter.
 * Shows enlarged animated VoiceOrbView, live partial STT transcription,
 * inline confirmation prompt for destructive actions, and text fallback input.
 * Fully unified through Google Research Harness² recursive agent pipeline.
 */
class VoiceInteractionDialog(
    context: Context,
    private val speechManager: DexterSpeechManager,
    private val actionExecutor: DexterActionExecutor,
    private val onActionCompleted: ((String) -> Unit)? = null,
    private val onLaunchSystemVoice: (() -> Unit)? = null
) : Dialog(context, R.style.Theme_Dexter_Dialog_FullScreen) {

    private lateinit var binding: DialogVoiceInteractionBinding
    private val dialogScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var pendingDestructiveAction: ActionContract? = null
    private var autoSystemFallbackAttempted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogVoiceInteractionBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        setupListeners()
        observeSpeechState()

        // Auto-start active listening when dialog is presented
        speechManager.startListening()
    }

    private fun setupListeners() {
        binding.btnClose.setOnClickListener {
            dismiss()
        }

        binding.btnCancelModal.setOnClickListener {
            dismiss()
        }

        binding.dialogVoiceOrb.onTap = {
            autoSystemFallbackAttempted = false
            if (speechManager.orbState.value == OrbVisualState.LISTENING) {
                speechManager.stopListening()
            } else {
                speechManager.startListening()
            }
        }

        binding.dialogVoiceOrb.onLongPress = {
            autoSystemFallbackAttempted = false
            speechManager.startListening()
        }

        // Confirmation Actions
        binding.btnAcceptConfirm.setOnClickListener {
            pendingDestructiveAction?.let { action ->
                val confirmedAction = action.copy(confirmed = true)
                executeAction(confirmedAction)
            }
            binding.confirmationCard.visibility = View.GONE
            pendingDestructiveAction = null
        }

        binding.btnCancelConfirm.setOnClickListener {
            binding.confirmationCard.visibility = View.GONE
            pendingDestructiveAction = null
            speechManager.speak("Action cancelled.")
        }

        // Silent manual text fallback
        binding.btnSendText.setOnClickListener {
            val text = binding.inputFallbackText.text.toString().trim()
            if (text.isNotEmpty()) {
                processUserText(text)
                binding.inputFallbackText.setText("")
            }
        }

        binding.inputFallbackText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                val text = binding.inputFallbackText.text.toString().trim()
                if (text.isNotEmpty()) {
                    processUserText(text)
                    binding.inputFallbackText.setText("")
                }
                true
            } else {
                false
            }
        }

        // Quick Command Action Chips across Segments
        binding.chipTraveling.setOnClickListener {
            processUserText("spent 45 in traveling")
        }
        binding.chipDailyBriefing.setOnClickListener {
            processUserText("Daily briefing")
        }
        binding.chipExpense.setOnClickListener {
            processUserText("Spent 350 on lunch")
        }
        binding.chipTask.setOnClickListener {
            processUserText("Create task Review architecture")
        }
        binding.chipReminder.setOnClickListener {
            processUserText("Remind me at 5 PM to call team")
        }
        binding.chipDiary.setOnClickListener {
            processUserText("Note: Deep work session on Dexter")
        }
        binding.chipSummary.setOnClickListener {
            processUserText("Summarize expenses")
        }
        binding.chipShowTasks.setOnClickListener {
            processUserText("Pending tasks")
        }

        // Speech Diagnostics & Future-Bug Flagging Controls
        binding.btnFlagBug.setOnClickListener {
            val dbHelper = com.aistudio.dexter.data.db.DexterDatabaseHelper.getInstance(context)
            val flagged = VoiceDebugTraceStore.markLatestFlagged(dbHelper)
            val reportText = flagged?.formatReport() ?: speechManager.latestDiagnostics.value.formatDiagnosticReport()
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Dexter Voice Trace", reportText))
            binding.diagnosticsCard.visibility = View.VISIBLE
            binding.diagnosticsReportText.text = reportText
            scrollContentToBottom()
            android.widget.Toast.makeText(
                context,
                if (flagged != null) "Flagged & copied voice trace to clipboard!" else "Diagnostics copied to clipboard!",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnDiagnostics.setOnClickListener {
            if (binding.diagnosticsCard.visibility == View.VISIBLE) {
                binding.diagnosticsCard.visibility = View.GONE
            } else {
                binding.diagnosticsCard.visibility = View.VISIBLE
                binding.diagnosticsReportText.text = speechManager.latestDiagnostics.value.formatDiagnosticReport()
                scrollContentToBottom()
            }
        }

        binding.btnCloseDiagnostics.setOnClickListener {
            binding.diagnosticsCard.visibility = View.GONE
        }

        binding.btnProbeHardware.setOnClickListener {
            binding.btnProbeHardware.isEnabled = false
            binding.diagnosticsReportText.text = "Sampling direct microphone hardware for 1.2s...\nPlease speak now to test physical mic."
            dialogScope.launch {
                val probeResult = SpeechHardwareProbe.runProbe(context)
                binding.btnProbeHardware.isEnabled = true
                val currentDiag = speechManager.latestDiagnostics.value
                currentDiag.hardwareProbeResult = probeResult.message
                binding.diagnosticsReportText.text = currentDiag.formatDiagnosticReport()
            }
        }

        binding.btnSystemVoice.setOnClickListener {
            speechManager.stopListening()
            if (onLaunchSystemVoice != null) {
                onLaunchSystemVoice.invoke()
            } else {
                try {
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak a command to Dexter")
                    }
                    context.startActivity(intent)
                } catch (e: Exception) {
                    binding.diagnosticsReportText.text = "System speech intent failed: ${e.message}"
                }
            }
        }

        binding.btnQuickSystemVoice.setOnClickListener {
            speechManager.stopListening()
            if (onLaunchSystemVoice != null) {
                onLaunchSystemVoice.invoke()
            } else {
                try {
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak a command to Dexter")
                    }
                    context.startActivity(intent)
                } catch (e: Exception) {
                    binding.transcriptText.text = "System speech intent failed: ${e.message}"
                }
            }
        }
    }

    private fun observeSpeechState() {
        // Observe Orb State
        dialogScope.launch {
            speechManager.orbState.collectLatest { state ->
                binding.dialogVoiceOrb.setState(state)
                when (state) {
                    OrbVisualState.IDLE -> {
                        if (!speechManager.isRecognitionAvailable()) {
                            binding.stateLabel.text = "Voice Ready"
                            binding.btnQuickSystemVoice.visibility = View.VISIBLE
                        } else {
                            binding.stateLabel.text = "Tap orb to speak"
                        }
                        binding.audioIndicator.visibility = View.GONE
                    }
                    OrbVisualState.LISTENING -> {
                        binding.stateLabel.text = "Listening... Speak now"
                        binding.transcriptText.text = "Listening for voice command... (e.g. 'spent 45 in traveling')"
                        binding.audioIndicator.visibility = View.VISIBLE
                        binding.audioIndicator.text = "● LISTENING · 0.0 dB"
                    }
                    OrbVisualState.PROCESSING -> {
                        binding.stateLabel.text = "Processing..."
                        binding.audioIndicator.visibility = View.VISIBLE
                        binding.audioIndicator.text = "⚙ BUSY"
                    }
                    OrbVisualState.SPEAKING -> {
                        binding.stateLabel.text = "Speaking..."
                        binding.audioIndicator.visibility = View.GONE
                    }
                    OrbVisualState.ERROR -> {
                        binding.stateLabel.text = "Something went wrong"
                        binding.audioIndicator.visibility = View.GONE
                    }
                }
            }
        }

        // Observe Live Audio Detection & Volume
        dialogScope.launch {
            speechManager.rmsVolume.collectLatest { rms ->
                if (speechManager.orbState.value == OrbVisualState.LISTENING) {
                    val formattedRms = String.format(Locale.US, "%.1f", rms)
                    if (rms > 2.0f) {
                        binding.audioIndicator.text = "● AUDIO DETECTED · $formattedRms dB"
                        binding.audioIndicator.setTextColor(ContextCompat.getColor(context, R.color.status_live))
                    } else {
                        binding.audioIndicator.text = "● LISTENING · $formattedRms dB"
                        binding.audioIndicator.setTextColor(ContextCompat.getColor(context, R.color.dexter_primary))
                    }
                }
            }
        }

        // Observe Live Diagnostics Report
        dialogScope.launch {
            speechManager.latestDiagnostics.collectLatest { diag ->
                if (binding.diagnosticsCard.visibility == View.VISIBLE) {
                    binding.diagnosticsReportText.text = diag.formatDiagnosticReport()
                }
            }
        }

        // Observe Live Transcript
        dialogScope.launch {
            speechManager.partialTranscript.collectLatest { transcript ->
                if (transcript.isNotBlank()) {
                    binding.transcriptText.text = "\"$transcript\""
                }
            }
        }

        // Observe TTS Spoken Response
        dialogScope.launch {
            speechManager.lastSpokenResponse.collectLatest { response ->
                if (response.isNotBlank()) {
                    binding.responseText.visibility = View.VISIBLE
                    binding.responseText.text = response
                    scrollContentToBottom()
                }
            }
        }

        speechManager.onSpeechResult = { recognizedText ->
            processUserText(recognizedText)
        }

        speechManager.onSpeechErrorWithCode = { errorCode, errorMsg ->
            dialogScope.launch(Dispatchers.Main) {
                binding.stateLabel.text = "Voice Assistant Ready"
                binding.transcriptText.text = errorMsg
                binding.audioIndicator.visibility = View.GONE
                binding.btnQuickSystemVoice.visibility = View.VISIBLE

                val shouldAutoFallback = errorCode in setOf(
                    -1,
                    android.speech.SpeechRecognizer.ERROR_CLIENT,
                    android.speech.SpeechRecognizer.ERROR_NETWORK,
                    android.speech.SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                    android.speech.SpeechRecognizer.ERROR_SERVER,
                    android.speech.SpeechRecognizer.ERROR_AUDIO,
                    android.speech.SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                )
                if (shouldAutoFallback && !autoSystemFallbackAttempted && onLaunchSystemVoice != null) {
                    autoSystemFallbackAttempted = true
                    binding.transcriptText.text = "Opening Android system voice input..."
                    onLaunchSystemVoice.invoke()
                }
            }
        }
    }

    fun processRecognizedText(text: String) {
        processUserText(text)
    }

    private fun processUserText(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return

        binding.transcriptText.text = "\"$clean\""
        speechManager.setVisualState(OrbVisualState.PROCESSING)

        dialogScope.launch {
            try {
                val repository = (context.applicationContext as DexterApp).repository
                val harnessEngine = Harness2Engine.getInstance(context, repository, actionExecutor)
                val streamBuffer = StringBuilder()
                val harnessResult = withContext(Dispatchers.IO) {
                    harnessEngine.executeHarness(clean) { tokenPiece ->
                        synchronized(streamBuffer) {
                            streamBuffer.append(tokenPiece)
                            val partial = streamBuffer.toString().trimStart()
                            binding.root.post {
                                binding.responseText.visibility = View.VISIBLE
                                binding.responseText.text = partial
                                scrollContentToBottom()
                            }
                        }
                    }
                }

                // Update ONNX Telemetry Badge
                val modelTag = if (harnessResult.isModelBacked) "[ONNX Neural]" else "[Fallback Rules]"
                val badgeText = "$modelTag · ${harnessResult.executionLatencyMs}ms"
                binding.telemetryBadge.text = badgeText
                binding.telemetryBadge.visibility = View.VISIBLE
                if (harnessResult.isModelBacked) {
                    binding.telemetryBadge.setTextColor(ContextCompat.getColor(context, R.color.status_live))
                } else {
                    binding.telemetryBadge.setTextColor(ContextCompat.getColor(context, R.color.dexter_text_secondary))
                }

                if (harnessResult.requiresUserConfirmation) {
                    val prompt = harnessResult.confirmationPrompt ?: "Proceed with this change? Confirm?"
                    pendingDestructiveAction = harnessResult.pendingActionContract
                    binding.confirmationCard.visibility = View.VISIBLE
                    binding.confirmationPromptText.text = prompt
                    binding.responseText.visibility = View.VISIBLE
                    binding.responseText.text = prompt
                    scrollContentToBottom()
                    speechManager.speak(prompt)
                } else {
                    binding.responseText.visibility = View.VISIBLE
                    binding.responseText.text = harnessResult.summaryText
                    scrollContentToBottom()
                    speechManager.speak(harnessResult.summaryText)
                    onActionCompleted?.invoke(harnessResult.summaryText)

                    // 5-Second Tappable Undo Banner for reversible mutations
                    if (harnessResult.isReversibleMutation && harnessResult.success) {
                        com.google.android.material.snackbar.Snackbar.make(
                            binding.root,
                            harnessResult.summaryText,
                            5000
                        ).setAction("UNDO") {
                            dialogScope.launch {
                                val undone = withContext(Dispatchers.IO) {
                                    com.aistudio.dexter.data.db.DexterDatabaseHelper.getInstance(context).rollbackLastAction()
                                }
                                if (undone) {
                                    com.aistudio.dexter.data.repository.DexterRepository.notifyDataChanged()
                                    speechManager.speak("Undone, sir. The record has been removed.")
                                    binding.transcriptText.text = "Action reverted."
                                    binding.responseText.text = "Record removed."
                                }
                            }
                        }.show()
                    }
                }
            } catch (e: Exception) {
                speechManager.speak("Sorry, I encountered an issue processing that.")
            }
        }
    }

    private fun executeAction(action: ActionContract) {
        dialogScope.launch {
            val result = withContext(Dispatchers.IO) {
                actionExecutor.executeContract(action)
            }
            if (result.success) {
                com.aistudio.dexter.data.repository.DexterRepository.notifyDataChanged()
            }
            binding.responseText.text = result.message
            speechManager.speak(result.message)
            onActionCompleted?.invoke(result.message)
        }
    }

    private fun scrollContentToBottom() {
        binding.voiceContentScrollView.post {
            binding.voiceContentScrollView.smoothScrollTo(
                0,
                binding.centerContainer.bottom
            )
        }
    }

    override fun dismiss() {
        speechManager.stopListening()
        speechManager.stopSpeaking()
        speechManager.setVisualState(OrbVisualState.IDLE)
        com.aistudio.dexter.service.DexterVoiceService.resumeWakeWordListening()
        dialogScope.cancel()
        super.dismiss()
    }
}
