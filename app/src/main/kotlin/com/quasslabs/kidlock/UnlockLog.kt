package com.quasslabs.kidlock

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.time.ZoneId

/** One line of the unlock log. [photo] is a file name in the log folder, or empty. */
data class UnlockEntry(val time: Long, val what: String, val how: String, val photo: String) {
    fun encode() = listOf(time.toString(), what, how, photo).joinToString("\t") { it.replace(Regex("[\t\r\n]"), " ") }

    companion object {
        /** Null for a line that is not an entry, such as one cut short by a dead battery. */
        fun decode(line: String): UnlockEntry? {
            val parts = line.split("\t")
            val time = parts[0].toLongOrNull()
            return if (parts.size == 4 && time != null) UnlockEntry(time, parts[1], parts[2], parts[3]) else null
        }
    }
}

/**
 * Records every parent unlock, extra time and wrong PIN during curfew hours, including the hours a parent
 * has already opened with extra time. Entries stay for 90 days and KidLock offers no way to delete them.
 * They live in the app's private storage, which Android will not clear for a Device Owner.
 */
object UnlockLog {
    const val KEY_PHOTOS = "unlock_photos"
    const val KEEP_MS = 90L * 24 * 60 * 60_000

    private const val CONFIRM_MS = 7L * 24 * 60 * 60_000
    private const val KEY_WAITED = "log_expiry_waited"
    private const val KEY_WAIT_LAST = "log_expiry_last_look"
    private const val KEY_WAIT_STARTED = "log_expiry_started"
    private const val TAG = "UnlockLog"
    private const val FOLDER = "unlocks"
    private const val LOG_FILE = "log.tsv"
    private val worker by lazy { Handler(HandlerThread("unlock-log").apply { start() }.looper) }

    /**
     * Before this date the clock was wrong, for example after the battery ran flat. When such an entry was
     * really made is unknown, so it never expires.
     */
    private const val CLOCK_FLOOR_MS = 1_767_225_600_000L // 2026-01-01 UTC

    /** Splits entries into those to keep and those older than 90 days. */
    fun expired(entries: List<UnlockEntry>, now: Long): Pair<List<UnlockEntry>, List<UnlockEntry>> =
        entries.partition { it.time < CLOCK_FLOOR_MS || now - it.time <= KEEP_MS }

    /**
     * The wait before old entries are removed. Only entries that were already too old at [startedAt] may go:
     * one that looks old since then, because the clock jumped ahead, needs a wait of its own.
     */
    data class Wait(val startedAt: Long, val waited: Long, val lastElapsed: Long)

    /** The wait after another look at the clock, or a new one when [before] is null. */
    fun look(before: Wait?, now: Long, elapsed: Long): Wait = if (before == null) {
        Wait(now, 0, elapsed)
    } else {
        // A clock that was ahead when the wait began has been corrected since, so the earlier date counts.
        Wait(minOf(before.startedAt, now), waited(before.waited, before.lastElapsed, elapsed), elapsed)
    }

    /**
     * Time the device has really run since entries first looked expired: [waited] so far, plus what passed
     * since the last look. [lastElapsed] is larger than [elapsed] after a restart, which begins at zero.
     */
    fun waited(waited: Long, lastElapsed: Long, elapsed: Long): Long =
        waited + if (elapsed >= lastElapsed) elapsed - lastElapsed else elapsed

    fun photosEnabled(context: Context) = KidLock.prefs(context).getBoolean(KEY_PHOTOS, false)

    fun folder(context: Context) = File(context.filesDir, FOLDER)

