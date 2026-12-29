package com.quasslabs.kidlock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatesTest {
    private fun refusal(
        app: String = "com.quasslabs.spellwright",
        installed: Boolean = true,
        owner: Boolean = true,
        inSession: Boolean = false,
        screenOn: Boolean = false,
        now: Boolean = false,
    ) = Updates.refusal(app, installed, owner, inSession, screenOn, now)

    @Test fun anUpdateGoesAheadWhileTheScreenIsOff() = assertNull(refusal())

    @Test fun anUpdateWaitsWhileSomeoneUsesTheDevice() {
        assertEquals("later: the screen is on", refusal(screenOn = true))
        assertNull(refusal(screenOn = true, now = true))
    }

    @Test fun kidLockIsNeverUpdatedDuringASession() {
        val kidLock = "com.quasslabs.kidlock"
        assertEquals("later: a session is running", refusal(app = kidLock, inSession = true))
        assertEquals("later: a session is running", refusal(app = kidLock, inSession = true, now = true))
        assertNull(refusal(app = kidLock))
        assertNull(refusal(inSession = true)) // closing the game leaves the session screen in front
    }

    @Test fun onlyAHigherVersionOfTheSameAppIsAccepted() {
        assertNull(Updates.wrongFile("a", "a", 3, 2))
        for ((name, version) in listOf("a" to 2L, "a" to 1L, "b" to 3L, null to 0L)) {
            assertTrue("$name $version", Updates.wrongFile("a", name, version, 2)!!.startsWith("error"))
        }
    }

    @Test fun onlyKnownAppsAreUpdated() {
        assertTrue(refusal(app = "com.example.game", now = true)!!.startsWith("error"))
        assertTrue(refusal(app = "")!!.startsWith("error"))
    }

    @Test fun nothingNewIsEverInstalled() = assertTrue(refusal(installed = false, now = true)!!.startsWith("error"))

    @Test fun onlyADeviceOwnerInstalls() = assertTrue(refusal(owner = false, now = true)!!.startsWith("error"))
}
