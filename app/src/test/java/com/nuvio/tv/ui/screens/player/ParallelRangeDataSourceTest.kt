package com.nuvio.tv.ui.screens.player

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.nuvio.tv.core.streams.PlaybackWarmupStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.random.Random

class ParallelRangeDataSourceTest {

    private val server = MockWebServer()
    private val file = Random(11).nextBytes(2 * 1024 * 1024)

    // Unlike the file's own start, so a read shows whether it came from the warmed window.
    private val warmedHead = ByteArray(256 * 1024) { (file[it].toInt() xor 0xFF).toByte() }
    private val playbackHeaders = mapOf("Authorization" to "one")

    @Before
    fun setUp() {
        mockkStatic(Uri::class, SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000L }
        every { SystemClock.uptimeMillis() } answers { System.nanoTime() / 1_000_000L }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val parts = request.getHeader("Range")!!.removePrefix("bytes=").split("-")
                val from = parts[0].toInt()
                val to = minOf(parts.getOrNull(1)?.toIntOrNull() ?: (file.size - 1), file.size - 1)
                return MockResponse().setResponseCode(206)
                    .setHeader("Accept-Ranges", "bytes")
                    .setHeader("Content-Range", "bytes $from-$to/${file.size}")
                    .setBody(Buffer().write(file, from, to - from + 1))
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        ParallelRangeDataSource.releaseRetainedSession()
        PrefetchWindowStore.clearForTests()
        server.shutdown()
        unmockkStatic(Uri::class, SystemClock::class)
    }

    @Test
    fun `a read through a warmed head continues to the end of the resource`() {
        val uri = fileUri()
        putWarmedHead(uri, playbackHeaders)

        // ExoPlayer adds this header to its own requests; the warm-up never sees it.
        val read = readAll(uri, playbackHeaders, mapOf("Icy-MetaData" to "1"))

        assertArrayEquals(warmedHead + file.copyOfRange(warmedHead.size, file.size), read)
    }

    @Test
    fun `a head warmed with other headers is not used`() {
        val uri = fileUri()
        putWarmedHead(uri, mapOf("Authorization" to "two"))

        assertArrayEquals(file, readAll(uri, playbackHeaders))
    }

    private fun fileUri(): Uri {
        val url = server.url("/file").toString()
        return mockk(relaxed = true) {
            every { this@mockk.toString() } returns url
            every { host } returns "127.0.0.1"
            every { path } returns "/file"
            every { getQueryParameter(any()) } returns null
        }
    }

    private fun putWarmedHead(uri: Uri, headers: Map<String, String>) {
        PrefetchWindowStore.putHead(
            ParallelRangeDataSource.BootstrapCacheEntry(
                requestUri = uri,
                startPosition = 0L,
                resolvedUri = uri,
                totalFileLength = file.size.toLong(),
                bootstrapData = warmedHead,
                bootstrapSize = warmedHead.size,
                createdAtUptimeMs = SystemClock.uptimeMillis(),
                headerHash = PlaybackWarmupStore.headerFingerprint(headers)
            )
        )
    }

    private fun readAll(
        uri: Uri,
        requestHeaders: Map<String, String>,
        dataSpecHeaders: Map<String, String> = emptyMap()
    ): ByteArray {
        val source = ParallelRangeDataSource(
            OkHttpDataSource.Factory(OkHttpClient()).apply { setDefaultRequestProperties(requestHeaders) },
            parallelConnections = 2,
            chunkSize = 512L * 1024L,
            requestHeaders = requestHeaders
        )
        val spec = DataSpec.Builder().setUri(uri).setHttpRequestHeaders(dataSpecHeaders).build()
        try {
            assertEquals(file.size.toLong(), source.open(spec))
            val read = ByteArrayOutputStream()
            val buffer = ByteArray(8_192)
            while (true) {
                val count = source.read(buffer, 0, buffer.size)
                if (count == C.RESULT_END_OF_INPUT) break
                read.write(buffer, 0, count)
            }
            return read.toByteArray()
        } finally {
            source.close()
        }
    }

    @Test
    fun `parseRetryAfterHeaderMs reads delta-seconds`() {
        assertEquals(30_000L, ParallelRangeRetryAfter.parseHeaderMs("30"))
        assertEquals(0L, ParallelRangeRetryAfter.parseHeaderMs("0"))
        assertEquals(1_000L, ParallelRangeRetryAfter.parseHeaderMs("1"))
    }

    @Test
    fun `parseRetryAfterHeaderMs reads RFC1123 HTTP-date`() {
        val now = 1_700_000_000_000L // fixed epoch for determinism
        val target = Instant.ofEpochMilli(now + 45_000L)
        val header = DateTimeFormatter.RFC_1123_DATE_TIME
            .withLocale(Locale.US)
            .withZone(ZoneOffset.UTC)
            .format(target)

        assertEquals(45_000L, ParallelRangeRetryAfter.parseHeaderMs(header, nowEpochMs = now))
    }

    @Test
    fun `parseRetryAfterHeaderMs returns null for missing or garbage`() {
        assertNull(ParallelRangeRetryAfter.parseHeaderMs(null))
        assertNull(ParallelRangeRetryAfter.parseHeaderMs(""))
        assertNull(ParallelRangeRetryAfter.parseHeaderMs("not-a-date"))
    }

    @Test
    fun `parseRetryAfterHeaderMs clamps past HTTP-date to zero`() {
        val now = 1_700_000_000_000L
        val past = Instant.ofEpochMilli(now - 60_000L)
        val header = DateTimeFormatter.RFC_1123_DATE_TIME
            .withLocale(Locale.US)
            .withZone(ZoneOffset.UTC)
            .format(past)

        assertEquals(0L, ParallelRangeRetryAfter.parseHeaderMs(header, nowEpochMs = now))
    }
}
