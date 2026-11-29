package app.orchard.tv.shelf

import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.scale
import app.orchard.tv.system.DiagLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** An app that offers Home a top shelf: an exported provider answering [TopShelf.ACTION]. */
data class ShelfSource(val pkg: String, val authority: String, val label: String)

/** One of a source's sections ("recent", "trending"), in the order the source gives them. */
data class ShelfSection(val source: ShelfSource, val id: String, val title: String) {
    val key: String get() = "${source.pkg}/$id"
}

/**
 * A card on the shelf. [progress] is 0..1; [image] its 16:9 picture, read ahead for the card row.
 * [backdropUri], [logoUri] and [summary] are for the full-screen poster (ShelfPictures reads the
 * pictures when they are shown); sources before them leave them out.
 */
class ShelfItem(
    val key: String,
    val title: String,
    val subtitle: String?,
    val imageUri: String?,
    val progress: Float?,
    val intentUri: String,
    val image: ImageBitmap? = null,
    val backdropUri: String? = null,
    val logoUri: String? = null,
    val summary: String? = null,
) {
    fun withImage(image: ImageBitmap) = ShelfItem(key, title, subtitle, imageUri, progress, intentUri, image, backdropUri, logoUri, summary)
}

/**
 * What shows above Home's top row. As on Apple TV: with focus on a top-row tile whose app offers a
 * top shelf, that app's shelf; anywhere else (or turned off) the wallpaper, exactly as it was.
 * Which of an app's sections shows is chosen on the shelf itself and kept per app.
 */
object ShelfChoice {
    /** The sections of [pkg] that have cards, in the source's order. */
    fun sectionsOf(pkg: String?, sections: List<ShelfSection>, items: Map<String, List<ShelfItem>>): List<ShelfSection> =
        if (pkg == null) emptyList() else sections.filter { it.source.pkg == pkg && !items[it.key].isNullOrEmpty() }

    /**
     * The section to show, or null for the wallpaper: off, focus on no source's tile, or a source
     * with nothing to show. The one last chosen for that app ([chosen], by package: section id)
     * while it has cards, else the first that has.
     */
    fun resolve(on: Boolean, sections: List<ShelfSection>, items: Map<String, List<ShelfItem>>, focusedPkg: String?, chosen: Map<String, String>): ShelfSection? {
        if (!on) return null
        val own = sectionsOf(focusedPkg, sections, items)
        return own.firstOrNull { it.id == chosen[focusedPkg] } ?: own.firstOrNull()
    }
}

/**
 * Top shelves from other apps (docs/ARCHITECTURE.md, "Top shelf"). A source declares an exported
 * ContentProvider with an intent filter for [ACTION] and answers:
 * - `content://<authority>/sections`: `section_id, title` (and `_id, count`), in its order;
 * - `content://<authority>/items?section=<id>`: `key, title, subtitle, image_uri, progress
 *   (per mille), intent_uri` (Intent.toUri(URI_INTENT_SCHEME)), and optionally `backdrop_uri`,
 *   `logo_uri` (a transparent PNG of the title) and `summary`;
 * and calls notifyChange on `content://<authority>` when they change.
 *
 * Everything is read off the main thread; a source missing, gone, throwing or empty only leaves
 * Home its wallpaper. Compose state, written on the main thread.
 */
object TopShelf {
    const val ACTION = "app.orchard.tv.action.TOP_SHELF"

    /** Per section, at most this many cards. */
    private const val MAX_ITEMS = 20

    /** Changes from a source come in bursts (one per row it writes): read once they settle. */
    private const val SETTLE_MS = 400L

    var sections by mutableStateOf<List<ShelfSection>>(emptyList()); private set

    /** By [ShelfSection.key]. */
    var items by mutableStateOf<Map<String, List<ShelfItem>>>(emptyMap()); private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private val main = Handler(Looper.getMainLooper())
    private val observers = HashMap<String, ContentObserver>()
    private lateinit var app: Context

    /** Looks for sources again and reads them all; on Home's load, and when a source says it changed. */
    fun refresh(context: Context, after: Long = 0L) {
        app = context.applicationContext
        job?.cancel()
        job = scope.launch {
            if (after > 0) delay(after)
            val (found, read) = withContext(Dispatchers.IO) { readAll(app) }
            watch(found.map { it.authority }.toSet())
            sections = found.flatMap { s -> read[s].orEmpty().map { it.first } }
            items = read.values.flatten().associate { (section, list) -> section.key to list }
        }
    }

