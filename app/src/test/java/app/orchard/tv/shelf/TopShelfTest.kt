package app.orchard.tv.shelf

import android.content.ComponentName
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TopShelfTest {
    private val flick = ShelfSource("com.layoute.cinema", "com.layoute.cinema.topshelf", "Flick")
    private val recent = ShelfSection(flick, "recent", "继续观看")
    private val trending = ShelfSection(flick, "trending", "本周热门")
    private val other = ShelfSection(ShelfSource("com.example.tv", "com.example.tv.shelf", "Other"), "new", "New")
    private fun item(key: String) = ShelfItem(key, key, null, null, null, "intent:#Intent;end")

    @Test
    fun sectionsKeepTheSourcesOrderAndSkipRowsWithoutAnId() {
        val c = MatrixCursor(arrayOf("_id", "section_id", "title", "count")).apply {
            addRow(arrayOf<Any?>(0, "recent", "继续观看", 12))
            addRow(arrayOf<Any?>(1, null, "nothing", 0))
            addRow(arrayOf<Any?>(2, "trending", "", 8))
            addRow(arrayOf<Any?>(3, "recent", "again", 1))
        }
        val read = ShelfCursors.sections(c, flick)
        assertEquals(listOf("recent", "trending"), read.map { it.id })
        assertEquals("继续观看", read[0].title)
        // No title: the id stands in.
        assertEquals("trending", read[1].title)
    }

    @Test
    fun sectionsWithoutTheIdColumnAreNone() {
        val c = MatrixCursor(arrayOf("_id", "title")).apply { addRow(arrayOf<Any?>(0, "x")) }
        assertTrue(ShelfCursors.sections(c, flick).isEmpty())
    }

    @Test
    fun itemsReadOptionalColumnsAndProgressPerMille() {
        val c = MatrixCursor(arrayOf("_id", "key", "title", "subtitle", "image_uri", "progress", "intent_uri")).apply {
            addRow(arrayOf<Any?>(0, "a", "Halo · S2 E5", "44 min ago", "content://com.layoute.cinema.topshelf/image/1.img", 845L, "intent:#Intent;end"))
            addRow(arrayOf<Any?>(1, "b", "No extras", null, null, null, "intent:#Intent;end"))
            addRow(arrayOf<Any?>(2, "c", "", null, null, null, "intent:#Intent;end"))
            addRow(arrayOf<Any?>(3, "d", "No intent", null, null, null, null))
            addRow(arrayOf<Any?>(4, "e", "Over", "", "", 4000L, "intent:#Intent;end"))
        }
        val read = ShelfCursors.items(c)
        assertEquals(listOf("a", "b", "e"), read.map { it.key })
        assertEquals(0.845f, read[0].progress!!, 1e-6f)
        assertEquals("44 min ago", read[0].subtitle)
        assertNull(read[1].progress)
        assertNull(read[1].subtitle)
        assertNull(read[1].imageUri)
        assertEquals(1f, read[2].progress!!, 0f)
        assertNull(read[2].subtitle)
    }

    @Test
    fun itemsStopAtTheLimit() {
        val c = MatrixCursor(arrayOf("key", "title", "intent_uri")).apply {
            repeat(30) { addRow(arrayOf<Any?>("k$it", "t$it", "intent:#Intent;end")) }
        }
        assertEquals(12, ShelfCursors.items(c).size)
    }

    @Test
    fun noMoreThanFiftyRowsAreReadLookingForValidOnes() {
        val c = MatrixCursor(arrayOf("key", "title", "intent_uri")).apply {
            repeat(60) { addRow(arrayOf<Any?>("bad$it", "", "intent:#Intent;end")) }
            addRow(arrayOf<Any?>("good", "t", "intent:#Intent;end"))
        }
        assertTrue(ShelfCursors.items(c).isEmpty())
        assertEquals(50, c.position + 1)
    }

    @Test
    fun textsAreCutAndOverlongUrisDropped() {
        val long = "x".repeat(5000)
        val c = MatrixCursor(arrayOf("key", "title", "subtitle", "summary", "image_uri", "intent_uri")).apply {
            addRow(arrayOf<Any?>("a", long, long, long, "content://a/" + long, "intent:#Intent;end"))
            addRow(arrayOf<Any?>("b", "dropped", null, null, null, "intent:#Intent;S.k=" + long + ";end"))
            addRow(arrayOf<Any?>("a", "same key again", null, null, null, "intent:#Intent;end"))
        }
        val read = ShelfCursors.items(c).single()
        assertEquals(120, read.title.length)
        assertEquals(200, read.subtitle!!.length)
        assertEquals(600, read.summary!!.length)
        assertNull(read.imageUri)
    }

    @Test
    fun atMostEightSections() {
        val c = MatrixCursor(arrayOf("section_id", "title")).apply { repeat(20) { addRow(arrayOf<Any?>("s$it", "S$it")) } }
        assertEquals(8, ShelfCursors.sections(c, flick).size)
    }

    @Test
    fun perMilleIsClamped() {
        assertEquals(0f, ShelfCursors.perMille(-5), 0f)
        assertEquals(0.5f, ShelfCursors.perMille(500), 0f)
        assertEquals(1f, ShelfCursors.perMille(1001), 0f)
    }

    @Test
    fun followShowsTheFocusedAppsShelfAndTheWallpaperElsewhere() {
        val sections = listOf(recent, trending, other)
        val items = mapOf(recent.key to listOf(item("r")), trending.key to listOf(item("t")), other.key to listOf(item("o")))
        assertEquals(recent, ShelfChoice.resolve(true, sections, items, "com.layoute.cinema", emptyMap()))
        assertEquals(other, ShelfChoice.resolve(true, sections, items, "com.example.tv", emptyMap()))
        assertNull(ShelfChoice.resolve(true, sections, items, "com.some.app", emptyMap()))
        assertNull(ShelfChoice.resolve(true, sections, items, null, emptyMap()))
        // Off: always the wallpaper.
        assertNull(ShelfChoice.resolve(false, sections, items, "com.layoute.cinema", emptyMap()))
    }

    @Test
    fun theSectionLastChosenForAnAppIsKeptWhileItHasCards() {
        val sections = listOf(recent, trending)
        val chosen = mapOf("com.layoute.cinema" to "trending")
        val both = mapOf(recent.key to listOf(item("r")), trending.key to listOf(item("t")))
        assertEquals(trending, ShelfChoice.resolve(true, sections, both, "com.layoute.cinema", chosen))
        // Emptied, or gone: the first that has cards.
        val emptied = mapOf(recent.key to listOf(item("r")), trending.key to emptyList())
        assertEquals(recent, ShelfChoice.resolve(true, sections, emptied, "com.layoute.cinema", chosen))
        assertEquals(recent, ShelfChoice.resolve(true, listOf(recent), both, "com.layoute.cinema", chosen))
        // Nothing anywhere: the wallpaper.
        assertNull(ShelfChoice.resolve(true, sections, mapOf(recent.key to emptyList(), trending.key to emptyList()), "com.layoute.cinema", chosen))
    }

    @Test
    fun anAppsTabsAreItsSectionsWithCardsInItsOrder() {
        val sections = listOf(recent, other, trending)
        val items = mapOf(recent.key to listOf(item("r")), trending.key to listOf(item("t")), other.key to listOf(item("o")))
        assertEquals(listOf(recent, trending), ShelfChoice.sectionsOf("com.layoute.cinema", sections, items))
        assertEquals(listOf(trending), ShelfChoice.sectionsOf("com.layoute.cinema", sections, items - recent.key))
        assertTrue(ShelfChoice.sectionsOf(null, sections, items).isEmpty())
    }

    @Test
    fun posterColumnsAreReadWhenThere() {
        val c = MatrixCursor(arrayOf("key", "title", "intent_uri", "backdrop_uri", "logo_uri", "summary")).apply {
            addRow(arrayOf<Any?>("a", "第五波", "intent:#Intent;end", "content://x/image/b.img", "content://x/image/l.png", "外星人入侵。"))
            addRow(arrayOf<Any?>("b", "急诊室的奇迹", "intent:#Intent;end", null, null, ""))
        }
        val read = ShelfCursors.items(c)
        assertEquals("content://x/image/b.img", read[0].backdropUri)
        assertEquals("content://x/image/l.png", read[0].logoUri)
        assertEquals("外星人入侵。", read[0].summary)
        assertNull(read[1].backdropUri)
        assertNull(read[1].logoUri)
        assertNull(read[1].summary)
    }

    @Test
    fun anOlderSourceWithoutThePosterColumnsStillReads() {
        val c = MatrixCursor(arrayOf("key", "title", "intent_uri")).apply { addRow(arrayOf<Any?>("a", "t", "intent:#Intent;end")) }
        val read = ShelfCursors.items(c).single()
        assertNull(read.backdropUri)
        assertNull(read.logoUri)
        assertNull(read.summary)
    }

    @Test
    fun picturesAreReadOnlyFromTheSourcesOwnAuthority() {
        assertEquals("com.layoute.cinema.topshelf", ShelfDecode.own(flick, "content://com.layoute.cinema.topshelf/image/a.img")?.authority)
        assertNull(ShelfDecode.own(flick, "content://com.android.contacts/contacts"))
        assertNull(ShelfDecode.own(flick, "file:///sdcard/a.jpg"))
        assertNull(ShelfDecode.own(flick, "https://example.com/a.jpg"))
        assertNull(ShelfDecode.own(flick, null))
    }

    @Test
    fun launchIsANewExplicitMainIntentWithPlainExtrasOnly() {
        val given = Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.layoute.cinema", "com.ghosten.player.MainActivity"))
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addCategory("com.example.OTHER")
            .setData(Uri.parse("content://com.android.contacts/contacts"))
            .putExtra("s", "v")
            .putExtra("i", 3)
            .putExtra("l", 4L)
            .putExtra("b", true)
            .putExtra("long", "x".repeat(600))
            .putExtra("uri", Uri.parse("content://media/external/images/1"))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        given.selector = Intent(Intent.ACTION_VIEW).setPackage("com.evil")
        val opened = ShelfLaunch.intent(given.toUri(Intent.URI_INTENT_SCHEME), "com.layoute.cinema")!!
        assertEquals(Intent.ACTION_MAIN, opened.action)
        assertEquals(ComponentName("com.layoute.cinema", "com.ghosten.player.MainActivity"), opened.component)
        assertEquals(setOf(Intent.CATEGORY_LAUNCHER), opened.categories)
        assertNull(opened.data)
        assertNull(opened.clipData)
        assertNull(opened.selector)
        assertEquals(setOf("s", "i", "l", "b"), opened.extras!!.keySet())
        assertEquals("v", opened.getStringExtra("s"))
        assertEquals(3, opened.getIntExtra("i", 0))
        assertEquals(4L, opened.getLongExtra("l", 0))
        assertTrue(opened.getBooleanExtra("b", false))
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED, opened.flags)
    }

    @Test
    fun launchRefusesOtherAppsOtherActionsAndImplicitIntents() {
        fun uri(i: Intent) = i.toUri(Intent.URI_INTENT_SCHEME)
        val settings = Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.android.settings", "com.android.settings.Settings"))
        assertNull(ShelfLaunch.intent(uri(settings), "com.layoute.cinema"))
        val send = Intent(Intent.ACTION_SEND).setComponent(ComponentName("com.layoute.cinema", "com.ghosten.player.MainActivity"))
        assertNull(ShelfLaunch.intent(uri(send), "com.layoute.cinema"))
        assertNull(ShelfLaunch.intent(uri(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).setPackage("com.layoute.cinema")), "com.layoute.cinema"))
        assertNull(ShelfLaunch.intent("not an intent ::", "com.layoute.cinema"))
        assertNull(ShelfLaunch.intent("intent:#Intent;component=com.layoute.cinema/.A;S.k=" + "x".repeat(3000) + ";end", "com.layoute.cinema"))
    }

    @Test
    fun atMostSixteenExtrasAreCopied() {
        val given = Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.layoute.cinema", "com.ghosten.player.MainActivity"))
        repeat(30) { given.putExtra("k%02d".format(it), it) }
        assertEquals(16, ShelfLaunch.intent(given.toUri(Intent.URI_INTENT_SCHEME), "com.layoute.cinema")!!.extras!!.size())
    }

    @Test
    fun flicksOwnIntentUriIsOpened() {
        val uri = "intent:#Intent;action=android.intent.action.MAIN;category=android.intent.category.LAUNCHER;launchFlags=0x10200000;" +
            "component=com.layoute.cinema/com.ghosten.player.MainActivity;S.com.ghosten.player.extra.TOP_SHELF_SECTION=recent;" +
            "S.com.ghosten.player.extra.TOP_SHELF_KEY=show%3Aghosten-item%3A%2F%2Fs-1%2F616945;end"
        val opened = ShelfLaunch.intent(uri, "com.layoute.cinema")!!
        assertEquals("recent", opened.getStringExtra("com.ghosten.player.extra.TOP_SHELF_SECTION"))
        assertEquals("show:ghosten-item://s-1/616945", opened.getStringExtra("com.ghosten.player.extra.TOP_SHELF_KEY"))
        assertEquals(setOf(Intent.CATEGORY_LAUNCHER), opened.categories)
        assertEquals(0x10200000, opened.flags)
    }

    @Test
    fun authoritiesArePlainOrRefused() {
        assertEquals("com.layoute.cinema.topshelf", ShelfAuthority.of("com.layoute.cinema.topshelf"))
        assertEquals("a.b", ShelfAuthority.of("a.b;c-d_e"))
        assertNull(ShelfAuthority.of("a.b;c/d"))
        assertNull(ShelfAuthority.of("evil@com.android.contacts"))
        assertNull(ShelfAuthority.of("com.android.contacts/contacts#"))
        assertNull(ShelfAuthority.of("a%2Fb"))
        assertNull(ShelfAuthority.of("host:80"))
        assertNull(ShelfAuthority.of(""))
        assertNull(ShelfAuthority.of(";"))
        assertNull(ShelfAuthority.of(null))
        val uri = ShelfAuthority.uri("a.b", "items", "section" to "x/y&z")
        assertEquals("a.b", uri.authority)
        assertEquals(listOf("items"), uri.pathSegments)
        assertEquals("x/y&z", uri.getQueryParameter("section"))
    }

    @Test
    fun decodingIsSampledToTheTargetAndBoundedInPixels() {
        // 4000x2250 for 480x270: halved three times, still covering it.
        assertEquals(8, ShelfDecode.sampleSize(4000, 2250, 480, 270))
        // Already small: as it is.
        assertEquals(1, ShelfDecode.sampleSize(400, 225, 480, 270))
        // A very long strip for a 16:9 cut: the short side alone would leave it at full size;
        // it is reduced until at most four times the target's pixels.
        val s = ShelfDecode.sampleSize(40000, 300, 480, 270)
        assertTrue((40000 / s).toLong() * (300 / s) <= 4L * 480 * 270)
    }

    @Test
    fun picturesOverTheByteLimitAreNotRead() {
        val data = ByteArray(1000) { it.toByte() }
        assertEquals(1000, ShelfDecode.capped(java.io.ByteArrayInputStream(data), 1000)!!.size)
        assertNull(ShelfDecode.capped(java.io.ByteArrayInputStream(data), 999))
    }

    @Test
    fun theSelectedItemFollowsItsKeyAndFallsBackWhereItWas() {
        val items = listOf(item("a"), item("b"), item("c"))
        assertEquals("b", ShelfChoice.selected(items, "b", 0)?.key)
        // b went: the one now where it was.
        assertEquals("c", ShelfChoice.selected(listOf(item("a"), item("c")), "b", 1)?.key)
        // The last went: the new last.
        assertEquals("b", ShelfChoice.selected(listOf(item("a"), item("b")), "c", 2)?.key)
        assertEquals("a", ShelfChoice.selected(items, null, 0)?.key)
        assertNull(ShelfChoice.selected(emptyList(), "a", 0))
    }
}
