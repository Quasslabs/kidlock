package com.quasslabs.kidlock

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OvalPictureTest {
    @Test fun theMiddleAndTheEdgesOfTheOvalAreShown() {
        assertTrue(OvalPicture.shows(640, 480, 320f, 240f))
        assertTrue(OvalPicture.shows(640, 480, 320f, 5f))
        assertTrue(OvalPicture.shows(640, 480, 320f + 180, 240f))
    }

    @Test fun theSidesOfAWidePictureAreNotShown() {
        assertFalse(OvalPicture.shows(640, 480, 320f + 190, 240f))
        assertFalse(OvalPicture.shows(640, 480, 320f - 190, 240f))
    }

    @Test fun theCornersAroundTheOvalAreNotShown() {
        for (x in listOf(-150f, 150f)) for (y in listOf(-200f, 200f)) {
            assertFalse(OvalPicture.shows(640, 480, 320f + x, 240f + y))
        }
    }

    @Test fun aTallPictureIsCutAtTheTopAndBottom() {
        assertTrue(OvalPicture.shows(480, 1000, 240f, 500f + 300))
        assertFalse(OvalPicture.shows(480, 1000, 240f, 500f + 310))
    }
}
