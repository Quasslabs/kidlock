package com.quasslabs.kidlock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbControlTest {

    private val appUid = 10123

    @Test
    fun shellMayControlWhenSwitchIsOn() {
        assertTrue(AdbControl.mayControl(AdbControl.SHELL_UID, adbControlOn = true, hasPin = true))
        assertTrue(AdbControl.mayControl(AdbControl.ROOT_UID, adbControlOn = true, hasPin = true))
    }

    @Test
    fun shellMayControlBeforeFirstPinEvenWithSwitchOff() {
        assertTrue(AdbControl.mayControl(AdbControl.SHELL_UID, adbControlOn = false, hasPin = false))
    }

    @Test
    fun shellIsRefusedOnceAPinIsSetAndSwitchIsOff() {
        assertFalse(AdbControl.mayControl(AdbControl.SHELL_UID, adbControlOn = false, hasPin = true))
        assertFalse(AdbControl.mayControl(AdbControl.ROOT_UID, adbControlOn = false, hasPin = true))
    }

    @Test
    fun otherAppsAreAlwaysRefused() {
        for (on in listOf(true, false)) for (pin in listOf(true, false)) {
            assertFalse(AdbControl.mayControl(appUid, adbControlOn = on, hasPin = pin))
        }
        assertFalse(AdbControl.mayControl(1000, adbControlOn = true, hasPin = false)) // system uid
    }

    @Test
    fun switchValuesParseAndTyposAreRefused() {
        for (v in listOf("on", "ON", " true ", "1", "yes")) assertEquals(true, AdbControl.parseSwitch(v))
        for (v in listOf("off", "False", "0", "no")) assertEquals(false, AdbControl.parseSwitch(v))
        for (v in listOf(null, "", "onn", "2", "enable")) assertNull(AdbControl.parseSwitch(v))
    }

    @Test
    fun packageNamesAreChecked() {
        assertTrue(AdbControl.isPackageName("com.example.app"))
        assertTrue(AdbControl.isPackageName("org.videolan.vlc"))
        assertFalse(AdbControl.isPackageName(null))
        assertFalse(AdbControl.isPackageName("app"))
        assertFalse(AdbControl.isPackageName("com..example"))
        assertFalse(AdbControl.isPackageName("com.example;rm"))
        assertFalse(AdbControl.isPackageName("1com.example"))
    }

    @Test
    fun applyKeepsAnAdbChangeTheParentDidNotTouch() {
        // Screen opened with ADB control off; a computer turned it on; the parent left the switch alone.
        assertTrue(SettingsMerge.switch(shown = false, onScreen = false, stored = true))
        // The parent flipped it themselves: their choice wins.
        assertFalse(SettingsMerge.switch(shown = true, onScreen = false, stored = true))
        assertTrue(SettingsMerge.switch(shown = false, onScreen = true, stored = false))
    }

    @Test
    fun applyMergesAllowlistEdits() {
        val shown = setOf("a.app", "b.app")
        val onScreen = setOf("a.app", "c.app") // parent unticked b, ticked c
        val stored = setOf("a.app", "b.app", "d.app") // a computer allowed d meanwhile
        assertEquals(setOf("a.app", "c.app", "d.app"), SettingsMerge.allowed(shown, onScreen, stored))
        // A computer disallowed a meanwhile and the parent did not touch it: it stays disallowed.
        assertEquals(setOf("b.app"), SettingsMerge.allowed(shown, shown, setOf("b.app")))
    }

    @Test
    fun commandsResolveByMethodName() {
        assertEquals(AdbControl.Command.ALLOW, AdbControl.Command.from("allow"))
        assertEquals(AdbControl.Command.SET_ADB_CONTROL, AdbControl.Command.from("set-adb-control"))
        assertNull(AdbControl.Command.from("Allow"))
        assertNull(AdbControl.Command.from(null))
        assertFalse(AdbControl.Command.STATUS.needsArg)
        assertTrue(AdbControl.Command.DISALLOW.needsArg)
        assertEquals(AdbControl.Command.SET_PAUSED, AdbControl.Command.from("set-paused"))
        assertTrue(AdbControl.Command.SET_PAUSED.needsArg)
    }
}
