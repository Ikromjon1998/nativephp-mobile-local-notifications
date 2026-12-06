# Events

The plugin dispatches events for the full notification lifecycle. You can listen to them in Livewire, standard Laravel listeners, or JavaScript.

## Event Payload Keys

| Event | Payload keys |
|-------|-------------|
| `NotificationScheduled` | `id`, `title`, `body` |
| `NotificationReceived` | `id`, `title`, `body`, `data` |
| `NotificationTapped` | `id`, `title`, `body`, `data` |
| `NotificationUpdated` | `id`, `title`, `body` |
| `NotificationActionPressed` | `notificationId`, `actionId`, `data`, `inputText`, `snoozed`, `snoozeSeconds` |
| `PermissionGranted` | _(none)_ |
| `PermissionDenied` | _(none)_ |

Events for a **snoozed delivery** or a **day-of-week sub-alarm** always report the original id you scheduled — the internal `{id}_snooze` and `{id}_day_N` sub-ids are never exposed, so listeners can match on the original id.

## Livewire

Use the `#[OnNative]` attribute in your Livewire components. Parameter names must match the payload keys — Livewire 3 and 4 both map dispatched payload keys to named method parameters.

```php
use Native\Mobile\Attributes\OnNative;
use Ikromjon\LocalNotifications\Events\NotificationScheduled;
use Ikromjon\LocalNotifications\Events\NotificationReceived;
use Ikromjon\LocalNotifications\Events\NotificationTapped;
use Ikromjon\LocalNotifications\Events\NotificationUpdated;
use Ikromjon\LocalNotifications\Events\PermissionGranted;
use Ikromjon\LocalNotifications\Events\PermissionDenied;
use Ikromjon\LocalNotifications\Events\NotificationActionPressed;

#[OnNative(NotificationScheduled::class)]
public function onScheduled(string $id = '', string $title = '', string $body = ''): void
{
    // Notification was scheduled
}

#[OnNative(NotificationUpdated::class)]
public function onUpdated(string $id = '', string $title = '', string $body = ''): void
{
    // Notification was updated
}

#[OnNative(NotificationReceived::class)]
public function onReceived(string $id = '', string $title = '', string $body = '', ?array $data = null): void
{
    // Notification was delivered to the device (app in foreground)
}

#[OnNative(NotificationTapped::class)]
public function onTapped(string $id = '', string $title = '', string $body = '', ?array $data = null): void
{
    // User tapped a notification
}

#[OnNative(PermissionGranted::class)]
public function onPermissionGranted(): void
{
    // Permission was granted
}

#[OnNative(PermissionDenied::class)]
public function onPermissionDenied(): void
{
    // Permission was denied
}

#[OnNative(NotificationActionPressed::class)]
public function onActionPressed(string $notificationId = '', string $actionId = '', ?array $data = null, ?string $inputText = null, bool $snoozed = false, ?int $snoozeSeconds = null): void
{
    // Action button pressed
    // $inputText is set when the action has 'input' => true
    // $snoozed and $snoozeSeconds are set when the action has a 'snooze' duration
}
```

## Laravel Event Listeners

For apps without Livewire, register standard Laravel event listeners. NativePHP relays each native event to the PHP backend through the app's WebView, so listeners receive the events with any WebView frontend: Livewire, Inertia (Vue/React) or Blade, with or without EDGE components. On NativePHP v4 screens built from native components there is no WebView to relay them, and the events reach only `#[On]` handlers.

Every event implements `Native\Mobile\Events\Contracts\DispatchableFromNative`, which NativePHP 3.3.11+ and 4.6.1+ require before they hand a native event to Laravel listeners. With an older plugin version on those NativePHP releases, listeners receive nothing — see [Upgrading](upgrading.md).

Treat event payloads as untrusted input. On NativePHP v3, and on v4 before 4.8.0, a script running in the app's WebView can post these events itself, so don't let a listener do something sensitive (like marking a medication dose as taken) on the strength of an event alone.

```php
// app/Listeners/HandleNotificationTap.php
namespace App\Listeners;

use Ikromjon\LocalNotifications\Events\NotificationTapped;

class HandleNotificationTap
{
    public function handle(NotificationTapped $event): void
    {
        // $event->id, $event->title, $event->body, $event->data
    }
}
```

Register in your `AppServiceProvider` or `EventServiceProvider`:

```php
use App\Listeners\HandleNotificationTap;
use App\Listeners\HandleNotificationAction;
use Ikromjon\LocalNotifications\Events\NotificationTapped;
use Ikromjon\LocalNotifications\Events\NotificationActionPressed;

protected $listen = [
    NotificationTapped::class => [HandleNotificationTap::class],
    NotificationActionPressed::class => [HandleNotificationAction::class],
];
```

This approach works with any WebView frontend: Livewire, Inertia (Vue/React) and Blade, including EDGE components. On NativePHP v4 screens built from native components, handle the events with `#[On]` instead.

## JavaScript

See [JavaScript API — Events](javascript-api.md#listening-to-events) for event handling in Vue, React, and Inertia apps.
