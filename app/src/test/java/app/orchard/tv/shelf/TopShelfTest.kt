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
        val read = ShelfCursors.items(c, 20)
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
        assertEquals(20, ShelfCursors.items(c, 20).size)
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
        val read = ShelfCursors.items(c, 20)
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
        val read = ShelfCursors.items(c, 20).single()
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
    fun launchOpensOnlyTheSourcesOwnActivities() {
        val own = Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.layoute.cinema", "com.ghosten.player.MainActivity"))
            .putExtra("k", "v")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        own.selector = Intent(Intent.ACTION_VIEW).setPackage("com.evil")
        val opened = ShelfLaunch.intent(own.toUri(Intent.URI_INTENT_SCHEME), "com.layoute.cinema")
        assertNotNull(opened)
        opened!!
        assertEquals("com.ghosten.player.MainActivity", opened.component?.className)
        assertEquals("v", opened.getStringExtra("k"))
        assertNull(opened.selector)
        assertEquals(0, opened.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
        assertTrue(opened.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertTrue(opened.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)

        val foreign = Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.android.settings", "com.android.settings.Settings"))
        assertNull(ShelfLaunch.intent(foreign.toUri(Intent.URI_INTENT_SCHEME), "com.layoute.cinema"))
        // No component at all (an implicit intent, or only a package) is not opened either.
        assertNull(ShelfLaunch.intent(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).setPackage("com.layoute.cinema").toUri(Intent.URI_INTENT_SCHEME), "com.layoute.cinema"))
        assertNull(ShelfLaunch.intent("not an intent ::", "com.layoute.cinema"))
    }

    @Test
    fun flicksOwnIntentUriIsOpened() {
        val uri = "intent:#Intent;action=android.intent.action.MAIN;category=android.intent.category.LAUNCHER;launchFlags=0x10200000;" +
            "component=com.layoute.cinema/com.ghosten.player.MainActivity;S.com.ghosten.player.extra.TOP_SHELF_SECTION=recent;end"
        val opened = ShelfLaunch.intent(uri, "com.layoute.cinema")
        assertEquals("recent", opened?.getStringExtra("com.ghosten.player.extra.TOP_SHELF_SECTION"))
    }
}
