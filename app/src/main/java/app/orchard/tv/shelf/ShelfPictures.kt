package app.orchard.tv.shelf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToInt

/**
 * The full-screen poster's pictures (TopShelfPoster): a title's backdrop at the screen's pixels,
 * its shading baked in, and its logo. Read one at a time on a background thread; at most
 * [KEEP] backdrops are kept (the one showing, the next, and the one fading out), each a
 * full-screen bitmap (8 MB at 1080p).
 */
object ShelfPictures {
    private const val KEEP = 3
    private const val KEEP_LOGOS = 8

    private val lock = Mutex()
    private val backdrops = object : LinkedHashMap<String, ImageBitmap>(KEEP, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > KEEP
    }
    private val logos = object : LinkedHashMap<String, ImageBitmap>(KEEP_LOGOS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > KEEP_LOGOS
    }

    /** Already read: for the first frame of a poster, before anything is awaited. */
    fun backdropReady(source: ShelfSource, item: ShelfItem, w: Int, h: Int): ImageBitmap? =
        synchronized(backdrops) { backdrops[key(source, item.backdropUri ?: item.imageUri, w, h)] }

    /**
     * [item]'s backdrop (its `backdrop_uri`, else its card picture) cut to [w] x [h] px with the
     * poster's shading baked in, or null where it cannot be read.
     */
    suspend fun backdrop(context: Context, source: ShelfSource, item: ShelfItem, w: Int, h: Int): ImageBitmap? {
        val uri = item.backdropUri ?: item.imageUri ?: return null
        val key = key(source, uri, w, h)
        synchronized(backdrops) { backdrops[key] }?.let { return it }
        return lock.withLock {
            synchronized(backdrops) { backdrops[key] }?.let { return@withLock it }
            val made = TopShelf.bounded {
                (ShelfDecode.cut(context, source, uri, w, h)
                    ?: item.imageUri?.takeIf { it != uri }?.let { ShelfDecode.cut(context, source, it, w, h) })
                    ?.let(::shaded)?.asImageBitmap()
            } ?: return@withLock null
            synchronized(backdrops) { backdrops[key] = made }
            made
        }
    }

    /** [item]'s title logo fitted to [maxW] x [maxH] px, or null: then the title is set in type. */
    suspend fun logo(context: Context, source: ShelfSource, item: ShelfItem, maxW: Int, maxH: Int): ImageBitmap? {
        val uri = item.logoUri ?: return null
        val key = key(source, uri, maxW, maxH)
        synchronized(logos) { logos[key] }?.let { return it }
        val made = TopShelf.bounded { ShelfDecode.fit(context, source, uri, maxW, maxH)?.asImageBitmap() } ?: return null
        synchronized(logos) { logos[key] = made }
        return made
    }

    /** A card's 16:9 picture, [w] px wide: kept by the card row while it shows, not here. */
    suspend fun card(context: Context, source: ShelfSource, item: ShelfItem, w: Int): ImageBitmap? =
        TopShelf.bounded { ShelfDecode.cut(context, source, item.imageUri, w, (w * 9f / 16f).roundToInt())?.asImageBitmap() }

    /** For the system's low-memory signals, and when no poster shows. */
    fun clear() {
        synchronized(backdrops) { backdrops.clear() }
        synchronized(logos) { logos.clear() }
    }

    private fun key(source: ShelfSource, uri: String?, w: Int, h: Int) = "${source.authority}|$uri|${w}x$h"

    /**
     * The shading, painted once on the CPU (a gradient drawn every frame is what TV GPUs cannot
     * afford, docs/ARCHITECTURE.md): dark toward the bottom, where the top row and the text sit,
     * and toward the left, under the title; a little at the top, under the status pill.
     */
    private fun shaded(src: Bitmap): Bitmap {
        val out = if (src.isMutable && src.config == Bitmap.Config.ARGB_8888) src else src.copy(Bitmap.Config.ARGB_8888, true).also { src.recycle() }
        shade(Canvas(out), out.width.toFloat(), out.height.toFloat())
        return out
    }

    /**
     * The poster's shading alone, for over its trailer (PosterTrailer), where the picture with it
     * baked in gives way: a quarter of the screen's size (it is only gradients, drawn scaled up).
     */
    suspend fun shadeOnly(w: Int, h: Int): ImageBitmap {
        val key = "${w}x$h"
        shades?.takeIf { it.first == key }?.let { return it.second }
        // Painted once, off the main thread, and kept (a few hundred KB).
        val made = withContext(Dispatchers.Default) {
            val out = Bitmap.createBitmap((w / 4).coerceAtLeast(1), (h / 4).coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            shade(Canvas(out), out.width.toFloat(), out.height.toFloat())
            out.asImageBitmap()
        }
        shades = key to made
        return made
    }

    @Volatile private var shades: Pair<String, ImageBitmap>? = null

    private fun shade(c: Canvas, w: Float, h: Float) {
        fun band(x0: Float, y0: Float, x1: Float, y1: Float, colors: IntArray, stops: FloatArray) {
            c.drawRect(0f, 0f, w, h, Paint().apply { shader = LinearGradient(x0, y0, x1, y1, colors, stops, Shader.TileMode.CLAMP) })
        }
        band(0f, 0f, 0f, h, intArrayOf(argb(0.35f), argb(0f), argb(0f), argb(0.55f), argb(0.88f)), floatArrayOf(0f, 0.22f, 0.4f, 0.68f, 1f))
        band(0f, 0f, w, 0f, intArrayOf(argb(0.6f), argb(0.25f), argb(0f)), floatArrayOf(0f, 0.35f, 0.6f))
    }

    private fun argb(alpha: Float) = android.graphics.Color.argb((alpha * 255).toInt(), 0, 0, 0)
}
