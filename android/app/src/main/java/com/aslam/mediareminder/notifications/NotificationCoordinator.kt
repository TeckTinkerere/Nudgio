package com.aslam.mediareminder.notifications

import android.Manifest
import android.app.Notification
import android.app.KeyguardManager
import android.os.PowerManager
import android.app.NotificationChannel
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.aslam.mediareminder.R
import com.aslam.mediareminder.alarm.AlarmActionReceiver
import com.aslam.mediareminder.alarm.AlarmActivity
import com.aslam.mediareminder.alarm.AlarmIds
import com.aslam.mediareminder.alarm.DevicePresentationState
import com.aslam.mediareminder.alarm.FullScreenIntentAccess
import com.aslam.mediareminder.alarm.NotificationDeliveryPolicy
import com.aslam.mediareminder.diagnostics.NativeLogger

/**
 * MR-06 "Notification construction" / "Notification channels".
 *
 * Posts the actionable due-alarm notification — title, due time/media name,
 * Play/Snooze/Dismiss — for every presentation path
 * [com.aslam.mediareminder.alarm.DevicePresentationState] can produce. The
 * notification itself is the same shape whether or not a full-screen intent
 * is attached; [AlarmActivity] (the locked/non-interactive takeover surface)
 * and continuous ringing are additive on top of it, not a replacement for it
 * — the notification is always there so Play/Snooze/Dismiss remain reachable
 * even if the activity is dismissed or never shown.
 *
 * "Channels are versioned because Android channel importance and sound
 * become user-controlled after creation." [CHANNEL_ALARM]/[CHANNEL_REMINDER]
 * carry a `_v1` suffix for exactly that reason — a future default change
 * ships as `_v2` and a migration prompt, never a mutation of the existing
 * channel object.
 */
class NotificationCoordinator(private val context: Context) {

    private val manager = NotificationManagerCompat.from(context)

