# Segment 6: Alarms & Timed Reminders (`alarms`)

## Locations
- **Original Design Doc:** [dexter_database_notifications_alarms_briefings_v1.md](../../dexter/architecture_docs/dexter_database_notifications_alarms_briefings_v1.md)
- **Consolidated Report Section:** [DEXTER_16_SEGMENT_DATABASE_REPORT.md](../../DEXTER_16_SEGMENT_DATABASE_REPORT.md#L130-L139)
- **SQLite Table (`DexterDatabaseHelper.kt`):** `alarms` (`L320`)
- **Capability Matrix:** `DexterCapabilityMatrix.kt` (`segmentId = 6`, `L252`)
- **Repository & OS Receiver:** `AlarmRepository.kt`, `DexterAlarmReceiver.kt`
- **UI Screens:** `SegmentDetailActivity.kt` (`EXTRA_SEGMENT_NUMBER = 6`), `SegmentDetailScreen.kt` (reactive via `dataRevision`)

## Database Schema & Contracts
- **Columns (`alarms`):** `id`, `alarm_time` (`requiredOnCreate`, epoch millis, aliases `alarmTime, time, time_millis`), `label` (`requiredOnCreate`, aliases `title, name, message`), `is_enabled` (`0/1`, default `1`, aliases `enabled, status`), `repeat_days` (`DAILY, Mon-Fri, One-time`), `vibrate` (`0/1`), `created_at`, `request_id`.
- **Seed Baseline & Filters:** 3 seeded alarms (`Review day wrap-up and priorities`, `Morning Workout`, `Take Vitamin D tablet`). Active filter `is_enabled = 1`; disabled filter `is_enabled = 0`.
- **Matrix Ops:** `CREATE, COUNT, LIST, SEARCH, UPDATE, DELETE`.
- **Voice Intents & Tools:** `CREATE_ALARM`, `LIST_ALARMS`, `CANCEL_ALARMS`, `ALARM_SNOOZE`, `ALARM_DISMISS`, `ALARM_I_AM_AWAKE`, `MATRIX_*`, Needle tool `create_alarm`.
- **Working Memory Integration:** `"set an alarm"` saves a 60s `pendingSlotState` so `"7 am"` merges into a valid `CREATE_ALARM`; `Harness2Engine.probe()` advances past timestamps forward `+24h`.

## Summary
Segment 6 schedules real millisecond OS alarms (`triggerMillis: Long`), restores active future alarms on `BOOT_COMPLETED`, cancels active `AlarmManager` intents before disabling on `CANCEL_ALARMS`, and preserves multi-turn pending-slot completion.
