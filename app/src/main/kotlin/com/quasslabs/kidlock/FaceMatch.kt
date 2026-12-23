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

    /** The lowest similarity accepted between straight and turned, where every match gets weaker. */
    const val STILL_SAME = 0.35f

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

    /** How alike two saved people are. */
    fun likeness(a: SavedFace, b: SavedFace): Float =
        if (a.samples.isEmpty()) -1f else a.samples.map { score(it, b) }.average().toFloat()

    /** From here on two saved faces are the same person, not just alike. */
    const val SURELY_SAME = 0.80f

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
 * One camera frame with a face in it. [turn] is how far the nose sits from the middle of the eyes, measured
 * along the line between them, so tilting a photo does not change it. In eye distances it is about 0 when looking straight ahead, positive when the head turns to the person's own left.
 * [x], [y] and [size] place the face in the frame.
 */
class FaceFrame(val turn: Float, val x: Float, val y: Float, val size: Float, val face: FloatArray)

/**
 * Decides whether a parent is really in front of the camera: look straight, then turn the head to a side
 * picked at random and back, [turns] times. Only the next side is ever shown, and each turn has a short limit,
 * so there is little time to find the right piece of a video. A turn counts only when the head was seen moving
 * in it, so flicking from a front photo to a side photo does not. After the first match nothing starts
 * over: a wrong turn, a swapped face or a pause is a refused try.
 */
class FaceCheck(
    private val saved: List<SavedFace>,
    startedAt: Long,
    private val turns: Int,
    private val pickLeft: () -> Boolean,
) {
    enum class Step { LOOK, TURN_LEFT, TURN_RIGHT, LOOK_AGAIN, PASSED, FAILED }

    /** Why a try was refused, so the parent knows what to do differently. */
    enum class Refusal { NO_FACE, NOT_RECOGNIZED, TOO_SLOW, WRONG_WAY, LOST }

    var step = Step.LOOK
        private set

    /** Set once [step] is [Step.FAILED]. */
    var refusal: Refusal? = null
        private set

    /** The best match with a saved parent while looking straight ahead. Tells bad light from a wrong turn. */
    var bestScore = -1f
        private set

    /** The parent who passed, or who is being checked. */
    var parent: SavedFace? = null
        private set

    /** True once any face was seen, so an empty room does not count as a refused try. */
    var sawFace = false
        private set

    private val deadline = startedAt + LOOK_MS
    private var stepStarted = startedAt
    private var streak = 0
    private var turned = 0
    private var leastTurn = Float.MAX_VALUE
    private var mostTurn = 0f
    private var last: FaceFrame? = null
    private var lastSeen = startedAt

    /** Call for every frame, with null when there is no face, more than one, or one that is tilted. */
    fun onFrame(now: Long, frame: FaceFrame?): Step {
        if (step == Step.PASSED || step == Step.FAILED) return step
        if (step == Step.LOOK && now > deadline) return refuse(if (sawFace) Refusal.NOT_RECOGNIZED else Refusal.NO_FACE, now)
        if (step != Step.LOOK && now - stepStarted > STEP_MS) return refuse(Refusal.TOO_SLOW, now)
        if (frame == null) {
            if (step == Step.LOOK) streak = 0
            return if (step != Step.LOOK && now - lastSeen > MAX_GAP_MS) refuse(Refusal.LOST, now) else step
        }
        sawFace = true
        val jumped = last?.let { jumped(it, frame) } ?: false
        last = frame
        lastSeen = now
        val match = FaceMatch.parent(frame.face, saved)
        if (step == Step.LOOK) return look(now, frame, match, jumped)

        val score = parent?.let { FaceMatch.score(frame.face, it) } ?: -1f
        if (jumped || score < FaceMatch.STILL_SAME) return refuse(Refusal.LOST, now)
        // Where it counts, straight or fully turned, the face must match as well as at the start.
        val same = match === parent
        if (step == Step.LOOK_AGAIN) {
            return when {
                !same || abs(frame.turn) > STRAIGHT -> step
                turned >= turns -> go(Step.PASSED, now)
                else -> nextTurn(now)
            }
        }
        val towards = if (step == Step.TURN_LEFT) frame.turn else -frame.turn
        if (towards <= -TURNED) return refuse(Refusal.WRONG_WAY, now)
        if (towards < MOVING) return step
        leastTurn = minOf(leastTurn, towards)
        mostTurn = maxOf(mostTurn, towards)
        if (!same || towards < TURNED || mostTurn - leastTurn < MOTION) return step
        turned++
        return go(Step.LOOK_AGAIN, now)
    }

    private fun look(now: Long, frame: FaceFrame, match: SavedFace?, jumped: Boolean): Step {
        if (abs(frame.turn) <= STRAIGHT) {
            saved.filter { it.role == FaceRole.PARENT }.forEach { bestScore = maxOf(bestScore, FaceMatch.score(frame.face, it)) }
        }
        val good = match != null && abs(frame.turn) <= STRAIGHT && !jumped
        streak = when {
            !good -> 0
            match === parent -> streak + 1
            else -> 1
        }
        if (good) parent = match
        return if (streak >= LOOK_FRAMES) nextTurn(now) else step
    }

    /** A real head moves smoothly from frame to frame; a swapped one appears somewhere else or in another size. */
    private fun jumped(a: FaceFrame, b: FaceFrame): Boolean {
        val moved = maxOf(abs(a.x - b.x), abs(a.y - b.y)) / a.size
        return moved > 0.6f || b.size / a.size !in 0.6f..1.7f
    }

    private fun nextTurn(now: Long) = go(if (pickLeft()) Step.TURN_LEFT else Step.TURN_RIGHT, now)

    private fun refuse(why: Refusal, now: Long): Step {
        refusal = why
        return go(Step.FAILED, now)
    }

    private fun go(next: Step, now: Long): Step {
        step = next
        stepStarted = now
        streak = 0
        leastTurn = Float.MAX_VALUE
        mostTurn = 0f
        return next
    }

    companion object {
        const val STRAIGHT = 0.16f

        /** People turn to 0.6 or more when asked. A photo curled into a tube reached 0.36. */
        const val TURNED = 0.40f

        /** From here on the head is on its way. A photo held still keeps one value; a head passes through many. */
        private const val MOVING = 0.18f
        private const val MOTION = 0.07f
        const val MOST_TURNS = 3

        /** One turn for a parent, and one more after each refused try. */
        fun turnsAfter(refused: Int) = (1 + refused).coerceIn(1, MOST_TURNS)

        private const val LOOK_FRAMES = 3
        private const val MAX_GAP_MS = 700L

        /** For one turn, and for coming back from it. */
        const val STEP_MS = 4_000L
        const val LOOK_MS = 20_000L
    }
}