    /**
     * Adds an entry when it is curfew hours now. It is on disk before this returns, so nobody can unlock,
     * restart the device and leave no trace. If it cannot be written, for example because storage is full,
     * the unlock still goes ahead: a parent must never be locked out by the log.
     * [picture] is saved as the photo when the face check already took one; otherwise the camera takes it.
     */
    fun record(context: Context, what: String, how: String, withPhoto: Boolean, picture: Bitmap? = null) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        if (!Bedtime.isEnabled(app) || KidLock.isPaused(app)) return
        // No extra time here: hours a parent has opened early still count.
        if (Curfew.state(now, Bedtime.schedule(app), 0, ZoneId.systemDefault()) !is Curfew.State.Locked) return
        val photo = if (withPhoto && photosEnabled(app)) "$now.jpg" else ""
        try {
            append(app, UnlockEntry(now, what, how, photo))
        } catch (e: IOException) {
            Log.e(TAG, "Entry not saved", e)
        }
        if (photo.isEmpty()) return
        val file = File(folder(app), photo)
        worker.post {
            if (picture == null) {
                UnlockCamera.capture(app, file, worker)
            } else {
                try {
                    file.writeBytes(FaceCamera.jpeg(picture))
                } catch (e: IOException) {
                    Log.e(TAG, "Photo not saved", e)
                }
            }
        }
    }

    /**
     * Removes entries and photos older than 90 days. Runs whether or not curfew is on, but not while
     * paused, when anyone can change the clock.
     */
    fun prune(context: Context) {
        val app = context.applicationContext
        if (KidLock.isPaused(app)) return
        worker.post {
            try {
                removeExpired(app, System.currentTimeMillis())
            } catch (e: IOException) {
                Log.e(TAG, "Old entries not removed", e)
            }
        }
    }

    /** The log, newest first. */
    fun entries(context: Context): List<UnlockEntry> = try {
        read(context).sortedByDescending { it.time }
    } catch (e: IOException) {
        Log.e(TAG, "Log not readable", e)
        emptyList()
    }

    private fun file(context: Context) = AtomicFile(File(folder(context).apply { mkdirs() }, LOG_FILE))

    @Synchronized
    private fun read(context: Context): List<UnlockEntry> {
        val file = file(context)
        // openRead() also recovers the previous version if a cleanup was cut short.
        val text = try {
            file.openRead().use { it.readBytes().decodeToString() }
        } catch (e: FileNotFoundException) {
            return emptyList()
        }
        return text.lines().mapNotNull { UnlockEntry.decode(it) }
    }

    @Synchronized
    private fun append(context: Context, entry: UnlockEntry) {
        read(context) // finishes an interrupted cleanup before the file is added to
        FileOutputStream(file(context).baseFile, true).use {
            // The leading newline ends a line that a dead battery may have cut short.
            it.write("\n${entry.encode()}\n".toByteArray())
            it.fd.sync()
        }
    }

    private fun endWait(prefs: SharedPreferences) =
        prefs.edit().remove(KEY_WAITED).remove(KEY_WAIT_LAST).remove(KEY_WAIT_STARTED).apply()

    @Synchronized
    private fun removeExpired(context: Context, now: Long) {
        val entries = read(context)
        val prefs = KidLock.prefs(context)
        if (expired(entries, now).second.isEmpty()) {
            if (prefs.contains(KEY_WAITED)) endWait(prefs)
            return
        }
        // Setting the clock ahead makes every entry look old. Only a further week of running time, which
        // nobody can set, removes them; by then a wrong clock has been noticed or corrected.
        val elapsed = SystemClock.elapsedRealtime()
        // A wait begun by an older version has no start date, so it begins again.
        val before = if (prefs.contains(KEY_WAITED) && prefs.contains(KEY_WAIT_STARTED)) {
            Wait(prefs.getLong(KEY_WAIT_STARTED, now), prefs.getLong(KEY_WAITED, 0), prefs.getLong(KEY_WAIT_LAST, 0))
        } else {
            null
        }
        val wait = look(before, now, elapsed)
        if (wait.waited < CONFIRM_MS) {
            prefs.edit().putLong(KEY_WAIT_STARTED, wait.startedAt).putLong(KEY_WAITED, wait.waited)
                .putLong(KEY_WAIT_LAST, wait.lastElapsed).apply()
            return
        }
        endWait(prefs)
        val (keep, old) = expired(entries, wait.startedAt)
        if (old.isEmpty()) return
        val file = file(context)
        val out = file.startWrite()
        try {
            out.write(keep.joinToString("\n", postfix = "\n") { it.encode() }.toByteArray())
        } catch (e: IOException) {
            file.failWrite(out)
            throw e
        }
        file.finishWrite(out)
        old.filter { it.photo.isNotEmpty() }.forEach { File(folder(context), it.photo).delete() }
    }
}
