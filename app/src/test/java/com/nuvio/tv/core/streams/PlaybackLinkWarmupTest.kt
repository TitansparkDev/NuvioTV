package com.nuvio.tv.core.streams

import android.net.Uri
import androidx.media3.datasource.DataSpec
import com.nuvio.tv.core.player.FrameRateUtils
import com.nuvio.tv.ui.screens.player.PrefetchWindowStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PlaybackLinkWarmupTest {
    private val server = MockWebServer()
    private val uris = ConcurrentHashMap<String, Uri>()
    private val detection = FrameRateUtils.FrameRateDetection(23.976f, 23.976f)
    private val warmup = PlaybackLinkWarmup(mockk()).apply {
        client = { OkHttpClient() }
        excludedMarkers = emptyList()
    }

    @Before fun setUp() {
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } answers {
            val url = firstArg<String>()
            uris.getOrPut(url) { mockk(relaxed = true) }
        }
        mockkObject(FrameRateUtils)
        every {
            FrameRateUtils.detectFrameRateWithOkHttpProbe(any(), any(), any(), any(), any(), any())
        } returns detection
    }

    @After fun reset() {
        PlaybackWarmupStore.clear()
        PlaybackWarmupStore.nowMs = System::currentTimeMillis
        PrefetchWindowStore.clearForTests()
        FrameRateUtils.clearFrameRateCache()
        unmockkObject(FrameRateUtils)
        unmockkStatic(Uri::class)
        server.shutdown()
    }

    @Test fun expiredEntryReturnsOriginalUrl() {
        var now = 1_000L
        PlaybackWarmupStore.nowMs = { now }
        PlaybackWarmupStore.put("https://source/video", emptyMap(), PlaybackWarmupEntry("https://cdn/video", 42, now))
        assertEquals("https://cdn/video", PlaybackWarmupStore.effectiveUrl("https://source/video", emptyMap()))
        now += 10 * 60 * 1000L
        assertEquals("https://source/video", PlaybackWarmupStore.effectiveUrl("https://source/video", emptyMap()))
    }

    @Test fun headersHaveIndependentEntries() {
        PlaybackWarmupStore.put("https://source/video", mapOf("Authorization" to "one"), PlaybackWarmupEntry("https://cdn/one", 42, System.currentTimeMillis()))
        assertEquals("https://cdn/one", PlaybackWarmupStore.effectiveUrl("https://source/video", mapOf("authorization" to "one")))
        assertEquals("https://source/video", PlaybackWarmupStore.effectiveUrl("https://source/video", mapOf("Authorization" to "two")))
    }

    @Test fun `a redirected Matroska file keeps its windows under the final URL and the headers`() = runBlocking {
        val total = 20L * 1024 * 1024
        serve(total, magic = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()))
        val link = server.url("/link").toString()
        val finalUrl = server.url("/file").toString()
        val headers = mapOf("Authorization" to "one")

        assertTrue(warmup.warm(link, headers, "movie.mkv", null, true))

        assertEquals(finalUrl, PlaybackWarmupStore.effectiveUrl(link, headers))
        val spec = DataSpec.Builder().setUri(Uri.parse(finalUrl)).build()
        val own = PlaybackWarmupStore.headerFingerprint(headers)
        val other = PlaybackWarmupStore.headerFingerprint(mapOf("Authorization" to "two"))
        assertNull(PrefetchWindowStore.consumeHead(spec, other))
        assertNull(PrefetchWindowStore.peekTail(Uri.parse(finalUrl), other, total - 1))
        assertNotNull(PrefetchWindowStore.peekTail(Uri.parse(finalUrl), own, total - 1))
        assertEquals(total, PrefetchWindowStore.consumeHead(spec, own)?.totalFileLength)
        assertEquals(detection, FrameRateUtils.getCachedFrameRate(finalUrl, headers, "movie.mkv"))
    }

    @Test fun `the frame rate is cached for other containers only when matching is on`() = runBlocking {
        serve(1_000_000L, magic = ByteArray(4))
        val url = server.url("/file").toString()

        assertTrue(warmup.warm(url, emptyMap(), "movie.mp4", null, false))
        verify(exactly = 0) {
            FrameRateUtils.detectFrameRateWithOkHttpProbe(any(), any(), any(), any(), any(), any())
        }

        assertTrue(warmup.warm(url, emptyMap(), "movie.mp4", null, true))
        assertEquals(detection, FrameRateUtils.getCachedFrameRate(url, emptyMap(), "movie.mp4"))
    }

    private fun serve(total: Long, magic: ByteArray) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/link") {
                    return MockResponse().setResponseCode(302).setHeader("Location", "/file")
                }
                val (from, to) = request.getHeader("Range")!!.removePrefix("bytes=").split("-").map(String::toLong)
                val end = minOf(to, total - 1)
                val body = ByteArray((end - from + 1).toInt())
                if (from == 0L) magic.copyInto(body)
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $from-$end/$total")
                    .setBody(Buffer().write(body))
            }
        }
        server.start()
    }
}
