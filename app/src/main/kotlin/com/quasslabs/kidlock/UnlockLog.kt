package com.quasslabs.kidlock

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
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

    fun photosEnabled(context: Context) = KidLock.prefs(context).getBoolean(KEY_PHOTOS, false)

    fun folder(context: Context) = File(context.filesDir, FOLDER)

    /**
     * Adds an entry when it is curfew hours now. It is on disk before this returns, so nobody can unlock,
     * restart the device and leave no trace. If it cannot be written, for example because storage is full,
     * the unlock still goes ahead: a parent must never be locked out by the log.
     */
    fun record(context: Context, what: String, how: String, withPhoto: Boolean) {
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
        if (photo.isNotEmpty()) worker.post { UnlockCamera.capture(app, File(folder(app), photo), worker) }
    }

    /** Removes entries and photos older than 90 days. Runs whether or not curfew is on. */
    fun prune(context: Context) {
        val app = context.applicationContext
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

    @Synchronized
    private fun removeExpired(context: Context, now: Long) {
        val (keep, old) = expired(read(context), now)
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
