package com.quasslabs.kidlock.parent

import org.json.JSONException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class HouseTest {
    private val view = """{"now":"x","boys":[{"pc":"a","name":"Ann","line":"Locked now.","link":"On.","adult":true,
        "job":"Film, until 11:00 PM","on":true}],"lamps":[{"id":"dad","name":"Dad light","on":true,"reachable":false,"note":"On a call"}]}"""
    private val socket = ServerSocket(0)
    private val asked = CopyOnWriteArrayList<String>()

    @After
    fun close() = socket.close()

    /** Answers one request with [code] and [body], and keeps what was asked. */
    private fun server(code: Int, body: String, token: String? = "key"): HouseServer {
        thread(isDaemon = true) {
            socket.accept().use { s ->
                val input = s.getInputStream().bufferedReader()
                val head = generateSequence { input.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                val size = head.firstOrNull { it.startsWith("Content-Length", true) }?.substringAfter(":")?.trim()?.toInt() ?: 0
                asked += head
                asked += String(CharArray(size) { input.read().toChar() })
                s.getOutputStream().write("HTTP/1.1 $code x\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
            }
        }
        return HouseServer("http://127.0.0.1:${socket.localPort}/curfew/", token)
    }

    @Test
    fun readsTheServersAnswer() {
        val house = House.parse(view)
        assertEquals(listOf(Computer("a", "Ann", "Locked now.", "On.", true, "Film, until 11:00 PM")), house.computers)
        assertEquals(listOf(Lamp("dad", "Dad light", true, false, "On a call")), house.lamps)
        assertNull(House.parse("""{"boys":[],"lamps":null}""").lamps)
        assertThrows(JSONException::class.java) { House.parse("{}") }
    }

    @Test
    fun sendsTheKeyAndTheAction() {
        server(200, view).act("a", "add30")
        assertEquals("POST /curfew/api/parent/act HTTP/1.1", asked.first())
        assertTrue("Authorization: Bearer key" in asked)
        assertEquals("add30", JSONObject(asked.last()).getString("action"))
    }

    @Test
    fun signsIn() {
        assertEquals("abc", server(200, """{"token":"abc"}""", null).signIn("2580"))
        assertTrue(asked.none { it.startsWith("Authorization") })
    }

    @Test
    fun tellsWrongPinFromLockout() {
        assertEquals("Wrong PIN.", assertThrows(SignInNeeded::class.java) { server(403, """{"wait":0}""").signIn("1") }.message)
        assertTrue("60" in assertThrows(SignInNeeded::class.java) { server(403, """{"wait":60}""").signIn("1") }.message!!)
    }

    @Test
    fun onlyAnExpiredKeyAsksForThePin() {
        assertThrows(SignInNeeded::class.java) { server(401, "{}").look() }
        assertThrows(HouseProblem::class.java) { server(502, view).lamp("dad", true) }
        assertThrows(HouseProblem::class.java) { server(200, "<html>").look() }
        assertThrows(HouseProblem::class.java) { server(303, "").look() }
    }

    @Test
    fun acceptsPlainHttpOnlyAtHome() {
        assertEquals("http://192.168.1.10:8080/curfew/", HouseAddress.clean(" 192.168.1.10:8080/curfew "))
        assertEquals("http://house.local/", HouseAddress.clean("http://house.local/"))
        assertEquals("https://example.com/a/", HouseAddress.clean("https://example.com/a"))
        for (bad in listOf("", "http://example.com/", "example.com", "http://8.8.8.8/", "ftp://192.168.1.1/",
            "http://192.168.1.1@example.com/", "http://192.168.1.1.example.com/", "http://192.168.1.1/?a=b")) {
            assertNull(bad, HouseAddress.clean(bad))
        }
    }
}
