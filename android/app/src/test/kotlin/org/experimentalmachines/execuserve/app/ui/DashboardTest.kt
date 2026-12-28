package org.experimentalmachines.execuserve.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime

class DashboardTest {
    @Test
    fun anAxisEndsOnARoundNumberJustAboveTheTallestBar() {
        assertEquals(listOf(1.0, 1.0, 3.0, 250.0, 1000.0, 0.25), listOf(0.0, 1.0, 3.0, 205.0, 1000.0, 0.21).map(::roundUp))
    }

    @Test
    fun daysAreTheClocksDaysAcrossADaylightSavingChange() {
        // Berlin put its clocks back on 25 October 2026: that day had 25 hours.
        val starts = Period.WEEK.starts(ZonedDateTime.of(2026, 10, 27, 15, 30, 0, 0, ZoneId.of("Europe/Berlin")))
        assertEquals(7, starts.size)
        assertTrue(starts.all { it.hour == 0 && it.minute == 0 })
        assertEquals(25, starts.zipWithNext { a, b -> Duration.between(a, b).toHours() }[4])
        assertEquals(24, Period.DAY.starts(starts.last()).size)
    }

    @Test
    fun aSearchNeedsEveryWordSomewhere() {
        assertTrue(found("gemma 8-bit", "gemma-3-1b-it", "32k-token context · 8-bit cache", null))
        assertTrue(found("", "anything"))
        assertFalse(found("gemma 16k", "gemma-3-1b-it", "32k-token context"))
    }
}
