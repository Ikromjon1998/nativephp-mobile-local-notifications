<?php

declare(strict_types=1);

namespace Ikromjon\LocalNotifications\Events;

use Illuminate\Foundation\Events\Dispatchable;
use Illuminate\Queue\SerializesModels;
use Native\Mobile\Events\Contracts\DispatchableFromNative;

class NotificationReceived implements DispatchableFromNative
{
    use Dispatchable;
    use SerializesModels;

    public readonly string $title;

    public readonly string $body;

    /**
     * Title and body accept null because Laravel's ConvertEmptyStringsToNull
     * middleware turns an empty string in the native payload into null.
     *
     * @param  array<string, mixed>|null  $data
     */
    public function __construct(
        public readonly string $id,
        ?string $title,
        ?string $body,
        public readonly ?array $data = null,
    ) {
        $this->title = $title ?? '';
        $this->body = $body ?? '';
    }
}
