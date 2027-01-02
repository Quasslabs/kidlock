package com.quasslabs.kidlock

/**
 * Rules for the ADB control channel (see AdbControlProvider). Kept free of Android types so the
 * unit tests can run on the JVM.
 */
object AdbControl {
    /** Linux uids of the adb shell and of root. Only these callers can use the channel. */
    const val SHELL_UID = 2000
    const val ROOT_UID = 0

    const val AUTHORITY = "com.quasslabs.kidlock.adb"

    enum class Command(val method: String, val needsArg: Boolean) {
        STATUS("status", false),
        ALLOW("allow", true),
        DISALLOW("disallow", true),
        SET_ADB_CONTROL("set-adb-control", true),
        SET_BLOCK_DEBUGGING("set-block-debugging", true),
        SET_PAUSED("set-paused", true),
        REMOTE_SETUP("remote-setup", true),
        REMOTE_STATUS("remote-status", false);

        companion object {
            fun from(method: String?): Command? = entries.firstOrNull { it.method == method }
            val usage: String get() = entries.joinToString(", ") { it.method }
        }
    }

    /**
     * True when a caller with [uid] may run commands. It must be the adb shell or root, and either
     * the parent has ADB control switched on, or no PIN is set yet. Before the first PIN, the person
     * with the cable is the person setting the device up, which is what lets an installer choose
     * this setting per device.
     */
    fun mayControl(uid: Int, adbControlOn: Boolean, hasPin: Boolean): Boolean =
        (uid == SHELL_UID || uid == ROOT_UID) && (adbControlOn || !hasPin)

    /** Reads on/off style values. Returns null for anything else, so typos are refused. */
    fun parseSwitch(value: String?): Boolean? = when (value?.trim()?.lowercase()) {
        "on", "true", "1", "yes" -> true
        "off", "false", "0", "no" -> false
        else -> null
    }

    private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

    fun isPackageName(value: String?): Boolean = value != null && PACKAGE_NAME.matches(value)
}

/**
 * Combines what Parent settings showed, what the parent left on screen, and what is stored now.
 * A computer can change settings over ADB while the screen is open, so Apply keeps the stored
 * value for anything the parent did not touch.
 */
object SettingsMerge {
    /** The on-screen value if the parent changed it, otherwise the stored value. */
    fun switch(shown: Boolean, onScreen: Boolean, stored: Boolean): Boolean =
        if (onScreen != shown) onScreen else stored

    /** The stored allowlist plus the parent's ticks, minus the parent's unticks. */
    fun allowed(shown: Set<String>, onScreen: Set<String>, stored: Set<String>): Set<String> =
        stored + (onScreen - shown) - (shown - onScreen)
}
