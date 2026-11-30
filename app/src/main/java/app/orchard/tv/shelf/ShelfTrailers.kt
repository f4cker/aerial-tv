package app.orchard.tv.shelf

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI

/**
 * Where a top shelf title's trailer plays from, as its source answered `trailer` (TopShelf.trailer).
 * [expiresAt] is epoch ms; 0 when the source did not say, and then it is used once and not kept.
 */
class ShelfTrailer(
    val uri: String,
    val userAgent: String?,
    val referer: String?,
    val mime: String?,
    val expiresAt: Long,
)

/**
 * The only addresses Aerial plays a trailer from (AGENTS.md: the one exception to "no third-party
 * servers", and only for what a source hands over): HTTPS anywhere, or plain HTTP to the source's
 * own relay on this TV (`http://127.0.0.1:<port>/...`). Nothing with a user in it, nothing longer
 * than [ShelfLimits.URI]; anything else is turned down.
 */
object ShelfTrailerAddress {
    private const val HEADER = 512

    fun accept(uri: String?): String? {
        if (uri.isNullOrEmpty() || uri.length > ShelfLimits.URI) return null
        if (uri.any { it.code <= 0x20 || it.code == 0x7f }) return null
        // java.net.URI is strict: a backslash, a space or a stray character fails the parse.
        val u = runCatching { URI(uri) }.getOrNull() ?: return null
        if (u.isOpaque || u.rawUserInfo != null) return null
        val host = u.host ?: return null
        return when (u.scheme) {
            "https" -> uri.takeIf { host.isNotEmpty() }
            "http" -> uri.takeIf { host == "127.0.0.1" && u.port in 1..65535 }
            else -> null
        }
    }

    /** A request header's value as given, or null: blank, too long, or with a control character in it. */
    fun header(value: String?): String? =
        value?.takeIf { it.isNotBlank() && it.length <= HEADER && it.none { c -> c.code < 0x20 || c.code == 0x7f } }
}

/**
 * Trailer addresses already answered, while they are good, and the titles whose trailer failed
 * (none, no answer, or it would not play): those are not asked again while Aerial runs.
 */
class TrailerAddresses(private val now: () -> Long = System::currentTimeMillis) {
    private val known = HashMap<String, ShelfTrailer>()
    private val failed = HashSet<String>()

    fun failed(id: String) = id in failed

    fun fail(id: String) {
        failed += id
        known -= id
    }

    /**
     * [id]'s address: the one kept while it has more than [MARGIN_MS] to go, else [ask]ed anew. An
     * address with no expiry, or one already past it, is used this once and not kept.
     */
    suspend fun get(id: String, ask: suspend () -> ShelfTrailer?): ShelfTrailer? {
        known[id]?.let { if (it.expiresAt - now() > MARGIN_MS) return it else known -= id }
        val got = ask() ?: return null
        if (got.expiresAt - now() > MARGIN_MS) known[id] = got
        return got
    }

    companion object {
        /** An address this close to expiring is asked for again: it must last until the first frames are in. */
        const val MARGIN_MS = 30_000L
    }
}

/**
 * Whether the poster plays a title's trailer: chosen ([on]), not a low-end TV ([lite]: pictures
 * only, nothing asked, no player), the poster style, the title has one, focus on its app's tile or
 * in the poster ([focused]), and Home showing it with nothing over it ([shown]).
 */
fun trailerPlays(on: Boolean, lite: Boolean, poster: Boolean, trailer: Boolean, focused: Boolean, shown: Boolean): Boolean =
    on && !lite && poster && trailer && focused && shown

/** The one player of a poster's trailer (PosterTrailer), as the run below drives it. */
interface TrailerPlayback {
    /** Starts [trailer]; true once its first frame is on screen, false if it failed first. */
    suspend fun start(trailer: ShelfTrailer): Boolean

    /** How long it runs, ms, once known; 0 or less when not. */
    fun durationMs(): Long

    /** True once it played to the end, false if it failed on the way. */
    suspend fun finish(): Boolean

    /** Lets go of the player, its decoder and its connection. Again is nothing. */
    fun release()
}

/** Where a poster's trailer is: [Still] until it shows ([Playing]), and back. */
enum class TrailerPhase { Still, Asking, Loading, Playing }

/** How long a trailer may hold the poster at most, whatever its stream says. */
const val TRAILER_MAX_MS = 4 * 60_000L

