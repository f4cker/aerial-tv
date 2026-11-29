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

/** A card on the shelf. [progress] is 0..1, [image] its 16:9 picture, both optional. */
class ShelfItem(
    val key: String,
    val title: String,
    val subtitle: String?,
    val imageUri: String?,
    val progress: Float?,
    val intentUri: String,
    val image: ImageBitmap? = null,
)

/**
 * What shows above Home's top row: the wallpaper (as always), one section of one source, or the
 * first section of the source whose tile is focused on the top row (tvOS's own top shelf).
 */
object ShelfChoice {
    const val WALLPAPER = "wallpaper"
    const val FOLLOW = "follow"
    private const val SECTION = "section:"

    fun section(s: ShelfSection) = SECTION + s.key
    fun sectionKey(choice: String): String? = choice.removePrefix(SECTION).takeIf { choice.startsWith(SECTION) }

    /**
     * The section to show for [choice], or null for the wallpaper: a section gone or empty falls
     * back to it, and so does Follow off a source's tile. [items] holds what each section has.
     */
    fun resolve(choice: String, sections: List<ShelfSection>, items: Map<String, List<ShelfItem>>, focusedPkg: String?): ShelfSection? {
        fun filled(s: ShelfSection) = !items[s.key].isNullOrEmpty()
        return when (choice) {
            WALLPAPER -> null
            FOLLOW -> focusedPkg?.let { pkg -> sections.firstOrNull { it.source.pkg == pkg && filled(it) } }
            else -> sectionKey(choice)?.let { key -> sections.firstOrNull { it.key == key && filled(it) } }
        }
    }

    /** What may be chosen now: the wallpaper, each section with something in it, and Follow. */
    fun options(sections: List<ShelfSection>, items: Map<String, List<ShelfItem>>): List<String> {
        val filled = sections.filter { !items[it.key].isNullOrEmpty() }
        if (filled.isEmpty()) return listOf(WALLPAPER)
        return listOf(WALLPAPER) + filled.map(::section) + FOLLOW
    }

    /** The option after [choice]; from one no longer offered, the first after the wallpaper. */
    fun next(choice: String, options: List<String>): String {
        if (options.size <= 1) return WALLPAPER
        val at = options.indexOf(choice).coerceAtLeast(0)
        return options[(at + 1) % options.size]
    }
}

/**
 * Top shelves from other apps (docs/ARCHITECTURE.md, "Top shelf"). A source declares an exported
 * ContentProvider with an intent filter for [ACTION] and answers:
 * - `content://<authority>/sections`: `section_id, title` (and `_id, count`), in its order;
 * - `content://<authority>/items?section=<id>`: `key, title, subtitle, image_uri, progress
 *   (per mille), intent_uri` (Intent.toUri(URI_INTENT_SCHEME));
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
                    section to readItems(context, section).map { it.withImage(context, source, imageW) }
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

    private fun ShelfItem.withImage(context: Context, source: ShelfSource, width: Int): ShelfItem {
        val uri = imageUri?.let(Uri::parse)
        // Only the source's own pictures: Aerial's read permissions are not lent to another app.
        if (uri == null || uri.scheme != "content" || uri.authority != source.authority) return this
        val bitmap = runCatching { decode(context, uri, width) }
            .onFailure { DiagLog.i("top shelf ${source.pkg}: picture $key: ${it.javaClass.simpleName} ${it.message}") }
            .getOrNull() ?: return this
        return ShelfItem(key, title, subtitle, imageUri, progress, intentUri, bitmap.asImageBitmap())
    }

    /** The picture cut to 16:9 about its middle, [width] px wide. */
    private fun decode(context: Context, uri: Uri, width: Int): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // Bounds only: decodeStream answers null here by design.
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= width && bounds.outHeight / (sample * 2) >= width * 9 / 16) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val src = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val height = (width * 9f / 16f).roundToInt()
        val cropW = minOf(src.width, (src.height * 16f / 9f).roundToInt())
        val cropH = minOf(src.height, (cropW * 9f / 16f).roundToInt())
        val cut = Bitmap.createBitmap(src, (src.width - cropW) / 2, (src.height - cropH) / 2, cropW, cropH)
        val out = cut.scale(width, height)
        if (cut !== src) src.recycle()
        return out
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
