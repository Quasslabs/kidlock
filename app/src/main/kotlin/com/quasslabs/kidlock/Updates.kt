package com.quasslabs.kidlock

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Installs updates that the separate KidLock Updates app has downloaded. KidLock has no network code of its
 * own; it is involved because only a Device Owner may install without anyone tapping Install.
 *
 * It only ever updates the apps in [APPS] that are already installed, and only to a higher version. Android
 * itself refuses a file with a different signing key, so a tampered download cannot get in.
 */
object Updates {
    /** The apps that may be updated this way. All are published by the maker of KidLock. */
    val APPS = setOf("com.quasslabs.kidlock", "com.quasslabs.kidlock.updates", "com.quasslabs.spellwright")

    private const val KIDLOCK = "com.quasslabs.kidlock"
    private const val TAG = "Updates"
    private const val FOLDER = "updates"
    private const val KEY_LAST = "updates_last_result"

    /** Null when an update of [packageName] may go ahead, else the reason why not. */
    fun refusal(
        packageName: String,
        installed: Boolean,
        deviceOwner: Boolean,
        inSession: Boolean,
        screenOn: Boolean,
        now: Boolean,
    ): String? = when {
        packageName !in APPS -> "error: $packageName is not an app KidLock updates"
        !installed -> "error: $packageName is not installed"
        !deviceOwner -> "error: KidLock is not Device Owner"
        // Closing KidLock ends the session, and nothing would lock the device again. So this always waits.
        packageName == KIDLOCK && inSession -> "later: a session is running"
        // An update closes the app, so it waits until nobody is using the device, unless a parent asked for it.
        screenOn && !now -> "later: the screen is on"
        else -> null
    }

    /** Null when the downloaded file is a newer version of [packageName], else what is wrong with it. */
    fun wrongFile(packageName: String, foundName: String?, foundVersion: Long, installedVersion: Long): String? = when {
        foundName != packageName -> "error: the file is not $packageName"
        // Android would install the same version again, which closes the app each time.
        foundVersion <= installedVersion -> "error: $packageName $foundVersion is not newer than $installedVersion"
        else -> null
    }

    /** Where the download of [packageName] goes. */
    fun file(context: Context, packageName: String): File {
        require(packageName in APPS)
        return File(File(context.noBackupFilesDir, FOLDER).apply { mkdirs() }, "$packageName.apk")
    }

    fun clear(context: Context) {
        File(context.noBackupFilesDir, FOLDER).deleteRecursively()
    }

    /** "ready" when an update may go ahead, so nothing is downloaded in vain. */
    fun ready(context: Context, packageName: String, now: Boolean): String {
        val screenOn = context.getSystemService(PowerManager::class.java).isInteractive
        val installed = installedVersion(context, packageName) != null
        return refusal(packageName, installed, KidLock.isDeviceOwner(context), KidLock.inSession(context), screenOn, now) ?: "ready"
    }

    /** Installs the download, which is gone afterwards whatever happens. */
    fun install(context: Context, packageName: String, now: Boolean): String {
        if (packageName !in APPS) return "error: $packageName is not an app KidLock updates"
        val apk = file(context, packageName)
        return try {
            ready(context, packageName, now).takeIf { it != "ready" }
                ?: check(context, packageName, apk)
                ?: commit(context, packageName, apk)
        } finally {
            apk.delete()
        }
    }

    private fun check(context: Context, packageName: String, apk: File): String? {
        if (!apk.exists()) return "error: nothing was downloaded for $packageName"
        val found = context.packageManager.getPackageArchiveInfo(apk.path, 0)
        val installed = installedVersion(context, packageName) ?: return "error: $packageName is not installed"
        return wrongFile(packageName, found?.packageName, found?.let { version(it) } ?: 0, installed)
    }

    private fun commit(context: Context, packageName: String, apk: File): String {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(packageName) // Android refuses a file with any other name
            setSize(apk.length())
        }
        var id = -1
        return try {
            id = installer.createSession(params)
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                session.commit(resultSender(context, id, packageName))
            }
            "installing $packageName"
        } catch (e: IOException) {
            fail(installer, id, packageName, e)
        } catch (e: RuntimeException) { // refused by Android, or too many sessions
            fail(installer, id, packageName, e)
        }
    }

    private fun fail(installer: PackageInstaller, id: Int, packageName: String, e: Exception): String {
        Log.e(TAG, "$packageName not updated", e)
        if (id != -1) runCatching { installer.abandonSession(id) }
        return "error: $packageName could not be installed"
    }

    fun lastResult(context: Context): String = KidLock.prefs(context).getString(KEY_LAST, null) ?: "none yet"

    fun recordResult(context: Context, text: String) {
        Log.i(TAG, text)
        KidLock.prefs(context).edit().putString(KEY_LAST, text).apply()
    }

    private fun installedVersion(context: Context, packageName: String): Long? = try {
        version(context.packageManager.getPackageInfo(packageName, 0))
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun version(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()

    private fun resultSender(context: Context, id: Int, packageName: String) = PendingIntent.getBroadcast(
        context,
        id,
        Intent(context, UpdateResultReceiver::class.java).putExtra(UpdateResultReceiver.EXTRA_APP, packageName),
        // Android adds the result to this intent, so it cannot be immutable. It names its receiver.
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    ).intentSender
}

/** Android's answer to an update. Not exported. */
class UpdateResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = intent.getStringExtra(EXTRA_APP) ?: return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        Updates.recordResult(
            context,
            if (status == PackageInstaller.STATUS_SUCCESS) {
                "updated $app"
            } else {
                "$app not updated: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status"}"
            },
        )
    }

    companion object {
        const val EXTRA_APP = "app"
    }
}

/**
 * How the KidLock Updates app hands a download over: it writes the file to
 * content://com.quasslabs.kidlock.updates/<package>, then calls "install". Guarded by a signature permission,
 * so only an app signed with KidLock's own key can reach it.
 */
class UpdateProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val context = context ?: throw FileNotFoundException("KidLock is not ready")
        val app = uri.pathSegments.singleOrNull()
        if (mode != "w" || app == null || app !in Updates.APPS) throw FileNotFoundException("Not an update: $uri")
        return ParcelFileDescriptor.open(
            Updates.file(context, app),
            ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
        )
    }

    /**
     * "ready" and "install" take the package as [arg]; with "-now" they do not wait for the screen to be off.
     * "discard" drops the downloads and "status" tells the last result.
     */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = context ?: return result("error: KidLock is not ready")
        val token = Binder.clearCallingIdentity()
        try {
            return result(
                when (method) {
                    "ready", "ready-now" -> Updates.ready(context, arg.orEmpty(), now = method == "ready-now")
                    "install", "install-now" -> Updates.install(context, arg.orEmpty(), now = method == "install-now")
                    "discard" -> "discarded".also { Updates.clear(context) }
                    "status" -> Updates.lastResult(context)
                    else -> "error: unknown method"
                },
            )
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun result(text: String) = Bundle().apply { putString("result", text) }

    // Not a data provider: the standard methods are unused.
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
