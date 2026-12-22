package com.quasslabs.kidlock

import kotlin.math.abs
import kotlin.math.sqrt

/** What a saved face may do. A [KID] never opens anything: it is saved so a lookalike can be refused. */
enum class FaceRole { PARENT, KID }

/** A saved face: [samples] are the recognizer's numbers for several photos of one person, not the photos. */
class SavedFace(val name: String, val role: FaceRole, val samples: List<FloatArray>) {
    fun encode(): String =
        (listOf(role.name, name.replace(Regex("[\t\r\n]"), " ")) + samples.map { it.joinToString(",") }).joinToString("\t")

    companion object {
        fun decode(line: String): SavedFace? {
            val parts = line.split("\t")
            val role = FaceRole.entries.firstOrNull { it.name == parts[0] } ?: return null
            if (parts.size < 3) return null
            val samples = parts.drop(2).map { sample ->
                sample.split(",").map { it.toFloatOrNull() ?: return null }.toFloatArray()
            }
            return SavedFace(parts[1], role, samples)
        }
    }
}

/** Compares faces. Kept free of Android and OpenCV types so it can be unit tested. */
object FaceMatch {
    /**
     * Similarity runs from -1 to 1. The model's authors call two photos the same person from 0.363; this is
     * much stricter, because a child of the parent is exactly the person who will try.
     */
    const val SAME_PERSON = 0.50f

    /** A parent must also beat every saved child's face by this much. */
    const val KID_MARGIN = 0.10f

    /** The lowest similarity still accepted while the head is turned, when every match gets weaker. */
    const val STILL_SAME = 0.25f

    fun similarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return -1f
        var dot = 0f
        var aa = 0f
        var bb = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            aa += a[i] * a[i]
            bb += b[i] * b[i]
        }
        return if (aa == 0f || bb == 0f) -1f else dot / sqrt(aa * bb)
    }

    /** Average of the three best samples, so one lucky or bad sample does not decide. */
    fun score(face: FloatArray, saved: SavedFace): Float {
        val best = saved.samples.map { similarity(face, it) }.sortedDescending().take(3)
        return if (best.isEmpty()) -1f else best.average().toFloat()
    }

    /** The saved parent this face belongs to, or null when it is nobody, unclear, or closer to a child. */
    fun parent(face: FloatArray, saved: List<SavedFace>): SavedFace? {
        val (parents, kids) = saved.partition { it.role == FaceRole.PARENT }
        val best = parents.maxByOrNull { score(face, it) } ?: return null
        val score = score(face, best)
        val kid = kids.maxOfOrNull { score(face, it) } ?: -1f
        return best.takeIf { score >= SAME_PERSON && score - kid >= KID_MARGIN }
    }
}

/**
 * One camera frame with a face in it. [turn] is how far the nose sits from the middle of the eyes, in eye
 * distances: about 0 when looking straight ahead, positive when the head turns to the person's own left.
 * [x], [y] and [size] place the face in the frame.
 */
class FaceFrame(val turn: Float, val x: Float, val y: Float, val size: Float, val face: FloatArray)

/**
 * Decides whether a parent is really in front of the camera: look straight, turn the head to a side picked at
 * random, look straight again. A flat photo cannot do the turn, because its nose stays between its eyes
 * however it is tilted. The same face has to stay in view the whole time, so a photo cannot be swapped for a
 * real head halfway.
 */
class FaceCheck(private val saved: List<SavedFace>, startedAt: Long, private val pickLeft: () -> Boolean) {
    enum class Step { LOOK, TURN_LEFT, TURN_RIGHT, LOOK_AGAIN, PASSED, FAILED }

    var step = Step.LOOK
        private set

    /** The parent who passed, or who is being checked. */
    var parent: SavedFace? = null
        private set

    /** True once any face was seen, so an empty room does not count as a failed try. */
    var sawFace = false
        private set

    private val deadline = startedAt + TOTAL_MS
    private var stepStarted = startedAt
    private var streak = 0
    private var last: FaceFrame? = null
    private var lastSeen = startedAt

