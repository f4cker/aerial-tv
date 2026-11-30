package app.orchard.tv.ui.home

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class PosterFitTest {
    @Test
    fun fullSizeWhereThereIsRoomUnderThePill() {
        assertEquals(1f, posterFit(484.dp), 0f)
        assertEquals(1f, posterFit(400.dp), 0f)
    }

    @Test
    fun smallerAboveATopRowThatLeavesLessRoom() {
        // One row on its plate: the block ends some 369 dp down, 299 dp under the pill.
        assertEquals(299f / 330f, posterFit(369.dp), 1e-4f)
        // Two rows: much less, but never under half.
        assertEquals(0.5f, posterFit(200.dp), 0f)
    }
}
