# Dexter Android App — UI/UX & Navigation Specification

**Status:** Active Codebase Specification (`DESIGN.md` Obsidian Graphite System)  
**Design Tokens:** [DESIGN.md](DESIGN.md) · [Color.kt](app/src/main/java/com/aistudio/dexter/ui/theme/Color.kt) · [Type.kt](app/src/main/java/com/aistudio/dexter/ui/theme/Type.kt)  
**Platform:** Android 5.0+ (`minSdk = 21`) with ViewBinding + Jetpack Compose Material 3 Dark Theme

---

## 1. Visual Tokens (Obsidian Graphite Dark)

| Role | Token (`Color.kt` / `DESIGN.md`) | Hex | Usage |
|---|---|---|---|
| Canvas | `AppleCanvas` / `dexter_background` | `#0C0F14` | Root Activity & Scaffold background |
| Card Surface | `AppleCardBackground` / `dexter_surface` | `#141923` | Grouped cards, briefing card, bottom bar |
| Elevated Surface | `AppleElevatedSurface` / `dexter_surface_variant` | `#1C2331` | Dialogs, sheets, input bars, chips |
| Hairline Divider | `AppleHairline` / `dexter_hairline` | `#2B3548` | Crisp `1dp` table & card dividers |
| Primary Accent | `AppleAccentBlue` / `dexter_primary` | `#2F80ED` | Primary CTAs, Voice Orb core, active chips |
| Secondary Glow | `AppleAccentCyan` / `dexter_primary_glow` | `#56CCF2` | Listening halo & telemetry accents |
| Primary Ink | `AppleLabelPrimary` | `#F5F7FA` | Headlines, values, primary copy |
| Secondary Ink | `AppleLabelSecondary` | `#9BA6BC` | Subtitles, metadata, timestamps |
| Success | `AppleSuccess` | `#27AE60` | Live indicators, credits, completed habits |
| Warning | `AppleWarning` | `#F2994A` | Pending states, high priority alerts |
| Error / Urgent | `AppleError` | `#EB5757` | Destructive confirms, debits, critical priority |

---

## 2. Activity & Screen Navigation Map

Dexter uses multi-Activity navigation launched from `MainActivity` and `SegmentsActivity` (no monolithic Compose `NavHost`):

```
MainActivity (activity_main.xml + Compose VoiceOrbFab)
├── Voice Orb / FAB / Mic button ──> VoiceInteractionDialog (dialog_voice_interaction.xml)
│                                    └── System Voice fallback (RecognizerIntent)
├── Status Chip (top right)        ──> ModelManagerDialog (Needle 3, Gemma/Qwen GGUF, Laya weights)
├── Profile Avatar                 ──> ProfileActivity (ProfileScreen)
├── Briefing Card                  ──> SegmentDetailActivity (Segment 14 / MorningBriefingScreen)
├── Overflow / Menu                ──> VoiceLabActivity (VoiceLabScreen), Segment 15/16 shortcuts
└── Bottom Navigation Bar:
    ├── Home     ──> MainActivity refresh
    ├── Tasks    ──> TasksActivity (TaskManagerScreen)
    ├── Finance  ──> FinanceActivity (FinanceScreen)
    └── Segments ──> SegmentsActivity (activity_segments.xml + SegmentsAdapter)
                     ├── Segment 1  ──> TasksActivity (TaskManagerScreen)
                     ├── Segment 4  ──> FinanceActivity (FinanceScreen)
                     ├── Segment 5  ──> JournalActivity (JournalScreen)
                     └── Segments 2,3,6..16 ──> SegmentDetailActivity (SegmentDetailScreen)
```

---

## 3. Primary Screen Responsibilities

### 3.1 `MainActivity` (Voice Control Hub & Live Dashboard)
- **Top chrome**: App brand title, Model Manager `statusChip` (`Live` / `Tier 2` / `Tier 1`), and user `ProfileAvatar` button (`UserPreferencesRepository`).
- **Voice hub**: Custom Canvas `VoiceOrbView`, floating Compose `VoiceOrbFab`, inline command input (`inputHomeCommand` + `btnHomeSend`), and quick sample chips (`spent 45 on travel`, `add task Review design`, `remind me at 5 PM`, `daily briefing`, `summarize expenses`). Background `cardAlexaMode` remains hidden (`View.GONE`).
- **Live Briefing card**: Calls `DexterRepository.getDailyBriefing()` to render `pendingTasksCount`, active alarm summary + millisecond-formatted `nextAlarmLabel` / `nextAlarmTime`, today's `todaySpentMinor` (₹), and top priority task (`topTaskTitle`); tapping opens Segment 14.

### 3.2 `VoiceInteractionDialog`
- 3-tier scrollable overlay (`dialog_voice_interaction.xml`) displaying live `partialTranscript`, recognized text, `Harness2Engine` tier status, inline destructive confirmation prompt, and a 2-minute Snackbar/Undo hook (`DexterDatabaseHelper.rollbackLastAction()`).

### 3.3 Dedicated & 16-Segment Compose Screens
- **`TasksActivity` -> `TaskManagerScreen`** (backed by `TaskManagerViewModel`): Pending/Completed task views, priority indicators (`CRITICAL`..`SOMEDAY`), completion toggle, and creation.
- **`FinanceActivity` -> `FinanceScreen`**: Account balance, period summaries, and `finance_transactions` ledger table.
- **`JournalActivity` -> `JournalScreen`**: Mood-tagged encrypted diary entries with full-text filtering (`journal_fts`).
- **`SegmentsActivity` -> `SegmentDetailActivity` (`SegmentDetailScreen`)**: Hosts all remaining segments (`2` Projects & Milestones, `3` Goals, `6` Alarms & Reminders with ms scheduling/picking via `ModernClockPicker`/`ModernDatePicker`, `7` Schedule, `8` People, `9` Health, `10` Habits, `11` Knowledge, `12` Intake, `13` Attention, `14` Briefing / `MorningBriefingScreen`, `15` Rules, `16` Audit).
- **`ProfileActivity` -> `ProfileScreen`**: Avatar/preferences, JSON backup export/restore (`DexterBackupManager`), and domain purge.
- **`VoiceLabActivity` -> `VoiceLabScreen`**: Interactive pipeline test runner showing `VoicePipelineTrace` (`tierHistory`, extracted slots, latency, `🐞 Flag` trace capture).

---

## 4. Layout & Accessibility Rules
- Minimum interactive height: `44dp`–`48dp` (`DESIGN.md` contract).
- Multi-line AI output & ledger tables always sit inside scrollable containers (`verticalScroll` / `horizontalScroll`) to avoid clipping under large font scales (`fontScale > 1.0`).
- Reactive updates flow via `DexterRepository.dataRevision` (`SharedFlow` / companion `notifyDataChanged()`).
