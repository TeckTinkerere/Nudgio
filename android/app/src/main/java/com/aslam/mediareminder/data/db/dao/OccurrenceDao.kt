package com.aslam.mediareminder.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.aslam.mediareminder.data.db.entity.OccurrenceEntity

@Dao
interface OccurrenceDao {
    @Query("SELECT * FROM occurrences WHERE id = :id")
    suspend fun getById(id: String): OccurrenceEntity?

    @Query("SELECT * FROM occurrences WHERE reminder_id = :reminderId AND occurrence_key = :occurrenceKey")
    suspend fun getByReminderAndKey(reminderId: String, occurrenceKey: String): OccurrenceEntity?

    /**
     * What the UI calls "next": the soonest `pending` row, or the one ringing
     * now when nothing else is waiting. `pending` sorts first because the next
     * base occurrence exists while the current one is still alerting
     * (DL-121); an unanswered alarm must not keep showing as "next".
     */
    @Query(
        "SELECT * FROM occurrences WHERE reminder_id = :reminderId AND state IN ('pending', 'claimed') " +
            "ORDER BY state = 'claimed', scheduled_at ASC LIMIT 1",
    )
    suspend fun getPendingForReminder(reminderId: String): OccurrenceEntity?

    /**
     * Reminders whose next *scheduled* occurrence already exists, so
     * [com.aslam.mediareminder.alarm.SchedulerCoordinator] has nothing to
     * compute for them.
     *
     * `pending` base rows only (DL-121). Counting `claimed` here made every
     * future alarm depend on the current one being answered: one ignored
     * Gentle notification, or a process death mid-ring, and the reminder never
     * fired again.
     */
    @Query(
        "SELECT DISTINCT reminder_id FROM occurrences WHERE reminder_id IN (:reminderIds) AND state = 'pending' AND kind = 'base'",
    )
    suspend fun getReminderIdsWithPendingBase(reminderIds: List<String>): List<String>

    /**
     * Reminders with anything still ringing or waiting, snoozes and retries
     * included. A one-time reminder in this set must not be archived yet:
     * [getEarliestEligible] ignores archived reminders, so its snooze would
     * never ring.
     */
    @Query(
        "SELECT DISTINCT reminder_id FROM occurrences WHERE reminder_id IN (:reminderIds) AND state IN ('pending', 'claimed')",
    )
    suspend fun getReminderIdsWithLiveOccurrence(reminderIds: List<String>): List<String>

    /**
     * Batched variant of [getPendingForReminder] for callers listing many
     * reminders at once (e.g. `ReminderMutationService.list`) — one query
     * instead of N. A reminder can have several rows (one ringing, a snooze,
     * the next base occurrence), so callers take the *first* per reminder; the
     * order matches the single-reminder query.
     */
    @Query(
        "SELECT * FROM occurrences WHERE reminder_id IN (:reminderIds) AND state IN ('pending', 'claimed') " +
            "ORDER BY state = 'claimed', scheduled_at ASC",
    )
    suspend fun getPendingForReminders(reminderIds: List<String>): List<OccurrenceEntity>

    /**
     * ADR-005: "Schedule only the globally earliest due occurrence." This is
     * the query that makes that decision — one row, across every enabled
     * reminder, is what [com.aslam.mediareminder.alarm.SchedulerCoordinator]
     * ever registers with `AlarmManager`.
     *
     * `pending` only, not `claimed`: a `claimed` occurrence's alarm has
     * already fired — it is currently alerting/being handled by
     * [com.aslam.mediareminder.alarm.AlarmDispatchReceiver]/`AlarmRingingService`,
     * not something that still needs a *new* `AlarmManager` registration.
     * Including `claimed` here used to mean a still-alerting occurrence
     * (whose `scheduled_at` is necessarily in the past) would keep winning
     * this `ORDER BY scheduled_at ASC` forever, starving a second reminder
     * that becomes due while the first is still being handled — the
     * multiple-simultaneous-reminders case this exact bug blocked
     * (docs/decision-log.md).
     */
    @Query(
        """
        SELECT o.* FROM occurrences o
        INNER JOIN reminders r ON r.id = o.reminder_id
        WHERE o.state = 'pending'
          AND r.enabled_intent = 1
          AND r.effective_state = 'active'
        ORDER BY o.scheduled_at ASC
        LIMIT 1
        """,
    )
    suspend fun getEarliestEligible(): OccurrenceEntity?

