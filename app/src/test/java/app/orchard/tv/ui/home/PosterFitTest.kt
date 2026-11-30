package app.orchard.tv.ui.home

import org.junit.Assert.assertEquals
import org.junit.Test

class PosterFitTest {
    @Test
    fun fullSizeWhereItFits() {
        assertEquals(1f, posterFit(800f, 700), 0f)
        assertEquals(1f, posterFit(700f, 700), 0f)
    }

    @Test
    fun smallerWhereTheRoomIsShort() {
        assertEquals(0.75f, posterFit(525f, 700), 1e-6f)
        // Never under half.
        assertEquals(0.5f, posterFit(100f, 700), 0f)
    }

    @Test
    fun fullUntilMeasured() {
        assertEquals(1f, posterFit(100f, 0), 0f)
    }
}
