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
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * Asks for a parent: KidLock's own face check when a parent's face is saved in KidLock (see [FaceDialog]),
 * else the device's own unlock when that switch is on, else the PIN.
 *
 * About the device's own unlock:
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
    private const val UNLOCK_SETTLE_MS = 300L
    private const val CONFIRM_MS = 10_000L
    private val LOCK_CHECKS_MS = listOf(0L, 300L, 1000L)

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
            activity is AppCompatActivity && usesFaceCheck(activity) -> promptFace(activity, title, onSuccess)
            !isEnabled(activity) || !isAvailable(activity) -> KidLock.promptPin(activity, title, onSuccess)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && sharesBiometric(activity) ->
                promptBiometric(activity, title, onSuccess)
            else -> promptScreenLock(activity, title, onSuccess)
        }
    }

    private fun usesFaceCheck(activity: AppCompatActivity) =
        FaceStore.hasParent(activity) && UnlockCamera.hasPermission(activity) && !FaceDialog.lockedOut(activity)

    private fun promptFace(activity: AppCompatActivity, title: String, onSuccess: () -> Unit) = FaceDialog.check(
        activity, title, FaceStore.load(activity),
        onPassed = { name, picture ->
            FaceDialog.recordTry(activity, passed = true)
            UnlockLog.record(activity, title, "Face: $name", withPhoto = true, picture = picture)
            onSuccess()
        },
        onFailed = { picture ->
            FaceDialog.recordTry(activity, passed = false)
            UnlockLog.record(activity, "Face refused: $title", "Face", withPhoto = true, picture = picture)
            Toast.makeText(activity, "Not recognized", Toast.LENGTH_SHORT).show()
        },
        usePin = { KidLock.promptPinIfOpen(activity, title, onSuccess) },
    )

    /**
     * Waits for the parent to turn the screen off and open the lock screen again. KidLock cannot turn the
     * screen off itself: Android then insists on the PIN and refuses the face. While the switch is on,
     * applyPolicies keeps the lock screen active during sessions, so waking the device always shows it.
     *
     * The unlock is followed by a question, because a child could start this and then ask a parent to "just
     * unlock it". The device must really have been locked: with Extend Unlock it opens for anyone.
     */
    private fun promptScreenLock(activity: Activity, title: String, onSuccess: () -> Unit) {
        val keyguard = activity.getSystemService(KeyguardManager::class.java)
        val handler = Handler(Looper.getMainLooper())
        var wasLocked = false
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage("Press the power button to turn the screen off, press it again, and unlock with your face, fingerprint or screen lock PIN.")
            .setNeutralButton("Use PIN") { _, _ -> KidLock.promptPin(activity, title, onSuccess) }
            .setNegativeButton("Cancel", null)
            .create()
        val checkLocked = Runnable { if (keyguard.isDeviceLocked) wasLocked = true }
        val answer = Runnable {
            val accepted = wasLocked && !keyguard.isDeviceLocked && !activity.isFinishing && !activity.isDestroyed
            dialog.dismiss()
            if (accepted) confirm(activity, title, onSuccess) else KidLock.promptPinIfOpen(activity, title, onSuccess)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    // The lock can land a moment after the screen goes off, so look more than once.
                    Intent.ACTION_SCREEN_OFF -> LOCK_CHECKS_MS.forEach { handler.postDelayed(checkLocked, it) }
                    Intent.ACTION_SCREEN_ON -> checkLocked.run()
                    // The lock screen was opened. Only the system can send this.
                    Intent.ACTION_USER_PRESENT -> handler.postDelayed(answer, UNLOCK_SETTLE_MS)
                }
            }
        }
        dialog.setOnDismissListener {
            handler.removeCallbacksAndMessages(null)
            activity.unregisterReceiver(receiver)
        }
        activity.registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        })
        handler.postDelayed({ dialog.dismiss() }, SCREEN_LOCK_WAIT_MS)
        dialog.show()
    }

    /** The parent sees this as the device opens. It closes on its own before the device is likely to be back with a child. */
    private fun confirm(activity: Activity, title: String, onSuccess: () -> Unit) {
        val handler = Handler(Looper.getMainLooper())
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Approve \"$title\"?")
            .setMessage("This was asked for before you unlocked the device. If it was a child asking, tap No.")
            .setPositiveButton("Yes") { _, _ ->
                UnlockLog.record(activity, title, "Device screen lock", withPhoto = true)
                onSuccess()
            }
            .setNegativeButton("No", null)
            .create()
        dialog.setOnDismissListener { handler.removeCallbacksAndMessages(null) }
        handler.postDelayed({ dialog.dismiss() }, CONFIRM_MS)
        dialog.show()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun promptBiometric(activity: Activity, title: String, onSuccess: () -> Unit) {
        fun usePin() = KidLock.promptPinIfOpen(activity, title, onSuccess)
        BiometricPrompt.Builder(activity)
            .setTitle(title)
            .setSubtitle("A parent's face or fingerprint")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
            .setConfirmationRequired(false)
            .setNegativeButton("Use PIN", activity.mainExecutor) { _, _ -> usePin() }
            .build()
            .authenticate(CancellationSignal(), activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (activity.isFinishing || activity.isDestroyed) return
                    UnlockLog.record(activity, title, "Face or fingerprint", withPhoto = true)
                    onSuccess()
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
