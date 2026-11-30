package app.orchard.tv.shelf

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.graphics.scale
import app.orchard.tv.system.DiagLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.math.roundToInt

/** An app that offers Home a top shelf: an exported provider answering [TopShelf.ACTION]. */
data class ShelfSource(val pkg: String, val authority: String, val label: String)

/** One of a source's sections ("recent", "trending"), in the order the source gives them. */
data class ShelfSection(val source: ShelfSource, val id: String, val title: String) {
    val key: String get() = "${source.pkg}/$id"
}

/**
 * A card on the shelf. [progress] is 0..1. Its pictures ([imageUri] for the card, [backdropUri]
 * and [logoUri] for the poster) are read only when they are shown (TopShelfRow, ShelfPictures).
 * [backdropUri], [logoUri] and [summary] are optional: sources before them leave them out.
 */
class ShelfItem(
    val key: String,
    val title: String,
    val subtitle: String?,
    val imageUri: String?,
    val progress: Float?,
    val intentUri: String,
    val backdropUri: String? = null,
    val logoUri: String? = null,
    val summary: String? = null,
    /** The source may have a trailer for it (`trailer` 1); asked for only when it would play (ShelfTrailers). */
    val trailer: Boolean = false,
)

/**
 * What another app may hand Home, at most: a source is someone else's code, and Home must stay
 * light whatever it answers.
 */
internal object ShelfLimits {
    const val SECTIONS = 8
    /** Rows read from a cursor, valid or not. */
    const val ROWS = 50
    const val ITEMS = 12
    const val KEY = 256
    const val TITLE = 120
    const val SUBTITLE = 200
    const val SUMMARY = 600
    /** An intent or picture URI longer than this is dropped, not cut. */
    const val URI = 2048
    const val EXTRAS = 16
    const val EXTRA_STRING = 512
    /** A picture's file: more is not read at all. */
    const val IMAGE_BYTES = 12 * 1024 * 1024
    /** A source's answer, all its sections and items; a picture. */
    const val READ_MS = 6_000L
    /** A trailer's address: a source may look it up on the network first (Flick's IMDb lookup, up to 12 s). */
    const val TRAILER_MS = 13_000L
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

    /**
     * The item shown or focused: the one keyed [key] while it is there, else the one now at
     * [lastIndex] (the next after it, as it went), else the first; null for none.
     */
    fun selected(items: List<ShelfItem>, key: String?, lastIndex: Int): ShelfItem? =
        items.firstOrNull { it.key == key } ?: items.getOrNull(lastIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0)))
}

/** Authorities as other apps declare them, checked before Aerial asks anything of them. */
object ShelfAuthority {
    private val valid = Regex("[A-Za-z0-9._-]+")

    /**
     * The authority to ask of a provider declaring [declared] ("a" or "a;b"): the first, and only
     * if every one is plain (letters, digits, dots, dashes, underscores). Anything else (a slash, an
     * at, a colon, an escape) could make the URI built from it name another provider.
     */
    fun of(declared: String?): String? {
        val parts = declared?.split(';') ?: return null
        if (parts.isEmpty() || parts.any { !valid.matches(it) }) return null
        return parts.first()
    }

    fun uri(authority: String, path: String, query: Pair<String, String>? = null): Uri =
        Uri.Builder().scheme("content").authority(authority).appendPath(path)
            .apply { query?.let { (k, v) -> appendQueryParameter(k, v) } }.build()

    fun root(authority: String): Uri = Uri.Builder().scheme("content").authority(authority).build()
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
 * Sources are looked for whenever Home loads its apps ([refresh], [sources]: Personalize offers
 * the setting once there is one). They are read, and watched, only while a Home that shows top
 * shelves is up ([start], [stop]). Each source is read on its own, with a time limit and at most
 * one read at a time: one that hangs holds up neither the others nor Home. Everything is read off
 * the main thread; a source missing, gone, throwing or empty only leaves Home its wallpaper.
 * Compose state, written on the main thread.
 */
object TopShelf {
    const val ACTION = "app.orchard.tv.action.TOP_SHELF"

    /** Changes from a source come in bursts (one per row it writes): read once they settle. */
    private const val SETTLE_MS = 400L

    /** The apps that offer a top shelf, whether or not Home shows them now. */
    var sources by mutableStateOf<List<ShelfSource>>(emptyList()); private set

    var sections by mutableStateOf<List<ShelfSection>>(emptyList()); private set

