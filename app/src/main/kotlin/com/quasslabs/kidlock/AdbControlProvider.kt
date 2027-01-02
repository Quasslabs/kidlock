package com.quasslabs.kidlock

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle

/**
 * Lets a computer connected over ADB manage KidLock without touching the screen, for example:
 *
 *   adb shell content call --uri content://com.quasslabs.kidlock.adb --method allow --arg com.example.app
 *
 * Only the adb shell or root can call it, and only while ADB control is on (a Parent settings
 * switch, or before the first PIN is set). Every change is applied straight away.
 */
class AdbControlProvider : ContentProvider() {

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = context ?: return result("error: KidLock is not ready")
        val uid = Binder.getCallingUid()
        if (!AdbControl.mayControl(uid, KidLock.adbControl(context), KidLock.hasPin(context))) {
            throw SecurityException("ADB control is off. Turn it on in KidLock Parent settings.")
        }
        val command = AdbControl.Command.from(method)
            ?: return result("error: unknown method '$method'. Use one of: ${AdbControl.Command.usage}")
        if (command.needsArg && arg.isNullOrBlank()) return result("error: '$method' needs --arg")

        // Calls below act as KidLock itself, not as the adb shell that called in. The lock keeps each
        // change and its policy update together, against other ADB calls and the Apply button.
        val token = Binder.clearCallingIdentity()
        try {
            return result(
                when (command) {
                    // Not under that lock: these wait for Remote, which may itself be waiting for KidLock.
                    AdbControl.Command.REMOTE_SETUP -> Remote.setUp(context, arg.orEmpty())
                    AdbControl.Command.REMOTE_STATUS -> Remote.status(context)
                    else -> synchronized(KidLock) { run(context, command, arg?.trim()) }
                },
            )
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun run(context: Context, command: AdbControl.Command, arg: String?): String = when (command) {
        AdbControl.Command.STATUS -> status(context)
        AdbControl.Command.ALLOW -> allow(context, arg)
        AdbControl.Command.DISALLOW -> disallow(context, arg)
        AdbControl.Command.SET_ADB_CONTROL -> setAdbControl(context, arg)
        AdbControl.Command.SET_BLOCK_DEBUGGING -> setBlockDebugging(context, arg)
        AdbControl.Command.SET_PAUSED -> setPaused(context, arg)
        AdbControl.Command.REMOTE_SETUP, AdbControl.Command.REMOTE_STATUS -> error("handled in call()")
    }

    private fun setPaused(context: Context, arg: String?): String {
        val on = AdbControl.parseSwitch(arg) ?: return "error: use on or off"
        // Same rule as the button: without a PIN, anyone could resume or change settings while paused.
        if (on && !KidLock.hasPin(context)) return "error: set a PIN first"
        KidLock.setPaused(context, on)
        return if (on) "KidLock paused; nothing is enforced until it is resumed" else "KidLock resumed"
    }

    private fun allow(context: Context, arg: String?): String {
        if (arg == null || !AdbControl.isPackageName(arg)) return "error: '$arg' is not a package name"
        if (KidLock.launchableApps(context).none { it.packageName == arg }) {
            return "error: $arg is not installed, or has no home-screen icon"
        }
        val changed = KidLock.setAllowed(context, arg, true)
        KidLock.applyPolicies(context)
        return if (changed) "allowed $arg" else "$arg was already allowed"
    }

    private fun disallow(context: Context, arg: String?): String {
        if (arg == null || !AdbControl.isPackageName(arg)) return "error: '$arg' is not a package name"
        val changed = KidLock.setAllowed(context, arg, false)
        KidLock.applyPolicies(context)
        return if (changed) "disallowed $arg" else "$arg was not allowed"
    }

    private fun setAdbControl(context: Context, arg: String?): String {
        val on = AdbControl.parseSwitch(arg) ?: return "error: use on or off"
        KidLock.prefs(context).edit().putBoolean(KidLock.KEY_ADB_CONTROL, on).commit()
        KidLock.applyPolicies(context)
        return when {
            on -> "ADB control on; USB debugging stays allowed"
            !KidLock.hasPin(context) -> "ADB control off; it takes effect once a PIN is set"
            blocksDebugging(context) -> "ADB control off; further ADB commands are refused and USB debugging is now blocked"
            else -> "ADB control off; further ADB commands are refused"
        }
    }

    private fun setBlockDebugging(context: Context, arg: String?): String {
        val on = AdbControl.parseSwitch(arg) ?: return "error: use on or off"
        KidLock.prefs(context).edit().putBoolean(KidLock.KEY_BLOCK_DEBUGGING, on).commit()
        KidLock.applyPolicies(context)
        return when {
            !on -> "block debugging off"
            KidLock.adbControl(context) -> "block debugging on; it is not enforced while ADB control is on"
            else -> "block debugging on"
        }
    }

    private fun blocksDebugging(context: Context) =
        KidLock.prefs(context).getBoolean(KidLock.KEY_BLOCK_DEBUGGING, true) && !KidLock.adbControl(context) &&
            !KidLock.isPaused(context)

    private fun status(context: Context): String {
        val prefs = KidLock.prefs(context)
        return listOf(
            "device_owner=${KidLock.isDeviceOwner(context)}",
            "pin_set=${KidLock.hasPin(context)}",
            "paused=${KidLock.isPaused(context)}",
            "mode=${KidLock.mode(context).name.lowercase()}",
            "adb_control=${KidLock.adbControl(context)}",
            "block_debugging=${prefs.getBoolean(KidLock.KEY_BLOCK_DEBUGGING, true)}",
            "debugging_blocked_now=${blocksDebugging(context) && KidLock.isDeviceOwner(context)}",
            "curfew=${if (Bedtime.isEnabled(context)) "on" else "off"}",
            "curfew_locked_now=${Bedtime.isLocked(context)}",
            "allowed=${KidLock.allowedPackages(context).sorted().joinToString(",")}",
        ).joinToString("; ")
    }

    private fun result(text: String) = Bundle().apply { putString("result", text) }

    // Not a data provider: the standard methods are unused.
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
