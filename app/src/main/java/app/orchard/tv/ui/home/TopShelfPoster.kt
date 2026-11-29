package app.orchard.tv.ui.home

import android.content.Intent
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.orchard.tv.R
import app.orchard.tv.shelf.ShelfItem
import app.orchard.tv.shelf.ShelfLaunch
import app.orchard.tv.shelf.ShelfPictures
import app.orchard.tv.shelf.ShelfSection
import app.orchard.tv.ui.components.Dissolve
import app.orchard.tv.ui.components.Pressable
import app.orchard.tv.ui.theme.Motion
import app.orchard.tv.ui.theme.Palette
import app.orchard.tv.ui.theme.Type
import kotlin.math.roundToInt

/** Text over pictures: the soft shadow names have on Home, a little deeper. */
private val TextShadow = Shadow(Color.Black.copy(alpha = 0.7f), Offset(0f, 1f), blurRadius = 10f)

/**
 * The sections of an app's top shelf, as tabs over it (the "Continue Watching / Trending" of
 * Apple TV's own): focusing one shows it, and Home keeps the choice for that app. One section
 * alone is only named. Up from the cards or the poster comes here; Down goes back to them.
 */
@Composable
internal fun ShelfTabs(
    tabs: List<ShelfSection>,
    selected: ShelfSection,
    enabled: Boolean,
    requester: (ShelfSection) -> FocusRequester,
    up: () -> FocusRequester,
    down: () -> FocusRequester,
    onFocused: (ShelfSection) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        BasicText(
            selected.source.label,
            style = Type.Headline.copy(color = Color.White.copy(alpha = 0.75f), shadow = TextShadow),
            modifier = Modifier.padding(end = 8.dp),
        )
        if (tabs.size < 2) {
            BasicText(selected.title, style = Type.Headline.copy(shadow = TextShadow))
            return@Row
        }
        tabs.forEachIndexed { i, tab ->
            Pressable(
                onClick = { },
                enabled = enabled,
                focusRequester = requester(tab),
                modifier = Modifier
                    .focusProperties {
                        canFocus = enabled
                        left = if (i > 0) requester(tabs[i - 1]) else FocusRequester.Cancel
                        right = if (i < tabs.lastIndex) requester(tabs[i + 1]) else FocusRequester.Cancel
                        this.up = up()
                        this.down = down()
                    }
                    .onFocusChanged { if (it.isFocused) onFocused(tab) },
            ) { state ->
                val on = tab.key == selected.key
                val bg by animateColorAsState(
                    when {
                        state.focused -> Palette.Focus
                        on -> Color.White.copy(alpha = 0.22f)
                        else -> Color.Transparent
                    },
                    tween(140, easing = Motion.EaseOut), label = "tab-bg",
                )
                BasicText(
                    tab.title,
                    style = Type.Headline.copy(
                        color = when {
                            state.focused -> Palette.OnFocus
                            on -> Color.White
                            else -> Color.White.copy(alpha = 0.7f)
                        },
                        shadow = if (state.focused) null else TextShadow,
                    ),
                    maxLines = 1,
                    modifier = Modifier
                        .background(bg, RoundedCornerShape(50))
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }
        }
    }
}

/**
 * The poster's picture over the whole screen, where the wallpaper was: the title's backdrop with
 * its shading baked in (ShelfPictures), a new one fading in over the old. Opaque once in, so Home
 * draws no wallpaper under it (HomeScreen): still one full-screen draw a frame.
 */
@Composable
internal fun PosterBackdrop(image: ImageBitmap?, fades: Boolean, alpha: () -> Float) {
    // Without [fades] (a low-end TV) the new picture replaces the old in one frame.
    Dissolve(image, durationMs = if (fades) 600 else 0, easing = Motion.EaseOut, modifier = Modifier.fillMaxSize(), label = "poster") { bmp ->
        if (bmp != null) Canvas(
            Modifier.fillMaxSize().graphicsLayer {
                this.alpha = alpha()
                compositingStrategy = CompositingStrategy.ModulateAlpha
            },
        ) {
            drawImage(bmp, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Low)
        }
    }
}

/** How much the poster's text block takes at most, logo to button: under it a smaller one. */
internal val PosterFull = 300.dp

/**
 * The poster's front, over its picture at the left, as Apple TV's TV app lays it out: the tabs,
 * the title's logo (or its name set large), what it is, a few lines of its summary, how far it
 * was watched, then an Open button with a dot for each title. On the button, Left and Right go
 * through the titles; OK opens the one showing.
 */
