package com.nativephp.localnotifications

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * Parsed notification parameters. Used by Schedule and Update to avoid
 * passing 14+ individual arguments through every call.
 */
data class NotificationParams(
    val id: String,
    val title: String,
    val body: String,
    val sound: Boolean,
    val soundName: String?,
    val badge: Int?,
    val data: Map<*, *>?,
    val subtitle: String?,
    val imageUrl: String?,
    val bigText: String?,
    val actions: List<*>?,
    val priority: String?,
    val silent: Boolean,
)

/**
 * Shared scheduling utilities used by Schedule, Update, Cancel, and BootReceiver.
 * Eliminates duplicated timing calculations, alarm management, and event dispatch
 * that was previously copy-pasted across bridge function classes.
 */
object NotificationScheduler {

    private const val TAG = "LocalNotifications"

    /** Sentinel value for calendar-based monthly repeat (not a real interval). */
    const val REPEAT_MONTHLY_SENTINEL = -1L
    /** Sentinel value for calendar-based yearly repeat (not a real interval). */
    const val REPEAT_YEARLY_SENTINEL = -2L

    // -----------------------------------------------------------------------
    // Parameter Parsing
    // -----------------------------------------------------------------------

    /**
     * Parse notification parameters from a bridge call's parameter map.
     * Used by Schedule for fresh notifications.
     */
    fun parseParams(parameters: Map<String, Any>, defaultSound: Boolean): NotificationParams {
        val rawActions = parameters["actions"]
        val soundName = parameters["soundName"] as? String
        return NotificationParams(
            id = parameters["id"] as? String ?: "",
            title = parameters["title"] as? String ?: "",
            body = parameters["body"] as? String ?: "",
            sound = if (soundName != null) true else (parameters["sound"] as? Boolean ?: defaultSound),
            soundName = soundName,
            badge = (parameters["badge"] as? Number)?.toInt(),
            data = coerceToMap(parameters["data"]),
            subtitle = parameters["subtitle"] as? String,
            imageUrl = parameters["image"] as? String,
            bigText = parameters["bigText"] as? String,
            actions = coerceToList(rawActions),
            priority = PriorityLevel.normalize(parameters["priority"] as? String),
            silent = parameters["silent"] as? Boolean ?: false,
        )
    }

    /**
     * Parse notification parameters from a bridge call, merging with existing stored
     * notification data. New values override existing; missing values fall back to stored.
     * Used by Update when modifying an existing notification.
     */
    fun mergeParams(
        parameters: Map<String, Any>,
        existing: JSONObject,
        defaultSound: Boolean
    ): NotificationParams {
        return NotificationParams(
            id = parameters["id"] as? String ?: existing.optString("id"),
            title = parameters["title"] as? String ?: existing.optString("title"),
            body = parameters["body"] as? String ?: existing.optString("body"),
            sound = parameters["sound"] as? Boolean ?: existing.optBoolean("sound", defaultSound),
            soundName = parameters["soundName"] as? String
                ?: existing.optString("soundName", null),
            badge = (parameters["badge"] as? Number)?.toInt()
                ?: if (existing.has("badge")) existing.optInt("badge") else null,
            data = coerceToMap(parameters["data"])
                ?: if (existing.has("data")) jsonObjectToMap(existing.getJSONObject("data")) else null,
            subtitle = parameters["subtitle"] as? String
                ?: existing.optString("subtitle", null),
            imageUrl = parameters["image"] as? String
                ?: existing.optString("image", null),
            bigText = parameters["bigText"] as? String
                ?: existing.optString("bigText", null),
            actions = coerceToList(parameters["actions"])
                ?: if (existing.has("actions")) existing.optJSONArray("actions")?.let { jsonArrayToActionList(it) } else null,
            priority = PriorityLevel.normalize(parameters["priority"] as? String)
                ?: existing.optString("priority", null),
            silent = parameters["silent"] as? Boolean
                ?: existing.optBoolean("silent", false),
        )
    }

    // -----------------------------------------------------------------------
    // Timing Calculations
    // -----------------------------------------------------------------------

    /**
     * Calculate the absolute trigger time in milliseconds.
     */
    fun calculateTriggerTimeMs(delay: Long?, atTimestamp: Long?): Long {
        return when {
            delay != null && delay > 0 -> System.currentTimeMillis() + (delay * 1000)
            atTimestamp != null -> atTimestamp * 1000
            else -> System.currentTimeMillis() + 1000
        }
    }

