package com.aslam.mediareminder.alarm

import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aslam.mediareminder.MainActivity
import com.aslam.mediareminder.data.db.MediaReminderDatabase
import com.aslam.mediareminder.data.db.entity.ActiveAlarmSessionEntity
import com.aslam.mediareminder.data.db.entity.OccurrenceEntity
import com.aslam.mediareminder.data.db.entity.ReminderEntity
import com.aslam.mediareminder.data.db.entity.ReminderProfileEntity
import com.aslam.mediareminder.data.db.entity.ScheduleRuleEntity
import com.aslam.mediareminder.notifications.NotificationCoordinator
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalTime
import java.time.temporal.ChronoUnit

/**
 * DL-121 on a real Android runtime: Room, AlarmManager bookkeeping and
 * notification channels, which a JVM test cannot exercise.
 */
@RunWith(AndroidJUnit4::class)
class AlarmContinuityInstrumentedTest {

    private lateinit var context: Context
    private lateinit var database: MediaReminderDatabase
    private lateinit var scheduler: SchedulerCoordinator
    private val occurrences get() = database.occurrenceDao()

    /** Whole seconds, comfortably after today's rule time has passed. */
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        database = Room.inMemoryDatabaseBuilder(context, MediaReminderDatabase::class.java).build()
        scheduler = SchedulerCoordinator(context, database)
    }

    @After
    fun tearDown() {
        database.close()
        // Leave the device's real alarm registration matching the real database.
        runBlocking { SchedulerCoordinator(context, MediaReminderDatabase.getInstance(context)).reconcile("test_teardown") }
    }

    private suspend fun seedReminder(rule: ScheduleRule, id: String = "r1") {
        val at = now.toEpochMilli()
        if (database.reminderProfileDao().getById("p1") == null) {
            database.reminderProfileDao().upsert(
                ReminderProfileEntity("p1", "test", false, false, 60, 0, 60, 10, at, at),
            )
        }
        database.reminderDao().insert(
            ReminderEntity(
                id = id, mediaId = null, profileId = "p1", label = id, notes = null, enabledIntent = true,
                effectiveState = ReminderEntity.STATE_ACTIVE, snoozeDefaultMinutes = 10, snoozeAllowCustom = false,
                snoozeMinimumMinutes = 1, snoozeMaximumMinutes = 60, historyEnabled = true, createdAt = at, updatedAt = at,
            ),
        )
        val entity: ScheduleRuleEntity = ScheduleRuleMapper.toEntity(id, rule)
        database.scheduleRuleDao().upsert(entity)
    }

    private suspend fun seedRinging(at: Instant, session: Boolean = true, startedAt: Instant = at) {
        occurrences.insert(
            OccurrenceEntity(
                id = "o1", reminderId = "r1", kind = OccurrenceEntity.KIND_BASE, scheduledAt = at.toEpochMilli(),
                occurrenceKey = OccurrenceEntity.occurrenceKeyFor(OccurrenceEntity.KIND_BASE, at.toEpochMilli()),
                state = OccurrenceEntity.STATE_CLAIMED, triggeredAt = startedAt.toEpochMilli(), createdAt = at.toEpochMilli(),
            ),
        )
        if (session) {
            database.activeAlarmSessionDao().upsert(
                ActiveAlarmSessionEntity(
                    id = "s1", occurrenceId = "o1", reminderId = "r1", state = ActiveAlarmSessionEntity.STATE_ALERTING,
                    startedAt = startedAt.toEpochMilli(), presentationDecision = "unlocked_notification",
                    notificationId = 424242, actionNonce = "n1", lastUpdate = startedAt.toEpochMilli(),
                ),
            )
        }
    }

    private fun daily(): ScheduleRule = ScheduleRule.Daily(LocalTime.of(6, 15))

    @Test
    fun anUnansweredAlarmStillArmsTheNextOne() = runBlocking {
        seedReminder(daily())
        seedRinging(now)

        scheduler.reconcile("test")

        val next = occurrences.getEarliestEligible()
        assertNotNull("nothing scheduled after an unanswered alarm", next)
        assertTrue(next!!.scheduledAt > now.toEpochMilli())
        assertEquals(next.id, database.schedulerStateDao().get()?.desiredOccurrenceId)
        assertEquals("a fresh alarm must be left ringing", OccurrenceEntity.STATE_CLAIMED, occurrences.getById("o1")?.state)
        assertEquals("next must not be the alarm ringing now", next.id, occurrences.getPendingForReminder("r1")?.id)
        assertEquals(next.id, occurrences.getPendingForReminders(listOf("r1")).first().id)
    }

    @Test
    fun aOneTimeAlarmCanStillBeSnoozed() = runBlocking {
        seedReminder(ScheduleRule.Once(now))
        seedRinging(now)
        scheduler.reconcile("occurrence_dispatched")
        assertEquals(ReminderEntity.STATE_ACTIVE, database.reminderDao().getById("r1")?.effectiveState)

        AlarmActionProcessor.process(database, AlarmIds.ACTION_SNOOZE, "s1", "n1")
        scheduler.reconcile("alarm_action_snooze")
        assertEquals(OccurrenceEntity.KIND_SNOOZE, occurrences.getEarliestEligible()?.kind)

        val snooze = occurrences.getEarliestEligible()!!
        occurrences.resolve(snooze.id, OccurrenceEntity.STATE_DISMISSED, "dismiss", now.toEpochMilli())
        scheduler.reconcile("alarm_action_dismiss")
        assertEquals(ReminderEntity.STATE_ARCHIVED, database.reminderDao().getById("r1")?.effectiveState)
    }

    @Test
    fun aSnoozeRingsBeforeTheNextDay() = runBlocking {
        seedReminder(daily())
        seedRinging(now)
        scheduler.reconcile("occurrence_dispatched")
        val base = occurrences.getEarliestEligible()!!

        AlarmActionProcessor.process(database, AlarmIds.ACTION_SNOOZE, "s1", "n1")
        scheduler.reconcile("alarm_action_snooze")

        val live = occurrences.getPendingForReminders(listOf("r1"))
        assertEquals(2, live.size)
        assertTrue(live.any { it.id == base.id })
        assertEquals(live.minByOrNull { it.scheduledAt }?.id, occurrences.getEarliestEligible()?.id)
    }

    @Test
    fun anAlarmFromBeforeTheLastBootIsMissedAtOnce() = runBlocking {
        seedReminder(daily())
        val beforeBoot = Instant.ofEpochMilli(System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime() - 60_000)
        seedRinging(beforeBoot)
        scheduler.reconcile("boot_completed")
        assertEquals(OccurrenceEntity.STATE_MISSED, occurrences.getById("o1")?.state)
        assertNotNull(occurrences.getEarliestEligible())
    }

    @Test
    fun simultaneousReconcilesFromDifferentCoordinatorsLeaveOneAlarm() = runBlocking {
        seedReminder(daily())
        List(12) { async(kotlinx.coroutines.Dispatchers.IO) { SchedulerCoordinator(context, database).reconcile("race$it") } }.awaitAll()
        assertEquals(1, occurrences.getPendingForReminders(listOf("r1")).size)
        val state = database.schedulerStateDao().get()!!
        assertEquals(state.desiredGeneration, state.appliedGeneration)
    }

    @Test
    fun openingTheAppReArmsTheAlarm() = runBlocking {
        val real = MediaReminderDatabase.getInstance(context)
        SchedulerCoordinator(context, real).reconcile("before_open")
        ActivityScenario.launch(MainActivity::class.java).use {
            val reason = withTimeoutOrNull(10_000) {
                while (real.schedulerStateDao().get()?.lastReason != "app_opened") delay(100)
                "app_opened"
            }
            assertEquals("app_opened", reason)
        }
    }

    @Test
    fun theRingingChannelMakesNoSoundOfItsOwnAndTheFallbackDoes() {
        val coordinator = NotificationCoordinator(context)
        coordinator.ensureChannels()
        val system = context.getSystemService(NotificationManager::class.java)
        val ringing = system.getNotificationChannel(NotificationCoordinator.CHANNEL_ALARM)
        val fallback = system.getNotificationChannel(NotificationCoordinator.CHANNEL_ALARM_FALLBACK)

        assertNull("a second alarm sound that Silence cannot stop", ringing.sound)
        assertEquals(false, ringing.shouldVibrate())
        assertEquals(NotificationManager.IMPORTANCE_HIGH, ringing.importance)
        assertNotNull(fallback.sound)

        fun channelFor(soundFallback: Boolean) = coordinator.buildDueNotification(
            "s", "label", "body", "n", useAlarmChannel = true, ongoing = true, useFullScreenIntent = false, soundFallback = soundFallback,
        ).channelId
        assertEquals(ringing.id, channelFor(false))
        assertEquals(fallback.id, channelFor(true))
        assertNotEquals(ringing.id, fallback.id)
    }
}
