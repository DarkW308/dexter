package com.aistudio.dexter.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import com.aistudio.dexter.R
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.aistudio.dexter.engine.OrbVisualState
import com.aistudio.dexter.engine.ParsedIntent
import com.aistudio.dexter.ui.theme.*

@Composable
fun VoiceInteractionModal(
    visible: Boolean,
    orbState: OrbVisualState,
    transcript: String,
    lastResponse: String,
    pendingConfirmation: ParsedIntent?,
    audioIntensity: Float = 0f,
    onDismiss: () -> Unit,
    onConfirmAction: (ParsedIntent) -> Unit,
    onCancelConfirmation: () -> Unit,
    onSubmitText: (String) -> Unit
) {
    if (!visible) return

    var manualInput by remember { mutableStateOf("") }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        val scrollState = rememberScrollState()
        LaunchedEffect(transcript, lastResponse, pendingConfirmation) {
            scrollState.animateScrollTo(scrollState.maxValue)
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(DexterBackground.copy(alpha = 0.98f))
                .systemBarsPadding()
                .imePadding()
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            // Top Bar with Close (Pinned, never overlapped by center content)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = DexterSurfaceVariant
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(
                                    when (orbState) {
                                        OrbVisualState.LISTENING -> DexterPrimaryGlow
                                        OrbVisualState.PROCESSING -> DexterPrimary
                                        OrbVisualState.SPEAKING -> DexterSuccess
                                        OrbVisualState.ERROR -> DexterError
                                        OrbVisualState.IDLE -> DexterPrimary.copy(alpha = 0.5f)
                                    },
                                    CircleShape
                                )
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = when (orbState) {
                                OrbVisualState.LISTENING -> "Listening..."
                                OrbVisualState.PROCESSING -> "Processing..."
                                OrbVisualState.SPEAKING -> "Dexter Speaking"
                                OrbVisualState.ERROR -> "Action Clarification"
                                OrbVisualState.IDLE -> "Ready"
                            },
                            color = DexterOnSurface,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("close_voice_modal_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close Voice Modal",
                        tint = DexterOnSurfaceVariant
                    )
                }
            }

            HorizontalDivider(color = AppleHairline, thickness = 1.dp)

            // Center: Scrollable Voice Orb, Transcript, Response & Confirmation
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                VoiceOrb(
                    state = orbState,
                    audioIntensity = audioIntensity,
                    size = 156.dp,
                    onTap = {
                        // toggle or restart listening
                    }
                )

                Spacer(modifier = Modifier.height(16.dp))

                // Spoken / Transcribed Prompt Surface
                val promptHeadline = when {
                    transcript.isNotBlank() -> "\"$transcript\""
                    orbState == OrbVisualState.LISTENING -> "Say \"Hey Dexter\" or speak your request..."
                    else -> "Tap the orb or speak naturally"
                }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = DexterSurface,
                    border = BorderStroke(1.dp, AppleHairline)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = if (transcript.isNotBlank()) "YOU" else "STATUS",
                            color = DexterOnSurfaceVariant,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = promptHeadline,
                            color = DexterOnBackground,
                            fontSize = 16.sp,
                            lineHeight = 22.sp,
                            fontStyle = if (transcript.isNotBlank()) FontStyle.Italic else FontStyle.Normal,
                            fontWeight = FontWeight.Normal
                        )
                    }
                }

                // Full Scrollable Dexter Response Card (shown cleanly alongside transcript)
                if (lastResponse.isNotBlank()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = DexterSurfaceVariant,
                        border = BorderStroke(1.dp, DexterPrimary.copy(alpha = 0.35f))
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = "DEXTER",
                                color = DexterPrimaryGlow,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.8.sp
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = lastResponse,
                                color = DexterOnBackground,
                                fontSize = 15.sp,
                                lineHeight = 22.sp,
                                textAlign = TextAlign.Start
                            )
                        }
                    }
                }

                // Confirmation Card if an action requires explicit approval
                AnimatedVisibility(
                    visible = pendingConfirmation != null,
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    if (pendingConfirmation != null) {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 24.dp),
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(containerColor = DexterSurface)
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = "Confirm Action",
                                    color = DexterPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = pendingConfirmation.confirmationPrompt
                                        ?: "Are you sure you want to execute this action?",
                                    color = DexterOnBackground,
                                    fontSize = 16.sp,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(18.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = onCancelConfirmation,
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("cancel_action_button"),
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            contentColor = DexterOnSurfaceVariant
                                        )
                                    ) {
                                        Text("Cancel")
                                    }
                                    Button(
                                        onClick = { onConfirmAction(pendingConfirmation) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("confirm_action_button"),
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = DexterPrimary,
                                            contentColor = DexterOnPrimary
                                        )
                                    ) {
                                        Text("Confirm")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Bottom Fallback Text Input (Zero-Barrier Natural Language, Pinned safely)
            Surface(
                modifier = Modifier
                    .fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = DexterSurface,
                border = BorderStroke(1.dp, AppleHairline)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_mic),
                        contentDescription = "Voice Input",
                        tint = DexterPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    TextField(
                        value = manualInput,
                        onValueChange = { manualInput = it },
                        placeholder = {
                            Text(
                                "Or type phrase (e.g., spent 350 on lunch)",
                                color = DexterOnSurfaceVariant,
                                fontSize = 14.sp
                            )
                        },
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedTextColor = DexterOnBackground,
                            unfocusedTextColor = DexterOnBackground
                        ),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                if (manualInput.isNotBlank()) {
                                    onSubmitText(manualInput)
                                    manualInput = ""
                                }
                            }
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("voice_modal_text_input")
                    )
                    IconButton(
                        onClick = {
                            if (manualInput.isNotBlank()) {
                                onSubmitText(manualInput)
                                manualInput = ""
                            }
                        },
                        modifier = Modifier.testTag("voice_modal_send_button")
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_send),
                            contentDescription = "Send",
                            tint = if (manualInput.isNotBlank()) DexterPrimary else DexterOnSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
