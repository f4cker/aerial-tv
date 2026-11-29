package app.orchard.tv.ui.home

import android.content.ComponentName
import android.content.Intent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.orchard.tv.R
import app.orchard.tv.apps.AppEntry
import app.orchard.tv.apps.TileArt
import app.orchard.tv.shelf.ShelfChoice
import app.orchard.tv.shelf.ShelfItem
import app.orchard.tv.shelf.ShelfLaunch
import app.orchard.tv.shelf.ShelfSection
import app.orchard.tv.shelf.TopShelf
import app.orchard.tv.ui.theme.LocalReducedMotion
import app.orchard.tv.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

/** A choice's name as Personalize and Control Center show it. */
@Composable
fun shelfChoiceLabel(choice: String): String = when (choice) {
    ShelfChoice.WALLPAPER -> stringResource(R.string.top_shelf_wallpaper)
    ShelfChoice.FOLLOW -> stringResource(R.string.top_shelf_follow)
    else -> TopShelf.sections.firstOrNull { ShelfChoice.section(it) == choice }?.let(::sectionLabel)
        ?: stringResource(R.string.top_shelf_wallpaper)
}

fun sectionLabel(s: ShelfSection) = "${s.source.label} · ${s.title}"

/**
 * One section of another app's top shelf over Home's top row, as tvOS shows it: its cards in a row
 * that scrolls sideways with focus, each drawn as an app tile (AppTile: the same zoom, frame,
 * shadow and continuous corners), with its name, subtitle and progress. Shown once its cards'
 * faces are made in the background, so no frame waits for them.
 */
@Composable
internal fun TopShelfRow(
    section: ShelfSection,
    items: List<ShelfItem>,
    metrics: ShelfMetrics,
    margin: Dp,
    enabled: Boolean,
    requester: (Int) -> FocusRequester,
    /** Where Down goes: the top row's tile Up came from. */
    down: () -> FocusRequester?,
    up: FocusRequester,
    alpha: () -> Float,
    onFocused: (Int) -> Unit,
    focusedIndex: Int,
    onOpen: (Intent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val reduced = LocalReducedMotion.current
    var ready by remember(section.key, items, metrics.cardW) { mutableStateOf(false) }
    LaunchedEffect(section.key, items, metrics.cardW) {
        val w = with(density) { metrics.cardW.toPx() }
        val h = with(density) { metrics.cardH.toPx() }
        withContext(Dispatchers.Default) { TileFaces.prepareAt(items.map { it.image ?: placeholder }.distinct(), w, h, density.density) }
        ready = true
    }
    // The cards slide sideways so the focused one stays among those that fit.
    val scrollX = remember(section.key) { Animatable(0f) }
    val first = (focusedIndex - (metrics.columns - 1)).coerceIn(0, (items.size - metrics.columns).coerceAtLeast(0))
    val target = with(density) { (metrics.pitch * first).toPx() }
    LaunchedEffect(target) {
        if (reduced) scrollX.snapTo(target) else scrollX.animateTo(target, spring(dampingRatio = 1f, stiffness = 280f))
    }
    Box(
        modifier.graphicsLayer {
            this.alpha = alpha()
            compositingStrategy = CompositingStrategy.ModulateAlpha
        },
    ) {
        BasicText(
            sectionLabel(section),
            style = Type.Title.copy(shadow = Shadow(Color.Black.copy(alpha = 0.6f), blurRadius = 8f)),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = margin).offset(y = metrics.titleY),
        )
        if (!ready) return@Box
        items.forEachIndexed { index, item ->
            key(item.key) {
                val entry = remember(item) { cardEntry(section, item) }
                AppTile(
                    app = entry,
                    width = metrics.cardW,
                    height = metrics.cardH,
                    focusRequester = requester(index),
                    enabled = enabled,
                    moving = false,
                    onFocused = { onFocused(index) },
                    onClick = { _ ->
                        ShelfLaunch.intent(item.intentUri, section.source.pkg)?.let(onOpen)
                    },
                    onLongPress = { },
                    modifier = Modifier.offset {
                        IntOffset(
                            (margin + metrics.pitch * index).roundToPx() - scrollX.value.roundToInt(),
                            metrics.cardY.roundToPx(),
                        )
                    },
                    nameAlways = true,
                    subtitle = item.subtitle,
                    progress = item.progress,
                    focusTo = {
                        left = if (index > 0) requester(index - 1) else FocusRequester.Cancel
                        right = if (index < items.lastIndex) requester(index + 1) else FocusRequester.Cancel
                        this.up = up
                        down()?.let { this.down = it }
                    },
                )
            }
        }
    }
}

/** A card as an app tile: its picture as the artwork, its title as the name. */
private fun cardEntry(section: ShelfSection, item: ShelfItem): AppEntry {
    val image = item.image ?: placeholder
    return AppEntry(
        packageName = "shelf:${section.key}:${item.key}",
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
