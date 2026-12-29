package com.quasslabs.kidlock

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Sounds for the face check, so nobody has to read the screen while turning their head: a spoken direction,
 * beeps while the turn is still missing, and a ding when it is done. The voice is the device's own; a device
 * without one still beeps. Main thread only.
 */
class FaceSounds(context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private var tones: ToneGenerator? = try {
        ToneGenerator(AudioManager.STREAM_MUSIC, VOLUME)
    } catch (e: RuntimeException) { // no free audio channel
        null
    }
    private var voiceReady = false
    private var waiting: String? = null
    private var current: String? = null
    private val voice: TextToSpeech = TextToSpeech(context.applicationContext) { status -> handler.post { onVoice(status) } }
    private val beep = object : Runnable {
        override fun run() {
            tones?.startTone(ToneGenerator.TONE_PROP_BEEP, 90)
            handler.postDelayed(this, BEEP_EVERY_MS)
        }
    }

    /** Says [text] once, however often it is asked for, and beeps from then on when [beeping]. */
    fun ask(text: String, beeping: Boolean) {
        if (text == current) return
        current = text
        handler.removeCallbacks(beep)
        speak(text)
        if (beeping) handler.postDelayed(beep, BEEP_AFTER_MS)
    }

    fun ding() {
        handler.removeCallbacks(beep)
        tones?.startTone(ToneGenerator.TONE_PROP_ACK, 200)
    }

    /** Lets a last word or ding finish. */
    fun release() {
        handler.removeCallbacks(beep)
        handler.postDelayed({
            voice.shutdown()
            tones?.release()
            tones = null
        }, 1500)
    }

    private fun onVoice(status: Int) {
        voiceReady = status == TextToSpeech.SUCCESS && voice.setLanguage(Locale.US) >= TextToSpeech.LANG_AVAILABLE
        waiting?.let { speak(it) }
        waiting = null
    }

    private fun speak(text: String) {
        if (voiceReady) voice.speak(text, TextToSpeech.QUEUE_FLUSH, null, text) else waiting = text
    }

    private companion object {
        const val VOLUME = 70
        const val BEEP_EVERY_MS = 450L
        const val BEEP_AFTER_MS = 800L
    }
}
