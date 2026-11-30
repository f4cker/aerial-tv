package app.orchard.tv.shelf

import android.database.MatrixCursor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ShelfTrailersTest {
    @Test
    fun onlyHttpsOrTheTvsOwnRelayIsPlayed() {
        val ok = listOf(
            "https://img3.doubanio.com/view/trailer/abc.mp4?sig=1",
            "https://example.com/t.mkv",
            "http://127.0.0.1:8096/trailer/0123456789abcdef0123456789abcdef",
        )
        ok.forEach { assertEquals(it, ShelfTrailerAddress.accept(it)) }
        val no = listOf(
            null, "",
            "http://example.com/t.mp4",
            "http://127.0.0.1/t.mp4", // no port
            "http://localhost:8096/t.mp4",
            "http://127.0.0.2:8096/t.mp4",
            "http://192.168.1.2:8096/t.mp4",
            "https://user:pw@example.com/t.mp4",
            "http://x@127.0.0.1:8096/t.mp4",
            "file:///sdcard/t.mp4",
            "content://com.layoute.cinema.topshelf/t",
            "rtsp://example.com/t",
            "HTTPS://example.com/t.mp4",
            "https:///t.mp4",
            "https://example.com/a b.mp4",
            "https://example.com\\@127.0.0.1:1/t",
            "https://example.com/t.mp4\n",
            "javascript:alert(1)",
        )
        no.forEach { assertNull(it, ShelfTrailerAddress.accept(it)) }
    }

    @Test
    fun anAddressOverTheLimitIsTurnedDown() {
        val head = "https://example.com/"
        assertNotNull(ShelfTrailerAddress.accept(head + "a".repeat(ShelfLimits.URI - head.length)))
        assertNull(ShelfTrailerAddress.accept(head + "a".repeat(ShelfLimits.URI - head.length + 1)))
    }

    @Test
    fun headersMustBePlainText() {
        assertEquals("Flick/1.0", ShelfTrailerAddress.header("Flick/1.0"))
        assertNull(ShelfTrailerAddress.header("a\r\nX-Evil: 1"))
        assertNull(ShelfTrailerAddress.header(" "))
        assertNull(ShelfTrailerAddress.header("x".repeat(513)))
    }

    @Test
    fun theTrailerRowAndItsOptionalColumns() {
        val c = MatrixCursor(arrayOf("uri", "user_agent", "referer", "mime", "expires_at")).apply {
            addRow(arrayOf<Any?>("https://example.com/t.mp4", null, "https://movie.douban.com/", "video/mp4", 1_700_000_000_000L))
        }
        val t = ShelfCursors.trailer(c)!!
        assertEquals("https://example.com/t.mp4", t.uri)
        assertNull(t.userAgent)
        assertEquals("https://movie.douban.com/", t.referer)
        assertEquals(1_700_000_000_000L, t.expiresAt)
        // No rows, or an address that is not played: none.
        assertNull(ShelfCursors.trailer(MatrixCursor(arrayOf("uri", "expires_at"))))
        val bad = MatrixCursor(arrayOf("uri")).apply { addRow(arrayOf<Any?>("http://example.com/t.mp4")) }
        assertNull(ShelfCursors.trailer(bad))
        // Only the address: no expiry.
        val bare = MatrixCursor(arrayOf("uri")).apply { addRow(arrayOf<Any?>("https://example.com/t.mp4")) }
        assertEquals(0L, ShelfCursors.trailer(bare)!!.expiresAt)
    }

    @Test
    fun itemsReadTheTrailerFlagWhereThereIsOne() {
        val c = MatrixCursor(arrayOf("key", "title", "intent_uri", "trailer")).apply {
            addRow(arrayOf<Any?>("a", "A", "intent:#Intent;end", 1))
            addRow(arrayOf<Any?>("b", "B", "intent:#Intent;end", 0))
            addRow(arrayOf<Any?>("c", "C", "intent:#Intent;end", null))
            addRow(arrayOf<Any?>("d", "D", "intent:#Intent;end", 2))
        }
        assertEquals(listOf(true, false, false, false), ShelfCursors.items(c).map { it.trailer })
        // Sources from before the column: none has one.
        val old = MatrixCursor(arrayOf("key", "title", "intent_uri")).apply { addRow(arrayOf<Any?>("a", "A", "intent:#Intent;end")) }
        assertFalse(ShelfCursors.items(old).single().trailer)
    }

    @Test
    fun aLowEndTvShowsOnlyPictures() {
        assertTrue(trailerPlays(on = true, lite = false, poster = true, trailer = true, focused = true, shown = true))
        assertFalse(trailerPlays(on = true, lite = true, poster = true, trailer = true, focused = true, shown = true))
        assertFalse(trailerPlays(on = false, lite = false, poster = true, trailer = true, focused = true, shown = true))
        assertFalse(trailerPlays(on = true, lite = false, poster = false, trailer = true, focused = true, shown = true))
        assertFalse(trailerPlays(on = true, lite = false, poster = true, trailer = false, focused = true, shown = true))
        // Focus gone from the app, or Home covered, in the background, in the screensaver: stopped.
        assertFalse(trailerPlays(on = true, lite = false, poster = true, trailer = true, focused = false, shown = true))
        assertFalse(trailerPlays(on = true, lite = false, poster = true, trailer = true, focused = true, shown = false))
    }

    private fun trailer(expiresAt: Long) = ShelfTrailer("https://example.com/t.mp4", null, null, "video/mp4", expiresAt)

    @Test
    fun anAddressIsKeptUntilCloseToExpiringThenAskedAgain() = runBlocking {
        var now = 1_000_000L
        val addresses = TrailerAddresses { now }
        var asked = 0
        val ask: suspend () -> ShelfTrailer? = { asked++; trailer(now + 4 * 60_000L) }
        addresses.get("a", ask)
        addresses.get("a", ask)
        assertEquals(1, asked)
        now += 4 * 60_000L - TrailerAddresses.MARGIN_MS + 1
        addresses.get("a", ask)
        assertEquals(2, asked)
    }

    @Test
    fun anExpiredOrUndatedAddressIsNotKept() = runBlocking {
        val now = 1_000_000L
        val addresses = TrailerAddresses { now }
        var asked = 0
        addresses.get("a") { asked++; trailer(now - 1) }
        addresses.get("a") { asked++; trailer(now - 1) }
        addresses.get("b") { asked++; trailer(0L) }
        addresses.get("b") { asked++; trailer(0L) }
        assertEquals(4, asked)
    }

    /** A player that does what it is told, and says what was done with it. */
    private class FakePlayback(
        val starts: Boolean = true,
        val ends: CompletableDeferred<Boolean> = CompletableDeferred(true),
        val throws: Boolean = false,
    ) : TrailerPlayback {
        var started = 0
        var released = 0
        override suspend fun start(trailer: ShelfTrailer): Boolean {
            started++
            // As Media3 does for an HLS address without its module.
            if (throws) throw IllegalStateException("no media source for application/x-mpegURL")
            return starts
        }
        override fun durationMs() = 30_000L
        override suspend fun finish(): Boolean = ends.await()
        override fun release() { released++ }
    }

    private class Run(val addresses: TrailerAddresses = TrailerAddresses { 0L }) {
        val phases = ArrayList<TrailerPhase>()
        val shows = ArrayList<Boolean>()
        var cuts = 0
        var asked = 0
        val players = ArrayList<FakePlayback>()

        suspend fun go(
            answer: ShelfTrailer?,
            player: () -> FakePlayback = { FakePlayback() },
            firstFrameMs: Long = 1_000L,
            ready: Boolean = true,
            limit: (Long) -> Long = ::trailerPlayLimit,
            ask: suspend () -> ShelfTrailer? = { answer },
        ) = runTrailer(
            id = "flick|recent|a", stillMs = 1L, firstFrameMs = firstFrameMs, addresses = addresses,
            ask = { asked++; ask() },
            ready = { ready },
            open = { player().also { players += it } },
            show = { shows += it },
            cut = { cuts++ },
            phase = { phases += it },
            limit = limit,
        )
    }

    @Test
    fun stillThenTrailerThenStillAndOnToTheNext() = runBlocking {
        val run = Run()
        assertTrue(run.go(trailer(0L)))
        assertEquals(listOf(TrailerPhase.Still, TrailerPhase.Asking, TrailerPhase.Loading, TrailerPhase.Playing, TrailerPhase.Still), run.phases)
        assertEquals(listOf(true, false), run.shows)
        assertEquals(1, run.players.single().released)
        assertEquals(0, run.cuts)
    }

    @Test
    fun noTrailerFallsBackAndIsNotAskedAgain() = runBlocking {
        val run = Run()
        assertFalse(run.go(null))
        assertTrue(run.players.isEmpty())
        assertFalse(run.go(trailer(0L)))
        assertEquals(1, run.asked)
        assertTrue(run.shows.isEmpty())
    }

    @Test
    fun aPlayerThatFailsFallsBackReleasedAndIsNotTriedAgain() = runBlocking {
        val run = Run()
        assertFalse(run.go(trailer(0L), { FakePlayback(starts = false) }))
        assertEquals(1, run.players.single().released)
        assertTrue(run.shows.isEmpty())
        assertFalse(run.go(trailer(0L)))
        assertEquals(1, run.asked)
        assertEquals(1, run.players.size)
    }

    @Test
    fun failingHalfwayGoesBackToTheStillAndIsNotTriedAgain() = runBlocking {
        val run = Run()
        assertFalse(run.go(trailer(0L), { FakePlayback(ends = CompletableDeferred(false)) }))
        assertEquals(listOf(true, false), run.shows)
        assertEquals(1, run.players.single().released)
        assertFalse(run.go(trailer(0L)))
        assertEquals(1, run.asked)
    }

    @Test
    fun aSlowFirstFrameFallsBack() = runBlocking {
        val run = Run()
        val slow = object : TrailerPlayback {
            var released = 0
            override suspend fun start(trailer: ShelfTrailer): Boolean = CompletableDeferred<Boolean>().await()
            override fun durationMs() = 0L
            override suspend fun finish() = true
            override fun release() { released++ }
        }
        val played = runTrailer(
            id = "x", stillMs = 1L, firstFrameMs = 20L, addresses = run.addresses, ask = { trailer(0L) }, ready = { true },
            open = { slow }, show = { run.shows += it }, cut = { run.cuts++ }, phase = { run.phases += it },
        )
        assertFalse(played)
        assertEquals(1, slow.released)
        assertTrue(run.addresses.failed("x"))
    }

    @Test
    fun leavingStopsAndReleasesAtOnce() = runBlocking {
        val run = Run()
        val never = CompletableDeferred<Boolean>()
        val job = async(start = CoroutineStart.UNDISPATCHED) { run.go(trailer(0L), { FakePlayback(ends = never) }) }
        while (run.phases.lastOrNull() != TrailerPhase.Playing) yield()
        job.cancel()
        job.join()
        assertEquals(1, run.players.single().released)
        // Cut off at once, no fade; and the title may play again later.
        assertEquals(1, run.cuts)
        assertEquals(listOf(true), run.shows)
        assertEquals(TrailerPhase.Still, run.phases.last())
        assertFalse(run.addresses.failed("flick|recent|a"))
    }

    @Test
    fun leavingDuringTheStillAsksNothing() = runBlocking {
        val run = Run()
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            runTrailer(
                id = "y", stillMs = 60_000L, firstFrameMs = 1_000L, addresses = run.addresses, ask = { run.asked++; trailer(0L) },
                ready = { true }, open = { FakePlayback() }, show = {}, cut = {}, phase = { run.phases += it },
            )
        }
        job.cancel()
        job.join()
        assertEquals(0, run.asked)
        assertEquals(TrailerPhase.Still, run.phases.last())
        assertFalse(TrailerPhase.Asking in run.phases)
    }

    @Test
    fun aThrowingPlayerFallsBackWithoutACrash() = runBlocking {
        val run = Run()
        assertFalse(run.go(trailer(0L), { FakePlayback(throws = true) }))
        assertEquals(1, run.players.single().released)
        assertTrue(run.addresses.failed("flick|recent|a"))
        assertEquals(TrailerPhase.Still, run.phases.last())
    }

    @Test
    fun aThrowingQuestionIsNoTrailer() = runBlocking {
        val run = Run()
        assertFalse(run.go(null, ask = { throw IllegalStateException("provider died") }))
        assertTrue(run.players.isEmpty())
        assertTrue(run.addresses.failed("flick|recent|a"))
    }

    @Test
    fun leavingWhileAskingGoesBackToStill() = runBlocking {
        val run = Run()
        val never = CompletableDeferred<ShelfTrailer?>()
        val job = async(start = CoroutineStart.UNDISPATCHED) { run.go(null, ask = { never.await() }) }
        while (run.phases.lastOrNull() != TrailerPhase.Asking) yield()
        job.cancel()
        job.join()
        assertEquals(TrailerPhase.Still, run.phases.last())
        assertTrue(run.players.isEmpty())
        assertFalse(run.addresses.failed("flick|recent|a"))
    }

    @Test
    fun aDecoderNotLetGoKeepsThePictureAndMayTryAgain() = runBlocking {
        val run = Run()
        assertFalse(run.go(trailer(0L), ready = false))
        assertTrue(run.players.isEmpty())
        assertFalse(run.addresses.failed("flick|recent|a"))
        assertEquals(TrailerPhase.Still, run.phases.last())
    }

    @Test
    fun aStreamThatNeverEndsStopsAtTheLimit() = runBlocking {
        val run = Run()
        var asked = -1L
        val played = run.go(trailer(0L), { FakePlayback(ends = CompletableDeferred()) }, limit = { asked = it; 30L })
        assertTrue(played)
        assertEquals(30_000L, asked)
        assertEquals(listOf(true, false), run.shows)
        assertEquals(1, run.players.single().released)
    }

    @Test
    fun thePlayLimitIsTheLengthAndALittleAtMostFourMinutes() {
        assertEquals(TRAILER_MAX_MS, trailerPlayLimit(0L))
        assertEquals(45_000L, trailerPlayLimit(30_000L))
        assertEquals(TRAILER_MAX_MS, trailerPlayLimit(195_200L + TRAILER_MAX_MS))
        assertEquals(210_200L, trailerPlayLimit(195_200L))
    }

    @Test
    fun redirectsAreCheckedHopByHop() {
        val from = "https://vt3.doubanio.com/a/b.mp4"
        assertEquals("https://vt1.doubanio.com/c.mp4", TrailerRedirect.next(from, "https://vt1.doubanio.com/c.mp4", 1))
        assertEquals("https://vt3.doubanio.com/a/c.mp4", TrailerRedirect.next(from, "c.mp4", 1))
        assertNull(TrailerRedirect.next(from, "http://vt1.doubanio.com/c.mp4", 1))
        assertNull(TrailerRedirect.next("http://127.0.0.1:8096/t", "http://api.open-meteo.com/x", 1))
        assertNull(TrailerRedirect.next(from, "https://u:p@evil.example/c.mp4", 1))
        assertNull(TrailerRedirect.next(from, null, 1))
        assertNull(TrailerRedirect.next(from, "https://vt1.doubanio.com/c.mp4", TrailerRedirect.MAX_HOPS + 1))
        assertTrue(TrailerRedirect.sameOrigin("https://a.com/x", "https://A.com:443/y"))
        assertFalse(TrailerRedirect.sameOrigin("https://a.com/x", "https://b.com/x"))
        assertFalse(TrailerRedirect.sameOrigin("http://127.0.0.1:1/x", "http://127.0.0.1:2/x"))
    }
}
