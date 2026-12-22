package com.quasslabs.kidlock

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.widget.Toast
import java.text.SimpleDateFormat
import java.time.ZoneId
import java.util.Date
import java.util.Locale

/** Stores the curfew hours and switches the device in and out of curfew. The math lives in [Curfew]. */
object Bedtime {
    const val KEY_ENABLED = "curfew_enabled"
    const val KEY_SCHOOL_START = "curfew_school_start"
    const val KEY_SCHOOL_END = "curfew_school_end"
    const val KEY_WEEKEND_START = "curfew_weekend_start"
    const val KEY_WEEKEND_END = "curfew_weekend_end"
    const val KEY_24_HOUR = "use_24_hour_times"
    const val KEY_EXTRA_UNTIL = "curfew_extra_until"

    /** Time for a running game to pause and save before its task is closed. */
    private const val CLOSE_APPS_DELAY_MS = 2000L
    private const val BACKUP_WINDOW_MS = 10 * 60_000L
    private val handler = Handler(Looper.getMainLooper())

    fun schedule(context: Context): Curfew.Schedule {
        val p = KidLock.prefs(context)
        return Curfew.Schedule(
            schoolNight = Curfew.Hours(p.getInt(KEY_SCHOOL_START, 20 * 60), p.getInt(KEY_SCHOOL_END, 6 * 60 + 30)),
            weekend = Curfew.Hours(p.getInt(KEY_WEEKEND_START, 21 * 60), p.getInt(KEY_WEEKEND_END, 7 * 60)),
        )
    }

    fun isEnabled(context: Context) = KidLock.prefs(context).getBoolean(KEY_ENABLED, false)

    /** The curfew state now, or null when no curfew applies (switched off, paused, or not set up). */
    fun state(context: Context, now: Long = System.currentTimeMillis()): Curfew.State? {
        if (!isEnabled(context) || KidLock.isPaused(context) || !KidLock.hasPin(context)) return null
        if (!KidLock.isDeviceOwner(context)) return null
        val extra = KidLock.prefs(context).getLong(KEY_EXTRA_UNTIL, 0)
        return Curfew.state(now, schedule(context), extra, ZoneId.systemDefault())
    }

    fun isLocked(context: Context) = state(context) is Curfew.State.Locked

    /** Gives extra time from now, or the rest of the night when [minutes] is null. */
    fun grantExtra(context: Context, minutes: Int?) {
        val now = System.currentTimeMillis()
        val until = if (minutes != null) {
            now + minutes * 60_000L
        } else {
            (state(context, now) as? Curfew.State.Locked)?.until ?: return
        }
        KidLock.prefs(context).edit().putLong(KEY_EXTRA_UNTIL, until).commit()
        refresh(context)
    }

    /**
     * Brings the device in line with the clock and sets the alarm for the next change. Safe to call at
     * any time; every trigger (alarm, boot, clock change, screen on, settings) comes through here.
     */
    fun refresh(context: Context) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val state = state(app, now)
        UnlockLog.prune(app)
        setAlarms(app, state?.let { Curfew.nextCheck(now, it) }, state?.let { Curfew.nextChange(it) })
        if (state is Curfew.State.Locked) {
            // Everything except closing the running app takes effect before the bedtime screen opens, so
            // the screen can always lock itself, even right after Resume or the first Apply.
            KidLock.applyPolicies(app, keepRunningApps = true)
            BedtimeActivity.show(app)
            handler.postDelayed({ KidLock.applyPolicies(app) }, CLOSE_APPS_DELAY_MS)
        } else {
            KidLock.applyPolicies(app)
            BedtimeActivity.closeIfOpen()
        }
    }

    /** Called by the alarm, which also goes off five minutes before curfew. */
    fun onAlarm(context: Context) {
        val now = System.currentTimeMillis()
        val next = (state(context, now) as? Curfew.State.Open)?.next
        if (next != null && next - now <= Curfew.WARNING_MS) {
            val minutes = ((next - now + 59_999) / 60_000).coerceAtLeast(1)
            val text = if (minutes == 1L) "Bedtime in 1 minute" else "Bedtime in $minutes minutes"
            Toast.makeText(context.applicationContext, text, Toast.LENGTH_LONG).show()
        }
        refresh(context)
    }

    /** 12-hour am/pm unless a parent chose 24-hour times, whatever the device's own clock uses. */
    fun uses24Hour(context: Context) = KidLock.prefs(context).getBoolean(KEY_24_HOUR, false)

    fun timeText(context: Context, millis: Long): String = format(context, millis, "")

    fun dateTimeText(context: Context, millis: Long): String = format(context, millis, "yMMMd")

    private fun format(context: Context, millis: Long, date: String): String {
        val locale = Locale.getDefault()
        val pattern = DateFormat.getBestDateTimePattern(locale, date + if (uses24Hour(context)) "Hm" else "hma")
        return SimpleDateFormat(pattern, locale).format(Date(millis))
    }

    /**
     * An exact alarm for the next check, plus an ordinary one for the next change as a backup. Android 12
     * lets anyone in Settings take exact alarms away, which cancels them; the backup still arrives, at
     * most about ten minutes late.
     */
    private fun setAlarms(context: Context, nextCheck: Long?, nextChange: Long?) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val exact = alarmIntent(context, 0)
        val backup = alarmIntent(context, 1)
        alarms.cancel(exact)
        alarms.cancel(backup)
        if (nextCheck != null && (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms())) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextCheck, exact)
        }
        if (nextChange != null) alarms.setWindow(AlarmManager.RTC_WAKEUP, nextChange, BACKUP_WINDOW_MS, backup)
    }

    private fun alarmIntent(context: Context, requestCode: Int): PendingIntent = PendingIntent.getBroadcast(
        context, requestCode, Intent(context, CurfewReceiver::class.java).setAction(CurfewReceiver.ACTION_CHECK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

/** The curfew alarm. Not exported, so only KidLock's own alarm reaches it. */
class CurfewReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_CHECK) Bedtime.onAlarm(context)
    }

    companion object {
        const val ACTION_CHECK = "com.quasslabs.kidlock.CURFEW_CHECK"
    }
}
