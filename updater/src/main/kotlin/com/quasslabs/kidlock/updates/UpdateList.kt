package com.quasslabs.kidlock.updates

import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.net.URISyntaxException

/** One app on the server. [file] is a plain file name next to the list. */
data class Update(val app: String, val versionCode: Long, val file: String, val sha256: String, val size: Long)

/** Reads updates.json. Kept free of Android types so it can be unit tested. */
object UpdateList {
    const val NAME = "updates.json"

    /** No app here comes near this; it keeps a broken server from filling the device. */
    const val MAX_SIZE = 400L * 1024 * 1024

    private val FILE = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,120}\\.apk")
    private val SHA256 = Regex("[0-9a-f]{64}")

    /** Entries that are not complete and valid are left out. Null when the list itself is not readable. */
    fun parse(text: String): List<Update>? = try {
        val apps = JSONObject(text).getJSONArray("apps")
        (0 until apps.length()).mapNotNull { apps.optJSONObject(it) }.map {
            Update(it.optString("package"), it.optLong("versionCode"), it.optString("file"), it.optString("sha256"), it.optLong("size"))
        }.filter {
            it.app.isNotEmpty() && it.versionCode > 0 && it.size in 1..MAX_SIZE && FILE.matches(it.file) && SHA256.matches(it.sha256)
        }
    } catch (e: JSONException) {
        null
    }

    /**
     * The updates that are newer than what is installed, given each app's [installed] version or null when it
     * is not there. This app and then KidLock come last, because their updates end the check.
     */
    fun newer(updates: List<Update>, installed: (String) -> Long?): List<Update> =
        updates.filter { update -> installed(update.app)?.let { update.versionCode > it } ?: false }
            .sortedBy { if (it.app == KIDLOCK) 2 else if (it.app == THIS_APP) 1 else 0 }

    /**
     * Whether to try [version] now, given the last version tried and when. A version that did not get installed
     * is tried once a day, so a file Android refuses is not downloaded every hour.
     */
    fun isDue(version: Long, triedVersion: Long, triedAt: Long, now: Long): Boolean =
        version != triedVersion || now - triedAt !in 0 until RETRY_MS

    const val KIDLOCK = "com.quasslabs.kidlock"
    const val THIS_APP = "com.quasslabs.kidlock.updates"
    const val RETRY_MS = 24 * 60 * 60_000L
}

/** The address of the folder with the updates. */
object ServerAddress {
    /** The cleaned address, ending in "/", or null when it is not acceptable. http is only for the home network. */
    fun clean(text: String): String? {
        val uri = try {
            URI(text.trim())
        } catch (e: URISyntaxException) {
            return null
        }
        val host = uri.host ?: return null
        if (uri.userInfo != null || uri.query != null || uri.fragment != null) return null
        val allowed = when (uri.scheme) {
            "https" -> true
            "http" -> isAtHome(host)
            else -> false
        }
        return if (allowed) uri.toString().trimEnd('/') + "/" else null
    }

    /** True for private IPv4 addresses and .local names. */
    fun isAtHome(host: String): Boolean {
        if (host.endsWith(".local", ignoreCase = true)) return true
        val parts = host.split(".").map { part -> part.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == part } ?: return false }
        if (parts.size != 4) return false
        return parts[0] == 10 || (parts[0] == 192 && parts[1] == 168) || (parts[0] == 172 && parts[1] in 16..31)
    }
}