/**
 * How long a trailer of [durationMs] (0 or less: unknown) may play before the picture comes back:
 * its length and a little, never more than [TRAILER_MAX_MS]. A stream that never ends still does.
 */
fun trailerPlayLimit(durationMs: Long): Long =
    if (durationMs <= 0) TRAILER_MAX_MS else minOf(TRAILER_MAX_MS, durationMs + 15_000L)

/** [block]'s value, or null if it threw: anything but a cancellation is a failure to fall back from. */
private inline fun <T> attempt(block: () -> T): T? = try {
    block()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    null
}

/**
 * One title's trailer on the poster, as on tvOS: its picture for [stillMs], then its address
 * ([addresses], [ask]), the decoder free ([ready], else the picture stays, to be tried again), a
 * player ([open]) that the picture gives way to once the first frame is in ([show] true), and back
 * to the picture at the end ([show] false), at the latest after [trailerPlayLimit]. True when it
 * played through (the poster then goes on to the next title); false when there was none or it
 * failed, and then [id] is not tried again. Any failure, a throw included, is only that (no crash);
 * a cancellation (the title changed, focus left, Home went) goes on up, the player let go at once,
 * the trailer [cut] off and the phase back to [TrailerPhase.Still]. [firstFrameMs] bounds the wait
 * for the first frame: a slow network falls back too.
 */
suspend fun runTrailer(
    id: String,
    stillMs: Long,
    firstFrameMs: Long,
    addresses: TrailerAddresses,
    ask: suspend () -> ShelfTrailer?,
    ready: suspend () -> Boolean,
    open: () -> TrailerPlayback,
    show: suspend (Boolean) -> Unit,
    /** Takes the trailer off the screen at once, no fade: it was cut short. */
    cut: () -> Unit,
    phase: (TrailerPhase) -> Unit,
    limit: (Long) -> Long = ::trailerPlayLimit,
): Boolean {
    phase(TrailerPhase.Still)
    if (addresses.failed(id)) return false
    var player: TrailerPlayback? = null
    var shown = false
    try {
        delay(stillMs)
        phase(TrailerPhase.Asking)
        val trailer = addresses.get(id) { attempt { ask() } }
        if (trailer == null) {
            addresses.fail(id)
            return false
        }
        // Not failed: the wallpaper's film may let go of its decoder another time.
        if (!ready()) return false
        phase(TrailerPhase.Loading)
        val p = attempt(open)
        player = p
        if (p == null || withTimeoutOrNull(firstFrameMs) { attempt { p.start(trailer) } } != true) {
            addresses.fail(id)
            return false
        }
        phase(TrailerPhase.Playing)
        shown = true
        show(true)
        // Past its limit it counts as played through.
        val ended = withTimeoutOrNull(limit(p.durationMs())) { attempt { p.finish() } ?: false } ?: true
        if (!ended) addresses.fail(id)
        // Its last frame holds while the picture comes back over it.
        show(false)
        shown = false
        return ended
    } finally {
        if (shown) cut()
        player?.release()
        phase(TrailerPhase.Still)
    }
}

/**
 * A trailer's redirects, followed by hand (TrailerHttpSource): each hop must itself be an address
 * Aerial plays ([ShelfTrailerAddress.accept]), at most [MAX_HOPS] of them, and the source's headers
 * go only to the origin it named.
 */
object TrailerRedirect {
    const val MAX_HOPS = 3

    /** Where [location] (absolute or relative to [from]) leads on hop [hop] (1-based), or null to stop there. */
    fun next(from: String, location: String?, hop: Int): String? {
        if (location.isNullOrEmpty() || hop > MAX_HOPS) return null
        val to = runCatching { URI(from).resolve(URI(location)).toString() }.getOrNull() ?: return null
        return ShelfTrailerAddress.accept(to)
    }

    /** Same scheme, host and port: the source's User-Agent and Referer may go there. */
    fun sameOrigin(a: String, b: String): Boolean {
        val x = runCatching { URI(a) }.getOrNull() ?: return false
        val y = runCatching { URI(b) }.getOrNull() ?: return false
        fun port(u: URI) = if (u.port >= 0) u.port else if (u.scheme == "https") 443 else 80
        return x.scheme == y.scheme && x.host.equals(y.host, ignoreCase = true) && port(x) == port(y)
    }
}
