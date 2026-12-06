# Permissions

The plugin declares all required permissions automatically via `nativephp.json`. No manual configuration needed.

## Android

| Permission | Purpose |
|-----------|---------|
| `POST_NOTIFICATIONS` | Show notifications (Android 13+, requested at runtime) |
| `SCHEDULE_EXACT_ALARM` | Deliver notifications at their exact time ("Alarms & reminders", granted by the user — see below) |
| `RECEIVE_BOOT_COMPLETED` | Restore scheduled notifications after device reboot |
| `VIBRATE` | Vibrate on notification delivery |

### Exact timing on Android

Android delivers a notification at its exact time only when the app may schedule exact alarms. That is the **Alarms & reminders** permission (`SCHEDULE_EXACT_ALARM`), which the user controls:

- **Android 14 and later:** denied by default for newly installed apps.
- **Android 12 and 13:** granted by default, but the user can turn it off.

Without it, the plugin schedules an inexact alarm instead. The notification is never early, but Android may deliver it up to about an hour late, and later in Doze or battery saver. Repeating notifications keep to their schedule: a late delivery does not move the ones after it.

There is no plugin call to check or request this permission. If your app needs exact timing, ask the user to turn it on in system settings under **Special app access → Alarms & reminders** (the path varies by manufacturer). If the user turns it off later, Android stops the app and cancels its pending exact alarms; those notifications come back after the next device restart, or when you schedule them again.

The plugin does not declare `USE_EXACT_ALARM`, which Android grants without asking. Google Play allows it only in apps whose core function is an alarm clock, timer or calendar, and rejects other apps that declare it. A plugin can't tell which kind of app it is in. If your app qualifies, declare it from a NativePHP plugin of your own: the `android.permissions` of every installed plugin are added to the manifest.

## iOS

- Notification authorization is requested at runtime via `requestPermission()` (alert, sound, badge)
- Minimum iOS version: 18.0 (NativePHP baseline)

### Entitlements for priority levels

The `priority` scheduling option maps to iOS interruption levels that need app capabilities beyond runtime authorization:

| Priority | Interruption level | Requirement |
|----------|--------------------|-------------|
| `high` | `.timeSensitive` | **Time Sensitive Notifications** capability (`com.apple.developer.usernotifications.time-sensitive`) in the app's entitlements |
| `urgent` | `.critical` | **Critical alerts entitlement** (`com.apple.developer.usernotifications.critical-alerts`, requires approval from Apple) **and** critical-alert authorization requested at runtime via `requestPermission(critical: true)` |

Without the Time Sensitive capability, iOS silently delivers `high`/`urgent` notifications as `.active` (regular banner) — no error is raised. For critical alerts, the entitlement alone is not enough: iOS only enables critical alerts after the app requests critical-alert authorization, so call `requestPermission(critical: true)` once (only in entitled apps). If critical alerts are not enabled — missing entitlement or authorization not requested — the plugin detects this at schedule time and downgrades `urgent` to `.timeSensitive` automatically.

## Environment Variables

None required. The plugin works entirely on-device with no external services.

## Requesting Permission

Permission must be requested before notifications can be shown on Android 13+ and iOS.

**PHP:**
```php
$result = LocalNotifications::requestPermission();
// Returns: ['granted' => true] or ['granted' => false, 'status' => 'pending']

// Apps holding Apple's critical-alerts entitlement can additionally request
// critical-alert authorization (needed for priority 'urgent'; ignored on Android):
$result = LocalNotifications::requestPermission(critical: true);
```

**JavaScript:**
```js
const { granted } = await requestPermission();
// With critical-alert authorization (entitled apps only):
const { granted } = await requestPermission({ critical: true });
```

Listen for the result with `PermissionGranted` or `PermissionDenied` events. See [Events](events.md) for details.

## Checking Permission Status

**PHP:**
```php
$result = LocalNotifications::checkPermission();
// Returns: ['status' => 'granted'] or ['status' => 'denied']
```

**JavaScript:**
```js
const { status } = await checkPermission();
```
