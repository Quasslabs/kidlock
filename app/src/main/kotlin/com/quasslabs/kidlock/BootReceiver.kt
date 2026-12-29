package com.quasslabs.kidlock

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Re-applies the saved policy and the curfew after a reboot, an update, or a clock or time zone change.
 * Device Owner policy persists on its own, but alarms do not survive a reboot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> Bedtime.refresh(context)
            // Before the first PIN, setup is still going on. The clock sync that follows joining Wi-Fi
            // must not lock the device down and cut off ADB before the parent has chosen anything.
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Updates.clear(context) // the download of this very update
                if (KidLock.hasPin(context)) {
                    Bedtime.refresh(context)
                    KidLock.lockHomeIfOpen(context) // the update closed KidLock, and its lock with it
                }
            }
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> if (KidLock.hasPin(context)) Bedtime.refresh(context)
        }
    }
}