    /**
     * Calculate the repeat interval in milliseconds from either a named interval
     * or a custom seconds value.
     *
     * Special return values: [REPEAT_MONTHLY_SENTINEL] = monthly,
     * [REPEAT_YEARLY_SENTINEL] = yearly (calendar-based), 0L = no repeat.
     */
    fun calculateRepeatMs(repeatInterval: String?, repeatIntervalSeconds: Long?): Long {
        if (repeatIntervalSeconds != null && repeatIntervalSeconds >= 60 && repeatInterval == null) {
            return repeatIntervalSeconds * 1000L
        }
        return when (repeatInterval) {
            RepeatType.MINUTE -> 60_000L
            RepeatType.HOURLY -> 3_600_000L
            RepeatType.DAILY -> AlarmManager.INTERVAL_DAY
            RepeatType.WEEKLY -> AlarmManager.INTERVAL_DAY * 7
            RepeatType.MONTHLY -> REPEAT_MONTHLY_SENTINEL
            RepeatType.YEARLY -> REPEAT_YEARLY_SENTINEL
            else -> 0L
        }
    }

    /**
     * Calculate the next trigger time for calendar-based repeat types (monthly/yearly).
     */
    fun calculateNextTrigger(repeatType: String, currentTriggerMs: Long): Long {
        val cal = Calendar.getInstance().apply { timeInMillis = currentTriggerMs }
        when (repeatType) {
            RepeatType.MONTHLY -> cal.add(Calendar.MONTH, 1)
            RepeatType.YEARLY -> cal.add(Calendar.YEAR, 1)
        }
        return cal.timeInMillis
    }

    /**
     * The next occurrence of a repeating notification after [now], counted from
     * [anchorMs]: the time the occurrence that just fired was scheduled for.
     *
     * Counting from the schedule instead of from the delivery keeps a late
     * delivery from pushing every later occurrence back. Without the exact-alarm
     * permission, Android may deliver up to an hour late; counted from the
     * delivery, a daily 09:00 reminder would creep later every day. Occurrences
     * missed in the meantime are skipped, not delivered in a burst.
     *
     * Without a usable anchor (none stored, or one after [now]) this counts from
     * [now], as earlier versions did.
     */
    fun nextRepeatTrigger(repeatType: String?, repeatMs: Long, anchorMs: Long?, now: Long): Long {
        val anchor = if (anchorMs != null && anchorMs in 1..now) anchorMs else now

        if (repeatType == RepeatType.MONTHLY || repeatType == RepeatType.YEARLY) {
            var next = calculateNextTrigger(repeatType, anchor)
            while (next <= now) {
                next = calculateNextTrigger(repeatType, next)
            }
            return next
        }

        // Not a fixed interval. Stored repeats never get here; keep the old result.
        if (repeatMs <= 0L) return now + repeatMs

        val intervals = (now - anchor) / repeatMs + 1
        return anchor + intervals * repeatMs
    }

    // -----------------------------------------------------------------------
    // Day-of-Week Scheduling
    // -----------------------------------------------------------------------

    /**
     * Parse repeatDays from bridge parameters, filtering to valid ISO days (1-7).
     * The bridge hands arrays over as JSONArray, which an `as? List` cast would
     * silently turn into null.
     */
    fun parseRepeatDays(parameters: Map<String, Any>): List<Int>? {
        return coerceToList(parameters["repeatDays"])?.mapNotNull {
            (it as? Number)?.toInt()
        }?.filter { it in 1..7 }
    }

    /**
     * Schedule day-of-week sub-alarms. Creates one alarm per ISO day, each firing
     * weekly at the time derived from [atTimestamp].
     *
     * @return list of sub-IDs created (e.g. "habit_day_1", "habit_day_3")
     */
    fun scheduleDayOfWeekAlarms(
        context: Context,
        id: String,
        params: NotificationParams,
        atTimestamp: Long,
        days: List<Int>,
        repeatCount: Int?,
        channelId: String
    ): List<String> {
        val baseDate = Calendar.getInstance().apply {
            timeInMillis = atTimestamp * 1000
        }
        val subIds = mutableListOf<String>()
        val weekMs = AlarmManager.INTERVAL_DAY * 7

        for (isoDay in days) {
            val subId = "$id${DayOfWeekId.SEPARATOR}$isoDay"
            subIds.add(subId)

            // Convert ISO day (1=Mon..7=Sun) to Java Calendar day (1=Sun..7=Sat)
            val calDay = if (isoDay == 7) Calendar.SUNDAY else isoDay + 1

            val triggerCal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, baseDate.get(Calendar.HOUR_OF_DAY))
                set(Calendar.MINUTE, baseDate.get(Calendar.MINUTE))
                set(Calendar.SECOND, baseDate.get(Calendar.SECOND))
                set(Calendar.MILLISECOND, 0)
                set(Calendar.DAY_OF_WEEK, calDay)
                if (timeInMillis <= System.currentTimeMillis()) {
                    add(Calendar.WEEK_OF_YEAR, 1)
                }
            }

