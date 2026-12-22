package com.quasslabs.kidlock

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Curfew math, kept free of Android types so it can be unit tested. */
object Curfew {
    const val WARNING_MS = 5 * 60_000L

    /** Longest extra time that is honored. Anything later means the clock moved back since it was given. */
    const val MAX_EXTRA_MS = 24 * 60 * 60_000L

    /** One night's hours, in minutes after midnight. Equal times mean no curfew that night. */
    data class Hours(val start: Int, val end: Int)

    /** [schoolNight] covers Sunday to Thursday nights, [weekend] covers Friday and Saturday nights. */
    data class Schedule(val schoolNight: Hours, val weekend: Hours)

    /** A curfew in epoch milliseconds, from [start] up to but not including [end]. */
    data class Window(val start: Long, val end: Long)

    sealed interface State {
        /** Curfew is on until [until]. */
        data class Locked(val until: Long) : State

        /** Curfew is off; it next comes on at [next], or never when that is null. */
        data class Open(val next: Long?) : State
    }

    /**
     * The curfew for the night that begins on [night]. A start time before noon belongs to the next
     * morning, so a 00:30 start on Friday night falls on Saturday's date.
     */
    fun window(night: LocalDate, schedule: Schedule, zone: ZoneId): Window? {
        val weekend = night.dayOfWeek == DayOfWeek.FRIDAY || night.dayOfWeek == DayOfWeek.SATURDAY
        val hours = if (weekend) schedule.weekend else schedule.schoolNight
        if (hours.start == hours.end) return null
        val startDate = if (hours.start < NOON) night.plusDays(1) else night
        val endDate = if (hours.end <= hours.start) startDate.plusDays(1) else startDate
        return Window(at(startDate, hours.start, zone), at(endDate, hours.end, zone))
    }

    /** Whether curfew is on at [now], given extra time a parent granted up to [extraUntil] (0 for none). */
    fun state(now: Long, schedule: Schedule, extraUntil: Long, zone: ZoneId): State {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val extra = if (extraUntil > now + MAX_EXTRA_MS) 0 else extraUntil
        // Two days back covers a late start with a long night. A week ahead always reaches the next
        // curfew, even when only school nights or only weekend nights have one.
        val windows = (-2L..7L).mapNotNull { window(today.plusDays(it), schedule, zone) }.filter { it.end > now }
        windows.filter { it.start <= now && extra <= now }.maxOfOrNull { it.end }?.let { return State.Locked(it) }
        val next = windows.mapNotNull { w -> maxOf(w.start, extra).takeIf { it < w.end } }.minOrNull()
        return State.Open(next)
    }

    /** When curfew next goes on or off. */
    fun nextChange(state: State): Long? = when (state) {
        is State.Locked -> state.until
        is State.Open -> state.next
    }

    /** When to look at the clock again: the five-minute warning, then the next change. */
    fun nextCheck(now: Long, state: State): Long? {
        val change = nextChange(state) ?: return null
        return if (state is State.Open && change - WARNING_MS > now) change - WARNING_MS else change
    }

    private const val NOON = 12 * 60

    private fun at(date: LocalDate, minutes: Int, zone: ZoneId): Long =
        date.atTime(LocalTime.of(minutes / 60, minutes % 60)).atZone(zone).toInstant().toEpochMilli()
}
