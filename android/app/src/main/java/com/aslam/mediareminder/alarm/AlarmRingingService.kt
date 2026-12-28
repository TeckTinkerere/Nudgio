package com.aslam.mediareminder.alarm

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.aslam.mediareminder.data.PreferencesRepository
import com.aslam.mediareminder.R
import com.aslam.mediareminder.data.db.MediaReminderDatabase
import com.aslam.mediareminder.data.db.entity.ActiveAlarmSessionEntity
import com.aslam.mediareminder.data.db.entity.OccurrenceEntity
import com.aslam.mediareminder.data.db.entity.ReminderEntity
import com.aslam.mediareminder.data.db.entity.ReminderProfileEntity
import com.aslam.mediareminder.diagnostics.NativeLogger
import com.aslam.mediareminder.notifications.NotificationCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.UUID

/**
 * MR-06 "Ringing service". A native foreground service, `mediaPlayback` type,
 * started only for a claimed session whose reminder profile wants continuous
 * sound/vibration (Standard/Persistent — [ReminderProfileEntity.fullScreenWhenLocked];
 * Gentle never starts this service, matching "CATEGORY_ALARM for Standard/
 * Persistent... CATEGORY_REMINDER for Gentle").
 *
 * "Multiple simultaneous reminders" (docs/decision-log.md): this service is
 * a singleton per process but rings **one session at a time**. A second due
 * session while one is already ringing is queued ([queue]) rather than
 * played concurrently — two overlapping alarm tones and two stacked
 * full-screen activities would be exactly the "aggressive interruption" the
 * presentation request explicitly asked to avoid. The queued session still
 * gets its own real notification (posted by [AlarmDispatchReceiver] before
 * this service is ever started for it), so it is visible and actionable
 * (Play/Snooze/Dismiss straight from the shade) even while not yet ringing;
 * it is promoted — sound, vibration, and [AlarmActivity] advance to it in
 * place — the moment the current session resolves or times out.
 */
class AlarmRingingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val database by lazy { MediaReminderDatabase.getInstance(applicationContext) }
    private val notificationCoordinator by lazy { NotificationCoordinator(applicationContext) }
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val powerManager by lazy { getSystemService(Context.POWER_SERVICE) as PowerManager }

    private var currentSessionId: String? = null
    private val queue = ArrayDeque<String>()
    private val silencedSessions = mutableSetOf<String>()

    private var tonePlayback: AlarmToneFallback<Uri>? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var timeoutJob: Job? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        // MR-06 "obtain audio focus... and respond to focus loss." Only a
        // true, permanent LOSS stops the tone — transient losses (a passing
        // system sound) are deliberately ignored: `USAGE_ALARM` exists
        // specifically to interrupt, not duck.
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            stopTone()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            AlarmIds.ACTION_RING -> {
                val sessionId = intent.getStringExtra(AlarmIds.EXTRA_SESSION_ID)
                if (sessionId != null) enqueueOrPromote(sessionId) else stopIfNothingRinging()
            }
            AlarmIds.ACTION_SILENCE -> silence(intent.getStringExtra(AlarmIds.EXTRA_SESSION_ID))
            AlarmIds.ACTION_STOP_SESSION -> {
                val sessionId = intent.getStringExtra(AlarmIds.EXTRA_SESSION_ID)
                if (sessionId != null) stopSession(sessionId)
            }
            // Null action/intent: the system recreated this service after
            // killing it (START_STICKY). MR-06: "recover its session after
            // service recreation from Room, or stop if no valid session
            // exists."
            else -> serviceScope.launch { recoverAfterRecreation() }
        }
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        running = true
    }

    override fun onDestroy() {
        running = false
        currentSessionId = null
        silencedSessions.clear()
        timeoutJob?.cancel()
        stopTone()
        stopVibration()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    // --- Queue management ------------------------------------------------------

    private fun enqueueOrPromote(sessionId: String) {
        when {
            currentSessionId == sessionId -> Unit // already ringing this one
            currentSessionId == null -> promote(sessionId)
            !queue.contains(sessionId) -> queue.addLast(sessionId)
        }
    }

    private fun promote(sessionId: String) {
        currentSessionId = sessionId
        serviceScope.launch {
            val session = database.activeAlarmSessionDao().getById(sessionId)
            if (session == null || session.state != ActiveAlarmSessionEntity.STATE_ALERTING) {
                // Resolved already (e.g. an in-app tap raced this promotion)
                // — nothing to ring for, move straight to the next one.
                NativeLogger.debug("alarmRinging.promoteAlreadyResolved", mapOf("sessionId" to sessionId))
                stopCurrentAndAdvance()
                return@launch
            }
            val reminder = database.reminderDao().getById(session.reminderId)
            val profile = reminder?.let { database.reminderProfileDao().getById(it.profileId) }

            if (currentSessionId != sessionId) return@launch
            if (profile?.fullScreenWhenLocked != true || !notificationCoordinator.canAlert(true)) {
                val now = System.currentTimeMillis()
                database.activeAlarmSessionDao().resolve(sessionId, now)
                database.occurrenceDao().resolve(session.occurrenceId, OccurrenceEntity.STATE_FAILED_SAFE,
                    action = "notifications_blocked", resolvedAt = now)
                notificationCoordinator.cancel(sessionId)
                if (currentSessionId == sessionId) stopCurrentAndAdvance()
                return@launch
            }

            // Re-check after the suspend points above: `stopSession`/
            // `stopIfNothingRinging` run synchronously on the same
            // Dispatchers.Main scope and may have already resolved this
            // session (and possibly called `stopSelf()`) while this
            // coroutine was suspended on the Room reads. Calling
            // `startForeground()` after that would resurrect a service
            // already mid-teardown — `stopCurrentAndAdvance()` already ran
            // whatever cleanup applies, so this is a plain bail-out, not
            // another advance.
            if (currentSessionId != sessionId) {
                NativeLogger.debug("alarmRinging.promoteRacedStop", mapOf("sessionId" to sessionId))
                return@launch
            }

            val notification = notificationCoordinator.buildDueNotification(
                sessionId = sessionId,
                reminderLabel = reminder?.label ?: "Reminder",
                mediaTitle = reminder?.let { AlarmNotificationText.resolveBody(database, it) } ?: "",
                nonce = session.actionNonce,
                useAlarmChannel = true,
                ongoing = true,
                useFullScreenIntent = false,
                playLabel = AlarmNotificationText.acceptLabel(this@AlarmRingingService, database, reminder),
            )
            runCatching {
                ServiceCompat.startForeground(
                    this@AlarmRingingService,
                    notificationCoordinator.notificationIdFor(sessionId),
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            }.onFailure { error ->
                NativeLogger.error("alarmRinging.startForegroundFailed", mapOf("sessionId" to sessionId), cause = error)
                // Posted before the service stops, which cancels this scope.
                repostNotification(sessionId, soundFallback = true)
                if (currentSessionId == sessionId) stopCurrentAndAdvance()
                return@launch
            }

            val customRingtoneUri = runCatching {
                PreferencesRepository(applicationContext).readSnapshot().alarmRingtoneUri
            }.getOrNull()

            // A terminal action may arrive while DataStore is suspended.
            if (currentSessionId != sessionId) return@launch
            if (!notificationCoordinator.canAlert(true)) {
                val now = System.currentTimeMillis()
                database.activeAlarmSessionDao().resolve(sessionId, now)
                database.occurrenceDao().resolve(session.occurrenceId, OccurrenceEntity.STATE_FAILED_SAFE,
                    action = "notifications_blocked", resolvedAt = now)
                notificationCoordinator.cancel(sessionId)
                if (currentSessionId == sessionId) stopCurrentAndAdvance()
                return@launch
            }

            val timeoutSeconds = (profile?.timeoutSeconds ?: DEFAULT_TIMEOUT_SECONDS).coerceIn(1, MAX_LIFETIME_SECONDS)
            acquireWakeLock(timeoutSeconds)
            if (sessionId !in silencedSessions) startRinging(customRingtoneUri)
            scheduleTimeout(session, reminder, profile, timeoutSeconds)
            advanceForegroundActivityIfShowing(sessionId)
            NativeLogger.debug("alarmRinging.promoted", mapOf("sessionId" to sessionId, "timeoutSeconds" to timeoutSeconds))
        }
    }

    /**
     * MR-06 rule 3: "Never launch AlarmActivity directly" when unlocked/
     * interactive. This only re-invokes it for a *promoted queued* session
     * when [AlarmActivity.isForeground] is already true — i.e. the activity
     * is already the foreground UI for the previous session, so updating it
     * in place is not a new, uninvited takeover; it is the same screen
     * advancing. If it is not currently foreground, this is a no-op and the
     * promoted session's own notification (with its own full-screen intent,
     * if [DevicePresentationState] granted one for *that* dispatch) is the
     * only way it can surface — exactly the system-mediated path rule 1
     * describes, never a direct call from here.
     */
    private fun advanceForegroundActivityIfShowing(sessionId: String) {
        if (!AlarmActivity.isForeground) return
        val intent = Intent(this, AlarmActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AlarmIds.EXTRA_SESSION_ID, sessionId)
        }
        startActivity(intent)
    }

    private fun stopCurrentAndAdvance() {
        timeoutJob?.cancel()
        stopTone()
        stopVibration()
        releaseWakeLock()
        currentSessionId?.let { silencedSessions.remove(it) }
        currentSessionId = null
        val next = queue.removeFirstOrNull()
        if (next != null) {
            promote(next)
        } else {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopIfNothingRinging() {
        if (currentSessionId == null && queue.isEmpty()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** MR-06: "stop within one second of Play, Snooze, Dismiss, timeout or invalidated session" — called by [AlarmActionReceiver]/`MediaReminderModule` once [AlarmActionProcessor] resolves an action. */
    private fun stopSession(sessionId: String) {
        if (sessionId == currentSessionId) {
            stopCurrentAndAdvance()
        } else {
            // Resolved (e.g. from the shade or in-app) before ever being
            // promoted — just drop it from the queue.
            queue.remove(sessionId)
        }
    }

    private fun silence(sessionId: String?) {
        if (currentSessionId != null || sessionId == null) {
            silenceCurrent()
            stopIfNothingRinging()
            return
        }
        // This service never got to ring, so the sound is the fallback
        // notification's. Moving it to the silent channel stops that sound
        // and keeps the buttons.
        serviceScope.launch {
            repostNotification(sessionId, soundFallback = false)
            stopIfNothingRinging()
        }
    }

    private suspend fun repostNotification(sessionId: String, soundFallback: Boolean) {
        val session = database.activeAlarmSessionDao().getById(sessionId)
        if (session?.state != ActiveAlarmSessionEntity.STATE_ALERTING) return
        val reminder = database.reminderDao().getById(session.reminderId) ?: return
        notificationCoordinator.postDueNotification(
            sessionId = sessionId,
            occurrenceId = session.occurrenceId,
            reminderLabel = reminder.label,
            mediaTitle = AlarmNotificationText.resolveBody(database, reminder),
            nonce = session.actionNonce,
            useAlarmChannel = true,
            ongoing = true,
            playLabel = AlarmNotificationText.acceptLabel(this, database, reminder),
            soundFallback = soundFallback,
        )
    }

    private fun silenceCurrent() {
        currentSessionId?.let { silencedSessions.add(it) }
        // MR-06: "the alarm UI also has a visible Silence sound action" —
        // mutes audio/vibration only. The session stays `alerting`; the
        // user still must explicitly Accept/Snooze/Dismiss.
        stopTone()
        stopVibration()
    }

    private suspend fun recoverAfterRecreation() {
        val alerting = database.activeAlarmSessionDao().getAllAlerting()
        if (alerting.isEmpty()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        queue.clear()
        alerting.drop(1).forEach { queue.addLast(it.id) }
        promote(alerting.first().id)
        NativeLogger.debug("alarmRinging.recovered", mapOf("alertingCount" to alerting.size))
    }

    // --- Timeout / retry ---------------------------------------------------------

    private fun scheduleTimeout(
        session: ActiveAlarmSessionEntity,
        reminder: ReminderEntity?,
        profile: ReminderProfileEntity?,
        timeoutSeconds: Int,
    ) {
        timeoutJob?.cancel()
        timeoutJob = serviceScope.launch {
            delay(timeoutSeconds * 1000L)
            handleTimeout(session, reminder, profile)
        }
    }

    /**
     * MR-06: "Maximum active lifetime is profile timeout, hard-capped at 10
     * minutes... Persistent retry is implemented as future one-shot alarms,
     * not an endlessly running service." A timed-out session that still has
     * retries left (profile `retryCount`, 0-3) gets a new `KIND_RETRY`
     * occurrence at now + `graceSeconds`; one that has exhausted its retries
     * is marked `missed` instead of `timed_out` — a final, non-retried
     * outcome.
     */
    private suspend fun handleTimeout(session: ActiveAlarmSessionEntity, reminder: ReminderEntity?, profile: ReminderProfileEntity?) {
        if (currentSessionId != session.id) return // already resolved/advanced past

        val occurrenceDao = database.occurrenceDao()
        val occurrence = occurrenceDao.getById(session.occurrenceId)
        val now = Instant.now().toEpochMilli()
        val retryCount = profile?.retryCount ?: 0
        val willRetry = occurrence != null && reminder != null && profile != null && occurrence.retryNumber < retryCount

        occurrenceDao.resolve(
            session.occurrenceId,
            if (willRetry) OccurrenceEntity.STATE_TIMED_OUT else OccurrenceEntity.STATE_MISSED,
            action = null,
            resolvedAt = now,
        )
        database.activeAlarmSessionDao().resolve(session.id, now)
        notificationCoordinator.cancel(session.id)

        if (willRetry && occurrence != null && reminder != null && profile != null) {
            val scheduledAt = now + profile.graceSeconds * 1000L
            occurrenceDao.insert(
                OccurrenceEntity(
                    id = UUID.randomUUID().toString(),
                    reminderId = reminder.id,
                    kind = OccurrenceEntity.KIND_RETRY,
                    parentOccurrenceId = occurrence.id,
                    scheduledAt = scheduledAt,
                    occurrenceKey = OccurrenceEntity.occurrenceKeyFor(OccurrenceEntity.KIND_RETRY, scheduledAt),
                    state = OccurrenceEntity.STATE_PENDING,
                    createdAt = now,
                    retryNumber = occurrence.retryNumber + 1,
                ),
            )
        }

        SchedulerCoordinator(applicationContext, database).reconcile("occurrence_timed_out")
        NativeLogger.debug("alarmRinging.timedOut", mapOf("sessionId" to session.id, "retried" to willRetry))
        stopCurrentAndAdvance()
    }

    // --- Audio / vibration ---------------------------------------------------------

    /**
     * MR-06 "Audio behavior": "During a detected communication audio mode,
     * default behavior is to reduce to notification sound/vibration rather
     * than overpower a call. No phone-state permission is requested" —
     * `AudioManager.getMode()` needs none.
     */
    private fun startRinging(customRingtoneUri: String?) {
        val inCall = audioManager.mode == AudioManager.MODE_IN_CALL || audioManager.mode == AudioManager.MODE_IN_COMMUNICATION
        vibrate(short = inCall)
        if (!inCall) {
            playTone(customRingtoneUri)
        }
    }

    private fun playTone(customRingtoneUri: String?) {
        stopTone()
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        audioFocusRequest = focusRequest
        audioManager.requestAudioFocus(focusRequest)

        // Use the custom ringtone URI from preferences when set; otherwise
        // fall back to the system default alarm tone.
        // "Bluetooth/headphone routing follows system alarm routing. The
        // app does not secretly force speaker output" — no
        // `setAudioStreamType`/output-device override here; `MediaPlayer`
        // follows whatever route `AudioAttributes.USAGE_ALARM` resolves to.
        val sources = listOfNotNull(
            customRingtoneUri?.let { runCatching { Uri.parse(it) }.getOrNull() },
            RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_ALARM),
            Uri.parse("android.resource://$packageName/${R.raw.nudgio_alarm}"),
        ).distinct()
        tonePlayback = AlarmToneFallback(sources) {
            object : AlarmToneFallback.Player<Uri> {
                private val player = MediaPlayer()
                override fun prepare(source: Uri, ready: () -> Unit, failed: () -> Unit) {
                    player.setAudioAttributes(attributes)
                    player.isLooping = true
                    player.setOnPreparedListener { ready() }
                    player.setOnErrorListener { _, what, extra ->
                        NativeLogger.warn("alarmRinging.toneFallback", mapOf("what" to what, "extra" to extra))
                        failed()
                        true
                    }
                    player.setDataSource(this@AlarmRingingService, source)
                    player.prepareAsync()
                }
                override fun start() = player.start()
                override fun release() = player.release()
            }
        }.also { it.start() }
    }

    private fun stopTone() {
        tonePlayback?.stop()
        tonePlayback = null
        audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        audioFocusRequest = null
    }

    /** MR-09 "Vibration total duration is capped" — satisfied by this waveform's own bound plus the absolute service/wake-lock timeout; never an indefinite repeat outside a bounded session. */
    private fun vibrate(short: Boolean) {
        val vibrator = vibratorOrNull() ?: return
        if (!vibrator.hasVibrator()) return
        val pattern = if (short) longArrayOf(0, 400) else longArrayOf(0, 800, 400, 800, 400)
        val repeatFromIndex = if (short) -1 else 0
        vibrator.vibrate(VibrationEffect.createWaveform(pattern, repeatFromIndex))
    }

    private fun stopVibration() {
        vibratorOrNull()?.cancel()
    }

    private fun vibratorOrNull(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    // --- Wake lock -----------------------------------------------------------------

    /** MR-06: "maintain a session-scoped partial wake lock only while actively ringing, with an absolute timeout." */
    private fun acquireWakeLock(timeoutSeconds: Int) {
        releaseWakeLock()
        val lock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MediaReminder:AlarmRinging")
        lock.acquire(timeoutSeconds * 1000L)
        wakeLock = lock
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    companion object {
        /**
         * Whether this service exists right now, which is the only honest
         * answer to "is an alarm actually ringing".
         *
         * `active_alarm_session.state = 'alerting'` is *not* that answer: the
         * row is written before the service starts and cleared by whoever
         * resolves the alarm, so if the service never starts (a refused
         * `startForegroundService`) or the process dies before anyone
         * accepts, the row stays `alerting` forever with nothing behind it.
         * Nothing in a service survives process death, so an `alerting` row
         * seen while this is `false` is always a leftover — see
         * [SchedulerCoordinator.resolveAbandonedAlarms], which is why this
         * exists.
         */
        @Volatile
        private var running = false

        val isRunning: Boolean get() = running

        /** Falls back only if a reminder/profile row is somehow missing — should not happen in practice. */
        private const val DEFAULT_TIMEOUT_SECONDS = 60

        /**
         * MR-06: "hard-capped at 10 minutes in v1." Internal rather than
         * private because [SchedulerCoordinator] derives its stale-session
         * window from it — no session can legitimately still be alerting
         * after the service itself would have stopped it.
         */
        internal const val MAX_LIFETIME_SECONDS = 600

        /**
         * [AlarmDispatchReceiver]'s single entry point for "this session needs
         * continuous ringing."
         *
         * The platform can refuse a foreground-service start that originates
         * from a background broadcast (`ForegroundServiceStartNotAllowedException`,
         * API 31+). An alarm delivered via `setAlarmClock` is normally exempt,
         * but the *inexact* fallback path — the one taken when exact-alarm
         * access has not been granted — is not reliably covered by that
         * exemption. Letting that throw would take the whole dispatch down
         * through `dispatchWithWakeLock`'s failure branch and, worse, would do
         * it silently from the user's point of view: no sound and no
         * explanation.
         *
         * Caught and logged instead, because the notification is still posted
         * and the caller re-posts it on the fallback channel, which has an
         * alarm-stream sound of its own (see
         * `NotificationCoordinator.ensureChannels`), so a refused service
         * degrades to "rings once via the notification" rather than "silent".
         *
         * @return false when the platform refused the start.
         */
        fun ring(context: Context, sessionId: String): Boolean {
            val intent = Intent(context, AlarmRingingService::class.java).apply {
                action = AlarmIds.ACTION_RING
                putExtra(AlarmIds.EXTRA_SESSION_ID, sessionId)
            }
            return runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { error ->
                    NativeLogger.error(
                        "alarmRinging.startRefused",
                        mapOf("sessionId" to sessionId),
                        cause = error,
                    )
                }
                .isSuccess
        }

        /** [AlarmActionReceiver]/`MediaReminderModule`'s entry point once [AlarmActionProcessor] resolves a session — MR-06: "stop within one second." */
        fun stopSession(context: Context, sessionId: String) {
            val intent = Intent(context, AlarmRingingService::class.java).apply {
                action = AlarmIds.ACTION_STOP_SESSION
                putExtra(AlarmIds.EXTRA_SESSION_ID, sessionId)
            }
            context.startService(intent)
        }

        /** The full-screen [AlarmActivity]'s "Silence sound" accessibility-overflow action. */
        fun silence(context: Context, sessionId: String) {
            val intent = Intent(context, AlarmRingingService::class.java).apply {
                action = AlarmIds.ACTION_SILENCE
                putExtra(AlarmIds.EXTRA_SESSION_ID, sessionId)
            }
            context.startService(intent)
        }
    }
}
