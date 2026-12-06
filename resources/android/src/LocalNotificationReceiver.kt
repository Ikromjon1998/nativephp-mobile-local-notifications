package com.nativephp.localnotifications

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * BroadcastReceiver that fires local notifications when the AlarmManager triggers.
 * Supports rich content: images (BigPictureStyle), big text (BigTextStyle), and subtitles.
 * After displaying the notification, dispatches a NotificationReceived event.
 */
class LocalNotificationReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "LocalNotifReceiver"

        /**
         * Build and post the notification for [id]. Shared by fresh deliveries
         * (onReceive) and Update's refresh of an already-visible notification,
         * so both paths carry the same tap intent, action buttons, styles, and
         * dismiss handling.
         *
         * [dataJson]/[actionsJson] are the pre-serialized forms carried in
         * intent extras; when null they are derived from [params].
         * [alertOnce] must be true when re-posting an already-visible
         * notification so the update does not re-alert.
         */
        fun postNotification(
            context: Context,
            id: String,
            params: NotificationParams,
            baseChannelId: String,
            effectiveChannelId: String,
            alertOnce: Boolean = false,
            dataJson: String? = null,
            actionsJson: String? = null
        ) {
            val title = params.title
            val body = params.body
            val sound = params.sound
            val soundName = params.soundName
            val subtitle = params.subtitle
            val imageUrl = params.imageUrl
            val bigText = params.bigText
            val priority = params.priority
            val silent = params.silent
            val effectiveDataJson = dataJson
                ?: params.data?.let { JSONObject(it.mapKeys { entry -> entry.key.toString() }).toString() }
            val effectiveActionsJson = actionsJson
                ?: params.actions?.let { NotificationScheduler.serializeActions(it).toString() }

            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            // Launch the app directly when the user taps the notification.
            // Using PendingIntent.getActivity() instead of getBroadcast() because
            // startActivity() from a BroadcastReceiver is restricted on Android 12+ (API 31).
            val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
                action = IntentActions.TAP
                putExtra(IntentExtras.NOTIFICATION_ID, id)
                putExtra(IntentExtras.NOTIFICATION_TITLE, title)
                putExtra(IntentExtras.NOTIFICATION_BODY, body)
                if (effectiveDataJson != null) putExtra(IntentExtras.NOTIFICATION_DATA, effectiveDataJson)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }

            val pendingIntent = if (launchIntent != null) {
                PendingIntent.getActivity(
                    context,
                    id.hashCode(),
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            } else {
                Log.e(TAG, "Could not resolve launch intent for package: ${context.packageName}")
                // Fallback: use a broadcast so the notification still works
                val fallbackIntent = Intent(context, NotificationTapReceiver::class.java).apply {
                    this.action = IntentActions.TAP
                    putExtra(IntentExtras.NOTIFICATION_ID, id)
                    putExtra(IntentExtras.NOTIFICATION_TITLE, title)
                    putExtra(IntentExtras.NOTIFICATION_BODY, body)
                    if (effectiveDataJson != null) putExtra(IntentExtras.NOTIFICATION_DATA, effectiveDataJson)
                }
                PendingIntent.getBroadcast(
                    context,
                    id.hashCode(),
                    fallbackIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }

            // Use app's small icon, fall back to Android's default icon
            val appIcon = try {
                val iconResId = context.applicationInfo.icon
                if (iconResId != 0) iconResId else android.R.drawable.ic_dialog_info
            } catch (e: Exception) {
                android.R.drawable.ic_dialog_info
            }

            val compatPriority = when (priority) {
                PriorityLevel.LOW -> NotificationCompat.PRIORITY_LOW
                PriorityLevel.DEFAULT -> NotificationCompat.PRIORITY_DEFAULT
                PriorityLevel.HIGH -> NotificationCompat.PRIORITY_HIGH
                PriorityLevel.URGENT -> NotificationCompat.PRIORITY_HIGH
                else -> NotificationCompat.PRIORITY_HIGH
            }

            val builder = NotificationCompat.Builder(context, effectiveChannelId)
                .setSmallIcon(appIcon)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .setPriority(compatPriority)
                .setContentIntent(pendingIntent)
                .setOnlyAlertOnce(alertOnce)

            if (subtitle != null) {
                builder.setSubText(subtitle)
            }

            if (silent || (!sound && soundName == null)) {
                builder.setSilent(true)
            }

            // Apply rich content styles
            val imageBitmap = if (imageUrl != null) downloadImage(imageUrl) else null

            if (imageBitmap != null) {
                // BigPictureStyle for image notifications
                val style = NotificationCompat.BigPictureStyle()
                    .bigPicture(imageBitmap)
                    .setSummaryText(bigText ?: body)
                builder.setStyle(style)
                    .setLargeIcon(imageBitmap)
            } else if (bigText != null) {
                // BigTextStyle for expanded text
                val style = NotificationCompat.BigTextStyle()
                    .bigText(bigText)
                builder.setStyle(style)
            } else if (effectiveActionsJson != null) {
                // BigTextStyle required for action buttons to appear on Samsung One UI.
                // Without an explicit expanded style, Samsung hides action buttons.
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
            }

            // Add action buttons if provided
            if (effectiveActionsJson != null) {
                Log.d(TAG, "Actions JSON for $id: $effectiveActionsJson")
                try {
                    val actions = JSONArray(effectiveActionsJson)
                    Log.d(TAG, "Parsed ${actions.length()} actions for notification $id")
                    for (i in 0 until minOf(actions.length(), LocalNotificationsFunctions.maxActions)) {
                        val action = actions.getJSONObject(i)
                        val actionId = action.getString("id")
                        val actionTitle = action.getString("title")
                        val isInput = action.optBoolean("input", false)

                        val snoozeSecs = action.optInt("snooze", 0)

                        val actionIntent = Intent(context, NotificationActionReceiver::class.java).apply {
                            this.action = IntentActions.ACTION
                            putExtra(IntentExtras.NOTIFICATION_ID, id)
                            putExtra(IntentExtras.ACTION_ID, actionId)
                            if (effectiveDataJson != null) putExtra(IntentExtras.NOTIFICATION_DATA, effectiveDataJson)
                            if (snoozeSecs > 0) {
                                putExtra(IntentExtras.SNOOZE_SECONDS, snoozeSecs)
                                putExtra(IntentExtras.TITLE, title)
                                putExtra(IntentExtras.BODY, body)
                                putExtra(IntentExtras.SOUND, sound)
                                if (soundName != null) putExtra(IntentExtras.SOUND_NAME, soundName)
                                putExtra(IntentExtras.CHANNEL_ID, baseChannelId)
                                if (subtitle != null) putExtra(IntentExtras.SUBTITLE, subtitle)
                                if (imageUrl != null) putExtra(IntentExtras.IMAGE, imageUrl)
                                if (bigText != null) putExtra(IntentExtras.BIG_TEXT, bigText)
                                putExtra(IntentExtras.ACTIONS, effectiveActionsJson)
                                if (priority != null) putExtra(IntentExtras.PRIORITY, priority)
                                if (silent) putExtra(IntentExtras.SILENT, true)
                            }
                        }

                        val actionPendingIntent = PendingIntent.getBroadcast(
                            context,
                            (id + actionId).hashCode(),
                            actionIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                        )

                        if (isInput) {
                            val remoteInput = RemoteInput.Builder(NotificationActionReceiver.REMOTE_INPUT_KEY)
                                .setLabel(actionTitle)
                                .build()
                            val notifAction = NotificationCompat.Action.Builder(0, actionTitle, actionPendingIntent)
                                .addRemoteInput(remoteInput)
                                .build()
                            builder.addAction(notifAction)
                        } else {
                            builder.addAction(0, actionTitle, actionPendingIntent)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing actions: ${e.message}")
                }
            }

            // Set deleteIntent: fires when user swipes away the notification.
            // Clears the stored tap payload so we don't dispatch a false NotificationTapped.
            // Does NOT fire on auto-cancel (tap), so the payload persists for tap detection.
            val dismissIntent = Intent(context, LocalNotificationReceiver::class.java).apply {
                action = IntentActions.DISMISS
                putExtra(IntentExtras.NOTIFICATION_ID, id)
            }
            val dismissPendingIntent = PendingIntent.getBroadcast(
                context,
                ("dismiss_$id").hashCode(),
                dismissIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.setDeleteIntent(dismissPendingIntent)

            // Store tap payload for warm-start detection.
            // On tap (auto-cancel), this persists. On dismiss (swipe), deleteIntent clears it.
            LocalNotificationsFunctions.storeTapPayload(context, id, title, body, effectiveDataJson)

            notificationManager.notify(id.hashCode(), builder.build())
        }

        /**
         * Downloads an image from a URL. Returns null on failure.
         * Only allows http:// and https:// schemes to prevent SSRF via file:// or other schemes.
         */
        private fun downloadImage(urlString: String): Bitmap? {
            return try {
                val url = URL(urlString)
                val scheme = url.protocol.lowercase()
                if (scheme != "http" && scheme != "https") {
                    Log.w(TAG, "Rejected image URL with unsupported scheme: $scheme")
                    return null
                }
                val connection = url.openConnection() as HttpURLConnection
                connection.connectTimeout = 10_000
                connection.readTimeout = 10_000
                connection.doInput = true
                connection.connect()
                val bitmap = connection.inputStream.use { BitmapFactory.decodeStream(it) }
                connection.disconnect()
                bitmap
            } catch (e: Exception) {
                Log.e(TAG, "Failed to download image: ${e.message}")
                null
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        // Handle notification dismiss (user swiped away): clear stored tap payload
        if (intent.action == IntentActions.DISMISS) {
            val dismissId = intent.getStringExtra(IntentExtras.NOTIFICATION_ID) ?: return
            LocalNotificationsFunctions.clearTapPayload(context, dismissId)
            return
        }

        val id = intent.getStringExtra(IntentExtras.NOTIFICATION_ID) ?: return
        val title = intent.getStringExtra(IntentExtras.TITLE) ?: return
        val body = intent.getStringExtra(IntentExtras.BODY) ?: return

        // Extend the BroadcastReceiver lifetime so image downloads
        // and rescheduling can complete without the system killing us.
        val pendingResult = goAsync()
        try {
            val sound = intent.getBooleanExtra(IntentExtras.SOUND, true)
            val soundName = intent.getStringExtra(IntentExtras.SOUND_NAME)
            val baseChannelId = intent.getStringExtra(IntentExtras.CHANNEL_ID) ?: Defaults.CHANNEL_ID
            val dataJson = intent.getStringExtra(IntentExtras.DATA)
            val subtitle = intent.getStringExtra(IntentExtras.SUBTITLE)
            val imageUrl = intent.getStringExtra(IntentExtras.IMAGE)
            val bigText = intent.getStringExtra(IntentExtras.BIG_TEXT)
            val actionsJson = intent.getStringExtra(IntentExtras.ACTIONS)
            val priority = intent.getStringExtra(IntentExtras.PRIORITY)
            val silent = intent.getBooleanExtra(IntentExtras.SILENT, false)

            Log.d(TAG, "Notification received: $id - $title, actionsJson=${actionsJson != null} (${actionsJson?.length ?: 0} chars)")

            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            // Resolve the effective channel: priority and sound each require separate channels
            val channelId = when {
                priority != null && soundName != null ->
                    ensurePrioritySoundChannel(context, notificationManager, baseChannelId, priority, soundName)
                priority != null ->
                    ensurePriorityChannel(context, notificationManager, baseChannelId, priority)
                soundName != null ->
                    ensureSoundChannel(context, notificationManager, baseChannelId, soundName)
                else -> baseChannelId
            }

            // data/actions stay in their serialized intent-extra form; params
            // carries the scalar fields for the shared builder.
            val params = NotificationParams(
                id = id,
                title = title,
                body = body,
                sound = sound,
                soundName = soundName,
                badge = null,
                data = null,
                subtitle = subtitle,
                imageUrl = imageUrl,
                bigText = bigText,
                actions = null,
                priority = priority,
                silent = silent,
            )

            postNotification(
                context, id, params, baseChannelId, channelId,
                alertOnce = false, dataJson = dataJson, actionsJson = actionsJson
            )

            // Dispatch NotificationReceived event if the app is active
            val activity = LocalNotificationsFunctions.ActivityHolder.get()
            if (activity != null) {
                val payload = JSONObject().apply {
                    put("id", PublicId.of(id))
                    put("title", title)
                    put("body", body)
                    if (dataJson != null) {
                        try {
                            put("data", JSONObject(dataJson))
                        } catch (e: org.json.JSONException) {
                            Log.e(TAG, "Invalid notification data JSON for $id: ${e.message}")
                        }
                    }
                }
                LocalNotificationsFunctions.dispatchEvent(
                    activity,
                    Events.NOTIFICATION_RECEIVED,
                    payload.toString()
                )
            } else {
                Log.d(TAG, "No active activity, skipping NotificationReceived event dispatch")
            }

            val repeatMs = intent.getLongExtra(IntentExtras.REPEAT_MS, 0L)
            val repeatType = intent.getStringExtra(IntentExtras.REPEAT_TYPE)
            val remainingCount = if (intent.hasExtra(IntentExtras.REMAINING_COUNT)) intent.getIntExtra(IntentExtras.REMAINING_COUNT, 0) else -1
            if (repeatMs == 0L || remainingCount == 1) {
                // Clean up: non-repeating or last repetition reached
                if (remainingCount == 1) Log.d(TAG, "Repeat count exhausted for: $id")
                synchronized(PrefsKeys.lock) {
                    val prefs = context.getSharedPreferences(LocalNotificationsFunctions.PREFS_NAME, Context.MODE_PRIVATE)
                    val ids = prefs.getStringSet(PrefsKeys.NOTIFICATION_IDS, mutableSetOf())?.toMutableSet() ?: mutableSetOf()
                    ids.remove(id)
                    prefs.edit()
                        .putStringSet(PrefsKeys.NOTIFICATION_IDS, ids)
                        .remove(PrefsKeys.notificationInfo(id))
                        .apply()
                }
            } else {
                // Self-reschedule the next occurrence for repeating notifications.
                // This replaces setRepeating() which is unreliable on modern Android.
                val nextCount = if (remainingCount > 1) remainingCount - 1 else -1
                rescheduleNext(context, id, title, body, sound, soundName, baseChannelId, repeatMs, repeatType, dataJson, subtitle, imageUrl, bigText, actionsJson, nextCount, priority, silent)
            }
        } finally {
            pendingResult.finish()
        }
    }

    /**
     * Reschedule the next occurrence of a repeating notification using setExactAndAllowWhileIdle.
     * The next occurrence is counted from the time this one was scheduled for, not from when
     * it was delivered, so a late (inexact) delivery does not shift the rest of the schedule.
     * For monthly/yearly repeats, uses Calendar-based calculation to handle variable month
     * lengths and leap years.
     */
    private fun rescheduleNext(
        context: Context,
        id: String,
        title: String,
        body: String,
        sound: Boolean,
        soundName: String?,
        channelId: String,
        repeatMs: Long,
        repeatType: String?,
        dataJson: String?,
        subtitle: String?,
        imageUrl: String?,
        bigText: String?,
        actionsJson: String?,
        remainingCount: Int = -1,
        priority: String? = null,
        silent: Boolean = false
    ) {
        val nextTriggerMs = NotificationScheduler.nextRepeatTrigger(
            repeatType, repeatMs, storedTriggerTimeMs(context, id), System.currentTimeMillis()
        )

        val rescheduleIntent = Intent(context, LocalNotificationReceiver::class.java).apply {
            action = IntentActions.NOTIFY
            putExtra(IntentExtras.NOTIFICATION_ID, id)
            putExtra(IntentExtras.TITLE, title)
            putExtra(IntentExtras.BODY, body)
            putExtra(IntentExtras.SOUND, sound)
            if (soundName != null) putExtra(IntentExtras.SOUND_NAME, soundName)
            putExtra(IntentExtras.CHANNEL_ID, channelId)
            putExtra(IntentExtras.REPEAT_MS, repeatMs)
            if (repeatType != null) putExtra(IntentExtras.REPEAT_TYPE, repeatType)
            if (remainingCount > 0) putExtra(IntentExtras.REMAINING_COUNT, remainingCount)
            if (dataJson != null) putExtra(IntentExtras.DATA, dataJson)
            if (subtitle != null) putExtra(IntentExtras.SUBTITLE, subtitle)
            if (imageUrl != null) putExtra(IntentExtras.IMAGE, imageUrl)
            if (bigText != null) putExtra(IntentExtras.BIG_TEXT, bigText)
            if (actionsJson != null) putExtra(IntentExtras.ACTIONS, actionsJson)
            if (priority != null) putExtra(IntentExtras.PRIORITY, priority)
            if (silent) putExtra(IntentExtras.SILENT, true)
        }

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            id.hashCode(),
            rescheduleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        try {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextTriggerMs, pendingIntent)
        } catch (e: SecurityException) {
            Log.w(TAG, "setExactAndAllowWhileIdle() denied for reschedule, falling back: ${e.message}")
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextTriggerMs, pendingIntent)
        }

        // Update the stored trigger time and remaining count for boot restoration and getPending()
        synchronized(PrefsKeys.lock) {
            val prefs = context.getSharedPreferences(LocalNotificationsFunctions.PREFS_NAME, Context.MODE_PRIVATE)
            val infoJson = prefs.getString(PrefsKeys.notificationInfo(id), null)
            if (infoJson != null) {
                val info = JSONObject(infoJson)
                info.put("triggerTimeMs", nextTriggerMs)
                if (remainingCount > 0) {
                    info.put("remainingCount", remainingCount)
                } else {
                    info.remove("remainingCount")
                }
                prefs.edit().putString(PrefsKeys.notificationInfo(id), info.toString()).apply()
            }
        }

        Log.d(TAG, "Rescheduled repeating notification: $id, next at $nextTriggerMs")
    }

    /**
     * The trigger time stored for [id], which is the time the occurrence that has
     * just fired was scheduled for. Null if nothing usable is stored.
     */
    private fun storedTriggerTimeMs(context: Context, id: String): Long? {
        val infoJson = synchronized(PrefsKeys.lock) {
            context.getSharedPreferences(LocalNotificationsFunctions.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PrefsKeys.notificationInfo(id), null)
        } ?: return null

        return try {
            JSONObject(infoJson).optLong("triggerTimeMs", 0L).takeIf { it > 0L }
        } catch (e: org.json.JSONException) {
            Log.w(TAG, "Unreadable stored info for $id, scheduling from now: ${e.message}")
            null
        }
    }

    /**
     * Create (or re-use) a notification channel with a custom sound.
     * Android O+ requires sound to be set on the channel, not the notification builder.
     * Channel ID format: {baseChannelId}_sound_{name} (extension stripped).
     */
    private fun ensureSoundChannel(
        context: Context,
        manager: NotificationManager,
        baseChannelId: String,
        soundName: String
    ): String {
        val name = soundName.substringBeforeLast(".")
        val soundChannelId = "${baseChannelId}_sound_$name"

        // Return early if channel already exists (channels are immutable once created)
        if (manager.getNotificationChannel(soundChannelId) != null) {
            return soundChannelId
        }

        val resId = context.resources.getIdentifier(name, "raw", context.packageName)
        if (resId == 0) {
            Log.w(TAG, "Custom sound resource not found: $name (res/raw/$name). Falling back to default channel.")
            return baseChannelId
        }

        val soundUri = Uri.parse("android.resource://${context.packageName}/raw/$name")
        val audioAttributes = AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .build()

        val channel = NotificationChannel(
            soundChannelId,
            "Notifications ($name)",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Notifications with custom sound: $name"
            setSound(soundUri, audioAttributes)
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)

        return soundChannelId
    }

    /**
     * Create (or re-use) a notification channel with a specific priority/importance level.
     * Channel ID format: {baseChannelId}_priority_{level}.
     */
    private fun ensurePriorityChannel(
        context: Context,
        manager: NotificationManager,
        baseChannelId: String,
        priority: String
    ): String {
        val priorityChannelId = "${baseChannelId}_priority_$priority"
        if (manager.getNotificationChannel(priorityChannelId) != null) {
            return priorityChannelId
        }

        val importance = priorityToImportance(priority)

        val channel = NotificationChannel(priorityChannelId, "Notifications ($priority)", importance).apply {
            description = "Notifications with $priority priority"
            if (priority == PriorityLevel.LOW) {
                setSound(null, null)
                enableVibration(false)
            } else {
                enableVibration(true)
            }
        }
        manager.createNotificationChannel(channel)
        return priorityChannelId
    }

    /**
     * Create (or re-use) a notification channel with both a specific priority and custom sound.
     * Channel ID format: {baseChannelId}_priority_{level}_sound_{name}.
     */
    private fun ensurePrioritySoundChannel(
        context: Context,
        manager: NotificationManager,
        baseChannelId: String,
        priority: String,
        soundName: String
    ): String {
        val name = soundName.substringBeforeLast(".")
        val channelId = "${baseChannelId}_priority_${priority}_sound_$name"
        if (manager.getNotificationChannel(channelId) != null) {
            return channelId
        }

        val resId = context.resources.getIdentifier(name, "raw", context.packageName)
        if (resId == 0) {
            Log.w(TAG, "Custom sound resource not found: $name. Falling back to priority-only channel.")
            return ensurePriorityChannel(context, manager, baseChannelId, priority)
        }

        val importance = priorityToImportance(priority)
        val soundUri = Uri.parse("android.resource://${context.packageName}/raw/$name")
        val audioAttributes = AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .build()

        val channel = NotificationChannel(channelId, "Notifications ($priority, $name)", importance).apply {
            description = "Notifications with $priority priority and custom sound: $name"
            setSound(soundUri, audioAttributes)
            enableVibration(priority != PriorityLevel.LOW)
        }
        manager.createNotificationChannel(channel)
        return channelId
    }

    private fun priorityToImportance(priority: String): Int {
        return when (priority) {
            PriorityLevel.LOW -> NotificationManager.IMPORTANCE_LOW
            PriorityLevel.DEFAULT -> NotificationManager.IMPORTANCE_DEFAULT
            PriorityLevel.HIGH -> NotificationManager.IMPORTANCE_HIGH
            PriorityLevel.URGENT -> NotificationManager.IMPORTANCE_HIGH
            else -> NotificationManager.IMPORTANCE_DEFAULT
        }
    }
}
