package com.quasslabs.kidlock

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class RemoteRequestTest {
    // Made by tools/remote.py with throwaway keys, so this also checks that both sides agree on the format.
    private val publicKey = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEP0jE6xeN2Waj4qD7Pzr/4KQFlG/nmRGfyYWL9HPUdjZJZO4DuEaoE7pgCHGi1diNnkiFiMgl78JZNYOC9Z9Ltw=="
    private val fromTool = """{"body": "eyJkZXZpY2UiOiAiYWFiYiIsICJpZCI6IDE4MDAwMDAwMDAwMDAsICJhY3Rpb24iOiAidW5sb2NrIiwgImV4cGlyZXMiOiAxODAwMDAzNjAwMDAwfQ==", "sig": "MEYCIQDJc9peSwDySEKUrqeCfT1RSKLObzM4ZeC2AOR7KkveqAIhAJNqThmRJ+qP8+Q145emwQNKao+7ZKXV6qc+U149pzl5"}"""
    private val withAnotherKey = """{"body": "eyJkZXZpY2UiOiAiYWFiYiIsICJpZCI6IDE4MDAwMDAwMDAwMDAsICJhY3Rpb24iOiAidW5sb2NrIiwgImV4cGlyZXMiOiAxODAwMDAzNjAwMDAwfQ==", "sig": "MEUCIB/UQbRx8+hDRMQEGViIxtkN/RNh7CQETzleS/nVSsw4AiEA7IUSYH8SP/Tkoqu5uKdCx7P45TWJjIUNtOqP2eGRccE="}"""
    private val now = 1_800_000_000_000L

    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun sign(body: String, purpose: String = "KidLock remote v1\n"): String {
        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update((purpose + body).toByteArray())
            sign()
        }
        return envelope(body, base64(sig))
    }

    private fun envelope(body: String, sig: String) = """{"body": "${base64(body.toByteArray())}", "sig": "$sig"}"""

    private fun base64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun body(vararg change: Pair<String, Any>) =
        JSONObject(mapOf("device" to "aabb", "id" to now, "action" to "unlock", "expires" to now + 60_000) + change).toString()

    private fun check(envelope: String, lastId: Long = 0, newestId: Long = 0) =
        RemoteRequest.check(envelope, keys.public, "aabb", lastId, newestId, now)

    private fun why(envelope: String, lastId: Long = 0) = (check(envelope, lastId) as? RemoteRequest.Checked.Bad)?.why

    private fun checkFromTool(envelope: String, device: String = "aabb", lastId: Long = 0, at: Long = now) =
        RemoteRequest.check(envelope, RemoteRequest.publicKey(publicKey)!!, device, lastId, 0, at)

    @Test
    fun aRequestFromTheToolIsAcceptedOnceOnOneDeviceAndForAnHour() {
        val request = (checkFromTool(fromTool) as RemoteRequest.Checked.Good).request
        assertEquals(RemoteRequest.Action.UNLOCK, request.action)
        assertEquals(now, request.id)
        assertNull(request.secret)
        assertTrue(checkFromTool(fromTool, at = now + 59 * 60_000) is RemoteRequest.Checked.Good)
        assertTrue(checkFromTool(fromTool, at = now + 60 * 60_000) is RemoteRequest.Checked.Bad)
        assertTrue(checkFromTool(fromTool, lastId = request.id) is RemoteRequest.Checked.Bad)
        assertTrue(checkFromTool(fromTool, device = "ccdd") is RemoteRequest.Checked.Bad)
    }

    @Test
    fun anotherKeyOrAChangedBodyIsRefused() {
        assertTrue(checkFromTool(withAnotherKey) is RemoteRequest.Checked.Bad)
        val changed = envelope(body("action" to "debugging"), sign(body()).substringAfter(""""sig": """").substringBefore('"'))
        assertEquals("the signature is wrong", why(changed))
        assertEquals("the signature is wrong", why(sign(body(), purpose = "Something else\n")))
        assertNull(why(sign(body())))
    }

    @Test
    fun everyLimitIsChecked() {
        assertEquals("it is for another device", why(sign(body("device" to "ccdd"))))
        assertEquals("it was used before", why(sign(body()), lastId = now))
        assertEquals("it was used before", why(sign(body()), lastId = now + 1))
        assertEquals("it is too old", why(sign(body("expires" to now))))
        // Right after a flat battery the device's clock can be far behind, so that one has to be tried again.
        assertTrue((check(sign(body("expires" to now + RemoteRequest.MAX_LIFE_MS + 1))) as RemoteRequest.Checked.Bad).later)
        assertFalse((check(sign(body("expires" to now))) as RemoteRequest.Checked.Bad).later)
        assertEquals("this KidLock does not know that request", why(sign(body("action" to "wipe"))))
        assertEquals("the PIN is missing", why(sign(body("action" to "set-pin"))))
        assertNull(why(sign(body("action" to "set-pin", "secret" to "AAAA"))))
    }

    @Test
    fun aNewerRequestReplacesAnOlderOne() {
        assertEquals("a newer request replaced it", (check(sign(body()), newestId = now + 1) as RemoteRequest.Checked.Bad).why)
        // The newest one itself stays good, because it may have to wait.
        assertTrue(check(sign(body()), newestId = now) is RemoteRequest.Checked.Good)
    }

    @Test
    fun theIdIsOnlyGivenWhenTheSignatureIsRight() {
        assertEquals(now, (check(sign(body("expires" to now))) as RemoteRequest.Checked.Bad).id)
        assertEquals(now, (check(sign(body()), lastId = now) as RemoteRequest.Checked.Bad).id)
        assertNull((check(sign(body(), purpose = "x")) as RemoteRequest.Checked.Bad).id)
        assertNull((check(sign(body("device" to "ccdd"))) as RemoteRequest.Checked.Bad).id)
    }

    @Test
    fun rubbishIsRefusedWithoutACrash() {
        assertEquals("not a request", why("[".repeat(8_000)))
        assertEquals("not a request", why("""{"body": ${"[".repeat(8_000)}, "sig": "AAAA"}"""))
        assertEquals("not a request", why(sign(body()) + "x"))
        val sig = base64(byteArrayOf(1, 2, 3))
        for (text in listOf("", "null", "[]", "{}", "<html>", """{"body":"%%","sig":"AAAA"}""", """{"body":"AAAA","sig":"$sig"}""")) {
            assertNotNull(text, why(text))
        }
        assertEquals("not a request", why(sign("not json")))
        assertEquals("not a request", why(sign("{}")))
        assertEquals("not a request", why(sign(body("secret" to "%%"))))
    }

    @Test
    fun keysAndPinsAreChecked() {
        assertNotNull(RemoteRequest.publicKey(publicKey))
        for (text in listOf("", "AAAA", "not base64")) assertNull(RemoteRequest.publicKey(text))
        for (pin in listOf("0000", "1234567890123456")) assertTrue(RemoteRequest.isPin(pin))
        for (pin in listOf("", "123", "12345678901234567", "12a4", "1234\n")) assertFalse(RemoteRequest.isPin(pin))
    }
}
