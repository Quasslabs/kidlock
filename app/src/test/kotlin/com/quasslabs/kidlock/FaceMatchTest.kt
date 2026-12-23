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
    private inner class Run(vararg lefts: Boolean, saved: List<SavedFace> = listOf(parent, kid)) {
        var now = 0L
        private val sides = lefts.iterator()
        val check = FaceCheck(saved, 0, turns = maxOf(lefts.size, 1)) { sides.next() }
        fun feed(turn: Float, face: FloatArray = parentFace, times: Int = 1, x: Float = 300f, size: Float = 200f): Step {
            repeat(times) { now += 200; check.onFrame(now, FaceFrame(turn, x, 240f, size, face)) }
            return check.step
        }
        fun gap(ms: Long): Step { now += ms; return check.onFrame(now, null) }
    }

    @Test fun threeTurnsToTheShownSidesPass() = Run(true, false, false).run {
        assertEquals(Step.TURN_LEFT, feed(0f, times = 3))
        assertEquals("not far enough yet", Step.TURN_LEFT, feed(0.2f))
        assertEquals(Step.LOOK_AGAIN, feed(0.4f))
        assertEquals(Step.TURN_RIGHT, feed(0f))
        feed(-0.2f)
        assertEquals(Step.LOOK_AGAIN, feed(-0.4f))
        assertEquals("the same side again needs looking straight first", Step.LOOK_AGAIN, feed(-0.4f))
        assertEquals(Step.TURN_RIGHT, feed(0f))
        feed(-0.2f)
        assertEquals(Step.LOOK_AGAIN, feed(-0.4f))
        assertEquals(Step.PASSED, feed(0f))
        assertEquals(parent, check.parent)
    }

    @Test fun aPhotoThatNeverTurnsFails() = Run(true).run {
        assertEquals(Step.FAILED, feed(0f, times = 40))
        assertTrue(check.sawFace)
    }

    @Test fun turningTheWrongWayFailsForGood() = Run(true).run {
        feed(0f, times = 3)
        assertEquals(Step.FAILED, feed(-0.4f))
        assertEquals(Step.FAILED, feed(0f, times = 5))
    }

    @Test fun aSlowTurnFails() = Run(true).run {
        feed(0f, times = 3)
        assertEquals("four seconds is the limit", Step.TURN_LEFT, feed(0.2f, times = 20))
        assertEquals(Step.FAILED, feed(0.4f))
    }

    @Test fun oneTurnIsEnoughForAParentAndRefusalsAddMore() {
        Run(true).run { feed(0f, times = 3); feed(0.2f); feed(0.4f); assertEquals(Step.PASSED, feed(0f)) }
        assertEquals(listOf(1, 2, 3, 3), listOf(0, 1, 2, 9).map { FaceCheck.turnsAfter(it) })
    }

    @Test fun flickingToASidePhotoIsNotATurn() = Run(true).run {
        feed(0f, times = 3)
        assertEquals(Step.TURN_LEFT, feed(0.6f, times = 3))
        assertEquals("a shaking hand changes nothing", Step.TURN_LEFT, feed(0.63f))
        assertEquals("nor does flicking back and forth", Step.TURN_LEFT, feed(0f).let { feed(0.6f) })
        assertEquals("a head that keeps moving counts", Step.LOOK_AGAIN, feed(0.7f))
    }

    @Test fun fastTurnsLikeTheOnesRecordedOnATabletPass() = Run(true, false, true).run {
        // Turn values from a real parent on a slow tablet: some turns skip every angle in between.
        for (turn in listOf(0.01f, 0.05f, 0.09f)) feed(turn)
        assertEquals(Step.LOOK_AGAIN, listOf(0.12f, 0.09f, 0.38f, 0.58f).map { feed(it) }.last())
        feed(0.68f)
        assertEquals(Step.TURN_RIGHT, feed(0.13f))
        assertEquals(Step.TURN_RIGHT, feed(-0.66f))
        assertEquals(Step.LOOK_AGAIN, feed(-0.44f))
        assertEquals(Step.TURN_LEFT, feed(-0.09f))
        assertEquals(Step.LOOK_AGAIN, listOf(0.59f, 0.60f, 0.66f).map { feed(it) }.last())
        assertEquals(Step.PASSED, feed(0.08f))
    }

    @Test fun nobodyElseCanDoTheTurnOrTheReturn() {
        for (other in listOf(strangerFace, kidFace)) {
            Run(true).run { feed(0f, times = 3); assertEquals(Step.FAILED, feed(0.4f, other, times = 25)) }
            Run(true).run { feed(0f, times = 3); feed(0.2f); feed(0.4f); assertEquals(Step.FAILED, feed(0f, other, times = 25)) }
        }
    }

    @Test fun aSavedKidNeverGetsPastTheFirstLook() = Run().run {
        assertEquals(Step.LOOK, feed(0f, kidFace, times = 50))
        assertEquals(Step.FAILED, feed(0f, kidFace, times = 60))
    }

    @Test fun aFaceThatJumpsOrVanishesFails() {
        Run(true).run { feed(0f, times = 3); assertEquals(Step.FAILED, feed(0.4f, x = 600f)) }
        Run(true).run { feed(0f, times = 3); assertEquals(Step.FAILED, feed(0.4f, size = 80f)) }
        Run(true).run { feed(0f, times = 3); assertEquals(Step.TURN_LEFT, gap(300)); assertEquals(Step.FAILED, gap(600)) }
    }

    @Test fun beforeTheFirstMatchNothingIsLost() = Run(true).run {
        feed(0f, times = 2)
        gap(2000)
        assertEquals("the count starts again", Step.LOOK, feed(0f, times = 2))
        assertEquals(Step.TURN_LEFT, feed(0f))
    }

    @Test fun anEmptyRoomFailsWithoutCountingAsATry() = Run().run {
        assertEquals(Step.FAILED, gap(FaceCheck.LOOK_MS + 1))
        assertEquals(false, check.sawFace)
    }

    @Test fun aRefusedTrySaysWhy() {
        fun why(steps: Run.() -> Unit) = Run(true).let { it.steps(); assertEquals(Step.FAILED, it.check.step); it.check.refusal }
        assertEquals(FaceCheck.Refusal.NO_FACE, why { gap(FaceCheck.LOOK_MS + 1) })
        assertEquals(FaceCheck.Refusal.NOT_RECOGNIZED, why { feed(0f, strangerFace, times = 110) })
        assertEquals(FaceCheck.Refusal.TOO_SLOW, why { feed(0f, times = 30) })
        assertEquals(FaceCheck.Refusal.WRONG_WAY, why { feed(0f, times = 3); feed(-0.4f) })
        assertEquals(FaceCheck.Refusal.LOST, why { feed(0f, times = 3); gap(900) })
        Run(true).run { feed(0f, kidFace); assertEquals(0.6f, check.bestScore, 0.01f); assertNull(check.refusal) }
    }

    @Test fun enrollmentWantsStraightThenBothSidesOfOnePerson() {
        val enrollment = FaceEnrollment()
        var now = 0L
        fun feed(face: FloatArray, turn: Float): List<FloatArray>? {
            now += 500
            return enrollment.onFrame(now, FaceFrame(turn, 0f, 0f, 200f, face))
        }
        repeat(3) { feed(strangerFace, 0f) }
        feed(parentFace, 0f)
        assertEquals("another face starts it over", 0f, enrollment.progress, 0f)
        repeat(6) { assertNull(feed(parentFace, 0f)) }
        assertEquals(FaceEnrollment.Want.LEFT, enrollment.want)
        assertNull("wrong side", feed(parentFace, -0.4f))
        assertEquals(FaceEnrollment.Want.LEFT, enrollment.want)
        repeat(4) { assertNull(feed(parentFace, 0.4f)) }
        assertEquals(FaceEnrollment.Want.RIGHT, enrollment.want)
        repeat(3) { assertNull(feed(parentFace, -0.4f)) }
        assertEquals(14, feed(parentFace, -0.4f)!!.size)
    }
}
