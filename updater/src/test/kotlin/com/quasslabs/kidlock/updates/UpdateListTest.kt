package com.quasslabs.kidlock.updates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateListTest {
    private val sum = "a".repeat(64)

    private fun entry(app: String = "com.a", version: Long = 2, file: String = "a-2.apk", sha: String = sum, size: Long = 10) =
        """{"package":"$app","versionCode":$version,"file":"$file","sha256":"$sha","size":$size}"""

    private fun parse(vararg entries: String) = UpdateList.parse("""{"apps":[${entries.joinToString(",")}]}""")

    @Test fun readsAnEntry() = assertEquals(listOf(Update("com.a", 2, "a-2.apk", sum, 10)), parse(entry()))

    @Test fun leavesOutWhatIsNotValid() {
        for (file in listOf("../a.apk", "x/a.apk", "http://evil/a.apk", ".apk", "a.zip", "")) assertEquals(file, 0, parse(entry(file = file))!!.size)
        assertEquals(0, parse(entry(sha = "abc"))!!.size)
        assertEquals(0, parse(entry(size = 0))!!.size)
        assertEquals(0, parse(entry(size = UpdateList.MAX_SIZE + 1))!!.size)
        assertEquals(0, parse(entry(version = 0))!!.size)
        assertEquals(1, parse("5", entry())!!.size)
    }

    @Test fun aBrokenListIsNotReadable() {
        assertNull(UpdateList.parse("<html>"))
        assertNull(UpdateList.parse("{}"))
    }

    @Test fun onlyNewerVersionsOfInstalledAppsKidLockLast() {
        val list = parse(entry(UpdateList.KIDLOCK, 3), entry(UpdateList.THIS_APP, 3), entry("com.same", 2), entry("com.old", 1), entry("com.new", 3), entry("com.missing", 9))!!
        val installed = mapOf(UpdateList.KIDLOCK to 2L, UpdateList.THIS_APP to 2L, "com.same" to 2L, "com.old" to 2L, "com.new" to 2L)
        assertEquals(listOf("com.new", UpdateList.THIS_APP, UpdateList.KIDLOCK), UpdateList.newer(list) { installed[it] }.map { it.app })
    }

    @Test fun aRefusedVersionIsTriedOnceADay() {
        val day = UpdateList.RETRY_MS
        assertTrue(UpdateList.isDue(3, triedVersion = 0, triedAt = 0, now = 5 * day))
        assertTrue(UpdateList.isDue(4, triedVersion = 3, triedAt = 5 * day, now = 5 * day + 1))
        assertFalse(UpdateList.isDue(3, triedVersion = 3, triedAt = 5 * day, now = 6 * day - 1))
        assertTrue(UpdateList.isDue(3, triedVersion = 3, triedAt = 5 * day, now = 6 * day))
        assertTrue("clock set back", UpdateList.isDue(3, triedVersion = 3, triedAt = 5 * day, now = day))
    }

    @Test fun plainHttpOnlyInsideTheHome() {
        assertEquals("http://192.168.0.5:8790/house/tablets/", ServerAddress.clean(" http://192.168.0.5:8790/house/tablets "))
        assertEquals("https://example.com/x/", ServerAddress.clean("https://example.com/x/"))
        for (bad in listOf("http://example.com/", "http://8.8.8.8/", "http://192.168.0.5.evil.com/", "ftp://192.168.0.5/", "192.168.0.5", "",
            "http://user@192.168.0.5/", "http://192.168.0.5/?x=1")) assertNull(bad, ServerAddress.clean(bad))
    }

    @Test fun knowsPrivateAddresses() {
        for (home in listOf("10.0.0.1", "172.16.0.1", "172.31.9.9", "192.168.1.1", "server.local")) assertTrue(home, ServerAddress.isAtHome(home))
        for (away in listOf("172.32.0.1", "11.0.0.1", "192.169.1.1", "192.168.1", "192.168.1.999", "local")) assertFalse(away, ServerAddress.isAtHome(away))
    }
}
