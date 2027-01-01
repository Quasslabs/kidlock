package com.quasslabs.kidlock.updates

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.util.Log
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Timer
import kotlin.concurrent.schedule

/**
 * Carries recovery requests and answers between KidLock, which has no network access, and a server at home.
 * KidLock checks the signature, so this only moves text. Guarded by KidLock's own signature permission.
 *
 * Runs before the first unlock after a restart too, so nothing here may read this app's settings by then.
 */
class RemoteProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = context ?: return Bundle()
        Updater.keepScheduled(context)
        val address = ServerAddress.clean(arg.orEmpty())?.trimEnd('/')
        val text = when {
            address == null -> "error: address not accepted"
            method == "check-address" -> "ok"
            method == "fetch" -> exchange(address, null)
            method == "report" -> if (exchange(address, extras?.getString("text").orEmpty()) != null) "ok" else null
            else -> "error: unknown method"
        }
        return Bundle().apply { putString("result", text) }
    }

    /** The answer, or null when there is none. Sends [text] when it is given. */
    private fun exchange(address: String, text: String?): String? = try {
        val connection = URL(address).openConnection() as HttpURLConnection
        // The timeouts below are per read, so a server that sends a byte now and then could hold this up for hours.
        val limit = Timer(true)
        limit.schedule(MOST_MS) { connection.disconnect() }
        try {
            connection.instanceFollowRedirects = false // a redirect could leave the home network
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.useCaches = false
            if (text != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(text.toByteArray()) }
            }
            if (connection.responseCode == 200) connection.inputStream.use { it.readUpTo(MAX_SIZE) } else null
        } finally {
            limit.cancel()
            connection.disconnect()
        }
    } catch (e: IOException) { // away from home, or the server is off
        Log.d("KidLockUpdates", "No answer: ${e.message}")
        null
    }

    /** Null when there is more than [most] bytes. */
    private fun java.io.InputStream.readUpTo(most: Int): String? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        while (out.size() <= most) {
            val count = read(buffer)
            if (count < 0) return out.toByteArray().decodeToString()
            out.write(buffer, 0, count)
        }
        return null
    }

    // Not a data provider: the standard methods are unused.
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    private companion object {
        const val TIMEOUT_MS = 5_000
        const val MOST_MS = 12_000L
        const val MAX_SIZE = 8 * 1024
    }
}
