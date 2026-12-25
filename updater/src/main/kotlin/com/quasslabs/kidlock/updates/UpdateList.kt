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
     * is not there. KidLock's own update comes last, because it may close the hand-over between the two apps.
     */
    fun newer(updates: List<Update>, installed: (String) -> Long?): List<Update> =
        updates.filter { update -> installed(update.app)?.let { update.versionCode > it } ?: false }
            .sortedBy { it.app == KIDLOCK }

    const val KIDLOCK = "com.quasslabs.kidlock"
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
