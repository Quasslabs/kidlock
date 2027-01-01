package com.quasslabs.kidlock.parent

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL

/** One child's computer. [curfew] and [link] are sentences from the server, shown as they are. */
data class Computer(
    val id: String,
    val name: String,
    val curfew: String,
    val link: String,
    val adult: Boolean,
    val job: String,
)

data class Lamp(val id: String, val name: String, val on: Boolean, val reachable: Boolean, val note: String)

/** What the server last said. [lamps] is null when the lamps did not answer. */
data class House(val computers: List<Computer>, val lamps: List<Lamp>?) {
    companion object {
        /** Throws [JSONException] when the answer is not complete. */
        fun parse(text: String): House {
            val root = JSONObject(text)
            val boys = root.getJSONArray("boys")
            val lamps = root.optJSONArray("lamps")
            return House(
                (0 until boys.length()).map { boys.getJSONObject(it) }.map {
                    Computer(it.getString("pc"), it.getString("name"), it.getString("line"), it.getString("link"),
                        it.getBoolean("adult"), it.getString("job"))
                },
                lamps?.let { list ->
                    (0 until list.length()).map { list.getJSONObject(it) }.map {
                        Lamp(it.getString("id"), it.getString("name"), it.getBoolean("on"), it.getBoolean("reachable"), it.getString("note"))
                    }
                },
            )
        }
    }
}

/** The PIN is needed: it was wrong, or this phone's key is no longer valid. */
class SignInNeeded(message: String) : Exception(message)

/** The server answered, but not with what was asked for. The message is for the parent. */
class HouseProblem(message: String) : IOException(message)

/** Talks to the house server at [address], which ends in "/". Blocks, so never use it on the main thread. */
class HouseServer(private val address: String, private val token: String?) {

    /** A key for this phone, in exchange for the PIN. */
    fun signIn(pin: String): String {
        val (code, text) = send("/login", JSONObject().put("pin", pin))
        if (code == 200) return read { JSONObject(text).getString("token") }
        if (code != 403) throw HouseProblem("the server answered $code")
        val wait = read { JSONObject(text).getInt("wait") }
        throw SignInNeeded(if (wait > 0) "Too many wrong PINs. Try again in $wait seconds." else "Wrong PIN.")
    }

    fun signOut() {
        send("/logout", JSONObject())
    }

    fun look(): House = house(send("", null))

    fun act(computer: String, action: String): House = house(send("/act", JSONObject().put("pc", computer).put("action", action)))

    fun lamp(lamp: String, on: Boolean): House {
        val answer = send("/lamp", JSONObject().put("lamp", lamp).put("on", on))
        if (answer.first == 502) throw HouseProblem("the lamps did not answer")
        return house(answer)
    }

    private fun house(answer: Pair<Int, String>): House = when (answer.first) {
        200 -> read { House.parse(answer.second) }
        401 -> throw SignInNeeded("Type your PIN again.")
        else -> throw HouseProblem("the server answered ${answer.first}")
    }

    private fun <T> read(json: () -> T): T = try {
        json()
    } catch (e: JSONException) {
        throw HouseProblem("the server's answer was not readable")
    }

    private fun send(path: String, body: JSONObject?): Pair<Int, String> {
        val connection = URL(address + "api/parent" + path).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false // a redirect could take the key out of the home network
            connection.connectTimeout = CONNECT_MS
            connection.readTimeout = READ_MS
            connection.useCaches = false
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                val data = body.toString().toByteArray()
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                // A fixed length also stops Android from sending a request twice, which would add time twice.
                connection.setFixedLengthStreamingMode(data.size)
                connection.outputStream.use { it.write(data) }
            }
            val code = connection.responseCode
            val stream = if (code < 400) connection.inputStream else connection.errorStream
            return code to (stream?.use { it.readBytes().decodeToString() } ?: "")
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val CONNECT_MS = 5_000
        const val READ_MS = 12_000 // longer than the server waits for the lamps
    }
}

/** The address of the house server. The same rule as ServerAddress in the updater, which is a separate app. */
object HouseAddress {
    /** The cleaned address, ending in "/", or null when it is not acceptable. http is only for the home network. */
    fun clean(text: String): String? {
        val typed = text.trim()
        val uri = try {
            URI(if ("://" in typed) typed else "http://$typed")
        } catch (e: URISyntaxException) {
            return null
        }
        val host = uri.host ?: return null
        if (uri.userInfo != null || uri.query != null || uri.fragment != null) return null
        val allowed = uri.scheme == "https" || (uri.scheme == "http" && isAtHome(host))
        return if (allowed) uri.toString().trimEnd('/') + "/" else null
    }

    /** True for private IPv4 addresses and .local names. */
    private fun isAtHome(host: String): Boolean {
        if (host.endsWith(".local", ignoreCase = true)) return true
        val parts = host.split(".").map { part -> part.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == part } ?: return false }
        if (parts.size != 4) return false
        return parts[0] == 10 || (parts[0] == 192 && parts[1] == 168) || (parts[0] == 172 && parts[1] in 16..31)
    }
}
