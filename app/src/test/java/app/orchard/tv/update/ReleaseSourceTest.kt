package app.orchard.tv.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReleaseSourceTest {
    @Test
    fun everythingComesFromTheForksLatestRelease() {
        assertEquals("https://github.com/f4cker/aerial-tv/releases/latest/download/version.txt", ReleaseSource.VERSION_URL)
        assertEquals("https://github.com/f4cker/aerial-tv/releases/latest/download/notes.json", ReleaseSource.NOTES_URL)
        assertEquals("https://github.com/f4cker/aerial-tv/releases/latest", ReleaseSource.PAGE)
        assertEquals(listOf("https://github.com/f4cker/aerial-tv/releases/latest/download/aerial-standard.apk"), ReleaseSource.apkUrls("standard"))
        assertEquals(listOf("https://github.com/f4cker/aerial-tv/releases/latest/download/aerial-guard.apk"), ReleaseSource.apkUrls("guard"))
        assertNull(ReleaseSource.SETUP_PAGE)
        val all = listOf(ReleaseSource.VERSION_URL, ReleaseSource.NOTES_URL, ReleaseSource.PAGE) + ReleaseSource.apkUrls("standard") + ReleaseSource.apkUrls("guard")
        assertTrue(all.none { "qust.me" in it || "pengchujin" in it })
    }

    @Test
    fun forkVersionsCountAfterTheirBase() {
        assertTrue(AerialVersion.newer("2.21-flick.2", "2.21-flick.1"))
        assertFalse(AerialVersion.newer("2.21-flick.1", "2.21-flick.2"))
        assertFalse(AerialVersion.newer("2.21-flick.1", "2.21-flick.1"))
        assertTrue(AerialVersion.newer("2.21-flick.10", "2.21-flick.9"))
        assertTrue(AerialVersion.newer("2.22-flick.1", "2.21-flick.5"))
        assertTrue(AerialVersion.newer("2.21-flick.1", "2.21"))
        assertFalse(AerialVersion.newer("2.21", "2.21-flick.1"))
        // An upstream number would only come after if it is a later base.
        assertTrue(AerialVersion.newer("2.22", "2.21-flick.3"))
        assertFalse(AerialVersion.newer("2.21", "2.21-flick.3"))
        assertFalse(AerialVersion.newer("2.20", "2.21-flick.1"))
        // Plain dotted numbers as before.
        assertTrue(AerialVersion.newer("1.10", "1.9"))
        assertFalse(AerialVersion.newer("1.9", "1.10"))
    }

    @Test
    fun whatAVersionLooksLike() {
        assertTrue(AerialVersion.valid("2.21"))
        assertTrue(AerialVersion.valid("2.21-flick.1"))
        assertFalse(AerialVersion.valid("2.21-flick"))
        assertFalse(AerialVersion.valid("2.21-beta.1"))
        assertFalse(AerialVersion.valid("<html>"))
        assertFalse(AerialVersion.valid(""))
    }

    @Test
    fun thisBuildsVersionLeavesOffTheFlavor() {
        assertEquals("2.21-flick.1", AerialVersion.own("2.21-flick.1"))
        assertEquals("2.21-flick.1", AerialVersion.own("2.21-flick.1-guard"))
        assertEquals("2.21-flick.1", AerialVersion.own("2.21-flick.1-diag-guard"))
        assertEquals("2.21", AerialVersion.own("2.21-guard"))
    }

    @Test
    fun notesForForkReleases() {
        val json = """{"releases":[{"v":"2.21-flick.2","zh":["二"],"en":["two"]},{"v":"2.21-flick.1","zh":["一"],"en":["one"]},{"v":"2.21","zh":["上游"]}]}"""
        val notes = ReleaseNotesParser.parse(json, current = "2.21", latest = "2.21-flick.2", zh = true)
        assertEquals(listOf("2.21-flick.2", "2.21-flick.1"), notes.map { it.version })
        assertEquals(listOf("2.21-flick.2"), ReleaseNotesParser.parse(json, current = "2.21-flick.1", latest = "2.21-flick.2", zh = false).map { it.version })
    }

    @Test
    fun `the API's tag names the latest version`() {
        assertEquals("2.21-flick.3", ReleaseSource.versionFromApi("""{"tag_name":"v2.21-flick.3","name":"v2.21-flick.3"}"""))
        assertEquals("2.22", ReleaseSource.versionFromApi("""{"tag_name":"2.22"}"""))
        assertNull(ReleaseSource.versionFromApi("""{"message":"Not Found"}"""))
        assertNull(ReleaseSource.versionFromApi("""{"tag_name":"nightly"}"""))
        assertNull(ReleaseSource.versionFromApi("<html>rate limited</html>"))
        assertTrue(ReleaseSource.LATEST_API.startsWith("https://api.github.com/repos/f4cker/aerial-tv/"))
    }
}
