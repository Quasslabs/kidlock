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
        screenOn: Boolean = false,
        now: Boolean = false,
    ) = Updates.refusal(app, installed, owner, screenOn, now)

    @Test fun anUpdateGoesAheadWhileTheScreenIsOff() = assertNull(refusal())

    @Test fun anUpdateWaitsWhileSomeoneUsesTheDevice() {
        assertEquals("later: the screen is on", refusal(screenOn = true))
        assertNull(refusal(screenOn = true, now = true))
    }

    @Test fun onlyKnownAppsAreUpdated() {
        assertTrue(refusal(app = "com.example.game", now = true)!!.startsWith("error"))
        assertTrue(refusal(app = "")!!.startsWith("error"))
    }

    @Test fun nothingNewIsEverInstalled() = assertTrue(refusal(installed = false, now = true)!!.startsWith("error"))

    @Test fun onlyADeviceOwnerInstalls() = assertTrue(refusal(owner = false, now = true)!!.startsWith("error"))
}
