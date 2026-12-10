# Dexter Personal Voice OS — Design System (`DESIGN.md`)

A high-craft, offline-first dark design system built for Android (`minSdk = 21` to `targetSdk = 35+`), engineered for zero text overlap, responsive grids, readable long-form AI responses, and crisp contrast on both AMOLED and budget IPS displays.

---

## 1. Visual Theme & Color Tokens

Dexter uses an **Obsidian Graphite Dark** surface architecture — never pure `#000000` canvas, never neon purple-on-dark glows, and one disciplined electric-cobalt primary accent calibrated for readability and focus.

| Token Name | Hex | Role | Usage Rules |
| :--- | :--- | :--- | :--- |
| `dexter_background` / `AppleCanvas` | `#0C0F14` | Primary App Canvas | Root backgrounds for Activities, Scaffolds, and Voice overlay scrims. |
| `dexter_surface` / `AppleCardBackground` | `#141923` | Level 1 Card Surface | Dashboard cards, ledger summaries, message containers, nav bars. |
| `dexter_surface_variant` / `AppleElevatedSurface` | `#1C2331` | Level 2 Elevated Surface | Input fields, table headers, interactive chips, bottom sheets, dialogs. |
| `dexter_hairline` / `AppleHairline` | `#2B3548` | Crisp Card & Grid Dividers | `1dp` strokes and horizontal/vertical grid dividers (minimum readable contrast on dark canvas). |
| `dexter_primary` / `AppleAccentBlue` | `#2F80ED` | Single Primary Accent | Primary CTAs, active chips, focus rings, response indicator accent bar. |
| `dexter_primary_glow` / `AppleAccentCyan` | `#56CCF2` | Secondary Highlight | Active listening orb halo, neural telemetry indicators, formula highlights. |
| `dexter_on_background` / `AppleLabelPrimary` | `#F5F7FA` | Primary High-Contrast Ink | Headings, message body copy, financial figures, list titles (`>= 13:1` contrast). |
| `dexter_on_surface` | `#E4E9F2` | Body Surface Ink | Secondary card paragraphs, transcripts, confirmation descriptions. |
| `dexter_on_surface_variant` / `AppleLabelSecondary` | `#9BA6BC` | Muted Metadata Ink | Timestamps, table sub-labels, chip hints (upgraded for comfortable contrast >= 5.5:1 on `#141923`). |
| `status_live` / `AppleSuccess` | `#27AE60` | Success / Credit / Live | Verified on-device inference badges, credit amounts, completed habits. |
| `dexter_warning` / `AppleWarning` | `#F2994A` | Caution / Pending | Medium alerts, pending deadlines, confirmation banners. |
| `dexter_error` / `AppleError` | `#EB5757` | Destructive / Debit / Urgent | Debit amounts, P0 urgent priorities, cancel/delete confirmation actions. |

---

## 2. Typography Hierarchy & Readability

1. **Strict Scale & Line Height**:
   - **Display / Screen Header**: `20sp`–`22sp`, `FontWeight.Bold`, tight tracking (`-0.02em`).
   - **Section Label**: `11sp`–`12sp`, `FontWeight.SemiBold`, uppercase, `+0.08em` tracking.
   - **Card Title**: `15sp`–`16sp`, `FontWeight.SemiBold`, max 2 lines with `ellipsize="end"` inside dense lists, unlimited inside detail/message cards.
   - **AI Response & Transcript Body**: `15sp`–`16sp`, `1.45` line-height multiplier (`lineSpacingExtra="4dp"`), **always enclosed in a scrollable container** so multi-paragraph output never clips.
   - **Monospace Telemetry & Ledger Figures**: `12sp`–`14sp`, `FontFamily.Monospace`, `tabular-nums` alignment inside financial tables, `fx` formula bars, and latency/RAM readouts.
2. **Minimum Legibility**: Never render essential UI copy below `11sp` (`10sp` reserved strictly for secondary index/ref metadata inside wide horizontal-scroll tables).

---

## 3. Spatial Architecture & Anti-Overlap Contracts

Every Dexter screen and modal MUST enforce structural separation between chrome, scrollable content, and docked actions:

1. **Zero Unconstrained Overlap (`RelativeLayout` / `Box` Centering Ban)**:
   - Never use `android:layout_centerInParent="true"` or Compose `Alignment.Center` for variable-height content alongside `alignParentTop` / `alignParentBottom` chrome.
   - Modals (`dialog_voice_interaction.xml`, `VoiceInteractionDialog.kt`) MUST use a 3-tier vertical flex column (`topBar` -> `weight(1f)` vertical `ScrollView` / `verticalScroll` -> pinned `bottomContainer`).
   - Pinned `bottomNavBar` + floating Voice Orb FAB (`MainActivity`) MUST reserve explicit bottom clearance (`ScrollView` `layout_above` or matching padding >= FAB + Nav height) so scrolled cards are never hidden or partially overlaid by the orb.
2. **Multiline Message Cards**:
   - Decorative left accent stripes inside horizontal card wrappers must fill dynamic content height cleanly (nested vertically expanding container or Compose `IntrinsicSize.Min`), never hardcoded to `36dp`.
   - Streaming tokens in the Voice Dialog automatically scroll the message viewport to reveal incoming lines without overflowing into toolbars.
3. **Scrollable Formula Bars & Adaptive Grids**:
   - Multi-metric formula bars (`fx` bar in `FinanceScreen`) and dense spreadsheet tables (`excel_transaction_table`) MUST wrap horizontally overflowing content in `horizontalScroll(rememberScrollState())` with crisp `1dp` `#2B3548` vertical/horizontal dividers.
   - Spreadsheet rows use `heightIn(min = ...)` rather than fixed `height(...)` so large system font sizes (`fontScale > 1.0`) never chop cell text.
   - Multi-item picker grids (`ProfileScreen` emoji selector, mood 2x3 grids, 2x2 metric grids) use responsive equal-width weights (`weight(1f)`) or adaptive cells with generous inner padding and guaranteed scrollability inside bounded dialogs.
4. **Touch Targets & Edge-to-Edge Safety**:
   - Minimum interactive touch target: **`44dp`–`48dp`** (`minHeight="48dp"` / `44.dp`).
   - Fullscreen XML activities and dialogs set `android:fitsSystemWindows="true"` (or Compose `systemBarsPadding()` + `imePadding()`) so status bars, camera cutouts, and soft keyboards never occlude top bars or input fields.
