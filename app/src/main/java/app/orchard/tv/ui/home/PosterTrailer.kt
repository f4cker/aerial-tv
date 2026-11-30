package app.orchard.tv.ui.home

import android.content.Context
import android.view.SurfaceView
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import app.orchard.tv.shelf.ShelfItem
import app.orchard.tv.shelf.ShelfSection
import app.orchard.tv.shelf.ShelfTrailer
import app.orchard.tv.shelf.TopShelf
import app.orchard.tv.shelf.TrailerAddresses
import app.orchard.tv.shelf.TrailerHttpSource
import app.orchard.tv.shelf.TrailerPhase
import app.orchard.tv.shelf.TrailerPlayback
import app.orchard.tv.shelf.runTrailer
import app.orchard.tv.system.DiagLog
import app.orchard.tv.ui.components.FilmSlot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

/** How long a title's picture shows before its trailer is asked for, as on tvOS. */
private const val TRAILER_STILL_MS = 3_000L

/** Its first frame later than this (a slow network) and the picture stays. */
private const val TRAILER_FIRST_FRAME_MS = 10_000L

/** How long the wallpaper's film has to let go of its decoder (LiveWallpaper yieldDecoder). */
private const val DECODER_WAIT_MS = 5_000L

/** Addresses and failures, for as long as Aerial runs. */
private val trailerAddresses = TrailerAddresses()

/**
 * Where the poster's trailer is, for Home: the turn waits while [busy], the picture gives way by
 * [cover]. Written only by the trailer that owns it now (a session): one cut short and cleaned up
 * late leaves the next one's state alone. [stop] ends whatever runs, at once, from anywhere.
 */
internal class PosterTrailerState {
    var phase by mutableStateOf(TrailerPhase.Still); private set

    /**
     * How far the trailer has taken over, 0..1: the poster's picture fades out over the first part
     * ([backdropAlpha]) and only then the shading in over the film ([shadeAlpha]), so no two
     * full-screen layers are drawn in the same frame. Read in draw only.
     */
    var cover by mutableFloatStateOf(0f); private set

    val busy: Boolean get() = phase != TrailerPhase.Still

    private var owner: Any? = null
    private var job: Job? = null
    internal var playback: TrailerPlayback? = null

    fun begin(session: Any, job: Job?) {
        owner = session
        this.job = job
        phase = TrailerPhase.Still
        cover = 0f
    }

    fun phase(session: Any, to: TrailerPhase) {
        if (owner === session) phase = to
    }

    fun cover(session: Any, to: Float) {
        if (owner === session) cover = to
    }

    /** Stops the trailer, its question and its player, now; true if there was one. Again is nothing. */
    fun stop(): Boolean {
        val had = job?.isActive == true || playback != null
        job?.cancel()
        job = null
        playback?.release()
        playback = null
        owner = null
        phase = TrailerPhase.Still
        cover = 0f
        return had
    }

    companion object {
        private const val SPLIT = 0.6f
        fun backdropAlpha(cover: Float) = (1f - cover / SPLIT).coerceIn(0f, 1f)
        fun shadeAlpha(cover: Float) = ((cover - SPLIT) / (1f - SPLIT)).coerceIn(0f, 1f)
    }
}