            val triggerTimeMs = triggerCal.timeInMillis
            scheduleAlarm(context, subId, params, triggerTimeMs, weekMs, RepeatType.WEEKLY, repeatCount, channelId)
            saveNotificationInfo(context, subId, params, triggerTimeMs, weekMs, RepeatType.WEEKLY, repeatCount, channelId)
        }

        return subIds
    }

    // -----------------------------------------------------------------------
    // Alarm Management
    // -----------------------------------------------------------------------

    /**
     * Schedule a single alarm via AlarmManager.
     */
    fun scheduleAlarm(
        context: Context,
        id: String,
        params: NotificationParams,
        triggerTimeMs: Long,
        repeatMs: Long,
        repeatType: String?,
        repeatCount: Int?,
        channelId: String
    ) {
        val intent = Intent(context, LocalNotificationReceiver::class.java).apply {
            action = IntentActions.NOTIFY
            putExtra(IntentExtras.NOTIFICATION_ID, id)
            putExtra(IntentExtras.TITLE, params.title)
            putExtra(IntentExtras.BODY, params.body)
            putExtra(IntentExtras.SOUND, params.sound)
            if (params.soundName != null) putExtra(IntentExtras.SOUND_NAME, params.soundName)
            putExtra(IntentExtras.CHANNEL_ID, channelId)
            if (params.badge != null) putExtra(IntentExtras.BADGE, params.badge)
            if (repeatMs != 0L) putExtra(IntentExtras.REPEAT_MS, repeatMs)
            if (repeatType != null) putExtra(IntentExtras.REPEAT_TYPE, repeatType)
            if (repeatCount != null) putExtra(IntentExtras.REMAINING_COUNT, repeatCount)
            if (params.data != null) {
                val dataJson = JSONObject(params.data.mapKeys { it.key.toString() }).toString()
                putExtra(IntentExtras.DATA, dataJson)
            }
            if (params.subtitle != null) putExtra(IntentExtras.SUBTITLE, params.subtitle)
            if (params.imageUrl != null) putExtra(IntentExtras.IMAGE, params.imageUrl)
            if (params.bigText != null) putExtra(IntentExtras.BIG_TEXT, params.bigText)
            if (params.actions != null) {
                val serialized = serializeActions(params.actions).toString()
                Log.d(TAG, "scheduleAlarm: putting actions for $id: $serialized")
                putExtra(IntentExtras.ACTIONS, serialized)
            } else {
                Log.d(TAG, "scheduleAlarm: no actions for $id")
            }
            if (params.priority != null) putExtra(IntentExtras.PRIORITY, params.priority)
            if (params.silent) putExtra(IntentExtras.SILENT, true)
        }

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        try {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerTimeMs, pendingIntent)
        } catch (e: SecurityException) {
            Log.w(TAG, "setExactAndAllowWhileIdle() denied, falling back: ${e.message}")
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerTimeMs, pendingIntent)
        }
    }

    /**
     * Cancel a single alarm and its displayed notification.
     * Shared by Cancel and Update bridge functions.
     */
    fun cancelAlarm(context: Context, id: String) {
        val intent = Intent(context, LocalNotificationReceiver::class.java).apply {
            action = IntentActions.NOTIFY
        }
        val requestCode = id.hashCode()
        val pendingIntent = PendingIntent.getBroadcast(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(requestCode)
    }

    // -----------------------------------------------------------------------
    // SharedPreferences Persistence
    // -----------------------------------------------------------------------

    /**
     * Save notification info to SharedPreferences for boot recovery and getPending.
     */
    fun saveNotificationInfo(
        context: Context,
        id: String,
        params: NotificationParams,
        triggerTimeMs: Long,
        repeatMs: Long,
        repeatType: String?,
        remainingCount: Int?,
        channelId: String
    ) {
        synchronized(PrefsKeys.lock) {
            val prefs = context.getSharedPreferences(LocalNotificationsFunctions.PREFS_NAME, Context.MODE_PRIVATE)
            val ids = prefs.getStringSet(PrefsKeys.NOTIFICATION_IDS, mutableSetOf())?.toMutableSet() ?: mutableSetOf()
            ids.add(id)

            val info = JSONObject().apply {
                put("id", id)
                put("title", params.title)
                put("body", params.body)
                put("triggerTimeMs", triggerTimeMs)
                put("repeatMs", repeatMs)
                put("channelId", channelId)
                if (repeatType != null) put("repeatType", repeatType)
                if (remainingCount != null) put("remainingCount", remainingCount)
                put("sound", params.sound)
                if (params.soundName != null) put("soundName", params.soundName)
                if (params.badge != null) put("badge", params.badge)
                if (params.data != null) put("data", JSONObject(params.data.mapKeys { it.key.toString() }))
                if (params.subtitle != null) put("subtitle", params.subtitle)
                if (params.imageUrl != null) put("image", params.imageUrl)
                if (params.bigText != null) put("bigText", params.bigText)
                if (params.actions != null) put("actions", serializeActions(params.actions))
                if (params.priority != null) put("priority", params.priority)
                if (params.silent) put("silent", true)
            }

            prefs.edit()
                .putStringSet(PrefsKeys.NOTIFICATION_IDS, ids)
                .putString(PrefsKeys.notificationInfo(id), info.toString())
                .apply()
        }
    }

    /**
     * Remove notification info from SharedPreferences.
     */
    fun removeNotificationInfo(context: Context, id: String) {
        synchronized(PrefsKeys.lock) {
            val prefs = context.getSharedPreferences(LocalNotificationsFunctions.PREFS_NAME, Context.MODE_PRIVATE)
            val ids = prefs.getStringSet(PrefsKeys.NOTIFICATION_IDS, mutableSetOf())?.toMutableSet() ?: mutableSetOf()
            ids.remove(id)

            prefs.edit()
                .putStringSet(PrefsKeys.NOTIFICATION_IDS, ids)
                .remove(PrefsKeys.notificationInfo(id))
                .apply()
        }
    }

    /**
     * Save a parent entry that maps a logical notification ID to its day-of-week sub-IDs.
     */
    fun saveRepeatDaysParent(context: Context, parentId: String, subIds: List<String>) {
        synchronized(PrefsKeys.lock) {
            val prefs = context.getSharedPreferences(LocalNotificationsFunctions.PREFS_NAME, Context.MODE_PRIVATE)
            val parentIds = prefs.getStringSet(PrefsKeys.REPEAT_DAYS_PARENT_IDS, mutableSetOf())?.toMutableSet() ?: mutableSetOf()
            parentIds.add(parentId)

            prefs.edit()
                .putStringSet(PrefsKeys.REPEAT_DAYS_PARENT_IDS, parentIds)
                .putString(PrefsKeys.repeatDays(parentId), JSONArray(subIds).toString())
                .apply()
        }
    }

    /**
     * Get the sub-IDs for a repeatDays parent, or null if not a parent ID.
     */
    fun getRepeatDaysSubIds(context: Context, parentId: String): List<String>? {
        val prefs = context.getSharedPreferences(LocalNotificationsFunctions.PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(PrefsKeys.repeatDays(parentId), null) ?: return null
        val arr = try {
            JSONArray(json)
        } catch (e: org.json.JSONException) {
            Log.e(TAG, "Corrupted repeat_days JSON for $parentId: ${e.message}")
            return null
        }
        return (0 until arr.length()).map { arr.getString(it) }
    }

    /**
     * Remove a repeatDays parent entry and its sub-ID mapping.
     */
    fun removeRepeatDaysParent(context: Context, parentId: String) {
        synchronized(PrefsKeys.lock) {
            val prefs = context.getSharedPreferences(LocalNotificationsFunctions.PREFS_NAME, Context.MODE_PRIVATE)
            val parentIds = prefs.getStringSet(PrefsKeys.REPEAT_DAYS_PARENT_IDS, mutableSetOf())?.toMutableSet() ?: mutableSetOf()
            parentIds.remove(parentId)

            prefs.edit()
                .putStringSet(PrefsKeys.REPEAT_DAYS_PARENT_IDS, parentIds)
                .remove(PrefsKeys.repeatDays(parentId))
                .apply()
        }
    }

    // -----------------------------------------------------------------------
    // Event Dispatch
    // -----------------------------------------------------------------------

    /**
     * Build and dispatch a notification lifecycle event (Scheduled, Updated, etc.).
     */
    fun dispatchNotificationEvent(
        activity: androidx.fragment.app.FragmentActivity,
        eventClass: String,
        id: String,
        title: String,
        body: String
    ) {
        val payload = JSONObject().apply {
            put("id", id)
            put("title", title)
            put("body", body)
        }
        LocalNotificationsFunctions.dispatchEvent(activity, eventClass, payload.toString())
    }

    // -----------------------------------------------------------------------
    // Serialization Helpers
    // -----------------------------------------------------------------------

    /**
     * Coerce a bridge parameter value into a List, handling the various types
     * that NativePHP's bridge framework may produce (List, JSONArray, or JSON String).
     */
    fun coerceToList(raw: Any?): List<*>? {
        return when (raw) {
            null, JSONObject.NULL -> null
            is List<*> -> raw
            is JSONArray -> (0 until raw.length()).map { raw.get(it) }
            is String -> try {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { arr.get(it) }
            } catch (_: Exception) { null }
            else -> {
                Log.w(TAG, "coerceToList: unexpected type ${raw.javaClass.name}")
                null
            }
        }
    }

    /**
     * Coerce a bridge parameter into a Map. The bridge hands nested JSON
     * objects over as JSONObject rather than Map, so a plain `as? Map` cast
     * silently turns them into null.
     */
    fun coerceToMap(raw: Any?): Map<*, *>? {
        return when (raw) {
            null, JSONObject.NULL -> null
            is Map<*, *> -> raw
            is JSONObject -> jsonObjectToMap(raw)
            // An empty PHP array encodes as [], which carries no data.
            is JSONArray -> null
            is String -> try {
                jsonObjectToMap(JSONObject(raw))
            } catch (_: Exception) { null }
            else -> {
                Log.w(TAG, "coerceToMap: unexpected type ${raw.javaClass.name}")
                null
            }
        }
    }

    /**
     * Serialize a list of action maps into a JSONArray.
     * Handles elements being Map, JSONObject, or other types from the bridge.
     */
    fun serializeActions(actions: List<*>, maxActions: Int = LocalNotificationsFunctions.maxActions): JSONArray {
        val actionsJson = JSONArray()
        for (action in actions.take(maxActions)) {
            val obj = when (action) {
                is Map<*, *> -> JSONObject().apply {
                    put("id", action["id"]?.toString() ?: "")
                    put("title", action["title"]?.toString() ?: "")
                    put("destructive", action["destructive"] as? Boolean ?: false)
                    put("input", action["input"] as? Boolean ?: false)
                    val snooze = (action["snooze"] as? Number)?.toInt() ?: 0
                    if (snooze > 0) put("snooze", snooze)
                }
                is JSONObject -> JSONObject().apply {
                    put("id", action.optString("id", ""))
                    put("title", action.optString("title", ""))
                    put("destructive", action.optBoolean("destructive", false))
                    put("input", action.optBoolean("input", false))
                    val snooze = action.optInt("snooze", 0)
                    if (snooze > 0) put("snooze", snooze)
                }
                else -> {
                    Log.w(TAG, "serializeActions: skipping unknown type ${action?.javaClass?.name}")
                    continue
                }
            }
            actionsJson.put(obj)
        }
        return actionsJson
    }

    fun jsonObjectToMap(obj: JSONObject): MutableMap<String, Any> {
        val map = mutableMapOf<String, Any>()
        for (key in obj.keys()) { map[key] = obj.get(key) }
        return map
    }

    private fun jsonArrayToActionList(arr: JSONArray): List<Map<String, Any>> {
        return (0 until arr.length()).map { i ->
            val a = arr.getJSONObject(i)
            mapOf(
                "id" to a.optString("id"),
                "title" to a.optString("title"),
                "destructive" to a.optBoolean("destructive", false),
                "input" to a.optBoolean("input", false),
                "snooze" to a.optInt("snooze", 0)
            )
        }
    }
}