    fun canAlert(useAlarmChannel: Boolean): Boolean {
        ensureChannels()
        val system = context.getSystemService(NotificationManager::class.java) ?: return false
        val channel = system.getNotificationChannel(if (useAlarmChannel) CHANNEL_ALARM else CHANNEL_REMINDER)
        val groupBlocked = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            channel?.group?.let { system.getNotificationChannelGroup(it)?.isBlocked } == true
        } else false
        return NotificationDeliveryPolicy.canAlert(manager.areNotificationsEnabled(), channel?.importance, groupBlocked)
    }

    fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val systemManager = context.getSystemService(NotificationManager::class.java) ?: return

        // CATEGORY_ALARM channel (Standard/Persistent — MR-06).
        //
        // The sound is set explicitly, with USAGE_ALARM attributes. A channel
        // created without `setSound` falls back to the default *notification*
        // tone on the *notification* stream — which the OS silences whenever
        // the phone is on vibrate/silent. That made a Standard reminder
        // arrive completely inaudibly on a silenced phone, which is the one
        // situation an alarm exists for. USAGE_ALARM routes it to the alarm
        // stream instead, the same stream the system clock app uses, so it
        // plays when notifications would not.
        //
        // This is the *fallback* only (DL-121). `AlarmRingingService` is the
        // sound of an alarm; when this channel sounded as well, two alarm
        // tones played at once and Silence could stop only the service's. A
        // foreground service started from a background broadcast can still be
        // refused (see `AlarmRingingService.ring`), and then this channel is
        // all that is left, so it must be able to ring on its own.
        val alarmToneUri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        systemManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ALARM_FALLBACK, "Reminders (backup alarm sound)", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Used when the alarm cannot ring by itself, and for previews"
                enableVibration(true)
                setBypassDnd(false)
                setSound(
                    alarmToneUri,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
            },
        )
        // The channel every ringing alarm uses. No sound or vibration of its
        // own: `AlarmRingingService` provides both and Silence stops both.
        if (systemManager.getNotificationChannel(CHANNEL_ALARM) == null) {
            // Someone who switched the previous alarm channel off must not
            // have it come back on under a new id.
            val previouslyBlocked = systemManager.getNotificationChannel(CHANNEL_ALARM_FALLBACK)?.importance ==
                NotificationManager.IMPORTANCE_NONE
            val importance = if (previouslyBlocked) NotificationManager.IMPORTANCE_NONE else NotificationManager.IMPORTANCE_HIGH
            systemManager.createNotificationChannel(
                NotificationChannel(CHANNEL_ALARM, "Reminders (alarm)", importance).apply {
                    description = "Standard and Persistent reminders"
                    enableVibration(false)
                    setBypassDnd(false)
                    setSound(null, null)
                },
            )
        }
        // CATEGORY_REMINDER channel (Gentle — MR-06).
        systemManager.createNotificationChannel(
            NotificationChannel(CHANNEL_REMINDER, "Reminders (gentle)", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Gentle reminders"
            },
        )
    }

    /**
     * Builds (without posting) the due-alarm notification. Split from
     * [postDueNotification] so [com.aslam.mediareminder.alarm.AlarmRingingService]
     * can pass the identical [Notification] object to `startForeground()` —
     * the foreground-service notification and the shade notification must be
     * the same content, not two builders that could silently drift apart.
     *
     * `notificationId` is derived from a stable hash of the session id
     * (MR-06: "Notification IDs are derived from stable session hashes with
     * collision tests" — the collision-test half belongs in an
     * instrumentation test once a real device is available, see
     * docs/decision-log.md).
     *
     * @param useFullScreenIntent MR-06 rule 1: attach a full-screen intent
     *   to [AlarmActivity] — see [com.aslam.mediareminder.alarm.DevicePresentationState].
     *   Never combined with `ongoing = false`; a full-screen-eligible
     *   session is by construction one [AlarmRingingService] is about to
     *   ring for.
     */
    fun buildDueNotification(
        sessionId: String,
        reminderLabel: String,
        mediaTitle: String,
        nonce: String,
        useAlarmChannel: Boolean,
        ongoing: Boolean,
        useFullScreenIntent: Boolean,
        /** Null (DL-118) leaves the notification with only Snooze and Dismiss: nothing to open. */
        playLabel: String? = context.getString(R.string.alarm_accept),
        /** The ringing service could not start, so the notification has to make the sound. */
        soundFallback: Boolean = false,
    ): Notification {
        // Bug fix: this is the real due-alarm path (AlarmDispatchReceiver,
        // AlarmRingingService), but unlike postGenericDueNotification/
        // postTestNotification it never called ensureChannels() itself. On a
        // fresh install where the user has never run Test reminder and the
        // device has never gone through a locked-boot direct-boot cycle,
        // CHANNEL_ALARM/CHANNEL_REMINDER would not exist yet — and
        // NotificationManager silently drops a notification posted against a
        // nonexistent channel on API 26+ (no exception, nothing shown). Idempotent:
        // createNotificationChannel() is a no-op once the channel exists.
        ensureChannels()
        val channelId = when {
            !useAlarmChannel -> CHANNEL_REMINDER
            soundFallback -> CHANNEL_ALARM_FALLBACK
            else -> CHANNEL_ALARM
        }
        val category = if (useAlarmChannel) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_REMINDER

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(reminderLabel)
            .setContentText(mediaTitle)
            // A personal message can run to a few lines; collapsed it still
            // shows the first line, expanded it shows all of it.
            .setStyle(NotificationCompat.BigTextStyle().bigText(mediaTitle))
            .setCategory(category)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            // MR-06 "A content intent opens the due item... without
            // resolving it" — tapping the body brings the alarm UI forward,
            // it is not itself a Play/Snooze/Dismiss action.
            .setContentIntent(alarmActivityIntent(sessionId))
            .apply { if (playLabel != null) addAction(playAction(sessionId, nonce, playLabel)) }
            .addAction(actionFor(context.getString(R.string.alarm_snooze), AlarmIds.ACTION_SNOOZE, sessionId, nonce, notificationIdFor(sessionId)))
            .addAction(actionFor(context.getString(R.string.alarm_dismiss), AlarmIds.ACTION_DISMISS, sessionId, nonce, notificationIdFor(sessionId)))

        if (useFullScreenIntent) {
            builder.setFullScreenIntent(alarmActivityIntent(sessionId), true)
        }
        return builder.build()
    }

    fun postDueNotification(
        sessionId: String,
        occurrenceId: String,
        reminderLabel: String,
        mediaTitle: String,
        nonce: String,
        useAlarmChannel: Boolean,
        ongoing: Boolean,
        useFullScreenIntent: Boolean = false,
        playLabel: String? = context.getString(R.string.alarm_accept),
        soundFallback: Boolean = false,
    ) {
        postNotification(
            notificationIdFor(sessionId),
            buildDueNotification(sessionId, reminderLabel, mediaTitle, nonce, useAlarmChannel, ongoing, useFullScreenIntent, playLabel, soundFallback),
        )
    }

    private fun alarmActivityIntent(sessionId: String): PendingIntent {
        val intent = Intent(context, AlarmActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AlarmIds.EXTRA_SESSION_ID, sessionId)
        }
        return PendingIntent.getActivity(
            context,
            notificationIdFor(sessionId),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Ids still in the shade, whose buttons the user can still press. Empty if the system will not say. */
    fun activeNotificationIds(): Set<Int> = runCatching {
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.map { it.id }?.toSet()
    }.getOrNull().orEmpty()

    fun cancel(sessionId: String) {
        manager.cancel(notificationIdFor(sessionId))
    }

    /**
     * Single guarded posting path (KNOWN_ISSUES.md "MissingPermission" x3):
     * on API 33+, `POST_NOTIFICATIONS` can be revoked at any time even after
     * being granted at launch (Settings > App info > Notifications > Off),
     * and `NotificationManagerCompat.notify()` would otherwise throw
     * `SecurityException` for the runtime-permission case. A silently
     * dropped notification is an acceptable degradation for an app whose
     * alarm activity/ringing service are independent of this call; a crash
     * is not.
     */
    private fun postNotification(id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            NativeLogger.warn("NotificationCoordinator.postNotification.blocked", mapOf("notificationId" to id))
            return
        }
        manager.notify(id, notification)
    }

    /**
     * ADR-017 / MR-06 "Reboot and direct boot": "the app can reschedule a
     * generic due alert" before first unlock. Deliberately hardcoded,
     * generic English copy with no reminder label or media title — Room
     * (and therefore any real content or localization lookup keyed off it)
     * is unreadable at this point, and MR-06 explicitly forbids putting
     * sensitive content in the direct-boot envelope this notification is
     * triggered from. Once `BOOT_COMPLETED` fires and Room reconciliation
     * runs, the normal, real notification path takes over and this one is
     * cancelled ([cancelGenericDueNotification]).
     */
    fun postGenericDueNotification() {
        ensureChannels()
        val notification = NotificationCompat.Builder(context, CHANNEL_ALARM_FALLBACK)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Reminder due")
            .setContentText("Unlock your device to see details.")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        postNotification(GENERIC_DIRECT_BOOT_NOTIFICATION_ID, notification)
    }

    fun cancelGenericDueNotification() {
        manager.cancel(GENERIC_DIRECT_BOOT_NOTIFICATION_ID)
    }

    /**
     * MR-03 "Test reminder": lets the user verify notifications actually
     * appear (and, indirectly, exercise the adaptive-presentation/capability
     * path) without a real reminder. Scope note (docs/decision-log.md): this
     * is a simple auto-cancel notification with no Play/Snooze/Dismiss
     * actions — those actions resolve against a real
     * [com.aslam.mediareminder.data.db.entity.ActiveAlarmSessionEntity] row,
     * which itself requires a real, FK-referenced `occurrences` row, and a
     * test reminder deliberately never writes real occurrence history
     * (MR-09/MR-03: it is explicitly outside "skip completed"/retention
     * semantics). Building fake session/occurrence rows just to hang three
     * buttons off a test notification was judged not worth the schema
     * contortion for what MR-03 frames as a capability smoke test.
     */
    /**
     * Settings "Preview alarm styles" (MR-03 "Test reminder", extended to be
     * profile-aware rather than a single fixed notification). `title`/`body`
     * are already-localized strings JS built from the profile the user
     * tapped — native never owns this copy. `fullScreenWhenLocked` mirrors
     * that profile's real field: when true, this attaches the same
     * `setFullScreenIntent` a real Standard/Persistent alarm would, targeting
     * [AlarmActivity] in its no-session preview mode (see that class'
     * `EXTRA_PREVIEW_*` handling) so the user sees the actual takeover
     * surface, not just a description of it.
     */
    fun postTestNotification(title: String, body: String, fullScreenWhenLocked: Boolean) {
        ensureChannels()
        if (!canAlert(fullScreenWhenLocked)) return
        val channelId = if (fullScreenWhenLocked) CHANNEL_ALARM_FALLBACK else CHANNEL_REMINDER
        val category = if (fullScreenWhenLocked) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_REMINDER
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setCategory(category)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(previewAlarmActivityIntent(title, body))
        val locked = runCatching {
            val keyguard = context.getSystemService(KeyguardManager::class.java)
            val power = context.getSystemService(PowerManager::class.java)
            keyguard != null && power != null && (keyguard.isKeyguardLocked || !power.isInteractive)
        }.getOrDefault(false)
        val presentation = DevicePresentationState.classify(
            locked, fullScreenWhenLocked, canAlert(fullScreenWhenLocked), FullScreenIntentAccess.isAvailable(context),
        )
        if (presentation.useFullScreenIntent) {
            builder.setFullScreenIntent(previewAlarmActivityIntent(title, body), true)
        }
        postNotification(TEST_NOTIFICATION_ID, builder.build())
    }

    private fun previewAlarmActivityIntent(title: String, body: String): PendingIntent {
        val intent = Intent(context, AlarmActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AlarmIds.EXTRA_PREVIEW_TITLE, title)
            putExtra(AlarmIds.EXTRA_PREVIEW_BODY, body)
        }
        return PendingIntent.getActivity(
            context,
            TEST_NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * Play opens the reminder, so unlike Snooze/Dismiss it is an *activity*
     * `PendingIntent` ([com.aslam.mediareminder.alarm.AlarmOpenActivity]):
     * a broadcast receiver may not start UI from a notification action on
     * Android 12+ (DL-080).
     */
    private fun playAction(sessionId: String, nonce: String, label: String): NotificationCompat.Action {
        val intent = Intent(context, com.aslam.mediareminder.alarm.AlarmOpenActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
            putExtra(AlarmIds.EXTRA_SESSION_ID, sessionId)
            putExtra(AlarmIds.EXTRA_NONCE, nonce)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationIdFor(sessionId) + AlarmIds.ACTION_PLAY.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Action.Builder(0, label, pendingIntent).build()
    }

    private fun actionFor(
        label: String,
        action: String,
        sessionId: String,
        nonce: String,
        requestCode: Int,
    ): NotificationCompat.Action {
        val intent = Intent(context, AlarmActionReceiver::class.java).apply {
            this.action = action
            putExtra(AlarmIds.EXTRA_SESSION_ID, sessionId)
            putExtra(AlarmIds.EXTRA_NONCE, nonce)
        }
        // Request code must be distinct per (session, action) pair or the
        // three actions' PendingIntents collide and Android silently reuses
        // one Intent's extras for all three buttons.
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode + action.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Action.Builder(0, label, pendingIntent).build()
    }

    /**
     * Stable, bounded 31-bit notification ID derived from the session id
     * (MR-06: "Notification IDs are derived from stable session hashes").
     * Public: [AlarmDispatchReceiver] needs the same ID to persist it on
     * [com.aslam.mediareminder.data.db.entity.ActiveAlarmSessionEntity]
     * before this class is ever asked to post anything.
     */
    fun notificationIdFor(sessionId: String): Int = sessionId.hashCode() and 0x7fffffff

    companion object {
        // A NotificationChannel's sound is immutable after creation, so a
        // changed default needs a new id. `_v3` is silent (DL-121): the
        // ringing service makes the sound. `_v2` sounds on the alarm stream
        // and stays as the fallback for when that service cannot start.
        const val CHANNEL_ALARM = "reminders_alarm_v3"
        const val CHANNEL_ALARM_FALLBACK = "reminders_alarm_v2"
        const val CHANNEL_REMINDER = "reminders_gentle_v1"

        /** A single, well-known ID — at most one generic direct-boot notification exists at a time. */
        private const val GENERIC_DIRECT_BOOT_NOTIFICATION_ID = 0x4452_424F // "DRBO"

        /** A single, well-known ID — MR-03's Test reminder is bounded and non-repeating, never more than one outstanding. */
        private const val TEST_NOTIFICATION_ID = 0x54455354 // "TEST"
    }
}
