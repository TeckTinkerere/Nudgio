package com.aslam.mediareminder.alarm

import java.time.Instant
import java.time.ZoneId

/**
 * Decides what the scheduler does for a reminder that has no `pending` base
 * occurrence (DL-121). Pure, so the rule "an unanswered alarm never blocks the
 * next one" is covered by JVM tests.
 */
object NextOccurrencePlanner {

    sealed class Plan {
        data class Schedule(val at: Instant) : Plan()

        /** Nothing to add yet, but the reminder must stay active. */
        object Hold : Plan()

        /** A one-time reminder that is completely finished. */
        object Archive : Plan()
    }

    /** Bounds the search past already-used instants: over a year of a daily reminder. */
    const val MAX_SEARCH_STEPS = 400

    /**
     * @param hasLiveOccurrence something for this reminder is still ringing,
     *   snoozed or waiting to retry.
     * @param isUsed whether this instant already has an occurrence row. After
     *   the clock moves back, the rule can produce an instant that already
     *   rang. It must not replay (AND-014), and it must not stop the search
     *   either, or the reminder would have no next alarm.
     */
    inline fun plan(
        rule: ScheduleRule,
        zoneId: ZoneId,
        now: Instant,
        searchFrom: Instant,
        hasLiveOccurrence: Boolean,
        isUsed: (Instant) -> Boolean,
    ): Plan {
        var after = searchFrom
        repeat(MAX_SEARCH_STEPS) {
            val next = OccurrenceCalculator.nextOccurrence(rule, zoneId, after)
                ?: return if (hasLiveOccurrence || isHeldByPause(rule, now)) Plan.Hold else Plan.Archive
            if (!isUsed(next)) return Plan.Schedule(next)
            after = next
        }
        return Plan.Hold
    }

    /**
     * A one-time reminder that falls inside a pause is held, not archived:
     * resuming early must bring it back. Once its moment has passed, the next
     * reconcile archives it as usual.
     */
    fun isHeldByPause(rule: ScheduleRule, now: Instant): Boolean =
        rule is ScheduleRule.Once && rule.instant.isAfter(now)
}
