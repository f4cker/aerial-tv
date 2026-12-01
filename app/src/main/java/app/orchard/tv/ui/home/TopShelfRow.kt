package app.orchard.tv.ui.home

import android.content.ComponentName
import android.content.Intent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import app.orchard.tv.shelf.ShelfPictures
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.orchard.tv.apps.AppEntry
import app.orchard.tv.apps.TileArt
import app.orchard.tv.shelf.ShelfItem
import app.orchard.tv.shelf.ShelfLaunch
import app.orchard.tv.shelf.ShelfSection
import app.orchard.tv.ui.theme.LocalReducedMotion
import kotlin.math.roundToInt

/** The status pill's lower edge: the shelf's title stays under it. */
private val ShelfTopMin = 66.dp

/** Under a card: its name and subtitle, as AppTile lays them out, and a margin to the top row's focus. */
private val CardNameRoom = 70.dp

/** Over the cards: the title's line and room for a focused card's zoom and frame. */
private val ShelfTitleRoom = 44.dp

/** The top shelf's geometry over a screen [screenW] wide whose shelf ends at [bottom]. */
internal class ShelfMetrics(screenW: Dp, bottom: Dp) {
    /** As many cards a row as fit the room, from four (Home's biggest tiles) to six. */
    val columns = (4..6).firstOrNull { c ->
        bottom - CardNameRoom - restTileWidth(screenW, c) * 9f / 16f - ShelfTitleRoom >= ShelfTopMin
    } ?: 6
    val cardW = restTileWidth(screenW, columns)
    val cardH = cardW * 9f / 16f
    val pitch = cardW + gridGap(columns)
    val cardY = bottom - CardNameRoom - cardH
    val titleY = cardY - ShelfTitleRoom
}

fun sectionLabel(s: ShelfSection) = "${s.source.label} · ${s.title}"

/**
 * One section of another app's top shelf over Home's top row, as tvOS shows it: its cards in a row
 * that scrolls sideways with focus, each drawn as an app tile (AppTile: the same zoom, frame,
 * shadow and continuous corners), with its name, subtitle and progress.
 *
 * The cards are there at once and stay through a refresh, keyed by the source's keys, so focus on
 * one is never dropped; their pictures arrive in the background (ShelfPictures.card), each shown
 * once its faces are made there too (TileFaces.prepareAt), plain dark until then. Only this
 * section's pictures are read, and let go with it.
 */
@Composable
internal fun TopShelfRow(
    section: ShelfSection,
    items: List<ShelfItem>,
    metrics: ShelfMetrics,
    margin: Dp,
    enabled: Boolean,
    requester: (String) -> FocusRequester,
    /** Where Down goes: the top row's tile Up came from. */
    down: () -> FocusRequester?,
    up: () -> FocusRequester,
    alpha: () -> Float,
    /** Over the cards: the section's tabs (ShelfTabs). */
    header: @Composable () -> Unit,
    onFocused: (ShelfItem) -> Unit,
    focusedIndex: Int,
    /** The card's activity, the card's rectangle in the window, which the app grows out of, and its key ([cardKey]). */
    onOpen: (Intent, Rect?, String) -> Unit,
    /** The card ([cardKey]) its app is coming back into (HomeScreen's landing), and how far, 1 down to 0. */
    landingKey: String? = null,
    landing: () -> Float = { 0f },
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val reduced = LocalReducedMotion.current
    val context = LocalContext.current
    val images = remember(section.key, metrics.cardW) { mutableStateMapOf<String, ImageBitmap>() }
    val latest by rememberUpdatedState(items)
    LaunchedEffect(section.key, items, metrics.cardW) {
        val w = with(density) { metrics.cardW.toPx() }
        val h = with(density) { metrics.cardH.toPx() }
        TileFaces.prepareAt(listOf(placeholder), w, h, density.density)
        images.keys.retainAll(items.map { it.key }.toSet())
        for (item in items) {
            if (item.key in images) continue
            val image = ShelfPictures.card(context, section.source, item, w.roundToInt()) ?: continue
            TileFaces.prepareAt(listOf(image), w, h, density.density)
            if (latest.any { it.key == item.key }) images[item.key] = image
        }
    }
    // The cards slide sideways so the focused one stays among those that fit.
    val scrollX = remember(section.key) { Animatable(0f) }
    val first = (focusedIndex - (metrics.columns - 1)).coerceIn(0, (items.size - metrics.columns).coerceAtLeast(0))
    val target = with(density) { (metrics.pitch * first).toPx() }
    LaunchedEffect(target) {
        if (reduced) scrollX.snapTo(target) else scrollX.animateTo(target, spring(dampingRatio = 1f, stiffness = 280f))
    }
    Box(
        // Over the top row while a card takes its app back in, which shrinks from the whole window.
        modifier.zIndex(if (landingKey != null && items.any { cardKey(section, it) == landingKey }) 1f else 0f).graphicsLayer {
            this.alpha = alpha()
            compositingStrategy = CompositingStrategy.ModulateAlpha
        },
    ) {
        Box(Modifier.padding(start = margin).offset(y = metrics.titleY - 6.dp)) { header() }
        items.forEachIndexed { index, item ->
            key(item.key) {
                val image = images[item.key]
                val entry = remember(item, image) { cardEntry(section, item, image ?: placeholder) }
                val lands = entry.key == landingKey
                AppTile(
                    app = entry,
                    width = metrics.cardW,
                    height = metrics.cardH,
                    focusRequester = requester(item.key),
                    enabled = enabled,
                    moving = false,
                    onFocused = { onFocused(item) },
                    onClick = { bounds -> ShelfLaunch.intent(item.intentUri, section.source.pkg)?.let { onOpen(it, bounds?.asFocusedTile(), entry.key) } },
                    onLongPress = { },
                    modifier = Modifier.zIndex(if (lands) 1f else 0f).offset {
                        IntOffset(
                            (margin + metrics.pitch * index).roundToPx() - scrollX.value.roundToInt(),
                            metrics.cardY.roundToPx(),
                        )
                    },
                    nameAlways = true,
                    subtitle = item.subtitle,
                    progress = item.progress,
                    focusTo = {
                        left = items.getOrNull(index - 1)?.let { requester(it.key) } ?: FocusRequester.Cancel
                        right = items.getOrNull(index + 1)?.let { requester(it.key) } ?: FocusRequester.Cancel
                        this.up = up()
                        down()?.let { this.down = it }
                    },
                    bakeOnDraw = false,
                    landing = if (lands) landing else ({ 0f }),
                )
            }
        }
    }
}

/** A card's key as an app tile, and in MainActivity.openShelf's landing. */
internal fun cardKey(section: ShelfSection, item: ShelfItem) = "shelf:${section.key}:${item.key}"

/** A card as an app tile: its picture as the artwork, its title as the name. */
private fun cardEntry(section: ShelfSection, item: ShelfItem, image: ImageBitmap): AppEntry {
    return AppEntry(
        packageName = cardKey(section, item),
        label = item.title,
        component = ComponentName(section.source.pkg, ""),
        leanback = true,
        removable = false,
        art = TileArt(image, null, Rect(0f, 0f, 1f, 1f), Color.DarkGray, image),
    )
}

/** For a card without a picture: plain dark glass. */
private val placeholder by lazy {
    androidx.compose.ui.graphics.ImageBitmap(16, 9).also {
        androidx.compose.ui.graphics.Canvas(it).drawRect(Rect(0f, 0f, 16f, 9f), androidx.compose.ui.graphics.Paint().apply { color = Color(0xFF2C2C2E) })
    }
}
