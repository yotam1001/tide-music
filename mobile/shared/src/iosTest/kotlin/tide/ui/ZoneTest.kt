package tide.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant
import platform.Foundation.NSTimeZone
import platform.Foundation.localTimeZone
import platform.Foundation.timeZoneWithName

class ZoneTest {
    private fun hoursIn(zone: String, at: String) = offsetMs(NSTimeZone.timeZoneWithName(zone)!!, Instant.parse(at).toEpochMilliseconds()) / 3_600_000.0

    /** A play belongs to the day it was heard on, by the clock of that day and not of today. */
    @Test fun theOffsetIsTheOneOfThatMoment() {
        assertEquals(2.0, hoursIn("Asia/Jerusalem", "2027-01-01T00:00:00Z"))
        assertEquals(3.0, hoursIn("Asia/Jerusalem", "2026-07-01T00:00:00Z"))
        // To the minute, on both nights the clocks change.
        assertEquals(2.0, hoursIn("Asia/Jerusalem", "2026-03-26T23:59:59Z"))
        assertEquals(3.0, hoursIn("Asia/Jerusalem", "2026-03-27T00:00:00Z"))
        assertEquals(3.0, hoursIn("Asia/Jerusalem", "2026-10-24T22:59:59Z"))
        assertEquals(2.0, hoursIn("Asia/Jerusalem", "2026-10-24T23:00:00Z"))
        // West of Greenwich, and a zone that isn't whole hours.
        assertEquals(-8.0, hoursIn("America/Los_Angeles", "2026-12-01T12:00:00Z"))
        assertEquals(-7.0, hoursIn("America/Los_Angeles", "2026-08-01T12:00:00Z"))
        assertEquals(5.5, hoursIn("Asia/Kolkata", "2026-08-01T12:00:00Z"))
        val now = Clock.System.now().toEpochMilliseconds()
        assertEquals(offsetMs(NSTimeZone.timeZoneWithName(NSTimeZone.localTimeZone.name)!!, now), zoneOffsetMs(now))
    }
}