    /** Call for every frame, with null when there is no face or more than one. */
    fun onFrame(now: Long, frame: FaceFrame?): Step {
        if (step == Step.PASSED || step == Step.FAILED) return step
        if (now > deadline) return go(Step.FAILED, now)
        if (frame == null) {
            streak = 0
            if (step != Step.LOOK && now - lastSeen > MAX_GAP_MS) restart(now)
            return step
        }
        sawFace = true
        val jumped = last?.let { jumped(it, frame) } ?: false
        last = frame
        lastSeen = now
        when (step) {
            Step.LOOK -> {
                val match = if (abs(frame.turn) <= STRAIGHT) FaceMatch.parent(frame.face, saved) else null
                streak = if (match != null && (streak == 0 || match === parent) && !jumped) streak + 1 else 0
                if (match != null) parent = match
                if (streak >= LOOK_FRAMES) go(if (pickLeft()) Step.TURN_LEFT else Step.TURN_RIGHT, now)
            }
            Step.TURN_LEFT, Step.TURN_RIGHT -> {
                val towards = if (step == Step.TURN_LEFT) frame.turn else -frame.turn
                when {
                    !stillParent(frame, jumped) || now - stepStarted > STEP_MS -> restart(now)
                    towards <= -TURNED -> go(Step.FAILED, now) // the wrong way, as a recording would
                    towards >= TURNED -> if (++streak >= TURN_FRAMES) go(Step.LOOK_AGAIN, now)
                    else -> streak = 0
                }
            }
            Step.LOOK_AGAIN -> when {
                !stillParent(frame, jumped) || now - stepStarted > STEP_MS -> restart(now)
                abs(frame.turn) > STRAIGHT -> streak = 0
                FaceMatch.parent(frame.face, saved) === parent -> if (++streak >= LOOK_FRAMES) go(Step.PASSED, now)
                else -> streak = 0
            }
            Step.PASSED, Step.FAILED -> Unit
        }
        return step
    }

    private fun stillParent(frame: FaceFrame, jumped: Boolean) =
        !jumped && parent?.let { FaceMatch.score(frame.face, it) >= FaceMatch.STILL_SAME } ?: false

    /** A real head moves smoothly from frame to frame; a swapped one appears somewhere else or in another size. */
    private fun jumped(a: FaceFrame, b: FaceFrame): Boolean {
        val moved = maxOf(abs(a.x - b.x), abs(a.y - b.y)) / a.size
        return moved > 0.6f || b.size / a.size !in 0.6f..1.7f
    }

    private fun restart(now: Long) {
        parent = null
        go(Step.LOOK, now)
    }

    private fun go(next: Step, now: Long): Step {
        step = next
        stepStarted = now
        streak = 0
        return next
    }

    companion object {
        const val STRAIGHT = 0.16f
        const val TURNED = 0.30f
        private const val LOOK_FRAMES = 3
        private const val TURN_FRAMES = 2
        private const val MAX_GAP_MS = 700L
        private const val STEP_MS = 7_000L
        const val TOTAL_MS = 30_000L
    }
}

/** Collects the samples for a new saved face. */
class FaceEnrollment {
    private val samples = mutableListOf<FloatArray>()
    private var lastAt = 0L

    val progress: Float get() = samples.size / SAMPLES.toFloat()

    /** The finished samples, or null while more are needed. */
    fun onFrame(now: Long, frame: FaceFrame?): List<FloatArray>? {
        if (frame == null || abs(frame.turn) > MAX_TURN || now - lastAt < SPACING_MS) return null
        // Someone else stepped in, or the first sample was a bad one: start over with this face.
        if (samples.isNotEmpty() && samples.map { FaceMatch.similarity(it, frame.face) }.average() < SAME_FACE) samples.clear()
        samples += frame.face
        lastAt = now
        return if (samples.size >= SAMPLES) samples.toList() else null
    }

    private companion object {
        const val SAMPLES = 10
        const val SPACING_MS = 400L
        const val MAX_TURN = 0.25f
        const val SAME_FACE = 0.55
    }
}
