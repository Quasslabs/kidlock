package com.quasslabs.kidlock

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.security.SecureRandom

/** The camera window used to check a parent's face and to save a new one. */
object FaceDialog {
    /**
     * Checks for a saved parent. [onPassed] gets the parent's name and the picture that passed. [usePin] runs
     * when the parent asks for it or the camera cannot be used; [onFailed] when someone was refused.
     */
    fun check(
        activity: AppCompatActivity,
        title: String,
        saved: List<SavedFace>,
        onPassed: (name: String, picture: Bitmap) -> Unit,
        onFailed: (picture: Bitmap) -> Unit,
        usePin: () -> Unit,
    ) {
        val random = SecureRandom()
        var check: FaceCheck? = null
        show(activity, title, "Starting the camera...", "Use PIN", usePin) { window, now, picture, frame ->
            // The clock starts with the first picture, because loading the models can take a while.
            val running = check ?: FaceCheck(saved, now) { random.nextBoolean() }.also { check = it }
            when (running.onFrame(now, frame)) {
                FaceCheck.Step.LOOK, FaceCheck.Step.LOOK_AGAIN -> window.say("Look straight at the tablet")
                FaceCheck.Step.TURN_LEFT -> window.say("←  Turn your head this way")
                FaceCheck.Step.TURN_RIGHT -> window.say("Turn your head this way  →")
                FaceCheck.Step.PASSED -> {
                    window.close()
                    onPassed(running.parent?.name ?: "", picture)
                }
                FaceCheck.Step.FAILED -> {
                    window.close()
                    if (running.sawFace) onFailed(picture)
                }
            }
        }
    }

    /** Takes the samples for a new saved face. */
    fun enroll(activity: AppCompatActivity, name: String, onDone: (samples: List<FloatArray>) -> Unit, onUnavailable: () -> Unit) {
        val enrollment = FaceEnrollment()
        show(activity, "Saving $name", "Starting the camera...", null, onUnavailable) { window, now, _, frame ->
            val samples = enrollment.onFrame(now, frame)
            when {
                samples != null -> {
                    window.close()
                    onDone(samples)
                }
                frame == null -> window.say("Move closer, with light on the face and nobody else in the picture")
                else -> window.say("Look at the tablet and move your head a little: ${(enrollment.progress * 100).toInt()}%")
            }
        }
    }

    private class Window(private val dialog: AlertDialog, private val message: TextView) {
        fun say(text: String) {
            if (message.text != text) message.text = text
        }

        fun close() = dialog.dismiss()
    }

    /** [onOther] runs for the extra button, and when the camera cannot be used. */
    private fun show(
        activity: AppCompatActivity,
        title: String,
        firstMessage: String,
        otherButton: String?,
        onOther: () -> Unit,
        onPicture: (window: Window, now: Long, picture: Bitmap, frame: FaceFrame?) -> Unit,
    ) {
        val density = activity.resources.displayMetrics.density
        val preview = ImageView(activity).apply { adjustViewBounds = true }
        val message = TextView(activity).apply {
            text = firstMessage
            textSize = 20f
            gravity = Gravity.CENTER
            minLines = 2
        }
        val pad = (16 * density).toInt()
        val height = (activity.resources.displayMetrics.heightPixels * 0.4f).toInt()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(message)
            addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(content)
            .setNegativeButton("Cancel", null)
            .apply { if (otherButton != null) setNeutralButton(otherButton) { _, _ -> onOther() } }
            .create()
        val window = Window(dialog, message)
        var ended = false
        val camera = FaceCamera(activity, object : FaceCamera.Listener {
            override fun onPicture(now: Long, picture: Bitmap, frame: FaceFrame?) {
                if (ended) return
                preview.setImageBitmap(picture)
                onPicture(window, now, picture, frame)
            }

            override fun onUnavailable() {
                if (ended) return
                window.close()
                onOther()
            }
        })
        // Leaving the screen, or turning it off, ends the check and lets go of the camera.
        val leaving = object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) = dialog.dismiss()
        }
        dialog.setOnDismissListener {
            ended = true
            camera.stop()
            activity.lifecycle.removeObserver(leaving)
        }
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        activity.lifecycle.addObserver(leaving)
        dialog.show()
        camera.start()
    }

    /** Refused tries lock the face check the way wrong PINs lock the PIN. */
    fun lockedOut(activity: AppCompatActivity): Boolean =
        KidLock.prefs(activity).getLong(KEY_LOCKED_UNTIL, 0).let { until ->
            val now = SystemClock.elapsedRealtime()
            // After a restart the running clock starts over, so a longer wait than possible is an old one.
            until > now && until - now <= Pin.MAX_LOCKOUT_MS
        }

    fun recordTry(activity: AppCompatActivity, passed: Boolean) {
        val prefs = KidLock.prefs(activity)
        val fails = if (passed) 0 else prefs.getInt(KEY_FAILS, 0) + 1
        val until = Pin.lockoutMs(fails).let { if (it > 0) SystemClock.elapsedRealtime() + it else 0 }
        prefs.edit().putInt(KEY_FAILS, fails).putLong(KEY_LOCKED_UNTIL, until).commit()
    }

    private const val KEY_FAILS = "face_fails"
    private const val KEY_LOCKED_UNTIL = "face_locked_until"
}
