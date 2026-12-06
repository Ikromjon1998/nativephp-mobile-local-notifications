# Epic 11: Android Exact Alarm Reliability

**Priority:** Medium
**Status:** Partial — Core features done (v1.1.1), tap detection timing configurable (v1.4.0), optional enhancements remain

## Description

Improve notification delivery timing accuracy on Android, especially for repeating notifications and devices with aggressive battery optimization. Currently, repeating notifications use `AlarmManager.setRepeating()` which is inexact on modern Android.

## Scope

- Replace `AlarmManager.setRepeating()` with `setExactAndAllowWhileIdle()` + manual rescheduling pattern for repeating notifications. After each delivery in `LocalNotificationReceiver`, calculate the next trigger time and schedule a new exact alarm
- Handle the `SCHEDULE_EXACT_ALARM` permission properly for Android 12+ (API 31+): check `canScheduleExactAlarms()` before scheduling, and guide the user to grant the permission in system settings if denied
- Add `AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` broadcast receiver to detect when the user grants/denies exact alarm permission
- Implement a `WorkManager` fallback for devices where exact alarms are not available — use `OneTimeWorkRequest` with initial delay as a best-effort alternative
- Handle Doze mode: use `setAlarmClock()` for the highest-priority notifications as it bypasses Doze restrictions entirely (shows alarm icon in status bar)
- Improve `BootReceiver` to verify all rescheduled alarms are actually set by checking `AlarmManager.getNextAlarmClock()`
- Add logging/telemetry events for missed or late notifications to help developers debug delivery issues

## Acceptance Criteria

- [x] Repeating notifications use `setExactAndAllowWhileIdle()` + self-rescheduling pattern (replaces `setRepeating()`)
- [x] Notifications survive Doze mode and battery optimization
- [ ] Graceful degradation on devices that don't allow exact alarms (`WorkManager` fallback)
- [x] Boot receiver successfully restores all notifications
- [ ] Developer-facing events for delivery diagnostics (logging/telemetry)

## Notes

- **v1.12.0:** `USE_EXACT_ALARM` is no longer declared. Google Play allows it only in alarm clock, timer and calendar apps, and apps cannot remove a plugin's permission (#27). Exact alarms now depend on `SCHEDULE_EXACT_ALARM` alone, which Android 14+ denies by default for new installs. That makes the open scope items matter more: checking `canScheduleExactAlarms()` and guiding the user to the setting, and listening for `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` (sent on grant only). Revoking the permission stops the app and cancels its exact alarms, and nothing restores them before the next reboot.
- **v1.12.0:** Repeats are rescheduled from the previous occurrence's scheduled time (`NotificationScheduler.nextRepeatTrigger()`), so inexact deliveries no longer accumulate drift.