@Composable
internal fun PosterFront(
    section: ShelfSection,
    item: ShelfItem,
    index: Int,
    count: Int,
    compact: Boolean,
    enabled: Boolean,
    requester: FocusRequester,
    up: () -> FocusRequester,
    down: () -> FocusRequester?,
    tabs: @Composable () -> Unit,
    onFocused: () -> Unit,
    onStep: (Int) -> Unit,
    /** Cross-fade from one title to the next; not on a low-end TV. */
    fades: Boolean,
    onOpen: (Intent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val logoW = if (compact) 280.dp else 340.dp
    val logoH = if (compact) 56.dp else 96.dp
    Column(modifier.width(480.dp)) {
        tabs()
        Spacer(Modifier.height(if (compact) 8.dp else 16.dp))
        AnimatedContent(
            targetState = item,
            transitionSpec = { fadeIn(tween(if (fades) 400 else 0, easing = Motion.EaseOut)) togetherWith fadeOut(tween(if (fades) 400 else 0, easing = Motion.EaseOut)) },
            // The same title refreshed (its progress, its subtitle) is not a new one.
            contentKey = { it.key },
            label = "poster-text",
        ) { it ->
            val logo by produceState<ImageBitmap?>(null, it.key, it.logoUri) {
                value = with(density) { ShelfPictures.logo(context, section.source, it, logoW.roundToPx(), logoH.roundToPx()) }
            }
            Column {
                val l = logo
                if (l != null) {
                    Image(
                        l, it.title, contentScale = ContentScale.Fit, alignment = Alignment.BottomStart,
                        modifier = Modifier.widthIn(max = logoW).heightIn(max = logoH).size(
                            with(density) { l.width.toDp() }.coerceAtMost(logoW),
                            with(density) { l.height.toDp() }.coerceAtMost(logoH),
                        ),
                    )
                } else {
                    BasicText(
                        it.title,
                        style = Type.LargeTitle.copy(fontSize = if (compact) 26.sp else 32.sp, fontWeight = FontWeight.W700, shadow = TextShadow),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                it.subtitle?.let { sub ->
                    Spacer(Modifier.height(6.dp))
                    BasicText(sub, style = Type.Body.copy(color = Color.White.copy(alpha = 0.85f), shadow = TextShadow), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                it.summary?.let { text ->
                    Spacer(Modifier.height(6.dp))
                    BasicText(
                        text,
                        style = Type.Callout.copy(color = Color.White.copy(alpha = 0.8f), shadow = TextShadow, lineHeight = 18.sp),
                        maxLines = if (compact) 2 else 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 440.dp),
                    )
                }
                it.progress?.let { p ->
                    Spacer(Modifier.height(10.dp))
                    Canvas(Modifier.width(220.dp).height(4.dp)) {
                        val r = CornerRadius(size.height / 2)
                        drawRoundRect(Color.White.copy(alpha = 0.3f), cornerRadius = r)
                        drawRoundRect(Color.White, size = Size(size.width * p.coerceIn(0f, 1f), size.height), cornerRadius = r)
                    }
                }
            }
        }
        Spacer(Modifier.height(if (compact) 10.dp else 16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Pressable(
                onClick = { ShelfLaunch.intent(item.intentUri, section.source.pkg)?.let(onOpen) },
                enabled = enabled,
                focusRequester = requester,
                onKey = { e ->
                    val step = when (e.nativeKeyEvent.keyCode) {
                        NativeKeyEvent.KEYCODE_DPAD_LEFT -> -1
                        NativeKeyEvent.KEYCODE_DPAD_RIGHT -> 1
                        else -> 0
                    }
                    if (step != 0 && e.type == KeyEventType.KeyDown) onStep(step)
                    step != 0
                },
                modifier = Modifier
                    .focusProperties {
                        canFocus = enabled
                        this.up = up()
                        down()?.let { this.down = it }
                    }
                    .onFocusChanged { if (it.isFocused) onFocused() },
            ) { state ->
                val bg by animateColorAsState(
                    if (state.focused) Palette.Focus else Color.White.copy(alpha = 0.22f),
                    tween(140, easing = Motion.EaseOut), label = "poster-open",
                )
                BasicText(
                    stringResource(R.string.top_shelf_open),
                    style = Type.Headline.copy(color = if (state.focused) Palette.OnFocus else Color.White),
                    modifier = Modifier
                        .background(bg, RoundedCornerShape(50))
                        .padding(horizontal = 22.dp, vertical = 8.dp),
                )
            }
            if (count > 1) {
                Spacer(Modifier.width(18.dp))
                Dots(index, count)
            }
        }
    }
}

/** A dot for each title, the one showing white. */
@Composable
private fun Dots(index: Int, count: Int) {
    val d = 6.dp
    val gap = 7.dp
    Canvas(Modifier.width(d * count + gap * (count - 1)).height(d)) {
        val r = d.toPx() / 2
        for (i in 0 until count) {
            drawCircle(
                if (i == index) Color.White else Color.White.copy(alpha = 0.4f),
                radius = r,
                center = Offset(r + i * (d + gap).toPx(), r),
            )
        }
    }
}

/** The poster's text block: full, or smaller where Home leaves less room above the top row. */
internal fun posterCompact(bottom: Dp): Boolean = bottom - 70.dp < PosterFull