    /** By [ShelfSection.key]. */
    var items by mutableStateOf<Map<String, List<ShelfItem>>>(emptyMap()); private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** A few sources at a time; a hung one keeps its thread, not everyone's. */
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(4))
    private val main = Handler(Looper.getMainLooper())
    private val observers = HashMap<String, ContentObserver>()
    private val pending = HashMap<String, Job>()
    private val reading = HashSet<String>()
    private val again = HashSet<String>()
    private var read: Map<String, List<Pair<ShelfSection, List<ShelfItem>>>> = emptyMap()
    private var users = 0
    private lateinit var app: Context

    /** A Home that shows top shelves is up: read and watch the sources until [stop]. */
    fun start(context: Context) {
        app = context.applicationContext
        users++
        if (users == 1) refresh(app)
    }

    /** That Home is gone, or top shelves turned off: the last one stops watching and lets go. */
    fun stop() {
        users = (users - 1).coerceAtLeast(0)
        if (users > 0) return
        val resolver = app.contentResolver
        observers.values.forEach { runCatching { resolver.unregisterContentObserver(it) } }
        observers.clear()
        pending.values.forEach { it.cancel() }
        pending.clear()
        again.clear()
        read = emptyMap()
        publish()
    }

    /** Looks for sources again, and while started reads them; on Home's load. */
    fun refresh(context: Context) {
        app = context.applicationContext
        scope.launch {
            val found = withContext(Dispatchers.IO) { runCatching { sources(app) }.getOrDefault(emptyList()) }
            sources = found
            if (users == 0) return@launch
            val by = found.associateBy { it.authority }
            read = read.filterKeys { it in by }
            watch(by.keys)
            publish()
            found.forEach(::readSource)
        }
    }

    /** Reads [source] in the background; a read under way is let finish and then done again. */
    private fun readSource(source: ShelfSource) {
        val authority = source.authority
        if (!reading.add(authority)) {
            again += authority
            return
        }
        val signal = CancellationSignal()
        val job = io.async { readOne(app, source, signal) }
        job.invokeOnCompletion {
            main.post {
                reading -= authority
                if (again.remove(authority) && users > 0) sources.firstOrNull { it.authority == authority }?.let(::readSource)
            }
        }
        scope.launch {
            val got = withTimeoutOrNull(ShelfLimits.READ_MS) { runCatching { job.await() }.getOrNull() }
            if (got == null) {
                signal.cancel()
                if (job.isActive) DiagLog.i("top shelf ${source.pkg}: no answer in ${ShelfLimits.READ_MS} ms")
                return@launch
            }
            if (users == 0 || sources.none { it.authority == authority }) return@launch
            read = read + (authority to got)
            publish()
        }
    }

    private fun publish() {
        sections = sources.flatMap { s -> read[s.authority].orEmpty().map { it.first } }
        items = read.values.flatten().associate { (section, list) -> section.key to list }
    }

    private fun watch(authorities: Set<String>) {
        val resolver = app.contentResolver
        for (gone in observers.keys - authorities) observers.remove(gone)?.let { runCatching { resolver.unregisterContentObserver(it) } }
        for (authority in authorities - observers.keys) {
            val observer = object : ContentObserver(main) {
                // One source's changes, settled, read that source again; the others are left be.
                override fun onChange(selfChange: Boolean) {
                    pending.remove(authority)?.cancel()
                    pending[authority] = scope.launch {
                        delay(SETTLE_MS)
                        pending.remove(authority)
                        if (users > 0) sources.firstOrNull { it.authority == authority }?.let(::readSource)
                    }
                }
            }
            runCatching { resolver.registerContentObserver(ShelfAuthority.root(authority), true, observer) }
                .onSuccess { observers[authority] = observer }
        }
    }

    private fun sources(context: Context): List<ShelfSource> {
        val pm = context.packageManager
        val found = runCatching { pm.queryIntentContentProviders(Intent(ACTION), 0) }.getOrNull().orEmpty()
        return found.mapNotNull { r ->
            val info = r.providerInfo ?: return@mapNotNull null
            if (!info.exported || info.packageName == context.packageName) return@mapNotNull null
            val authority = ShelfAuthority.of(info.authority) ?: return@mapNotNull null
            // The provider the system answers for that authority must be this app's own.
            val owner = runCatching { pm.resolveContentProvider(authority, 0)?.packageName }.getOrNull()
            if (owner != info.packageName) return@mapNotNull null
            val label = runCatching { info.applicationInfo.loadLabel(pm).toString() }.getOrNull() ?: info.packageName
            ShelfSource(info.packageName, authority, label.take(60))
        }.distinctBy { it.authority }
    }

