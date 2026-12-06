package com.aistudio.dexter.ui.theme

import androidx.compose.ui.graphics.Color

// DESIGN.md Obsidian Graphite Dark System Palette
val AppleCanvas = Color(0xFF0C0F14)           // Obsidian Graphite Background
val AppleCardBackground = Color(0xFF141923)   // Grouped Inset Card Surface
val AppleElevatedSurface = Color(0xFF1C2331)  // Elevated Dialogs, Sheets, & Top Bars
val AppleGlassSurface = Color(0xCC141923)     // Translucent Frosted Surface
val AppleHairline = Color(0xFF2B3548)         // Crisp Readable 1dp Hairline Divider
val AppleHairlineLight = Color(0x3DFFFFFF)    // Subtle Translucent Divider

val AppleAccentBlue = Color(0xFF2F80ED)       // Single Calibrated Cobalt Primary
val AppleAccentIndigo = Color(0xFF4F46E5)     // Supporting Indigo Accent
val AppleAccentCyan = Color(0xFF56CCF2)       // Secondary Cyan Highlight
val AppleAccentMint = Color(0xFF5EEAD4)       // Subtle Mint Highlight

val AppleSuccess = Color(0xFF27AE60)          // Calibrated Emerald Green
val AppleWarning = Color(0xFFF2994A)          // Calibrated Amber Orange
val AppleError = Color(0xFFEB5757)            // Calibrated Coral Red

val AppleLabelPrimary = Color(0xFFF5F7FA)     // High-Contrast Primary Ink
val AppleLabelSecondary = Color(0xFF9BA6BC)   // Readable Secondary Metadata Ink
val AppleLabelTertiary = Color(0xFF6B778D)    // Muted Hint / Placeholder Ink
val AppleFillTertiary = Color(0x1FFFFFFF)     // Subtle Fill

// Backward Compatibility Aliases mapped to DESIGN.md Palette
val DexterBackground = AppleCanvas
val DexterSurface = AppleCardBackground
val DexterSurfaceVariant = AppleElevatedSurface
val DexterPrimary = AppleAccentBlue
val DexterPrimaryGlow = AppleAccentCyan
val DexterOnPrimary = Color(0xFFFFFFFF)
val DexterOnBackground = AppleLabelPrimary
val DexterOnSurface = Color(0xFFE4E9F2)
val DexterOnSurfaceVariant = AppleLabelSecondary

val DexterSuccess = AppleSuccess
val DexterWarning = AppleWarning
val DexterError = AppleError

val PriorityCritical = AppleError
val PriorityHigh = AppleWarning
val PriorityNormal = AppleAccentBlue
val PriorityLow = AppleLabelSecondary
val PrioritySomeday = AppleLabelTertiary
