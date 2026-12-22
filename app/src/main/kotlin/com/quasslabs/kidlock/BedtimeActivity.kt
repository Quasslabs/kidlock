package com.quasslabs.kidlock

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.lang.ref.WeakReference

/**
 * Covers the device during curfew. Like LockActivity it enters lock task mode by itself, and while curfew
 * is on KidLock is the only app in the lock task allowlist, so nothing else can open. A parent can give
 * extra time; otherwise it closes when curfew ends.
 */
class BedtimeActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var closing = false
    private var extraDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_bedtime)
        // Floating windows from other apps must not stay usable on top of the bedtime screen.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(true)
        current = WeakReference(this)
        findViewById<Button>(R.id.parentButton).setOnClickListener {
            ParentUnlock.prompt(this, "Parent unlock") { pickExtraTime() }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = Unit
        })
    }

    override fun onResume() {
        super.onResume()
        if (closing) return
        val state = Bedtime.state(this)
        if (state !is Curfew.State.Locked) {
            // Also puts the allowed apps back, in case the alarm for the end of curfew was missed.
            Bedtime.refresh(this)
            return
        }
        findViewById<TextView>(R.id.untilText).text = "Apps open again at ${Bedtime.timeText(this, state.until)}."
        findViewById<TextView>(R.id.logNotice).text = if (UnlockLog.photosEnabled(this) && UnlockCamera.hasPermission(this)) {
            "Unlocking now is logged for parents, with a photo."
        } else {
            "Unlocking now is logged for parents."
        }
        if (!KidLock.inSession(this) && KidLock.dpm(this).isLockTaskPermitted(packageName)) {
            KidLock.sessionCount++
            startLockTask()
        }
    }

    /** A parent who walks away from the choice must not leave it open for a child. */
    override fun onStop() {
        extraDialog?.dismiss()
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (current?.get() === this) current = null
        super.onDestroy()
    }

    private fun pickExtraTime() {
        val choices = listOf(
            "15 more minutes" to 15,
            "30 more minutes" to 30,
            "1 more hour" to 60,
            "The rest of the night" to null,
        )
        extraDialog = AlertDialog.Builder(this)
            .setTitle("Extra time")
            .setItems(choices.map { it.first }.toTypedArray()) { _, which ->
                UnlockLog.record(this, "Gave: ${choices[which].first.lowercase()}", "", withPhoto = false)
                Bedtime.grantExtra(this, choices[which].second)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Leaves lock task mode and returns to "Pick an app". */
    private fun close() {
        if (closing) return
        closing = true
        extraDialog?.dismiss()
        KidLock.sessionEnding = true
        runCatching { stopLockTask() }
        KidLock.ensureSessionEnds(this)
        finishOnceUnlocked(0)
    }

    /** Android refuses to finish a task that is still locked, so wait for lock task mode to clear (up to 3 s). */
    private fun finishOnceUnlocked(attempt: Int) {
        if (KidLock.inSession(this) && attempt < 30) {
            handler.postDelayed({ finishOnceUnlocked(attempt + 1) }, 100)
            return
        }
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    companion object {
        private var current: WeakReference<BedtimeActivity>? = null

        fun show(context: Context) {
            context.startActivity(Intent(context, BedtimeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        fun closeIfOpen() {
            current?.get()?.let { it.runOnUiThread { it.close() } }
        }
    }
}
