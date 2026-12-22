package com.quasslabs.kidlock

import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi

/**
 * Asks for a parent: the device's own face or fingerprint check when that switch is on, otherwise the PIN.
 *
 * Android only says that an enrolled face or fingerprint matched, never whose. So the switch is off by
 * default, and is only safe on a device where nobody but the parents is enrolled.
 */
object ParentUnlock {
    const val KEY_BIOMETRIC = "parent_biometric"

    fun isEnabled(context: Context) = KidLock.prefs(context).getBoolean(KEY_BIOMETRIC, false)

    /**
     * True when the device shares an enrolled face or fingerprint with apps. Some tablets keep their face
     * unlock to the lock screen only; this is false on those, and the PIN is used.
     */
    fun isAvailable(context: Context): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        context.getSystemService(BiometricManager::class.java)
            ?.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS

    fun prompt(activity: Activity, title: String, onSuccess: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && isEnabled(activity) && isAvailable(activity)) {
            promptBiometric(activity, title, onSuccess)
        } else {
            KidLock.promptPin(activity, title, onSuccess)
        }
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