    private fun readOne(context: Context, source: ShelfSource, signal: CancellationSignal): List<Pair<ShelfSection, List<ShelfItem>>> =
        runCatching {
            val resolver = context.contentResolver
            val sections = resolver.query(ShelfAuthority.uri(source.authority, "sections"), null, null, null, null, signal)
                ?.use { ShelfCursors.sections(it, source) }.orEmpty()
            sections.map { section ->
                val uri = ShelfAuthority.uri(source.authority, "items", "section" to section.id)
                section to (runCatching { resolver.query(uri, null, null, null, null, signal)?.use { ShelfCursors.items(it) } }.getOrNull().orEmpty())
            }
        }.onFailure { DiagLog.i("top shelf ${source.pkg}: ${it.javaClass.simpleName} ${it.message}") }.getOrDefault(emptyList())

    /**
     * Trailer questions have threads of their own, two at most: a source that never answers one
     * holds up neither the shelves' reads and pictures ([io]) nor more than one other source.
     */
    private val trailerIo = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))

    /** The last trailer question to each source, by authority: one at a time per source (main thread). */
    private val asking = HashMap<String, Job>()

    /**
     * [source]'s trailer for [key] in [sectionId] (`content://<authority>/trailer?section=&key=`), or
     * null: none, or no answer within [ShelfLimits.TRAILER_MS] (the question is then cancelled). A
     * source still answering the one before (it may not heed the cancel) is let finish first, within
     * the same time, and no second question goes to it meanwhile: a slow source holds up only its own
     * trailers. Called on the main thread.
     */
    internal suspend fun trailer(context: Context, source: ShelfSource, sectionId: String, key: String): ShelfTrailer? {
        val app = context.applicationContext
        return withTimeoutOrNull(ShelfLimits.TRAILER_MS) {
            asking[source.authority]?.join()
            // The authority checked as the sources are found (ShelfAuthority), and once more here: the
            // app may have gone since, and another taken its authority.
            val uri = Uri.Builder().scheme("content").authority(source.authority).appendPath("trailer")
                .appendQueryParameter("section", sectionId).appendQueryParameter("key", key).build()
            val signal = CancellationSignal()
            val job = trailerIo.async {
                runCatching {
                    if (app.packageManager.resolveContentProvider(source.authority, 0)?.packageName != source.pkg) return@runCatching null
                    app.contentResolver.query(uri, null, null, null, null, signal)?.use(ShelfCursors::trailer)
                }
                    .onFailure { DiagLog.i("top shelf ${source.pkg}: trailer: ${it.javaClass.simpleName} ${it.message}") }
                    .getOrNull()
            }
            asking[source.authority] = job
            try {
                job.await()
            } finally {
                if (job.isActive) signal.cancel()
            }
        }
    }

    /** [read] for a picture of [source]'s: in the background, given up after [ShelfLimits.READ_MS]. */
    internal suspend fun <T> bounded(read: () -> T?): T? {
        val job = io.async { runCatching(read).getOrNull() }
        return withTimeoutOrNull(ShelfLimits.READ_MS) { job.await() }
    }
}

/** Reading a source's pictures: one file, of a bounded size, decoded to about the size it is shown. */
internal object ShelfDecode {
    /** [uri] as a content URI of [source]'s own, else null: Aerial's read permissions are not lent to another app. */
    fun own(source: ShelfSource, uri: String?): Uri? {
        if (uri == null || uri.length > ShelfLimits.URI) return null
        val u = Uri.parse(uri)
        return u.takeIf { it.scheme == "content" && it.authority == source.authority }
    }

    /**
     * The power of two to decode a [w] x [h] picture at for [tw] x [tw]: the largest that keeps
     * both sides at least the target, then larger while the picture would still have more than
     * four times the target's pixels (a very long or tall one, cut down to its middle anyway).
     */
    fun sampleSize(w: Int, h: Int, tw: Int, th: Int): Int {
        var s = 1
        while (w / (s * 2) >= tw && h / (s * 2) >= th) s *= 2
        val most = 4L * tw.coerceAtLeast(1) * th.coerceAtLeast(1)
        while ((w / s).toLong() * (h / s) > most && s < 1 shl 12) s *= 2
        return s
    }

    /** The whole of [uri], or null if it holds more than [limit] bytes. */
    fun bytes(context: Context, uri: Uri, limit: Int = ShelfLimits.IMAGE_BYTES): ByteArray? =
        context.contentResolver.openInputStream(uri)?.use { capped(it, limit) }

