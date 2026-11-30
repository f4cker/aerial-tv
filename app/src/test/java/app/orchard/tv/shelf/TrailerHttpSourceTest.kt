package app.orchard.tv.shelf

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import fi.iki.elonen.NanoHTTPD
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.ByteArrayInputStream

/** Redirects and headers against two small HTTP servers on 127.0.0.1, the one address plain HTTP may go to. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TrailerHttpSourceTest {
    private val body = ByteArray(1000) { (it % 251).toByte() }
    private lateinit var a: Server
    private lateinit var b: Server
    private val seen = ArrayList<Triple<String, String?, String?>>()
    private val ranges = ArrayList<String?>()

    /** One of the two servers: what it was asked, by port and path, with the User-Agent and Referer. */
    private inner class Server : NanoHTTPD("127.0.0.1", 0) {
        val port get() = listeningPort
        val base get() = "http://127.0.0.1:$listeningPort"

        override fun serve(session: IHTTPSession): Response {
            val path = session.uri
            val headers = session.headers
            synchronized(seen) { seen += Triple("$port$path", headers["user-agent"], headers["referer"]) }
            fun redirect(to: String) = newFixedLengthResponse(Response.Status.REDIRECT, "text/plain", "").apply { addHeader("Location", to) }
            return when {
                path == "/t" -> {
                    val range = headers["range"]
                    synchronized(ranges) { ranges += range }
                    val from = range?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
                    val part = body.copyOfRange(from, body.size)
                    newFixedLengthResponse(
                        if (range != null) Response.Status.PARTIAL_CONTENT else Response.Status.OK,
                        "video/mp4", ByteArrayInputStream(part), part.size.toLong(),
                    )
                }
                path == "/same" -> redirect("/t")
                path == "/other" -> redirect("${b.base}/t")
                path == "/away" -> redirect("http://example.com/t")
                path.startsWith("/hop") -> {
                    val n = path.removePrefix("/hop").toInt()
                    redirect(if (n > 0) "/hop${n - 1}" else "/t")
                }
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "")
            }
        }
    }

    @Before
    fun up() {
        a = Server().apply { start(NanoHTTPD.SOCKET_READ_TIMEOUT, true) }
        b = Server().apply { start(NanoHTTPD.SOCKET_READ_TIMEOUT, true) }
    }

    @After
    fun down() {
        a.stop()
        b.stop()
    }

    private fun readAll(url: String, position: Long = 0): ByteArray {
        val source = TrailerHttpSource(origin = "${a.base}/x", userAgent = "Flick/1", referer = "https://m.douban.com/movie/")
        try {
            source.open(DataSpec.Builder().setUri(Uri.parse(url)).setPosition(position).build())
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(128)
            while (true) {
                val n = source.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            source.close()
        }
    }

    @Test
    fun readsWithTheSourcesHeadersAndRanges() {
        assertTrue(body.contentEquals(readAll("${a.base}/t")))
        assertTrue(body.copyOfRange(600, 1000).contentEquals(readAll("${a.base}/t", position = 600)))
        assertEquals(listOf(null, "bytes=600-"), ranges)
        assertEquals("Flick/1", seen.first().second)
        assertEquals("https://m.douban.com/movie/", seen.first().third)
    }

    @Test
    fun followsARedirectOnTheSameOriginWithItsHeaders() {
        assertTrue(body.contentEquals(readAll("${a.base}/same")))
        assertEquals(listOf("/same", "/t").map { "${a.port}$it" }, seen.map { it.first })
        assertTrue(seen.all { it.third == "https://m.douban.com/movie/" })
    }

    @Test
    fun anotherOriginGetsNoneOfTheSourcesHeaders() {
        assertTrue(body.contentEquals(readAll("${a.base}/other")))
        val there = seen.single { it.first == "${b.port}/t" }
        assertNull(there.third)
        assertTrue(there.second != "Flick/1")
    }

    @Test
    fun aRedirectAwayFromTheAddressesAerialPlaysIsRefused() {
        try {
            readAll("${a.base}/away")
            fail("followed a redirect to plain HTTP elsewhere")
        } catch (_: IOException) {
        }
        assertTrue(seen.none { it.first.endsWith("example.com/t") })
    }

    @Test
    fun atMostThreeRedirects() {
        assertTrue(body.contentEquals(readAll("${a.base}/hop2")))
        try {
            readAll("${a.base}/hop3")
            fail("followed a fourth redirect")
        } catch (_: IOException) {
        }
    }

    @Test
    fun theRangeHeader() {
        assertNull(TrailerHttpSource.range(0, C.LENGTH_UNSET.toLong()))
        assertEquals("bytes=10-", TrailerHttpSource.range(10, C.LENGTH_UNSET.toLong()))
        assertEquals("bytes=10-19", TrailerHttpSource.range(10, 10))
    }
}
