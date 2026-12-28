package com.aslam.mediareminder.alarm

import com.aslam.mediareminder.alarm.NextOccurrencePlanner.Plan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/** DL-121: an unanswered alarm never stops the next one. */
class NextOccurrencePlannerTest {

    private val utc = ZoneId.of("UTC")
    private val daily = ScheduleRule.Daily(LocalTime.of(6, 15))
    private val rang = Instant.parse("2026-01-15T06:15:00Z")
    private val tomorrow = Instant.parse("2026-01-16T06:15:00Z")

    private fun plan(
        rule: ScheduleRule,
        now: Instant,
        live: Boolean,
        used: Set<Instant> = emptySet(),
        searchFrom: Instant = now,
    ) = NextOccurrencePlanner.plan(rule, utc, now, searchFrom, live) { it in used }

    @Test
    fun `a repeating reminder gets its next alarm while today's is still unanswered`() {
        assertEquals(Plan.Schedule(tomorrow), plan(daily, rang.plusSeconds(1), live = true, used = setOf(rang)))
    }

    @Test
    fun `a one-time reminder is not archived while it rings or is snoozed`() {
        assertEquals(Plan.Hold, plan(ScheduleRule.Once(rang), rang.plusSeconds(1), live = true, used = setOf(rang)))
    }

    @Test
    fun `a one-time reminder is archived once it is finished`() {
        assertEquals(Plan.Archive, plan(ScheduleRule.Once(rang), rang.plusSeconds(1), live = false, used = setOf(rang)))
    }

    @Test
    fun `a one-time reminder inside a pause is held`() {
        val now = rang.minusSeconds(3600)
        assertEquals(Plan.Hold, plan(ScheduleRule.Once(rang), now, live = false, searchFrom = rang.plusSeconds(3600)))
    }

    @Test
    fun `after the clock moves back, an alarm that already rang is skipped, not replayed`() {
        assertEquals(Plan.Schedule(tomorrow), plan(daily, rang.minusSeconds(600), live = false, used = setOf(rang)))
    }

    @Test
    fun `the search is bounded`() {
        var checks = 0
        val result = NextOccurrencePlanner.plan(daily, utc, rang, rang, false) { checks++; true }
        assertEquals(Plan.Hold, result)
        assertTrue(checks == NextOccurrencePlanner.MAX_SEARCH_STEPS)
    }
}