    /** All of [input], or null as soon as it passes [limit] bytes (the rest is not read). */
    fun capped(input: java.io.InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > limit) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** One read of the file, its size and its pixels from the same bytes. */
    private fun decoded(context: Context, uri: Uri, tw: (Int, Int) -> Pair<Int, Int>): Bitmap? {
        val data = bytes(context, uri) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val (w, h) = tw(bounds.outWidth, bounds.outHeight)
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, w, h) }
        return BitmapFactory.decodeByteArray(data, 0, data.size, opts)
    }

    private fun logged(source: ShelfSource, uri: String?, read: () -> Bitmap?): Bitmap? = runCatching(read)
        .onFailure { DiagLog.i("top shelf ${source.pkg}: picture $uri: ${it.javaClass.simpleName} ${it.message}") }
        .getOrNull()

    /** The picture cut about its middle to [w] x [h] px. */
    fun cut(context: Context, source: ShelfSource, uri: String?, w: Int, h: Int): Bitmap? {
        val u = own(source, uri) ?: return null
        return logged(source, uri) {
            // Decoded to cover the cut: the side that is cut away may stay longer.
            val src = decoded(context, u) { sw, sh ->
                val k = maxOf(w / sw.toFloat(), h / sh.toFloat())
                ceil(sw * k).toInt() to ceil(sh * k).toInt()
            } ?: return@logged null
            val cropW = minOf(src.width, (src.height * w / h.toFloat()).roundToInt()).coerceAtLeast(1)
            val cropH = minOf(src.height, (cropW * h / w.toFloat()).roundToInt()).coerceAtLeast(1)
            val cut = Bitmap.createBitmap(src, (src.width - cropW) / 2, (src.height - cropH) / 2, cropW, cropH)
            val out = cut.scale(w, h)
            if (cut !== out && cut !== src) cut.recycle()
            if (src !== out) src.recycle()
            out
        }
    }

    /** The picture whole, scaled to fit [maxW] x [maxH] px: a title's logo. */
    fun fit(context: Context, source: ShelfSource, uri: String?, maxW: Int, maxH: Int): Bitmap? {
        val u = own(source, uri) ?: return null
        return logged(source, uri) {
            val src = decoded(context, u) { sw, sh ->
                val k = minOf(maxW / sw.toFloat(), maxH / sh.toFloat())
                ceil(sw * k).toInt().coerceAtLeast(1) to ceil(sh * k).toInt().coerceAtLeast(1)
            } ?: return@logged null
            val k = minOf(maxW / src.width.toFloat(), maxH / src.height.toFloat())
            if (k >= 1f) return@logged src
            val out = src.scale((src.width * k).roundToInt().coerceAtLeast(1), (src.height * k).roundToInt().coerceAtLeast(1))
            if (out !== src) src.recycle()
            out
        }
    }
}

/** Reading a source's cursors; columns found by name, rows without what they need skipped, all within [ShelfLimits]. */
internal object ShelfCursors {
    fun sections(c: Cursor, source: ShelfSource): List<ShelfSection> {
        val id = c.getColumnIndex("section_id")
        val title = c.getColumnIndex("title")
        if (id < 0) return emptyList()
        val out = LinkedHashMap<String, ShelfSection>()
        var rows = 0
        while (out.size < ShelfLimits.SECTIONS && rows++ < ShelfLimits.ROWS && c.moveToNext()) {
            val sid = c.stringOrNull(id)?.takeIf { it.isNotBlank() && it.length <= ShelfLimits.KEY } ?: continue
            if (sid in out) continue
            out[sid] = ShelfSection(source, sid, c.stringOrNull(title)?.takeIf { it.isNotBlank() }?.take(ShelfLimits.TITLE) ?: sid)
        }
        return out.values.toList()
    }

