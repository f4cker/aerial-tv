package app.orchard.tv.ui.home

import android.content.Context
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
import android.view.SurfaceView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import app.orchard.tv.shelf.ShelfItem
import app.orchard.tv.shelf.ShelfSection
import app.orchard.tv.shelf.ShelfTrailer
import app.orchard.tv.shelf.TopShelf
import app.orchard.tv.shelf.TrailerAddresses
import app.orchard.tv.shelf.TrailerPhase
import app.orchard.tv.shelf.TrailerPlayback
import app.orchard.tv.shelf.runTrailer
import app.orchard.tv.system.DiagLog
import app.orchard.tv.ui.components.FilmSlot
import app.orchard.tv.ui.theme.Motion
import kotlinx.coroutines.CompletableDeferred

/** How long a title's picture shows before its trailer is asked for, as on tvOS. */
private const val TRAILER_STILL_MS = 3_000L

/** Its first frame later than this (a slow network) and the picture stays. */
private const val TRAILER_FIRST_FRAME_MS = 10_000L

/** Addresses and failures, for as long as Aerial runs. */
private val trailerAddresses = TrailerAddresses()

/** Where the poster's trailer is, for Home: the turn waits while [busy], the picture gives way by [cover]. */
internal class PosterTrailerState {
    var phase by mutableStateOf(TrailerPhase.Still)

    /** How far the trailer shows through the poster's picture, 0..1. Read in draw only. */
    var cover by mutableFloatStateOf(0f)

    val busy: Boolean get() = phase != TrailerPhase.Still
}

/**
 * The poster's trailer (shelf/ShelfTrailers): [item]'s, of [section], while it is given; null stops
 * and lets go of the player at once. One player at most, its film in a SurfaceView under the window
 * like the wallpaper's (FilmSlot), above the paused wallpaper film (a media overlay), shown through
 * where the poster's picture fades ([state].cover). Muted unless [audible]; without [sound] it has
 * no audio track at all (no second decoder). [onEnded] once it played to the end.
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
    onEnded: (String) -> Unit,
) {
    val context = LocalContext.current
    val slot = remember { TrailerSlot() }
    val audibleNow by rememberUpdatedState(audible)
    val ended by rememberUpdatedState(onEnded)
    LaunchedEffect(section?.key, item?.key, sound) {
        val s = section ?: return@LaunchedEffect
        val i = item ?: return@LaunchedEffect
        val played = runTrailer(
            id = "${s.source.authority}|${s.id}|${i.key}",
            stillMs = TRAILER_STILL_MS,
            firstFrameMs = TRAILER_FIRST_FRAME_MS,
            addresses = trailerAddresses,
            ask = { TopShelf.trailer(context, s.source, s.id, i.key) },
            open = { ExoTrailer(context, slot, sound) { if (audibleNow) 1f else 0f } },
            show = { on ->
                val to = if (on) 1f else 0f
                if (fades) animate(state.cover, to, animationSpec = tween(if (on) 700 else 500, easing = Motion.EaseOut)) { v, _ -> state.cover = v }
                else state.cover = to
            },
            cut = { state.cover = 0f },
            phase = { state.phase = it },
        )
        if (played) ended(i.key)
    }
    LaunchedEffect(audible) { slot.player?.volume = if (audible) 1f else 0f }
    if (state.busy && state.phase != TrailerPhase.Asking) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                FilmSlot(ctx).also {
                    // Above the wallpaper's paused film, still under the window.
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
        val http = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(5_000)
            .setReadTimeoutMs(8_000)
            // An HTTPS address that redirects to plain HTTP is not followed.
            .setAllowCrossProtocolRedirects(false)
            .apply {
                trailer.userAgent?.let(::setUserAgent)
                trailer.referer?.let { setDefaultRequestProperties(mapOf("Referer" to it)) }
            }
        // A few seconds ahead is plenty for a trailer, and little memory on a TV.
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(5_000, 15_000, 1_000, 2_000)
            .setTargetBufferBytes(16 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val p = ExoPlayer.Builder(context.applicationContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .setLoadControl(load)
            .build()
        player = p
        p.videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        p.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !sound)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .setMaxVideoSize(1920, 1080)
            .build()
        p.volume = volume()
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                first.complete(true)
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
        // The container is found by its bytes: the source's mime is not needed for a single file.
        p.setMediaItem(MediaItem.fromUri(trailer.uri))
        p.playWhenReady = true
        p.prepare()
        return first.await()
    }

    override suspend fun finish(): Boolean = end.await()

    override fun release() {
        if (slot.player === player) slot.player = null
        player?.release()
        player = null
    }
}