/**
 * The poster's trailer (shelf/ShelfTrailers): [item]'s, of [section], while it is given; null stops
 * and lets go of the player at once. One player at most, its film in a SurfaceView under the window
 * like the wallpaper's (FilmSlot), above it (a media overlay), shown through where the poster's
 * picture fades ([state].cover). It starts only once the wallpaper's film has let go of its decoder
 * ([decoderFree]). Muted unless [audible]; without [sound] it has no audio track at all (no second
 * decoder). [onEnded] once it played through. [stops] (rememberStops) starts it over after Aerial
 * stopped, which [PosterTrailerState.stop] ended at once.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun PosterTrailer(
    state: PosterTrailerState,
    section: ShelfSection?,
    item: ShelfItem?,
    sound: Boolean,
    audible: Boolean,
    fades: Boolean,
    stops: Int,
    decoderFree: () -> Boolean,
    onEnded: (String) -> Unit,
) {
    val context = LocalContext.current
    val slot = remember { TrailerSlot() }
    val audibleNow by rememberUpdatedState(audible)
    val ended by rememberUpdatedState(onEnded)
    val free by rememberUpdatedState(decoderFree)
    LaunchedEffect(section?.key, item?.key, sound, stops) {
        val s = section ?: return@LaunchedEffect
        val i = item ?: return@LaunchedEffect
        val session = Any()
        state.begin(session, coroutineContext[Job])
        val played = runTrailer(
            id = "${s.source.authority}|${s.id}|${i.key}",
            stillMs = TRAILER_STILL_MS,
            firstFrameMs = TRAILER_FIRST_FRAME_MS,
            addresses = trailerAddresses,
            ask = { TopShelf.trailer(context, s.source, s.id, i.key) },
            ready = {
                withTimeoutOrNull(DECODER_WAIT_MS) {
                    while (!free()) delay(100)
                    true
                } ?: false.also { DiagLog.i("top shelf trailer: the wallpaper's decoder was not let go; the picture stays") }
            },
            open = { ExoTrailer(context, slot, sound) { if (audibleNow) 1f else 0f }.also { state.playback = it } },
            show = { on ->
                val to = if (on) 1f else 0f
                if (fades) animate(state.cover, to, animationSpec = tween(if (on) 900 else 700, easing = LinearEasing)) { v, _ -> state.cover(session, v) }
                else state.cover(session, to)
            },
            cut = { state.cover(session, 0f) },
            phase = { state.phase(session, it) },
        )
        if (played) ended(i.key)
    }
    LaunchedEffect(audible) { slot.player?.volume = if (audible) 1f else 0f }
    if (state.phase == TrailerPhase.Loading || state.phase == TrailerPhase.Playing) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                FilmSlot(ctx).also {
                    // Above the wallpaper's film, still under the window.
                    it.surface.setZOrderMediaOverlay(true)
                    slot.surface = it.surface
                    slot.player?.setVideoSurfaceView(it.surface)
                }
            },
            onRelease = { slot.player?.clearVideoSurfaceView(it.surface); slot.surface = null },
        )
    }
}

/** The trailer's player and the surface it draws on, whichever comes first. */
private class TrailerSlot {
    var player: ExoPlayer? = null
    var surface: SurfaceView? = null
}

@androidx.annotation.OptIn(UnstableApi::class)
private class ExoTrailer(
    private val context: Context,
    private val slot: TrailerSlot,
    private val sound: Boolean,
    private val volume: () -> Float,
) : TrailerPlayback {
    private var player: ExoPlayer? = null
    private val first = CompletableDeferred<Boolean>()
    private val end = CompletableDeferred<Boolean>()

    override suspend fun start(trailer: ShelfTrailer): Boolean {
        val app = context.applicationContext
        // A few seconds ahead is plenty for a trailer, and little memory on a TV.
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(5_000, 15_000, 1_000, 2_000)
            .setTargetBufferBytes(16 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        // Never more than 1080p, nor a track the decoder says it cannot play: rather the picture.
        val tracks = DefaultTrackSelector(app).apply {
            setParameters(
                buildUponParameters()
                    .setMaxVideoSize(1920, 1080)
                    .setExceedVideoConstraintsIfNecessary(false)
                    .setExceedRendererCapabilitiesIfNecessary(false)
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !sound)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true),
            )
        }
        val p = ExoPlayer.Builder(app).setLoadControl(load).setTrackSelector(tracks).build()
        player = p
        p.videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        p.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
        p.volume = volume()
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                first.complete(true)
            }

            override fun onTracksChanged(tracks: Tracks) {
                // Nothing it may show (over 1080p, or no decoder for it): the picture stays.
                if (!tracks.isEmpty && !tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                    DiagLog.i("top shelf trailer: no video track it may play")
                    first.complete(false)
                    end.complete(false)
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) {
                    first.complete(false)
                    end.complete(true)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                DiagLog.i("top shelf trailer: ${error.errorCodeName}")
                first.complete(false)
                end.complete(false)
            }
        })
        slot.player = p
        slot.surface?.let(p::setVideoSurfaceView)
        // A single file, always (the sources give no HLS or DASH, and Aerial has no module for
        // them): an address that is something else fails in the extractor, and the picture stays.
        val source = ProgressiveMediaSource.Factory(TrailerHttpSource.Factory(trailer.uri, trailer.userAgent, trailer.referer))
            .createMediaSource(MediaItem.fromUri(trailer.uri))
        p.setMediaSource(source)
        p.playWhenReady = true
        p.prepare()
        return first.await()
    }

    override fun durationMs(): Long = player?.duration?.takeIf { it != C.TIME_UNSET } ?: 0L

    override suspend fun finish(): Boolean = end.await()

    override fun release() {
        val p = player ?: return
        player = null
        if (slot.player === p) slot.player = null
        p.release()
        first.complete(false)
        end.complete(false)
    }
}