    private fun watch(authorities: Set<String>) {
        val resolver = app.contentResolver
        for (gone in observers.keys - authorities) observers.remove(gone)?.let { runCatching { resolver.unregisterContentObserver(it) } }
        for (authority in authorities - observers.keys) {
            val observer = object : ContentObserver(main) {
                override fun onChange(selfChange: Boolean) = refresh(app, SETTLE_MS)
            }
            runCatching { resolver.registerContentObserver(Uri.parse("content://$authority"), true, observer) }
                .onSuccess { observers[authority] = observer }
        }
    }

    private fun sources(context: Context): List<ShelfSource> {
        val pm = context.packageManager
        val found = runCatching { pm.queryIntentContentProviders(Intent(ACTION), 0) }.getOrNull().orEmpty()
        return found.mapNotNull { r ->
            val info = r.providerInfo ?: return@mapNotNull null
            if (!info.exported || info.packageName == context.packageName) return@mapNotNull null
            // A provider may list several authorities; the first is the one to ask.
            val authority = info.authority?.split(';')?.firstOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val label = runCatching { info.applicationInfo.loadLabel(pm).toString() }.getOrNull() ?: info.packageName
            ShelfSource(info.packageName, authority, label)
        }.distinctBy { it.authority }
    }

    private fun readAll(context: Context): Pair<List<ShelfSource>, Map<ShelfSource, List<Pair<ShelfSection, List<ShelfItem>>>>> {
        val found = sources(context)
        val imageW = (context.resources.displayMetrics.widthPixels / 4).coerceIn(160, 960)
        val read = found.associateWith { source ->
            runCatching {
                readSections(context, source).map { section ->
                    section to readItems(context, section).map { it.withCardImage(context, source, imageW) }
                }
            }.onFailure { DiagLog.i("top shelf ${source.pkg}: ${it.javaClass.simpleName} ${it.message}") }.getOrNull().orEmpty()
        }
        return found to read
    }

    private fun readSections(context: Context, source: ShelfSource): List<ShelfSection> =
        context.contentResolver.query(Uri.parse("content://${source.authority}/sections"), null, null, null, null)
            ?.use { ShelfCursors.sections(it, source) }.orEmpty()

    private fun readItems(context: Context, section: ShelfSection): List<ShelfItem> {
        val uri = Uri.parse("content://${section.source.authority}/items").buildUpon()
            .appendQueryParameter("section", section.id).build()
        return runCatching { context.contentResolver.query(uri, null, null, null, null)?.use { ShelfCursors.items(it, MAX_ITEMS) } }
            .getOrNull().orEmpty()
    }

    private fun ShelfItem.withCardImage(context: Context, source: ShelfSource, width: Int): ShelfItem {
        val bitmap = ShelfDecode.cut(context, source, imageUri, width, (width * 9f / 16f).roundToInt()) ?: return this
        return withImage(bitmap.asImageBitmap())
    }
}

/** Reading a source's pictures, off the main thread. */
internal object ShelfDecode {
    /** [uri] as a content URI of [source]'s own, else null: Aerial's read permissions are not lent to another app. */
    fun own(source: ShelfSource, uri: String?): Uri? {
        val u = uri?.let(Uri::parse) ?: return null
        return u.takeIf { it.scheme == "content" && it.authority == source.authority }
    }

    private fun bounds(context: Context, uri: Uri): BitmapFactory.Options? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // Bounds only: decodeStream answers null here by design.
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        return bounds.takeIf { it.outWidth > 0 && it.outHeight > 0 }
    }

    /** Decoded at the largest power-of-two reduction still at least [w] x [h]: never the full picture for a small use. */
    private fun sampled(context: Context, uri: Uri, w: Int, h: Int): Bitmap? {
        val b = bounds(context, uri) ?: return null
        var sample = 1
        while (b.outWidth / (sample * 2) >= w && b.outHeight / (sample * 2) >= h) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private inline fun <T> logged(source: ShelfSource, uri: String?, read: () -> T?): T? = runCatching(read)
        .onFailure { DiagLog.i("top shelf ${source.pkg}: picture $uri: ${it.javaClass.simpleName} ${it.message}") }
        .getOrNull()

    /** The picture cut about its middle to [w] x [h] px. */
    fun cut(context: Context, source: ShelfSource, uri: String?, w: Int, h: Int): Bitmap? {
        val u = own(source, uri) ?: return null
        return logged(source, uri) {
            val src = sampled(context, u, w, h) ?: return@logged null
            val cropW = minOf(src.width, (src.height * w / h.toFloat()).roundToInt())
            val cropH = minOf(src.height, (cropW * h / w.toFloat()).roundToInt())
            val cut = Bitmap.createBitmap(src, (src.width - cropW) / 2, (src.height - cropH) / 2, cropW, cropH)
            val out = cut.scale(w, h)
            if (cut !== src && out !== src) src.recycle()
            out
        }
    }

    /** The picture whole, scaled to fit [maxW] x [maxH] px: a title's logo. */
    fun fit(context: Context, source: ShelfSource, uri: String?, maxW: Int, maxH: Int): Bitmap? {
        val u = own(source, uri) ?: return null
        return logged(source, uri) {
            val src = sampled(context, u, maxW / 2, maxH / 2) ?: return@logged null
            val k = minOf(maxW / src.width.toFloat(), maxH / src.height.toFloat())
            if (k >= 1f && src.width <= maxW) src else src.scale((src.width * k).roundToInt().coerceAtLeast(1), (src.height * k).roundToInt().coerceAtLeast(1))
        }
    }
}

