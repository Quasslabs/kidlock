package com.quasslabs.kidlock.updates

import android.app.Activity
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import kotlin.concurrent.thread

/** Fetches updates from a computer at home and hands them to KidLock, which installs them. */
object Updater {
    private const val TAG = "KidLockUpdates"
    private const val KEY_SERVER = "server"
    private const val KEY_LAST = "last_check"
    private const val JOB_ID = 1
    private const val EVERY_MS = 60 * 60_000L
    private const val TIMEOUT_MS = 20_000
    private const val SPARE = 200L * 1024 * 1024
    private const val MAX_CHECK_MS = 20 * 60_000L
    private const val MAX_LIST = 64 * 1024

    /** One check, which ends when its time is up or when [stopped] says so, for example because Wi-Fi went away. */
    private class Limit(private val stopped: () -> Boolean) {
        private val deadline = SystemClock.elapsedRealtime() + MAX_CHECK_MS

        fun verify() {
            if (stopped()) throw IOException("stopped")
            if (SystemClock.elapsedRealtime() > deadline) throw IOException("it took too long")
        }
    }
    private val kidLock = Uri.parse("content://com.quasslabs.kidlock.updates")

    private fun prefs(context: Context) = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

    fun server(context: Context): String? = prefs(context).getString(KEY_SERVER, null)

    /** Saves the address and starts the regular check. False when the address is not acceptable. */
    fun setServer(context: Context, text: String): Boolean {
        val address = ServerAddress.clean(text) ?: return false
        prefs(context).edit().putString(KEY_SERVER, address).commit()
        schedule(context)
        return true
    }

    /** Android drops the regular check in some cases, such as when this app is updated. Without it nothing is ever updated. */
    fun keepScheduled(context: Context) {
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) return // the address cannot be read yet
        if (server(context) == null) return
        if (context.getSystemService(JobScheduler::class.java).getPendingJob(JOB_ID) == null) schedule(context)
    }

    fun lastCheck(context: Context): String = prefs(context).getString(KEY_LAST, null) ?: "Not checked yet"

    private fun schedule(context: Context) {
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, UpdateJob::class.java))
            .setPeriodic(EVERY_MS)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setPersisted(true)
            .build()
        context.getSystemService(JobScheduler::class.java).schedule(job)
    }

    /**
     * Looks for updates and installs them. Without [now], KidLock puts an update off while the screen is on.
     * Blocks, so never call it on the main thread. Only one check runs at a time.
     */
    @Synchronized
    fun check(context: Context, now: Boolean, stopped: () -> Boolean = { false }): String {
        // It may have waited for another check, and been stopped meanwhile.
        if (stopped()) return "stopped"
        val limit = Limit(stopped)
        val result = try {
            run(context, now, limit)
        } catch (e: IOException) {
            Log.w(TAG, "Check failed", e)
            "The server did not answer: ${e.message}"
        } catch (e: SecurityException) {
            Log.w(TAG, "KidLock refused", e)
            "KidLock does not accept updates from this app"
        } catch (e: RuntimeException) { // for example a KidLock too old to take updates
            Log.w(TAG, "Check failed", e)
            "The check failed: ${e.message}"
        }
        Log.i(TAG, result)
        val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date())
        prefs(context).edit().putString(KEY_LAST, "$time: $result").commit()
        return result
    }

    private fun run(context: Context, now: Boolean, limit: Limit): String {
        val server = server(context) ?: return "No server address yet"
        val text = open(server + UpdateList.NAME) { stream, _ ->
            val bytes = stream.readNBytesUpTo(MAX_LIST + 1, limit)
            if (bytes.size > MAX_LIST) throw IOException("the list is too long")
            bytes.decodeToString()
        }
        val updates = UpdateList.parse(text) ?: return "The list on the server is not readable"
        val newer = UpdateList.newer(updates) { installedVersion(context, it) }
        if (newer.isEmpty()) return "Everything is up to date"
        return newer.joinToString("; ") { update ->
            val tried = prefs(context).getString("tried ${update.app}", null)?.split(" ")?.mapNotNull { it.toLongOrNull() }
            if (!now && tried?.size == 2 && !UpdateList.isDue(update.versionCode, tried[0], tried[1], System.currentTimeMillis())) {
                "${update.app} ${update.versionCode} was not installed; next try tomorrow. ${kidLockResult(context)}"
            } else {
                // One file that is missing must not keep the other apps from being updated.
                try {
                    fetch(context, server, update, now, limit)
                } catch (e: IOException) {
                    Log.w(TAG, "${update.app} not fetched", e)
                    "${update.app}: ${e.message}"
                }
            }
        }
    }

    /** What Android said about the last update KidLock tried. */
    fun kidLockResult(context: Context): String = try {
        "Last install: ${ask(context, "status", null)}"
    } catch (e: RuntimeException) {
        "KidLock did not answer"
    }

    private fun fetch(context: Context, server: String, update: Update, now: Boolean, limit: Limit): String {
        // Ask first, so an update that has to wait is not downloaded every hour.
        val ready = ask(context, if (now) "ready-now" else "ready", update.app)
        if (ready != "ready") return ready
        // The download, Android's copy of it, and the installed app all need room.
        if (context.filesDir.usableSpace < 3 * update.size + SPARE) return "${update.app}: not enough free space"
        var complete = false
        try {
            complete = download(context, server, update, limit)
        } finally {
            if (!complete) ask(context, "discard", null)
        }
        // Noted for a damaged file too, or it would be downloaded again every hour.
        prefs(context).edit().putString("tried ${update.app}", "${update.versionCode} ${System.currentTimeMillis()}").commit()
        if (!complete) return "${update.app}: the download was damaged"
        val answer = ask(context, if (now) "install-now" else "install", update.app)
        // Someone turned the screen on meanwhile. That was no real try, so the next check may try again.
        if (answer.startsWith("later")) prefs(context).edit().remove("tried ${update.app}").commit()
        return answer
    }

    /** False when the file is not the one on the list. */
    private fun download(context: Context, server: String, update: Update, limit: Limit): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        open(server + update.file) { stream, _ ->
            val target = context.contentResolver.openOutputStream(Uri.withAppendedPath(kidLock, update.app), "w")
                ?: throw IOException("KidLock is not there")
            target.use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    size += count
                    if (size > update.size) break
                    limit.verify()
                    digest.update(buffer, 0, count)
                    out.write(buffer, 0, count)
                }
            }
        }
        return size == update.size && digest.digest().joinToString("") { "%02x".format(it) } == update.sha256
    }

    private fun ask(context: Context, method: String, app: String?): String =
        context.contentResolver.call(kidLock, method, app, null)?.getString("result") ?: "KidLock did not answer"

    private fun installedVersion(context: Context, app: String): Long? = try {
        val info = context.packageManager.getPackageInfo(app, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun <T> open(address: String, use: (java.io.InputStream, HttpURLConnection) -> T): T {
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false // a redirect could leave the home network
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.useCaches = false
            if (connection.responseCode != 200) throw IOException("status ${connection.responseCode}")
            return connection.inputStream.use { use(it, connection) }
        } finally {
            connection.disconnect()
        }
    }

    private fun java.io.InputStream.readNBytesUpTo(most: Int, limit: Limit): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() < most) {
            limit.verify()
            val count = read(buffer, 0, minOf(buffer.size, most - out.size()))
            if (count < 0) break
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }
}

