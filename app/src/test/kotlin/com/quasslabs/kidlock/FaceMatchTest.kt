package com.quasslabs.kidlock

import com.quasslabs.kidlock.FaceCheck.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceMatchTest {
    private fun v(vararg x: Float) = x
    private val parentFace = v(1f, 0f, 0f)
    private val kidFace = v(0.6f, 0.8f, 0f) // 0.6 like the parent: a strong family likeness
    private val strangerFace = v(0f, 0f, 1f)
    private val parent = SavedFace("Pat", FaceRole.PARENT, List(3) { parentFace })
    private val kid = SavedFace("Sam", FaceRole.KID, List(3) { kidFace })

    @Test fun recognizesAParentAndNobodyElse() {
        assertEquals(parent, FaceMatch.parent(parentFace, listOf(parent)))
        assertNull(FaceMatch.parent(strangerFace, listOf(parent)))
        assertNull(FaceMatch.parent(parentFace, emptyList()))
    }

    @Test fun aSavedKidIsRefusedEvenWhenTheyLookLikeTheParent() {
        assertNotNull("without the kid saved, the likeness would pass", FaceMatch.parent(kidFace, listOf(parent)))
        assertNull(FaceMatch.parent(kidFace, listOf(parent, kid)))
        assertEquals(parent, FaceMatch.parent(parentFace, listOf(parent, kid)))
        // In between the two is not good enough either.
        assertNull(FaceMatch.parent(v(0.9f, 0.43f, 0f), listOf(parent, kid)))
    }

    @Test fun oddInputNeverMatches() {
        assertEquals(-1f, FaceMatch.similarity(v(), v()), 0f)
        assertEquals(-1f, FaceMatch.similarity(v(1f), v(1f, 2f)), 0f)
        assertEquals(-1f, FaceMatch.similarity(v(0f, 0f), v(1f, 0f)), 0f)
        assertNull(FaceMatch.parent(parentFace, listOf(SavedFace("Empty", FaceRole.PARENT, emptyList()))))
    }

    @Test fun savedFacesSurviveARoundTrip() {
        val copy = SavedFace.decode(SavedFace("A\tb", FaceRole.KID, listOf(v(0.5f, -1.25f), v(3f, 4f))).encode())!!
        assertEquals("A b", copy.name)
        assertEquals(FaceRole.KID, copy.role)
        assertEquals(listOf(listOf(0.5f, -1.25f), listOf(3f, 4f)), copy.samples.map { it.toList() })
        assertNull(SavedFace.decode(""))
        assertNull(SavedFace.decode("PARENT\tPat"))
        assertNull(SavedFace.decode("BOSS\tPat\t1,2"))
        assertNull(SavedFace.decode("PARENT\tPat\t1,x"))
    }

    /** Feeds frames 200 ms apart and remembers the last step. */
    private inner class Run(left: Boolean, saved: List<SavedFace> = listOf(parent, kid)) {
        var now = 0L
        val check = FaceCheck(saved, 0) { left }
        fun feed(turn: Float, face: FloatArray = parentFace, times: Int = 1, x: Float = 300f, size: Float = 200f): Step {
            repeat(times) { now += 200; check.onFrame(now, FaceFrame(turn, x, 240f, size, face)) }
            return check.step
        }
        fun gap(ms: Long): Step { now += ms; return check.onFrame(now, null) }
    }

    @Test fun lookTurnLookPasses() {
        for (left in listOf(true, false)) Run(left).run {
            assertEquals(if (left) Step.TURN_LEFT else Step.TURN_RIGHT, feed(0f, times = 3))
            val side = if (left) 1 else -1
            feed(0.2f * side)
            assertEquals(Step.LOOK_AGAIN, feed(0.4f * side, times = 2))
            assertEquals(Step.PASSED, feed(0f, times = 3))
            assertEquals(parent, check.parent)
        }
    }

    @Test fun aPhotoThatNeverTurnsDoesNotPass() = Run(true).run {
        feed(0f, times = 200)
        assertEquals(Step.FAILED, check.step)
        assertTrue(check.sawFace)
    }

    @Test fun turningTheWrongWayFails() = Run(true).run {
        feed(0f, times = 3)
        assertEquals(Step.FAILED, feed(-0.4f))
        assertEquals("a failed check stays failed", Step.FAILED, feed(0f, times = 5))
    }

    @Test fun someoneElseCannotDoTheTurn() = Run(true).run {
        feed(0f, times = 3)
        assertEquals(Step.LOOK, feed(0.4f, strangerFace))
    }

    @Test fun someoneElseCannotFinishTheCheck() = Run(true).run {
        feed(0f, times = 3)
        assertEquals(Step.LOOK_AGAIN, feed(0.4f, times = 2))
        feed(0f, kidFace, times = 20)
        assertTrue(check.step != Step.PASSED)
    }

    @Test fun aFaceThatJumpsOrVanishesStartsOver() {
        Run(true).run { feed(0f, times = 3); assertEquals(Step.LOOK, feed(0.4f, x = 600f)) }
        Run(true).run { feed(0f, times = 3); assertEquals(Step.LOOK, feed(0.4f, size = 80f)) }
        Run(true).run { feed(0f, times = 3); assertEquals(Step.TURN_LEFT, gap(300)); assertEquals(Step.LOOK, gap(600)) }
    }

    @Test fun anEmptyRoomFailsWithoutCountingAsATry() = Run(true).run {
        assertEquals(Step.FAILED, gap(FaceCheck.TOTAL_MS + 1))
        assertEquals(false, check.sawFace)
    }

    @Test fun enrollmentCollectsOnePersonAndStartsOverForAnother() {
        val enrollment = FaceEnrollment()
        var now = 0L
        fun feed(face: FloatArray, turn: Float = 0f): List<FloatArray>? { now += 500; return enrollment.onFrame(now, FaceFrame(turn, 0f, 0f, 200f, face)) }
        repeat(5) { assertNull(feed(strangerFace)) }
        assertNull("turned too far", feed(parentFace, 0.5f))
        assertEquals(0.5f, enrollment.progress, 0.01f)
        repeat(9) { assertNull(feed(parentFace)) }
        val samples = feed(parentFace)!!
        assertEquals(10, samples.size)
        assertTrue(samples.all { it.contentEquals(parentFace) })
    }
}
