package com.quasslabs.kidlock

import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog

/**
 * Asks for a parent: the device's own unlock when that switch is on, otherwise the PIN.
 *
 * Where the device shares its face or fingerprint check with apps, KidLock asks for it directly. Many
 * tablets keep face unlock to the lock screen, so there the parent turns the screen off and on and opens
 * the lock screen, and KidLock takes that as the answer.
 *
 * Android only says that the unlock worked, never who did it. So the switch is off by default, and is only
 * safe on a device where nobody but the parents is enrolled or knows the screen lock PIN.
 */
object ParentUnlock {
    const val KEY_BIOMETRIC = "parent_biometric"

    /** How long the lock screen route waits. An unlock long after the request was not meant as an answer. */
    private const val SCREEN_LOCK_WAIT_MS = 60_000L

    fun isEnabled(context: Context) = KidLock.prefs(context).getBoolean(KEY_BIOMETRIC, false)

    /** True when the switch can do anything: the device has a screen lock, which every enrolled face needs. */
    fun isAvailable(context: Context): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
        context.getSystemService(KeyguardManager::class.java).isDeviceSecure

    /** True when the device shares an enrolled face or fingerprint with apps. */
    private fun sharesBiometric(context: Context): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        context.getSystemService(BiometricManager::class.java)
            ?.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS

    fun prompt(activity: Activity, title: String, onSuccess: () -> Unit) {
        when {
            !isEnabled(activity) || !isAvailable(activity) -> KidLock.promptPin(activity, title, onSuccess)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && sharesBiometric(activity) ->
                promptBiometric(activity, title, onSuccess)
            else -> promptScreenLock(activity, title, onSuccess)
        }
    }

    /**
     * Waits for the parent to turn the screen off and open the lock screen again. KidLock cannot turn the
     * screen off itself: Android then insists on the PIN and refuses the face. While the switch is on,
     * applyPolicies keeps the lock screen active during sessions, so waking the device always shows it.
     */
    private fun promptScreenLock(activity: Activity, title: String, onSuccess: () -> Unit) {
        val deadline = SystemClock.elapsedRealtime() + SCREEN_LOCK_WAIT_MS
        var screenWentOff = false
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage("Press the power button to turn the screen off, press it again, and unlock with your face, fingerprint or screen lock PIN.")
            .setNeutralButton("Use PIN") { _, _ -> KidLock.promptPin(activity, title, onSuccess) }
            .setNegativeButton("Cancel", null)
            .create()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) {
                    screenWentOff = true
                    return
                }
                // ACTION_USER_PRESENT: the lock screen was opened. Only the system can send it.
                val accepted = screenWentOff && isAvailable(activity) &&
                    SystemClock.elapsedRealtime() <= deadline && !activity.isFinishing && !activity.isDestroyed
                dialog.dismiss()
                if (accepted) onSuccess()
            }
        }
        dialog.setOnDismissListener { activity.unregisterReceiver(receiver) }
        activity.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_USER_PRESENT) })
        dialog.show()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun promptBiometric(activity: Activity, title: String, onSuccess: () -> Unit) {
        fun usePin() {
            if (!activity.isFinishing && !activity.isDestroyed) KidLock.promptPin(activity, title, onSuccess)
        }
        BiometricPrompt.Builder(activity)
            .setTitle(title)
            .setSubtitle("A parent's face or fingerprint")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
            .setConfirmationRequired(false)
            .setNegativeButton("Use PIN", activity.mainExecutor) { _, _ -> usePin() }
            .build()
            .authenticate(CancellationSignal(), activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (!activity.isFinishing && !activity.isDestroyed) onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, message: CharSequence) {
                    // Dismissing the prompt means "never mind". Anything else (too many tries, no match,
                    // camera busy) falls back to the PIN.
                    val dismissed = errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                    if (!dismissed) usePin()
                }
            })
    }
}