/** Collects the samples for a new saved face: some straight, some turned to each side. */
class FaceEnrollment {
    enum class Want { STRAIGHT, LEFT, RIGHT }

    private val samples = mutableListOf<FloatArray>()
    private var lastAt = 0L

    /** What the person should do next. */
    val want: Want
        get() = when {
            samples.size < STRAIGHT_SAMPLES -> Want.STRAIGHT
            samples.size < STRAIGHT_SAMPLES + SIDE_SAMPLES -> Want.LEFT
            else -> Want.RIGHT
        }
    val progress: Float get() = samples.size / TOTAL.toFloat()

    /** The finished samples, or null while more are needed. */
    fun onFrame(now: Long, frame: FaceFrame?): List<FloatArray>? {
        if (frame == null || now - lastAt < SPACING_MS) return null
        val fits = when (want) {
            Want.STRAIGHT -> abs(frame.turn) <= FaceCheck.STRAIGHT
            Want.LEFT -> frame.turn in FaceCheck.TURNED..MAX_TURN
            Want.RIGHT -> -frame.turn in FaceCheck.TURNED..MAX_TURN
        }
        if (!fits) return null
        lastAt = now
        // Someone else stepped in, or the first sample was a bad one: start over.
        val needed = if (want == Want.STRAIGHT) SAME_STRAIGHT else SAME_TURNED
        if (samples.isNotEmpty() && samples.take(STRAIGHT_SAMPLES).map { FaceMatch.similarity(it, frame.face) }.average() < needed) {
            samples.clear()
            return null
        }
        samples += frame.face
        return if (samples.size >= TOTAL) samples.toList() else null
    }

    private companion object {
        const val STRAIGHT_SAMPLES = 6
        const val SIDE_SAMPLES = 4
        const val TOTAL = STRAIGHT_SAMPLES + 2 * SIDE_SAMPLES
        const val SPACING_MS = 300L
        const val MAX_TURN = 0.8f
        const val SAME_STRAIGHT = 0.55
        const val SAME_TURNED = 0.30
    }
}