    /**
     * Occurrences stuck in `claimed` with no `alerting` session left to
     * resolve them — the alarm was claimed, then the process died or
     * `startForegroundService` was refused before anything could accept,
     * snooze or dismiss it.
     *
     * They no longer block the next alarm (DL-121), but the user should still
     * see them as missed, and a one-time reminder stays un-archived until its
     * last occurrence resolves.
     * [com.aslam.mediareminder.alarm.SchedulerCoordinator] sweeps them on
     * every reconcile.
     */
    @Query(
        """
        SELECT o.* FROM occurrences o
        WHERE o.state = 'claimed'
          AND o.triggered_at IS NOT NULL
          AND o.triggered_at < :olderThanEpochMs
          AND NOT EXISTS (
            SELECT 1 FROM active_alarm_session s
            WHERE s.occurrence_id = o.id AND s.state = 'alerting'
          )
        """,
    )
    suspend fun getAbandonedClaimed(olderThanEpochMs: Long): List<OccurrenceEntity>

    /** All currently-alerting sessions' occurrences, earliest-claimed first — used to recover [com.aslam.mediareminder.alarm.AlarmRingingService]'s queue after process death. */
    @Query(
        """
        SELECT o.* FROM occurrences o
        WHERE o.state = 'claimed'
        ORDER BY o.triggered_at ASC
        """,
    )
    suspend fun getClaimed(): List<OccurrenceEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(occurrence: OccurrenceEntity): Long

    @Query("UPDATE occurrences SET state = :state, triggered_at = :triggeredAt WHERE id = :id AND state IN ('pending', 'claimed')")
    suspend fun claim(id: String, state: String, triggeredAt: Long): Int

    @Query("UPDATE occurrences SET state = :state, action = :action, resolved_at = :resolvedAt WHERE id = :id")
    suspend fun resolve(id: String, state: String, action: String?, resolvedAt: Long)

    @Query("DELETE FROM occurrences WHERE reminder_id = :reminderId AND state IN ('pending', 'claimed')")
    suspend fun deletePendingForReminder(reminderId: String)

    /**
     * The save/enable/disable-safe variant of [deletePendingForReminder]:
     * `claimed` rows are deliberately excluded, so editing a reminder while
     * one of its occurrences is mid-dispatch (claimed, notification already
     * posted) can never cascade-delete the
     * [com.aslam.mediareminder.data.db.entity.ActiveAlarmSessionEntity] a
     * user is actively looking at.
     */
    @Query("DELETE FROM occurrences WHERE reminder_id = :reminderId AND state = 'pending'")
    suspend fun deleteUnclaimedPendingForReminder(reminderId: String): Int

    /** Undoing "Skip next" recomputes the base occurrence only; a snooze the user asked for stays. */
    @Query("DELETE FROM occurrences WHERE reminder_id = :reminderId AND state = 'pending' AND kind = 'base'")
    suspend fun deletePendingBaseForReminder(reminderId: String): Int

