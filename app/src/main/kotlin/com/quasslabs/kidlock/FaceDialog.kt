package com.quasslabs.kidlock

import android.content.Context
import android.graphics.Bitmap
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.security.SecureRandom

/** The camera window used to check a parent's face and to save a new one. */
object FaceDialog {
    private const val LOOK = "Look straight at the tablet"
    private const val TURN_LEFT = "←  Turn your head left"
    private const val TURN_RIGHT = "Turn your head right  →"
    private const val CANNOT_SEE = "I can't see one clear face. Move closer, hold your head upright, and keep others out of the picture."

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
        val turns = FaceCheck.turnsAfter(KidLock.prefs(activity).getInt(KEY_FAILS, 0))
        var before = FaceCheck.Step.LOOK
        var check: FaceCheck? = null
        var lastPicture: Bitmap? = null
        var answered = false
        // Cancel, Use PIN or turning the screen off after showing a face counts as a refused try. Otherwise
        // someone could stop just before the check fails and try again forever. A right PIN clears the count.
        val abandoned = { lastPicture?.let { if (!answered && check?.sawFace == true) onFailed(it) } ?: Unit }
        show(activity, title, "Starting the camera...", "Use PIN", usePin, abandoned) { window, now, picture, frame ->
            lastPicture = picture
            // The clock starts with the first picture, because loading the models can take a while.
            val running = check ?: FaceCheck(saved, now, turns) { random.nextBoolean() }.also { check = it }
            val step = running.onFrame(now, frame)
            when (step) {
                FaceCheck.Step.LOOK -> if (frame == null) window.say(CANNOT_SEE) else window.ask(LOOK, "Look at the tablet")
                FaceCheck.Step.LOOK_AGAIN -> {
                    if (before != step) window.sounds.ding()
                    window.ask(LOOK, "Look back")
                }
                FaceCheck.Step.TURN_LEFT -> window.ask(TURN_LEFT, "Turn left", beeping = true)
                FaceCheck.Step.TURN_RIGHT -> window.ask(TURN_RIGHT, "Turn right", beeping = true)
                FaceCheck.Step.PASSED -> {
                    answered = true
                    window.sounds.ding()
                    window.close()
                    onPassed(running.parent?.name ?: "", picture)
                }
                FaceCheck.Step.FAILED -> window.close()
            }
            before = step
        }
    }

    /** Takes the samples for a new saved face. */
    fun enroll(activity: AppCompatActivity, name: String, onDone: (samples: List<FloatArray>, picture: Bitmap) -> Unit, onUnavailable: () -> Unit) {
        val enrollment = FaceEnrollment()
        var before = enrollment.want
        var straight: Bitmap? = null
        show(activity, "Saving $name", "Starting the camera...", null, onUnavailable, onEnded = {}) { window, now, picture, found ->
            // Someone nearer at the edge must not be saved without anyone seeing them on the screen.
            val frame = found?.takeIf { OvalPicture.shows(picture, it) }
            // The parent confirms this picture later, so it shows the face from the front.
            if (frame != null && enrollment.want == FaceEnrollment.Want.STRAIGHT) straight = picture
            val samples = enrollment.onFrame(now, frame)
            when {
                samples != null -> {
                    window.sounds.ding()
                    window.sounds.ask("Done", beeping = false)
                    window.close()
                    onDone(samples, straight ?: picture)
                }
                frame == null -> window.say(if (found == null) CANNOT_SEE else "Put your face in the middle of the oval")
                else -> {
                    val want = enrollment.want
                    if (want != before) window.sounds.ding()
                    before = want
                    val (shown, spoken) = when (want) {
                        FaceEnrollment.Want.STRAIGHT -> LOOK to "Look at the tablet"
                        FaceEnrollment.Want.LEFT -> "$TURN_LEFT and hold it" to "Turn left, and hold it"
                        FaceEnrollment.Want.RIGHT -> "$TURN_RIGHT and hold it" to "Turn right, and hold it"
                    }
                    window.ask("$shown\n${(enrollment.progress * 100).toInt()}%", spoken, beeping = want != FaceEnrollment.Want.STRAIGHT)
                }
            }
        }
    }

    private class Window(private val dialog: AlertDialog, private val message: TextView, val sounds: FaceSounds) {
        fun say(text: String) {
            if (message.text != text) message.text = text
        }

        fun ask(shown: String, spoken: String, beeping: Boolean = false) {
            say(shown)
            sounds.ask(spoken, beeping)
        }

        fun close() = dialog.dismiss()
    }

    /** [onOther] runs for the extra button, and when the camera cannot be used. [onEnded] runs however it ends. */
    private fun show(
        activity: AppCompatActivity,
        title: String,
        firstMessage: String,
        otherButton: String?,
        onOther: () -> Unit,
        onEnded: () -> Unit,
        onPicture: (window: Window, now: Long, picture: Bitmap, frame: FaceFrame?) -> Unit,
    ) {
        val density = activity.resources.displayMetrics.density
        val preview = OvalPicture(activity)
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
        val window = Window(dialog, message, FaceSounds(activity))
        var ended = false
        val camera = FaceCamera(activity, object : FaceCamera.Listener {
            override fun onPicture(now: Long, picture: Bitmap, frame: FaceFrame?) {
                if (ended) return
                preview.picture = picture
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
            window.sounds.release()
            activity.lifecycle.removeObserver(leaving)
            onEnded()
        }
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        activity.lifecycle.addObserver(leaving)
        dialog.show()
        camera.start()
    }

    /** Refused tries lock the face check the way wrong PINs lock the PIN. */
    fun lockedOut(activity: AppCompatActivity): Boolean =
        KidLock.prefs(activity).getLong(KEY_LOCKED_UNTIL, 0).let { until ->
            // The clock on the wall, like the PIN's own lockout, so a restart does not end the wait.
            val now = System.currentTimeMillis()
            until > now && until - now <= Pin.MAX_LOCKOUT_MS
        }

    fun recordTry(context: Context, passed: Boolean) {
        val prefs = KidLock.prefs(context)
        val fails = if (passed) 0 else prefs.getInt(KEY_FAILS, 0) + 1
        val until = Pin.lockoutMs(fails).let { if (it > 0) System.currentTimeMillis() + it else 0 }
        prefs.edit().putInt(KEY_FAILS, fails).putLong(KEY_LOCKED_UNTIL, until).commit()
    }

    private const val KEY_FAILS = "face_fails"
    private const val KEY_LOCKED_UNTIL = "face_locked_until"
}
