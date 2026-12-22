package com.quasslabs.kidlock

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import java.io.File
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

    private const val FOLDER = "unlocks"
    private const val LOG_FILE = "log.tsv"
    private val worker by lazy { Handler(HandlerThread("unlock-log").apply { start() }.looper) }

    /** Splits entries into those to keep and those older than 90 days. */
    fun expired(entries: List<UnlockEntry>, now: Long): Pair<List<UnlockEntry>, List<UnlockEntry>> =
        entries.partition { now - it.time <= KEEP_MS }

    fun photosEnabled(context: Context) = KidLock.prefs(context).getBoolean(KEY_PHOTOS, false)

    fun folder(context: Context) = File(context.filesDir, FOLDER)

    /** Adds an entry when it is curfew hours now. The entry is saved first; the photo follows if it works. */
    fun record(context: Context, what: String, how: String, withPhoto: Boolean) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        if (!Bedtime.isEnabled(app) || KidLock.isPaused(app)) return
        // No extra time here: hours a parent has opened early still count.
        if (Curfew.state(now, Bedtime.schedule(app), 0, ZoneId.systemDefault()) !is Curfew.State.Locked) return
        val photo = if (withPhoto && photosEnabled(app)) "$now.jpg" else ""
        worker.post {
            append(app, UnlockEntry(now, what, how, photo))
            if (photo.isNotEmpty()) UnlockCamera.capture(app, File(folder(app), photo), worker)
        }
    }

    /** The log, newest first. */
    fun entries(context: Context): List<UnlockEntry> = read(context).sortedByDescending { it.time }

    @Synchronized
    private fun read(context: Context): List<UnlockEntry> {
        val file = File(folder(context), LOG_FILE)
        return if (file.exists()) file.readLines().mapNotNull { UnlockEntry.decode(it) } else emptyList()
    }

    @Synchronized
    private fun append(context: Context, entry: UnlockEntry) {
        val folder = folder(context).apply { mkdirs() }
        val file = File(folder, LOG_FILE)
        val (keep, old) = expired(read(context), entry.time)
        if (old.isEmpty()) {
            // The leading newline ends a line that a dead battery may have cut short.
            file.appendText("\n" + entry.encode() + "\n")
            return
        }
        val next = File(folder, "$LOG_FILE.new")
        next.writeText((keep + entry).joinToString("\n", postfix = "\n") { it.encode() })
        if (next.renameTo(file)) old.filter { it.photo.isNotEmpty() }.forEach { File(folder, it.photo).delete() }
    }
}
