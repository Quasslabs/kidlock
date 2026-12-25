package com.quasslabs.kidlock.updates

import android.app.Activity
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.widget.Button
import android.widget.EditText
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
    private const val MAX_LIST = 64 * 1024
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
    fun check(context: Context, now: Boolean): String {
        val result = try {
            run(context, now)
        } catch (e: IOException) {
            Log.w(TAG, "Check failed", e)
            "The server did not answer: ${e.message}"
        } catch (e: SecurityException) {
            Log.w(TAG, "KidLock refused", e)
            "KidLock does not accept updates from this app"
        }
        Log.i(TAG, result)
        val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date())
        prefs(context).edit().putString(KEY_LAST, "$time: $result").commit()
        return result
    }

    private fun run(context: Context, now: Boolean): String {
        val server = server(context) ?: return "No server address yet"
        val text = open(server + UpdateList.NAME) { stream, _ ->
            val bytes = stream.readNBytesUpTo(MAX_LIST + 1)
            if (bytes.size > MAX_LIST) throw IOException("the list is too long")
            bytes.decodeToString()
        }
        val updates = UpdateList.parse(text) ?: return "The list on the server is not readable"
        val newer = UpdateList.newer(updates) { installedVersion(context, it) }
        if (newer.isEmpty()) return "Everything is up to date"
        return newer.joinToString("; ") { fetch(context, server, it, now) }
    }

    private fun fetch(context: Context, server: String, update: Update, now: Boolean): String {
        // Ask first, so an update that has to wait is not downloaded every hour.
        val ready = ask(context, "ready", update.app, now)
        if (ready != "ready") return ready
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
                    digest.update(buffer, 0, count)
                    out.write(buffer, 0, count)
                }
            }
        }
        val sum = digest.digest().joinToString("") { "%02x".format(it) }
        if (size != update.size || sum != update.sha256) {
            ask(context, "discard", null, now)
            return "${update.app}: the download was damaged"
        }
        return ask(context, "install", update.app, now)
    }

    private fun ask(context: Context, what: String, app: String?, now: Boolean): String {
        val method = if (now && what != "discard") "$what-now" else what
        return context.contentResolver.call(kidLock, method, app, null)?.getString("result") ?: "KidLock did not answer"
    }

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

    private fun java.io.InputStream.readNBytesUpTo(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() < limit) {
            val count = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (count < 0) break
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }
}

/** The regular check. */
class UpdateJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread(name = "updates") {
            Updater.check(applicationContext, now = false)
            jobFinished(params, false)
        }
        return true
    }

    /** Try again later when Wi-Fi went away halfway. */
    override fun onStopJob(params: JobParameters) = true
}

/** One screen: where the server is, the last result, and a button to update straight away. */
class UpdatesActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val address = EditText(this).apply {
            hint = "http://192.168.1.10:8080/tablets/"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(Updater.server(this@UpdatesActivity).orEmpty())
        }
        status = TextView(this).apply { textSize = 18f }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setPadding(pad, pad, pad, pad)
            addView(TextView(context).apply { text = "Folder with the updates, on a computer at home:" })
            addView(address)
            addView(Button(context).apply {
                text = "Save"
                setOnClickListener {
                    status.text = if (Updater.setServer(context, address.text.toString())) {
                        "Saved. It checks about once an hour on Wi-Fi."
                    } else {
                        "Use an https address, or an http address inside your home network."
                    }
                }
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
        status.text = Updater.lastCheck(this)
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
            "status" -> "server=${Updater.server(context)}; last=${Updater.lastCheck(context)}"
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
