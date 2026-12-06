package com.nativephp.localnotifications

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.nativephp.mobile.bridge.BridgeFunction
import com.nativephp.mobile.utils.NativeActionCoordinator
import com.nativephp.mobile.utils.WebViewProvider
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * Bridge functions for local notification operations.
 * Each inner class implements [BridgeFunction] and is registered in nativephp.json.
 *
 * Scheduling logic and SharedPreferences persistence are delegated to [NotificationScheduler]
 * to avoid duplication between Schedule and Update.
 */
object LocalNotificationsFunctions {

    private const val TAG = "LocalNotifications"
    const val PREFS_NAME = "nativephp_local_notifications_prefs"

    // Defaults — overridden at runtime from PHP config via _config parameter
    private var channelId = Defaults.CHANNEL_ID
    private var channelName = "Local Notifications"
    private var channelDescription = "Notifications scheduled by the app"
    var maxActions = 3
        private set
    private var defaultSound = true
    private var tapDetectionDelayMs = 500L
    private var navigationReplayDurationMs = 15000L

    /** Apply runtime configuration sent from the PHP layer. */
    fun applyConfig(config: Map<*, *>) {
        (config["channel_id"] as? String)?.let { channelId = it }
        (config["channel_name"] as? String)?.let { channelName = it }
        (config["channel_description"] as? String)?.let { channelDescription = it }
        (config["max_actions"] as? Number)?.let { maxActions = maxOf(1, it.toInt()) }
        (config["default_sound"] as? Boolean)?.let { defaultSound = it }
        (config["tap_detection_delay_ms"] as? Number)?.let { tapDetectionDelayMs = it.toLong() }
        (config["navigation_replay_duration_ms"] as? Number)?.let { navigationReplayDurationMs = it.toLong() }
    }

    /** Holds a weak reference to the current activity for event dispatch. */
    object ActivityHolder {
        private var ref: WeakReference<FragmentActivity>? = null
        fun set(activity: FragmentActivity) { ref = WeakReference(activity) }
        fun get(): FragmentActivity? = ref?.get()
    }

    // -----------------------------------------------------------------------
    // Common bridge function setup — called at the start of every execute()
    // -----------------------------------------------------------------------

    /** Apply config, store activity ref, and flush pending events. */
    private fun initBridgeCall(activity: FragmentActivity, parameters: Map<String, Any>) {
        // The bridge hands nested objects over as JSONObject, not Map.
        NotificationScheduler.coerceToMap(parameters["_config"])?.let { applyConfig(it) }
        ActivityHolder.set(activity)
        dispatchPendingEvents(activity)
    }

    // -----------------------------------------------------------------------
    // Notification Channel
    // -----------------------------------------------------------------------

