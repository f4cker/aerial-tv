package app.orchard.tv.shelf

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * A trailer's bytes over HTTP, for its player (PosterTrailer). Not Media3's DefaultHttpDataSource,
 * whose HttpURLConnection follows redirects by itself (to any host of the same scheme, the source's
 * headers along): here every redirect is followed by hand, only to an address Aerial plays
 * ([TrailerRedirect], at most three), and the source's User-Agent and Referer go only to the
 * origin it gave ([origin]). So the plain-HTTP exceptions in network_security_config, for other
 * hosts, are never reached from a trailer.
 */
@UnstableApi
class TrailerHttpSource(
    private val origin: String,
    private val userAgent: String?,
    private val referer: String?,
) : BaseDataSource(true) {
    private var connection: HttpURLConnection? = null
    private var input: InputStream? = null
    private var uri: Uri? = null
    private var left = C.LENGTH_UNSET.toLong()
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        var url = ShelfTrailerAddress.accept(dataSpec.uri.toString()) ?: throw IOException("trailer: address refused")
        var hop = 0
        while (true) {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_MS
                readTimeout = READ_MS
                setRequestProperty("Accept-Encoding", "identity")
                range(dataSpec.position, dataSpec.length)?.let { setRequestProperty("Range", it) }
                if (TrailerRedirect.sameOrigin(url, origin)) {
                    userAgent?.let { setRequestProperty("User-Agent", it) }
                    referer?.let { setRequestProperty("Referer", it) }
                }
            }
            connection = c
            val code = c.responseCode
            if (code in 300..399) {
                val location = c.getHeaderField("Location")
                c.disconnect()
                connection = null
                url = TrailerRedirect.next(url, location, ++hop) ?: throw IOException("trailer: redirect $hop refused")
                continue
            }
            if (code != 200 && code != 206) {
                c.disconnect()
                connection = null
                throw IOException("trailer: HTTP $code")
            }
            val stream = c.inputStream
            input = stream
            uri = Uri.parse(url)
            val length = c.getHeaderField("Content-Length")?.toLongOrNull()
            // A server that ignored the range sends it all: skip to where it was asked.
            if (code == 200 && dataSpec.position > 0) {
                var skip = dataSpec.position
                while (skip > 0) {
                    val n = stream.skip(skip)
                    if (n <= 0) {
                        if (stream.read() < 0) throw IOException("trailer: shorter than asked")
                        skip--
                    } else skip -= n
                }
            }
            left = when {
                dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
                length == null -> C.LENGTH_UNSET.toLong()
                code == 200 -> (length - dataSpec.position).coerceAtLeast(0)
                else -> length
            }
            opened = true
            transferStarted(dataSpec)
            return left
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left == 0L) return C.RESULT_END_OF_INPUT
        val stream = input ?: throw IOException("trailer: not open")
        val want = if (left == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), left).toInt()
        val n = stream.read(buffer, offset, want)
        if (n < 0) return C.RESULT_END_OF_INPUT
        if (left != C.LENGTH_UNSET.toLong()) left -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        try {
            input?.close()
        } catch (_: IOException) {
        } finally {
            input = null
            connection?.disconnect()
            connection = null
            uri = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    class Factory(private val origin: String, private val userAgent: String?, private val referer: String?) : DataSource.Factory {
        override fun createDataSource(): DataSource = TrailerHttpSource(origin, userAgent, referer)
    }

    companion object {
        private const val CONNECT_MS = 5_000
        private const val READ_MS = 8_000

        /** The Range header for [position] and [length] (C.LENGTH_UNSET: to the end), or null for the whole. */
        fun range(position: Long, length: Long): String? = when {
            position == 0L && length == C.LENGTH_UNSET.toLong() -> null
            length == C.LENGTH_UNSET.toLong() -> "bytes=$position-"
            else -> "bytes=$position-${position + length - 1}"
        }
    }
}