    /**
     * MR-06 "Time and timezone changes": "invalidates derived occurrences
     * beyond the idempotency horizon, recalculates, and registers the next
     * alarm." A `once` reminder's occurrence stores a fixed instant that does
     * not move with the zone (MR-09), so it is excluded here — only rules
     * whose next-due instant was *derived* from a local wall-clock time
     * (`daily`/`weekdays`/`monthly`/`yearly`/`custom`, all `zone_policy =
     * follow_device`) can have gone stale. Only `pending` (not `claimed`)
     * rows are touched, so this can never race an in-flight dispatch.
     * [com.aslam.mediareminder.alarm.SchedulerCoordinator] recomputes a
     * replacement immediately afterward in the same reconcile pass.
     */
    @Query(
        """
        DELETE FROM occurrences
        WHERE state = 'pending'
          AND kind = 'base'
          AND reminder_id IN (
              SELECT reminder_id FROM schedule_rules WHERE type != 'once'
          )
        """,
    )
    suspend fun invalidatePendingFollowDeviceOccurrences(): Int

    /** Skipped occurrences still ahead of [nowEpochMs] (DL-110 "Skip next"). */
    @Query(
        "SELECT * FROM occurrences WHERE reminder_id IN (:reminderIds) AND state = 'skipped' AND scheduled_at > :nowEpochMs",
    )
    suspend fun getFutureSkipped(reminderIds: List<String>, nowEpochMs: Long): List<OccurrenceEntity>

    /** Undoes "Skip next"; also run on every save, since a new schedule makes the old skip meaningless. */
    @Query("DELETE FROM occurrences WHERE reminder_id = :reminderId AND state = 'skipped' AND scheduled_at > :nowEpochMs")
    suspend fun deleteFutureSkippedForReminder(reminderId: String, nowEpochMs: Long): Int

    /**
     * Pause all (DL-110): every unclaimed occurrence except a Preview-style
     * test, so the next reconcile recomputes from the pause's end. Claimed
     * rows are spared for the same reason as [deleteUnclaimedPendingForReminder].
     */
    @Query("DELETE FROM occurrences WHERE state = 'pending' AND kind != 'test'")
    suspend fun deleteAllUnclaimedPending(): Int

    /** MR-09 "Data retention": occurrence history defaults to 90 days. */
    @Query("DELETE FROM occurrences WHERE resolved_at IS NOT NULL AND resolved_at < :cutoffEpochMs")
    suspend fun deleteResolvedBefore(cutoffEpochMs: Long): Int

    /**
     * Statistics source (see `StatisticsProvider`). Returns only the columns
     * the aggregation reads rather than whole entities — a 90-day window can
     * be thousands of rows, and none of the payload columns are wanted.
     *
     * Filtered to *resolved* states in SQL: `pending`/`claimed` are alarms
     * that have not happened yet, and counting them would make every total
     * drift as the day progresses. The window is half-open (`< :toEpochMs`)
     * so the caller can pass the start of the next day without double-counting
     * a midnight boundary.
     */
    @Query(
        """
        SELECT reminder_id AS reminderId, scheduled_at AS scheduledAt, state
        FROM occurrences
        WHERE scheduled_at >= :fromEpochMs
          AND scheduled_at < :toEpochMs
          AND state NOT IN ('pending', 'claimed')
        """,
    )
    suspend fun resolvedBetween(fromEpochMs: Long, toEpochMs: Long): List<ResolvedOccurrenceRow>

    /**
     * Moments the user never saw (MR-03 "older occurrences appear as Missed
     * in Today"): `missed` (unanswered after every retry) and `failed_safe`
     * (could not alert at all, e.g. notifications off). `timed_out` is left
     * out on purpose — a retry follows it, so it is not final yet.
     */
    @Query(
        """
        SELECT * FROM occurrences
        WHERE state IN ('missed', 'failed_safe') AND scheduled_at >= :sinceEpochMs
        ORDER BY scheduled_at DESC
        LIMIT :limit
        """,
    )
    suspend fun recentlyMissed(sinceEpochMs: Long, limit: Int): List<OccurrenceEntity>
}

/** Projection for [OccurrenceDao.resolvedBetween] — not an entity. */
data class ResolvedOccurrenceRow(
    val reminderId: String,
    val scheduledAt: Long,
    val state: String,
)