    fun ensureNotificationChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            channelId, channelName, NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = channelDescription
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
    }

    // -----------------------------------------------------------------------
    // Event Dispatch
    // -----------------------------------------------------------------------

    fun dispatchEvent(activity: FragmentActivity, event: String, payloadJson: String) {
        try {
            activity.runOnUiThread {
                try {
                    NativeActionCoordinator.dispatchEvent(activity, event, payloadJson)
                    injectLivewireInitFallback(activity, event, payloadJson)
                } catch (e: Exception) {
                    Log.e(TAG, "Error dispatching event on UI thread: ${e.message}", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error dispatching event: ${e.message}", e)
        }
    }

    /**
     * The activity's WebView, if it already has one.
     *
     * NativePHP v4 can run an app with no WebView at all and only creates one
     * when getWebView() is called, so asking for it here would start Chromium
     * in an app that never needed it. v4 adds getWebViewOrNull() for exactly
     * this; it is looked up by name because v3's interface does not have it.
     * v3 always has a WebView, so getWebView() is safe there.
     *
     * Nothing in the core calls getWebViewOrNull(), so R8 would strip it from
     * minified builds and this would fall back to getWebView(). The keep rule in
     * nativephp.json (`android.proguard_rules`) prevents that.
     */
    private fun existingWebView(activity: FragmentActivity): WebView? {
        val provider = activity as? WebViewProvider ?: return null
        val orNull = try {
            provider.javaClass.getMethod("getWebViewOrNull")
        } catch (_: NoSuchMethodException) {
            return provider.getWebView()
        }
        return orNull.invoke(provider) as? WebView
    }

    private fun injectLivewireInitFallback(activity: FragmentActivity, event: String, payloadJson: String) {
        try {
            val webView = existingWebView(activity) ?: return
            val eventForJs = event.replace("\\", "\\\\")
            val js = """
                (function() {
                    if (window.Livewire && typeof window.Livewire.dispatch === 'function') return;
                    document.addEventListener('livewire:init', function() {
                        window.Livewire.dispatch('native:$eventForJs', $payloadJson);
                    }, { once: true });
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
        } catch (e: Exception) {
            Log.e(TAG, "Error injecting livewire:init fallback: ${e.message}", e)
        }
    }

    // -----------------------------------------------------------------------
    // Tap Detection & Pending Events
    // -----------------------------------------------------------------------

    fun storeTapPayload(context: Context, id: String, title: String, body: String, dataJson: String?) {
        synchronized(PrefsKeys.lock) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            // Keyed by the raw (possibly _snooze/_day_N) ID for active-notification
            // matching; the payload itself reports the ID the developer scheduled.
            val payload = JSONObject().apply {
                put("id", PublicId.of(id))
                put("title", title)
                put("body", body)
                if (dataJson != null) {
                    try {
                        put("data", JSONObject(dataJson))
                    } catch (e: org.json.JSONException) {
                        Log.e(TAG, "Failed to parse tap payload data for $id: ${e.message}")
                    }
                }
            }
            prefs.edit().putString(PrefsKeys.tapPayload(id), payload.toString()).apply()
            Log.d(TAG, "Stored tap payload for: $id")
        }
    }

    fun clearTapPayload(context: Context, id: String) {
        synchronized(PrefsKeys.lock) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().remove(PrefsKeys.tapPayload(id)).apply()
            Log.d(TAG, "Cleared tap payload for dismissed notification: $id")
        }
    }

    fun storePendingEvent(context: Context, eventClass: String, payload: JSONObject) {
        synchronized(PrefsKeys.lock) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existing = prefs.getString(PrefsKeys.PENDING_EVENTS, null)
            val queue = if (existing != null) {
                try { JSONArray(existing) } catch (e: org.json.JSONException) {
                    Log.e(TAG, "Corrupted pending events, resetting: ${e.message}")
                    JSONArray()
                }
            } else JSONArray()
            queue.put(JSONObject().apply {
                put("event", eventClass)
                put("payload", payload)
            })
            prefs.edit().putString(PrefsKeys.PENDING_EVENTS, queue.toString()).apply()
            Log.d(TAG, "Stored pending event ($eventClass), queue size: ${queue.length()}")
        }
    }

    private var lifecycleCallback: Application.ActivityLifecycleCallbacks? = null

    private fun registerResumeDetection(activity: FragmentActivity) {
        if (lifecycleCallback != null) return

        val callback = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) {
                if (a is FragmentActivity) {
                    ActivityHolder.set(a)
                    Handler(Looper.getMainLooper()).postDelayed({
                        detectTappedNotifications(a)
                    }, tapDetectionDelayMs)
                }
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        }
        lifecycleCallback = callback
        activity.application.registerActivityLifecycleCallbacks(callback)
        Log.d(TAG, "Registered onResume callback for tap detection")
    }

    private fun injectNavigationReplay(activity: FragmentActivity, event: String, payloadJson: String) {
        try {
            val webView = existingWebView(activity) ?: return
            val eventForJs = event.replace("\\", "\\\\")
            val js = """
                (function() {
                    var expiry = Date.now() + $navigationReplayDurationMs;
                    function handler() {
                        if (Date.now() > expiry) {
                            document.removeEventListener('livewire:navigated', handler);
                            return;
                        }
                        if (window.Livewire && typeof window.Livewire.dispatch === 'function') {
                            window.Livewire.dispatch('native:$eventForJs', $payloadJson);
                        }
                    }
                    document.addEventListener('livewire:navigated', handler);
                })();
            """.trimIndent()
            activity.runOnUiThread { webView.evaluateJavascript(js, null) }
        } catch (e: Exception) {
            Log.e(TAG, "Error injecting navigation replay: ${e.message}", e)
        }
    }

    private fun dispatchPendingEvents(activity: FragmentActivity) {
        registerResumeDetection(activity)

        // Cold-start tap from PendingIntent
        val intent = activity.intent
        if (intent?.action == IntentActions.TAP) {
            val id = intent.getStringExtra(IntentExtras.NOTIFICATION_ID)
            val title = intent.getStringExtra(IntentExtras.NOTIFICATION_TITLE)
            val body = intent.getStringExtra(IntentExtras.NOTIFICATION_BODY)
            val dataJson = intent.getStringExtra(IntentExtras.NOTIFICATION_DATA)

            if (id != null && title != null && body != null) {
                val payload = JSONObject().apply {
                    put("id", PublicId.of(id))
                    put("title", title)
                    put("body", body)
                    if (dataJson != null) {
                        try {
                            put("data", JSONObject(dataJson))
                        } catch (e: org.json.JSONException) {
                            Log.e(TAG, "Invalid notification data JSON in activity intent for $id: ${e.message}")
                        }
                    }
                }
                val payloadStr = payload.toString()
                val eventClass = Events.NOTIFICATION_TAPPED
                Log.d(TAG, "Dispatching NotificationTapped from activity intent: $id")
                dispatchEvent(activity, eventClass, payloadStr)
                injectNavigationReplay(activity, eventClass, payloadStr)
                clearTapPayload(activity, id)
            }
            intent.action = null
        }

        // Warm-start tap detection
        detectTappedNotifications(activity)

        // Flush queued events
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val queue = synchronized(PrefsKeys.lock) {
            val eventsJson = prefs.getString(PrefsKeys.PENDING_EVENTS, null) ?: return
            try {
                val parsedQueue = JSONArray(eventsJson)
                prefs.edit().remove(PrefsKeys.PENDING_EVENTS).apply()
                parsedQueue
            } catch (e: org.json.JSONException) {
                prefs.edit().remove(PrefsKeys.PENDING_EVENTS).apply()
                Log.e(TAG, "Corrupted pending events JSON, clearing: ${e.message}")
                return
            }
        }
        Log.d(TAG, "Dispatching ${queue.length()} pending event(s) from queue")
        for (i in 0 until queue.length()) {
            val entry = queue.getJSONObject(i)
            val eventClass = entry.getString("event")
            val payloadStr = entry.getJSONObject("payload").toString()
            dispatchEvent(activity, eventClass, payloadStr)
            injectNavigationReplay(activity, eventClass, payloadStr)
        }
    }

    /** Cancel a notification's pending snooze side-alarm ({id}_snooze), if any. */
    private fun cancelSnoozeSubAlarm(context: Context, id: String) {
        if (SnoozeId.isSnooze(id)) return
        val snoozeId = SnoozeId.forId(id)
        NotificationScheduler.cancelAlarm(context, snoozeId)
        NotificationScheduler.removeNotificationInfo(context, snoozeId)
        clearTapPayload(context, snoozeId)
    }

    private fun detectTappedNotifications(activity: FragmentActivity) {
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val allKeys = prefs.all.keys.filter { it.startsWith(PrefsKeys.TAP_PAYLOAD_PREFIX) }
        if (allKeys.isEmpty()) return

        val notificationManager = activity.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val activeIds = notificationManager.activeNotifications.map { it.id }.toSet()

        for (key in allKeys) {
            val notifId = key.removePrefix(PrefsKeys.TAP_PAYLOAD_PREFIX)
            if (notifId.hashCode() !in activeIds) {
                val payloadJson = prefs.getString(key, null) ?: continue
                val eventClass = Events.NOTIFICATION_TAPPED
                Log.d(TAG, "Detected tapped notification (warm-start): $notifId")
                dispatchEvent(activity, eventClass, payloadJson)
                injectNavigationReplay(activity, eventClass, payloadJson)
                clearTapPayload(activity, notifId)
            }
        }
    }

    // =======================================================================
    // Bridge Functions
    // =======================================================================

    /** Schedule a local notification. */
    class Schedule(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            initBridgeCall(activity, parameters)

            val id = parameters["id"] as? String
                ?: return mapOf("success" to false, "error" to "Missing required parameter: id")
            if ((parameters["title"] as? String) == null)
                return mapOf("success" to false, "error" to "Missing required parameter: title")
            if ((parameters["body"] as? String) == null)
                return mapOf("success" to false, "error" to "Missing required parameter: body")

            val params = NotificationScheduler.parseParams(parameters, defaultSound)
            val delay = (parameters["delay"] as? Number)?.toLong()
            val atTimestamp = (parameters["at"] as? Number)?.toLong()
            val repeatInterval = parameters["repeat"] as? String
            val repeatIntervalSeconds = (parameters["repeatIntervalSeconds"] as? Number)?.toLong()
            val repeatDaysList = NotificationScheduler.parseRepeatDays(parameters)
            val repeatCount = (parameters["repeatCount"] as? Number)?.toInt()

            val context = activity as Context
            ensureNotificationChannel(context)

            return try {
                if (repeatDaysList != null && repeatDaysList.isNotEmpty() && atTimestamp != null) {
                    // Day-of-week scheduling
                    val subIds = NotificationScheduler.scheduleDayOfWeekAlarms(
                        context, id, params, atTimestamp, repeatDaysList, repeatCount, channelId
                    )
                    NotificationScheduler.saveRepeatDaysParent(context, id, subIds)

                    Log.d(TAG, "✅ Day-of-week notification scheduled: $id (${subIds.size} sub-alarms)")
                    NotificationScheduler.dispatchNotificationEvent(
                        activity, Events.NOTIFICATION_SCHEDULED,
                        id, params.title, params.body
                    )
                    mapOf("success" to true, "id" to id)
                } else {
                    // Standard single-alarm scheduling
                    val triggerTimeMs = NotificationScheduler.calculateTriggerTimeMs(delay, atTimestamp)
                    val repeatMs = NotificationScheduler.calculateRepeatMs(repeatInterval, repeatIntervalSeconds)

                    NotificationScheduler.scheduleAlarm(context, id, params, triggerTimeMs, repeatMs, repeatInterval, repeatCount, channelId)
                    NotificationScheduler.saveNotificationInfo(context, id, params, triggerTimeMs, repeatMs, repeatInterval, repeatCount, channelId)

                    Log.d(TAG, "✅ Notification scheduled: $id at $triggerTimeMs")
                    NotificationScheduler.dispatchNotificationEvent(
                        activity, Events.NOTIFICATION_SCHEDULED,
                        id, params.title, params.body
                    )
                    mapOf("success" to true, "id" to id)
                }
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error scheduling notification: ${e.message}", e)
                mapOf("success" to false, "error" to (e.message ?: "Unknown error"))
            }
        }
    }

    /** Cancel a scheduled notification by identifier. */
    class Cancel(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            initBridgeCall(activity, parameters)

            val id = parameters["id"] as? String
                ?: return mapOf("success" to false, "error" to "Missing required parameter: id")

            val context = activity as Context
            return try {
                val subIds = NotificationScheduler.getRepeatDaysSubIds(context, id)
                if (subIds != null) {
                    for (subId in subIds) {
                        NotificationScheduler.cancelAlarm(context, subId)
                        NotificationScheduler.removeNotificationInfo(context, subId)
                        clearTapPayload(context, subId)
                    }
                    NotificationScheduler.removeRepeatDaysParent(context, id)
                    Log.d(TAG, "✅ Day-of-week notification cancelled: $id (${subIds.size} sub-alarms)")
                } else {
                    NotificationScheduler.cancelAlarm(context, id)
                    NotificationScheduler.removeNotificationInfo(context, id)
                    clearTapPayload(context, id)
                    Log.d(TAG, "✅ Notification cancelled: $id")
                }
                // A pending snooze is a side alarm under {id}_snooze — cancelling
                // the notification must cancel its snoozed delivery too.
                cancelSnoozeSubAlarm(context, id)
                mapOf("success" to true, "id" to id)
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error cancelling notification: ${e.message}", e)
                mapOf("success" to false, "error" to (e.message ?: "Unknown error"))
            }
        }
    }

    /** Cancel all scheduled notifications. */
    class CancelAll(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            initBridgeCall(activity, parameters)

            val context = activity as Context
            return try {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val allIds = prefs.getStringSet(PrefsKeys.NOTIFICATION_IDS, emptySet()) ?: emptySet()

                for (id in allIds) {
                    NotificationScheduler.cancelAlarm(context, id)
                }

                synchronized(PrefsKeys.lock) {
                    prefs.edit().clear().apply()
                }

                val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                notificationManager.cancelAll()

                Log.d(TAG, "✅ All notifications cancelled")
                mapOf("success" to true)
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error cancelling all notifications: ${e.message}", e)
                mapOf("success" to false, "error" to (e.message ?: "Unknown error"))
            }
        }
    }

    /** Get all pending scheduled notifications. */
    class GetPending(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            initBridgeCall(activity, parameters)

            val context = activity as Context
            return try {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val allIds = prefs.getStringSet(PrefsKeys.NOTIFICATION_IDS, emptySet()) ?: emptySet()

                val parentIds = prefs.getStringSet(PrefsKeys.REPEAT_DAYS_PARENT_IDS, emptySet()) ?: emptySet()
                val subIdSet = mutableSetOf<String>()
                for (parentId in parentIds) {
                    NotificationScheduler.getRepeatDaysSubIds(context, parentId)?.let { subIdSet.addAll(it) }
                }

                val notifications = JSONArray()

                for (id in allIds) {
                    if (id in subIdSet) continue
                    val infoJson = prefs.getString(PrefsKeys.notificationInfo(id), null) ?: continue
                    val info = JSONObject(infoJson)
                    if (SnoozeId.isSnooze(id)) {
                        // Report snoozed deliveries under the ID the developer scheduled.
                        info.put("id", PublicId.of(id))
                        info.put("snoozed", true)
                    }
                    notifications.put(info)
                }

                for (parentId in parentIds) {
                    val subIds = NotificationScheduler.getRepeatDaysSubIds(context, parentId) ?: continue
                    val firstSubId = subIds.firstOrNull() ?: continue
                    val firstInfoJson = prefs.getString(PrefsKeys.notificationInfo(firstSubId), null) ?: continue
                    val parentInfo = JSONObject(firstInfoJson)
                    parentInfo.put("id", parentId)

                    val days = JSONArray()
                    for (subId in subIds) {
                        val dayStr = subId.substringAfterLast(DayOfWeekId.SEPARATOR)
                        days.put(dayStr.toIntOrNull() ?: continue)
                    }
                    parentInfo.put("repeatDays", days)
                    notifications.put(parentInfo)
                }

                mapOf("success" to true, "notifications" to notifications.toString(), "count" to notifications.length())
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error getting pending notifications: ${e.message}", e)
                mapOf("success" to false, "error" to (e.message ?: "Unknown error"))
            }
        }
    }

    /** Request notification permission (Android 13+). */
    class RequestPermission(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            initBridgeCall(activity, parameters)

            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val hasPermission = ContextCompat.checkSelfPermission(
                        activity, Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED

                    if (hasPermission) {
                        Log.d(TAG, "✅ Notification permission already granted")
                        dispatchEvent(activity, Events.PERMISSION_GRANTED, "{}")
                        return mapOf("granted" to true)
                    }

                    activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
                    mapOf("granted" to false, "status" to "pending")
                } else {
                    Log.d(TAG, "✅ Notification permission granted (pre-Android 13)")
                    dispatchEvent(activity, Events.PERMISSION_GRANTED, "{}")
                    mapOf("granted" to true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error requesting permission: ${e.message}", e)
                mapOf("granted" to false, "error" to (e.message ?: "Unknown error"))
            }
        }
    }

    /** Check current notification permission status. */
    class CheckPermission(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            initBridgeCall(activity, parameters)

            val context = activity as Context
            return try {
                val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val hasPermission = ContextCompat.checkSelfPermission(
                        context, Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED
                    if (hasPermission) "granted" else "denied"
                } else {
                    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    if (mgr.areNotificationsEnabled()) "granted" else "denied"
                }
                mapOf("status" to status)
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error checking permission: ${e.message}", e)
                mapOf("status" to "unknown", "error" to (e.message ?: "Unknown error"))
            }
        }
    }

    /**
     * Update an existing scheduled notification.
     * Merges new parameters with stored notification info. Content-only changes
     * preserve the original trigger time; timing changes reschedule the alarm.
     */
    class Update(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            initBridgeCall(activity, parameters)

            val id = parameters["id"] as? String
                ?: return mapOf("success" to false, "error" to "Missing required parameter: id")

            val context = activity as Context
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

            val subIds = NotificationScheduler.getRepeatDaysSubIds(context, id)
            val lookupId = if (subIds != null) subIds.firstOrNull() ?: id else id
            val directJson = prefs.getString(PrefsKeys.notificationInfo(lookupId), null)
            // A fired-then-snoozed one-shot has no info of its own anymore —
            // only the {id}_snooze side-alarm remains. It must still be
            // updatable (content-only), or the snooze fires with stale content.
            val snoozeOnlyJson = if (directJson == null && subIds == null) {
                prefs.getString(PrefsKeys.notificationInfo(SnoozeId.forId(id)), null)
            } else {
                null
            }
            val existingJson = directJson ?: snoozeOnlyJson
                ?: return mapOf("success" to false, "error" to "Notification not found: $id")

            return try {
                val existing = JSONObject(existingJson)
                val params = NotificationScheduler.mergeParams(parameters, existing, defaultSound)

                // Timing properties
                val newDelay = (parameters["delay"] as? Number)?.toLong()
                val newAt = (parameters["at"] as? Number)?.toLong()
                val newRepeat = parameters["repeat"] as? String
                val newRepeatIntervalSeconds = (parameters["repeatIntervalSeconds"] as? Number)?.toLong()
                val newRepeatDays = NotificationScheduler.parseRepeatDays(parameters)
                val newRepeatCount = (parameters["repeatCount"] as? Number)?.toInt()

                val timingChanged = newDelay != null || newAt != null || newRepeat != null
                    || newRepeatIntervalSeconds != null

                ensureNotificationChannel(context)

                // Cannot convert a single notification to day-of-week via update
                if (newRepeatDays != null && subIds == null) {
                    return mapOf(
                        "success" to false,
                        "error" to "Cannot add repeatDays to a non-day-of-week notification. Cancel and recreate it instead."
                    )
                }

                val dayTimingChanged = timingChanged || newRepeatDays != null

                if (subIds != null && !dayTimingChanged) {
                    // Content-only update for day-of-week sub-alarms
                    for (subId in subIds) {
                        val subJson = prefs.getString(PrefsKeys.notificationInfo(subId), null) ?: continue
                        val sub = JSONObject(subJson)
                        val remainingCount = if (sub.has("remainingCount")) sub.optInt("remainingCount") else null

                        NotificationScheduler.cancelAlarm(context, subId)
                        NotificationScheduler.scheduleAlarm(context, subId, params, sub.optLong("triggerTimeMs"), sub.optLong("repeatMs"), sub.optString("repeatType", null), remainingCount, channelId)
                        NotificationScheduler.saveNotificationInfo(context, subId, params, sub.optLong("triggerTimeMs"), sub.optLong("repeatMs"), sub.optString("repeatType", null), remainingCount, channelId)
                    }
                } else if (subIds != null && dayTimingChanged) {
                    // Cancel all sub-alarms and re-delegate to Schedule
                    for (subId in subIds) {
                        NotificationScheduler.cancelAlarm(context, subId)
                        NotificationScheduler.removeNotificationInfo(context, subId)
                        clearTapPayload(context, subId)
                    }
                    NotificationScheduler.removeRepeatDaysParent(context, id)

                    val mergedParams = buildMergedScheduleParams(id, params, parameters, newDelay, newAt, newRepeat, newRepeatIntervalSeconds, newRepeatDays, newRepeatCount)
                    val scheduleResult = Schedule(activity).execute(mergedParams)
                    if (scheduleResult["success"] != true) return scheduleResult
                } else if (directJson != null) {
                    // Single notification update
                    val existingRemainingCount = if (existing.has("remainingCount")) existing.optInt("remainingCount") else null

                    val triggerTimeMs: Long
                    val repeatMs: Long
                    val repeatType: String?
                    val repeatCount: Int?

                    if (timingChanged) {
                        triggerTimeMs = NotificationScheduler.calculateTriggerTimeMs(newDelay, newAt)
                            .let { if (newDelay == null && newAt == null) existing.optLong("triggerTimeMs") else it }
                        val effectiveRepeat = newRepeat ?: existing.optString("repeatType", null)
                        repeatMs = NotificationScheduler.calculateRepeatMs(effectiveRepeat, newRepeatIntervalSeconds)
                        repeatType = effectiveRepeat
                        repeatCount = newRepeatCount ?: existingRemainingCount
                    } else {
                        triggerTimeMs = existing.optLong("triggerTimeMs")
                        repeatMs = existing.optLong("repeatMs")
                        repeatType = existing.optString("repeatType", null)
                        repeatCount = newRepeatCount ?: existingRemainingCount
                    }

                    NotificationScheduler.cancelAlarm(context, id)
                    NotificationScheduler.scheduleAlarm(context, id, params, triggerTimeMs, repeatMs, repeatType, repeatCount, channelId)
                    NotificationScheduler.saveNotificationInfo(context, id, params, triggerTimeMs, repeatMs, repeatType, repeatCount, channelId)

                    // Refresh already-delivered notification if visible
                    refreshDeliveredNotification(context, id, params)
                }

                // A snoozed delivery lives under {id}_snooze with content frozen at
                // delivery time — apply the update there too, or it fires stale.
                refreshSnoozeState(context, id, params)

                Log.d(TAG, "✅ Notification updated: $id")
                NotificationScheduler.dispatchNotificationEvent(
                    activity, Events.NOTIFICATION_UPDATED,
                    id, params.title, params.body
                )
                mapOf("success" to true, "id" to id)
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error updating notification: ${e.message}", e)
                mapOf("success" to false, "error" to (e.message ?: "Unknown error"))
            }
        }

        private fun buildMergedScheduleParams(
            id: String, params: NotificationParams, original: Map<String, Any>,
            delay: Long?, at: Long?, repeat: String?, repeatIntervalSeconds: Long?,
            repeatDays: List<Int>?, repeatCount: Int?
        ): Map<String, Any> {
            val merged = mutableMapOf<String, Any>("id" to id, "title" to params.title, "body" to params.body, "sound" to params.sound)
            if (params.soundName != null) merged["soundName"] = params.soundName
            if (params.badge != null) merged["badge"] = params.badge
            if (params.data != null) merged["data"] = params.data
            if (params.subtitle != null) merged["subtitle"] = params.subtitle
            if (params.imageUrl != null) merged["image"] = params.imageUrl
            if (params.bigText != null) merged["bigText"] = params.bigText
            if (params.actions != null) merged["actions"] = params.actions
            if (params.priority != null) merged["priority"] = params.priority
            if (params.silent) merged["silent"] = params.silent
            if (delay != null) merged["delay"] = delay
            if (at != null) merged["at"] = at
            if (repeat != null) merged["repeat"] = repeat
            if (repeatIntervalSeconds != null) merged["repeatIntervalSeconds"] = repeatIntervalSeconds
            if (repeatDays != null) merged["repeatDays"] = repeatDays
            if (repeatCount != null) merged["repeatCount"] = repeatCount
            NotificationScheduler.coerceToMap(original["_config"])?.let { merged["_config"] = it }
            return merged
        }

        private fun refreshDeliveredNotification(context: Context, id: String, params: NotificationParams) {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val activeNotification = notificationManager.activeNotifications.firstOrNull { it.id == id.hashCode() } ?: return

            // Use the existing notification's channel to preserve priority/sound
            // settings. Delegate to the shared builder so the re-posted
            // notification keeps its tap intent, action buttons, and styles;
            // alertOnce prevents a re-alert (e.g. a silent notification would
            // otherwise play the channel sound on update).
            val effectiveChannelId = activeNotification.notification.channelId ?: channelId
            LocalNotificationReceiver.postNotification(
                context, id, params, channelId, effectiveChannelId, alertOnce = true
            )
            Log.d(TAG, "Refreshed delivered notification: $id")
        }

        /**
         * Apply updated content to the {id}_snooze side-alarm: re-post a visible
         * snoozed delivery and replace a still-pending snooze alarm in place
         * (same request code + FLAG_UPDATE_CURRENT), keeping its trigger time.
         */
        private fun refreshSnoozeState(context: Context, id: String, params: NotificationParams) {
            val snoozeId = SnoozeId.forId(id)
            refreshDeliveredNotification(context, snoozeId, params)

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val infoJson = prefs.getString(PrefsKeys.notificationInfo(snoozeId), null) ?: return
            val info = JSONObject(infoJson)
            val snoozeParams = params.copy(id = snoozeId)
            val snoozeChannelId = info.optString("channelId", channelId)
            val triggerTimeMs = info.optLong("triggerTimeMs")

            NotificationScheduler.scheduleAlarm(context, snoozeId, snoozeParams, triggerTimeMs, 0L, null, null, snoozeChannelId)
            NotificationScheduler.saveNotificationInfo(context, snoozeId, snoozeParams, triggerTimeMs, 0L, null, null, snoozeChannelId)
            Log.d(TAG, "Refreshed pending snooze: $snoozeId")
        }
    }
}