/** Reading a source's cursors; columns found by name, rows without what they need skipped. */
internal object ShelfCursors {
    fun sections(c: Cursor, source: ShelfSource): List<ShelfSection> {
        val id = c.getColumnIndex("section_id")
        val title = c.getColumnIndex("title")
        if (id < 0) return emptyList()
        val out = ArrayList<ShelfSection>()
        while (c.moveToNext()) {
            val sid = c.stringOrNull(id)?.takeIf { it.isNotBlank() } ?: continue
            out += ShelfSection(source, sid, c.stringOrNull(title)?.takeIf { it.isNotBlank() } ?: sid)
        }
        return out.distinctBy { it.id }
    }

    fun items(c: Cursor, max: Int): List<ShelfItem> {
        val key = c.getColumnIndex("key")
        val title = c.getColumnIndex("title")
        val subtitle = c.getColumnIndex("subtitle")
        val image = c.getColumnIndex("image_uri")
        val progress = c.getColumnIndex("progress")
        val intent = c.getColumnIndex("intent_uri")
        // Optional, added later: a source without them still reads (getColumnIndex is -1).
        val backdrop = c.getColumnIndex("backdrop_uri")
        val logo = c.getColumnIndex("logo_uri")
        val summary = c.getColumnIndex("summary")
        if (title < 0 || intent < 0) return emptyList()
        val out = ArrayList<ShelfItem>()
        while (out.size < max && c.moveToNext()) {
            val t = c.stringOrNull(title)?.takeIf { it.isNotBlank() } ?: continue
            val i = c.stringOrNull(intent)?.takeIf { it.isNotBlank() } ?: continue
            out += ShelfItem(
                key = c.stringOrNull(key) ?: "${out.size}",
                title = t,
                subtitle = c.stringOrNull(subtitle)?.takeIf { it.isNotBlank() },
                imageUri = c.stringOrNull(image)?.takeIf { it.isNotBlank() },
                progress = if (progress < 0 || c.isNull(progress)) null else perMille(c.getLong(progress)),
                intentUri = i,
                backdropUri = c.stringOrNull(backdrop)?.takeIf { it.isNotBlank() },
                logoUri = c.stringOrNull(logo)?.takeIf { it.isNotBlank() },
                summary = c.stringOrNull(summary)?.takeIf { it.isNotBlank() },
            )
        }
        return out
    }

    /** Per mille to 0..1; out of range is clamped. */
    fun perMille(value: Long): Float = value.coerceIn(0, 1000) / 1000f

    private fun Cursor.stringOrNull(index: Int): String? = if (index < 0 || isNull(index)) null else getString(index)
}

/** Opening a card: only into the app whose shelf it is on. */
object ShelfLaunch {
    private const val GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION

    /**
     * [uri] as an intent for an activity of [pkg], or null: an intent naming another app's (or no)
     * component is not opened. Its selector goes, and with the grant flags and clip data, Aerial
     * lends none of its own URI permissions.
     */
    fun intent(uri: String, pkg: String): Intent? {
        val intent = runCatching { Intent.parseUri(uri, Intent.URI_INTENT_SCHEME) }.getOrNull() ?: return null
        if (intent.component?.packageName != pkg) return null
        intent.selector = null
        intent.clipData = null
        intent.flags = (intent.flags and GRANTS.inv()) or Intent.FLAG_ACTIVITY_NEW_TASK
        return intent
    }
}
