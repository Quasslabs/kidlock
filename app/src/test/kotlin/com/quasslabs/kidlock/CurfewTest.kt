package com.quasslabs.kidlock

import com.quasslabs.kidlock.Curfew.Hours
import com.quasslabs.kidlock.Curfew.Schedule
import com.quasslabs.kidlock.Curfew.State
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class CurfewTest {
    private val zone = ZoneId.of("America/New_York")
    // School nights 20:00 to 06:30, weekend nights 21:00 to 07:00.
    private val schedule = Schedule(Hours(20 * 60, 6 * 60 + 30), Hours(21 * 60, 7 * 60))

    private fun ms(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
    private fun state(now: String, extra: String? = null, s: Schedule = schedule) =
        Curfew.state(ms(now), s, extra?.let { ms(it) } ?: 0, zone)

    // 2026-12-21 is a Monday, 2026-12-25 a Friday.

    @Test fun openDuringTheDay() =
        assertEquals(State.Open(ms("2026-12-21T20:00")), state("2026-12-21T15:00"))

    @Test fun locksExactlyAtTheStart() {
        assertEquals(State.Open(ms("2026-12-21T20:00")), state("2026-12-21T19:59:59"))
        assertEquals(State.Locked(ms("2026-12-22T06:30")), state("2026-12-21T20:00"))
    }

    @Test fun staysLockedPastMidnightAndOpensExactlyAtTheEnd() {
        assertEquals(State.Locked(ms("2026-12-22T06:30")), state("2026-12-22T06:29:59"))
        assertEquals(State.Open(ms("2026-12-22T20:00")), state("2026-12-22T06:30"))
    }

    @Test fun fridayAndSaturdayNightsUseWeekendHours() {
        assertEquals(State.Open(ms("2026-12-25T21:00")), state("2026-12-25T20:30"))
        assertEquals(State.Locked(ms("2026-12-26T07:00")), state("2026-12-26T06:45"))
        assertEquals(State.Locked(ms("2026-12-27T07:00")), state("2026-12-26T21:00"))
        // Sunday night is a school night.
        assertEquals(State.Locked(ms("2026-12-28T06:30")), state("2026-12-27T20:00"))
    }

    @Test fun extraTimeOpensThenLocksAgain() {
        assertEquals(State.Open(ms("2026-12-21T20:45")), state("2026-12-21T20:30", extra = "2026-12-21T20:45"))
        assertEquals(State.Locked(ms("2026-12-22T06:30")), state("2026-12-21T20:45", extra = "2026-12-21T20:45"))
    }

    @Test fun restOfTheNightLastsUntilTheNextCurfew() =
        assertEquals(State.Open(ms("2026-12-22T20:00")), state("2026-12-21T22:00", extra = "2026-12-22T06:30"))

    @Test fun oldExtraTimeChangesNothing() {
        assertEquals(State.Open(ms("2026-12-22T20:00")), state("2026-12-22T12:00", extra = "2026-12-21T20:45"))
        assertEquals(State.Locked(ms("2026-12-23T06:30")), state("2026-12-22T21:00", extra = "2026-12-21T20:45"))
    }

    @Test fun extraTimeFarInTheFutureIsIgnored() =
        assertEquals(State.Locked(ms("2026-12-22T06:30")), state("2026-12-21T21:00", extra = "2026-12-23T21:00"))

    @Test fun startAfterMidnightBelongsToTheNightBefore() {
        val late = Schedule(Hours(20 * 60, 6 * 60), Hours(30, 8 * 60)) // weekend: 00:30 to 08:00
        assertEquals(State.Open(ms("2026-12-26T00:30")), state("2026-12-25T23:00", s = late))
        assertEquals(State.Locked(ms("2026-12-26T08:00")), state("2026-12-26T00:30", s = late))
        assertEquals(State.Locked(ms("2026-12-27T08:00")), state("2026-12-27T01:00", s = late))
    }

    @Test fun equalTimesMeanNoCurfewThatNight() {
        val weekendsOnly = Schedule(Hours(0, 0), Hours(21 * 60, 7 * 60))
        assertEquals(State.Open(ms("2026-12-25T21:00")), state("2026-12-21T23:00", s = weekendsOnly))
        // From Sunday morning the next curfew is five days away.
        assertEquals(State.Open(ms("2027-01-01T21:00")), state("2026-12-27T08:00", s = weekendsOnly))
        val never = Schedule(Hours(0, 0), Hours(0, 0))
        assertEquals(State.Open(null), state("2026-12-21T23:00", s = never))
        assertEquals(null, Curfew.nextCheck(ms("2026-12-21T23:00"), State.Open(null)))
    }

    @Test fun clockChangeNightsKeepTheWallClockTimes() {
        // US clocks spring forward on 2027-03-14 and fall back on 2027-11-07, both at 2 a.m. on a Sunday.
        assertEquals(State.Locked(ms("2027-03-14T07:00")), state("2027-03-13T22:00"))
        assertEquals(State.Locked(ms("2027-11-07T07:00")), state("2027-11-06T22:00"))
    }

    @Test fun checksAtTheWarningThenAtTheChange() {
        val next = ms("2026-12-21T20:00")
        assertEquals(ms("2026-12-21T19:55"), Curfew.nextCheck(ms("2026-12-21T15:00"), State.Open(next)))
        assertEquals(next, Curfew.nextCheck(ms("2026-12-21T19:55"), State.Open(next)))
        assertEquals(next, Curfew.nextCheck(ms("2026-12-21T19:58"), State.Open(next)))
        assertEquals(next, Curfew.nextCheck(ms("2026-12-21T01:00"), State.Locked(next)))
    }
}
