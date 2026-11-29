package app.orchard.tv.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DissolveTest {
    @Test
    fun onceSettledOnlyTheCurrentTargetIsHeld() {
        val film = Shown<Any?>(ByteArray(8))
        val daily = Shown<Any?>(ByteArray(8))
        val passed = mutableListOf(film, daily)
        Shown.emptyAllBut(passed, daily)
        assertFalse(film.held)
        assertNull(film.value)
        assertTrue(daily.held)
        assertEquals(listOf(daily), passed)
        assertSame(passed.single(), daily)
    }

    @Test
    fun aNullTargetIsHeldAsNull() {
        val none = Shown<String?>(null)
        assertTrue(none.held)
        assertNull(none.value)
        Shown.emptyAllBut(mutableListOf(none), none)
        assertTrue(none.held)
    }
}
