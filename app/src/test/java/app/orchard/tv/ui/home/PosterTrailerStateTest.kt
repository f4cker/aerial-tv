package app.orchard.tv.ui.home

import app.orchard.tv.shelf.ShelfTrailer
import app.orchard.tv.shelf.TrailerPhase
import app.orchard.tv.shelf.TrailerPlayback
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PosterTrailerStateTest {
    @Test
    fun aSessionCleanedUpLateLeavesTheNextOneAlone() {
        val state = PosterTrailerState()
        val old = Any()
        val new = Any()
        state.begin(old, Job())
        state.phase(old, TrailerPhase.Asking)
        state.begin(new, Job())
        state.phase(new, TrailerPhase.Loading)
        // The old one's finally, after the new one began.
        state.phase(old, TrailerPhase.Still)
        state.cover(old, 0f)
        assertEquals(TrailerPhase.Loading, state.phase)
        assertTrue(state.busy)
    }

    @Test
    fun aSessionCutShortWithNoneAfterItGoesBackToStill() {
        val state = PosterTrailerState()
        val s = Any()
        state.begin(s, Job())
        state.phase(s, TrailerPhase.Asking)
        state.phase(s, TrailerPhase.Still)
        assertFalse(state.busy)
    }

    @Test
    fun stopEndsTheQuestionAndThePlayerAtOnce() {
        val state = PosterTrailerState()
        val s = Any()
        val job = Job()
        var released = 0
        state.begin(s, job)
        state.phase(s, TrailerPhase.Playing)
        state.cover(s, 1f)
        state.playback = object : TrailerPlayback {
            override suspend fun start(trailer: ShelfTrailer) = true
            override fun durationMs() = 0L
            override suspend fun finish() = true
            override fun release() { released++ }
        }
        assertTrue(state.stop())
        assertTrue(job.isCancelled)
        assertEquals(1, released)
        assertEquals(TrailerPhase.Still, state.phase)
        assertEquals(0f, state.cover)
        // Its late writes are not its own any more; and again is nothing.
        state.phase(s, TrailerPhase.Playing)
        assertFalse(state.busy)
        assertFalse(state.stop())
    }

    @Test
    fun theFilmFadesThePictureOutBeforeTheShadingIn() {
        for (i in 0..100) {
            val c = i / 100f
            val both = PosterTrailerState.backdropAlpha(c) > 0f && PosterTrailerState.shadeAlpha(c) > 0f
            assertFalse("both at $c", both)
        }
        assertEquals(1f, PosterTrailerState.backdropAlpha(0f))
        assertEquals(1f, PosterTrailerState.shadeAlpha(1f))
    }
}
