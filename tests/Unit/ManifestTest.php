<?php

declare(strict_types=1);

/*
 * nativephp.json is read by the native build, not by any PHP code. A key
 * dropped from it still passes every other test and only fails on a device.
 */

it('registers the iOS notification delegate when the app launches', function (): void {
    $root = dirname(__DIR__, 2);

    /** @var array{ios: array<string, mixed>} $manifest */
    $manifest = json_decode((string) file_get_contents($root.'/nativephp.json'), true, flags: JSON_THROW_ON_ERROR);

    // iOS only hands over the tap that launched the app to a delegate that is
    // already set when launching finishes. Without this, cold-start taps are lost.
    expect($manifest['ios']['init_function'] ?? null)
        ->toBe('LocalNotificationDelegate.ensureRegistered');

    $swift = (string) file_get_contents($root.'/resources/ios/Sources/LocalNotificationsFunctions.swift');

    expect($swift)
        ->toContain('class LocalNotificationDelegate')
        ->toContain('static func ensureRegistered()');
});

it('does not declare USE_EXACT_ALARM, which Google Play reserves for alarm and calendar apps', function (): void {
    /** @var array{android: array{permissions: list<string>}} $manifest */
    $manifest = json_decode((string) file_get_contents(dirname(__DIR__, 2).'/nativephp.json'), true, flags: JSON_THROW_ON_ERROR);

    // Apps cannot remove a plugin's permission, so declaring it here gets
    // every app that is not an alarm clock or calendar rejected from Play.
    expect($manifest['android']['permissions'])
        ->toContain('android.permission.SCHEDULE_EXACT_ALARM')
        ->not->toContain('android.permission.USE_EXACT_ALARM');
});

it('keeps getWebViewOrNull in minified Android builds', function (): void {
    /** @var array{android: array{proguard_rules?: list<string>}} $manifest */
    $manifest = json_decode((string) file_get_contents(dirname(__DIR__, 2).'/nativephp.json'), true, flags: JSON_THROW_ON_ERROR);

    // The plugin looks getWebViewOrNull() up by name and nothing in the core
    // calls it, so without this rule R8 strips it and the plugin falls back to
    // getWebView(), which starts a WebView in NativePHP v4 native-UI apps.
    expect(implode("\n", $manifest['android']['proguard_rules'] ?? []))
        ->toContain('com.nativephp.mobile.utils.WebViewProvider')
        ->toContain('getWebViewOrNull()');
});

it('declares the boot receiver with a BOOT_COMPLETED intent filter', function (): void {
    /** @var array{android: array{receivers: list<array<string, mixed>>}} $manifest */
    $manifest = json_decode((string) file_get_contents(dirname(__DIR__, 2).'/nativephp.json'), true, flags: JSON_THROW_ON_ERROR);

    $boot = collect($manifest['android']['receivers'])->firstWhere('name', '.BootReceiver');

    // Android only delivers BOOT_COMPLETED to a manifest receiver that filters
    // for it. Without the filter the receiver is never called and every
    // scheduled notification is lost on restart.
    expect($boot)->not->toBeNull()
        ->and(collect($boot['intent_filters'] ?? [])->pluck('action')->flatten()->all())
        ->toContain('android.intent.action.BOOT_COMPLETED');
});
