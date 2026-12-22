package com.quasslabs.kidlock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnlockLogTest {
    private val day = 24 * 60 * 60_000L

    @Test fun entriesSurviveARoundTrip() {
        val entry = UnlockEntry(1797909823028, "Parent unlock", "KidLock PIN", "1797909823028.jpg")
        assertEquals(entry, UnlockEntry.decode(entry.encode()))
        val bare = UnlockEntry(5, "Gave: 15 more minutes", "", "")
        assertEquals(bare, UnlockEntry.decode(bare.encode()))
    }

    @Test fun textCannotBreakTheLineFormat() {
        val decoded = UnlockEntry.decode(UnlockEntry(5, "a\tb\nc", "d\r", "").encode())
        assertEquals(UnlockEntry(5, "a b c", "d ", ""), decoded)
    }

    @Test fun damagedLinesAreSkipped() {
        assertNull(UnlockEntry.decode(""))
        assertNull(UnlockEntry.decode("1797909823028\tParent un"))
        assertNull(UnlockEntry.decode("x\ta\tb\tc"))
    }

    @Test fun entriesAreKeptForNinetyDays() {
        val start = 21_000 * day // mid 2027
        val now = start + 200 * day
        val (keep, old) = UnlockLog.expired(
            listOf(90 * day, 91 * day, 110 * day, 110 * day - 1, 110 * day + 1).map { UnlockEntry(start + it, "", "", "") }, now)
        assertEquals(listOf(110 * day, 110 * day + 1), keep.map { it.time - start })
        assertEquals(listOf(90 * day, 91 * day, 110 * day - 1), old.map { it.time - start })
    }

    @Test fun entriesMadeWhileTheClockWasResetAreKept() {
        val (keep, old) = UnlockLog.expired(listOf(UnlockEntry(3 * day, "", "", "")), 21_000 * day)
        assertEquals(1, keep.size)
        assertEquals(0, old.size)
    }

    @Test fun waitingCountsOnlyRunningTime() {
        assertEquals(day + 5, UnlockLog.waited(day, lastElapsed = 100, elapsed = 105))
        // After a restart the running clock starts over, so what it shows is all new time.
        assertEquals(day + 40, UnlockLog.waited(day, lastElapsed = 100, elapsed = 40))
    }

    @Test fun aClockThatMovedBackNeverExpiresAnything() {
        val (keep, old) = UnlockLog.expired(listOf(UnlockEntry(200 * day, "", "", "")), 10 * day)
        assertEquals(1, keep.size)
        assertEquals(0, old.size)
    }
}