    fun items(c: Cursor): List<ShelfItem> {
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
        val trailer = c.getColumnIndex("trailer")
        if (title < 0 || intent < 0) return emptyList()
        val out = ArrayList<ShelfItem>()
        val keys = HashSet<String>()
        var rows = 0
        while (out.size < ShelfLimits.ITEMS && rows++ < ShelfLimits.ROWS && c.moveToNext()) {
            val t = c.stringOrNull(title)?.takeIf { it.isNotBlank() } ?: continue
            val i = c.stringOrNull(intent)?.takeIf { it.isNotBlank() && it.length <= ShelfLimits.URI } ?: continue
            val k = (c.stringOrNull(key)?.takeIf { it.isNotBlank() } ?: "#${rows}").take(ShelfLimits.KEY)
            if (!keys.add(k)) continue
            out += ShelfItem(
                key = k,
                title = t.take(ShelfLimits.TITLE),
                subtitle = c.stringOrNull(subtitle)?.takeIf { it.isNotBlank() }?.take(ShelfLimits.SUBTITLE),
                imageUri = c.uriOrNull(image),
                progress = if (progress < 0 || c.isNull(progress)) null else perMille(c.getLong(progress)),
                intentUri = i,
                backdropUri = c.uriOrNull(backdrop),
                logoUri = c.uriOrNull(logo),
                summary = c.stringOrNull(summary)?.takeIf { it.isNotBlank() }?.take(ShelfLimits.SUMMARY),
                trailer = trailer >= 0 && !c.isNull(trailer) && c.getLong(trailer) == 1L,
            )
        }
        return out
    }

    /**
     * The first row of a `trailer` answer, or null: no row, or an address Aerial will not play
     * ([ShelfTrailerAddress.accept]). Headers that are not plain text are left out.
     */
    fun trailer(c: Cursor): ShelfTrailer? {
        val uri = c.getColumnIndex("uri")
        if (uri < 0 || !c.moveToFirst()) return null
        val address = ShelfTrailerAddress.accept(c.stringOrNull(uri)) ?: return null
        val expires = c.getColumnIndex("expires_at")
        return ShelfTrailer(
            uri = address,
            userAgent = ShelfTrailerAddress.header(c.stringOrNull(c.getColumnIndex("user_agent"))),
            referer = ShelfTrailerAddress.header(c.stringOrNull(c.getColumnIndex("referer"))),
            mime = ShelfTrailerAddress.header(c.stringOrNull(c.getColumnIndex("mime"))),
            expiresAt = if (expires < 0 || c.isNull(expires)) 0L else c.getLong(expires),
        )
    }

    /** Per mille to 0..1; out of range is clamped. */
    fun perMille(value: Long): Float = value.coerceIn(0, 1000) / 1000f

    private fun Cursor.stringOrNull(index: Int): String? = if (index < 0 || isNull(index)) null else getString(index)
    private fun Cursor.uriOrNull(index: Int): String? = stringOrNull(index)?.takeIf { it.isNotBlank() && it.length <= ShelfLimits.URI }
}

/** Opening a card: only an activity of the app whose shelf it is on, and nothing more than that. */
object ShelfLaunch {
    /**
     * [uri] as an intent to start, or null. Not the source's intent itself: a new explicit one for
     * the activity it names, which must be [pkg]'s, with action MAIN (and the launcher category if
     * it had it), no data, clip data or selector (nothing for the system to grant Aerial's URI
     * permissions on), at most [ShelfLimits.EXTRAS] extras of plain kinds (strings up to
     * [ShelfLimits.EXTRA_STRING] characters, ints, longs, booleans), and of its flags only
     * NEW_TASK and RESET_TASK_IF_NEEDED.
     */
    fun intent(uri: String, pkg: String): Intent? {
        if (uri.length > ShelfLimits.URI) return null
        val given = runCatching { Intent.parseUri(uri, Intent.URI_INTENT_SCHEME) }.getOrNull() ?: return null
        val component = given.component ?: return null
        if (component.packageName != pkg) return null
        if (given.action != null && given.action != Intent.ACTION_MAIN) return null
        val out = Intent(Intent.ACTION_MAIN).setComponent(ComponentName(component.packageName, component.className))
        if (given.categories?.contains(Intent.CATEGORY_LAUNCHER) == true) out.addCategory(Intent.CATEGORY_LAUNCHER)
        val extras = runCatching { given.extras }.getOrNull()
        if (extras != null) {
            var kept = 0
            for (k in extras.keySet().sorted()) {
                if (kept >= ShelfLimits.EXTRAS) break
                @Suppress("DEPRECATION")
                when (val v = extras.get(k)) {
                    is String -> if (v.length <= ShelfLimits.EXTRA_STRING) out.putExtra(k, v) else continue
                    is Int -> out.putExtra(k, v)
                    is Long -> out.putExtra(k, v)
                    is Boolean -> out.putExtra(k, v)
                    else -> continue
                }
                kept++
            }
        }
        out.flags = Intent.FLAG_ACTIVITY_NEW_TASK or (given.flags and Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return out
    }
}