/** Starts the regular check again after this app was updated, which ends it. */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) Updater.keepScheduled(context)
    }
}

/** The regular check. */
class UpdateJob : JobService() {
    @Volatile private var stopped = false

    override fun onStartJob(params: JobParameters): Boolean {
        stopped = false
        thread(name = "updates") {
            Updater.check(applicationContext, now = false) { stopped }
            jobFinished(params, false)
        }
        return true
    }

    /** Wi-Fi went away halfway: stop, and let Android try again later. */
    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        return true
    }
}

/**
 * One screen: where the server is, the last result, and a button to update straight away. The address cannot
 * be changed here, because a child may get to this screen between sessions. See [SetupProvider].
 */
class UpdatesActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()
        status = TextView(this).apply { textSize = 18f }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setPadding(pad, pad, pad, pad)
            addView(TextView(context).apply {
                text = Updater.server(context)?.let { "Updates come from $it" } ?: "Set the server from a computer. See the KidLock README."
            })
            addView(Button(context).apply {
                text = "Update now"
                setOnClickListener { button ->
                    button.isEnabled = false
                    status.text = "Checking..."
                    thread {
                        val result = Updater.check(applicationContext, now = true)
                        runOnUiThread {
                            button.isEnabled = true
                            status.text = result
                        }
                    }
                }
            })
            addView(status)
        })
    }

    override fun onResume() {
        super.onResume()
        status.text = "${Updater.lastCheck(this)}\n${Updater.kidLockResult(this)}"
    }
}

/**
 * Setup from a computer:
 *
 *   adb shell content call --uri content://com.quasslabs.kidlock.updates.setup --method set-server --arg <address>
 *
 * Also "check" (update now) and "status". The manifest lets only the adb shell in.
 */
class SetupProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = context ?: return Bundle()
        val text = when (method) {
            "set-server" -> if (Updater.setServer(context, arg.orEmpty())) "server saved" else "error: address not accepted"
            "check" -> Updater.check(context, now = true)
            "status" -> "server=${Updater.server(context)}; last=${Updater.lastCheck(context)}; ${Updater.kidLockResult(context)}"
            else -> "error: use set-server, check or status"
        }
        return Bundle().apply { putString("result", text) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
