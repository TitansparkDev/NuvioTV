package com.nuvio.tv.ui.screens.player.seekpreview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeekPreviewCacheTest {

    private var now = 1_000L
    private val cache = SeekPreviewCache<String>(nowMs = { now })

    private fun step(buffering: Boolean = false) = cache.nextStep(buffering)

    private fun requestAndComplete(bucketMs: Long) {
        cache.scrubTo(bucketMs)
        now += SeekPreviewCache.DEBOUNCE_MS
        assertEquals(SeekPreviewStep.Request(bucketMs), step())
        cache.completed(bucketMs, "frame $bucketMs")
    }

    @Test
    fun `a request waits until the position has rested for the debounce time`() {
        cache.scrubTo(10_000)
        assertEquals(SeekPreviewStep.Wait(150), step())
        now += 100
        cache.scrubTo(20_000)
        assertEquals(SeekPreviewStep.Wait(150), step())
        now += 149
        assertEquals(SeekPreviewStep.Wait(1), step())
        now += 1
        assertEquals(SeekPreviewStep.Request(20_000), step())
    }

    @Test
    fun `a position that never rests is still requested after the longest wait`() {
        var requested: SeekPreviewStep? = null
        var position = 0L
        val start = now
        while (requested == null && now - start < 2_000) {
            position += 10_000
            cache.scrubTo(position)
            requested = step().takeIf { it is SeekPreviewStep.Request }
            if (requested == null) now += 50
        }
        assertEquals(SeekPreviewStep.Request(position), requested)
        assertEquals(SeekPreviewCache.MAX_DEBOUNCE_MS, now - start)
    }

    @Test
    fun `only one request runs at a time and the latest position is next`() {
        cache.scrubTo(10_000)
        now += 150
        assertEquals(SeekPreviewStep.Request(10_000), step())

        cache.scrubTo(20_000)
        cache.scrubTo(30_000)
        now += 1_000
        assertEquals(SeekPreviewStep.Idle, step())

        cache.completed(10_000, "a")
        assertEquals(SeekPreviewStep.Request(30_000), step())
    }

    @Test
    fun `no request starts while the main player is buffering`() {
        cache.scrubTo(10_000)
        now += 150
        repeat(5) {
            assertEquals(SeekPreviewStep.Wait(SeekPreviewCache.BUFFERING_RECHECK_MS), step(buffering = true))
            now += SeekPreviewCache.BUFFERING_RECHECK_MS
        }
        assertEquals(SeekPreviewStep.Request(10_000), step(buffering = false))
    }

    @Test
    fun `nothing is requested unless the user is scrubbing`() {
        assertEquals(SeekPreviewStep.Idle, step())
        cache.scrubTo(10_000)
        cache.endScrub()
        now += 1_000
        assertEquals(SeekPreviewStep.Idle, step())
    }

    @Test
    fun `a cached frame is not requested again`() {
        requestAndComplete(10_000)
        cache.endScrub()
        cache.scrubTo(10_000)
        now += 1_000
        assertEquals(SeekPreviewStep.Idle, step())
        assertEquals("frame 10000", cache.frameFor(10_000, toleranceMs = 0))
    }

    @Test
    fun `the least recently used frame is dropped beyond forty`() {
        for (index in 1..40) requestAndComplete(index * 100_000L)
        assertEquals(40, cache.size)
        cache.endScrub()
        // Showing the oldest frame makes the second oldest the one to go.
        assertEquals("frame 100000", cache.frameFor(100_000, toleranceMs = 0))

        requestAndComplete(41 * 100_000L)
        cache.endScrub()

        assertEquals(40, cache.size)
        assertEquals("frame 100000", cache.frameFor(100_000, toleranceMs = 0))
        assertNull(cache.frameFor(200_000, toleranceMs = 0))
    }

    @Test
    fun `one decoder failure is retried after a pause and keeps earlier frames`() {
        requestAndComplete(10_000)
        cache.scrubTo(20_000)
        now += 150
        assertEquals(SeekPreviewStep.Request(20_000), step())

        cache.failed()

        assertFalse(cache.isDisabled)
        assertEquals(1, cache.size)
        assertEquals(SeekPreviewStep.Wait(SeekPreviewCache.RETRY_BACKOFF_MS), step())
        now += SeekPreviewCache.RETRY_BACKOFF_MS
        assertEquals(SeekPreviewStep.Request(20_000), step())
    }

    @Test
    fun `three failures in a row turn requests off for the playback`() {
        requestAndComplete(10_000)
        cache.scrubTo(20_000)
        repeat(SeekPreviewCache.MAX_FAILURES) {
            now += SeekPreviewCache.RETRY_BACKOFF_MS
            assertEquals(SeekPreviewStep.Request(20_000), step())
            cache.failed()
        }

        assertTrue(cache.isDisabled)
        assertEquals(0, cache.size)
        cache.endScrub()
        cache.scrubTo(30_000)
        now += 1_000
        assertEquals(SeekPreviewStep.Idle, step())
        assertNull(cache.frameFor(10_000, toleranceMs = 60_000))
    }

    @Test
    fun `a success resets the failure count`() {
        cache.scrubTo(10_000)
        repeat(SeekPreviewCache.MAX_FAILURES - 1) {
            now += SeekPreviewCache.RETRY_BACKOFF_MS
            assertEquals(SeekPreviewStep.Request(10_000), step())
            cache.failed()
        }
        now += SeekPreviewCache.RETRY_BACKOFF_MS
        assertEquals(SeekPreviewStep.Request(10_000), step())
        cache.completed(10_000, "frame")

        cache.scrubTo(20_000)
        now += SeekPreviewCache.RETRY_BACKOFF_MS
        assertEquals(SeekPreviewStep.Request(20_000), step())
        cache.failed()

        assertFalse(cache.isDisabled)
    }

    @Test
    fun `a slow frame is still kept`() {
        cache.scrubTo(10_000)
        now += 150
        step()
        now += 12_000
        cache.completed(10_000, "late")

        assertFalse(cache.isDisabled)
        assertEquals(1, cache.size)
    }

    @Test
    fun `a request dropped with the decoder is not a failure`() {
        cache.scrubTo(10_000)
        now += 150
        step()
        cache.abandon()

        assertFalse(cache.isDisabled)
        assertEquals(SeekPreviewStep.Request(10_000), step())
    }

    @Test
    fun `the frame shown is the nearest one, else the last decoded for this scrub, else none`() {
        requestAndComplete(10_000)
        requestAndComplete(20_000)
        assertEquals("frame 10000", cache.frameFor(11_000, toleranceMs = 10_000))
        assertEquals("frame 20000", cache.frameFor(500_000, toleranceMs = 10_000))

        cache.endScrub()
        cache.scrubTo(500_000)

        assertNull(cache.frameFor(500_000, toleranceMs = 10_000))
    }

    @Test
    fun `nearby positions share a bucket that stays inside the file`() {
        val twoHours = 7_200_000L
        assertEquals(
            SeekPreviewCache.bucketFor(60_100, twoHours),
            SeekPreviewCache.bucketFor(61_900, twoHours)
        )
        assertEquals(twoHours, SeekPreviewCache.bucketFor(twoHours + 5_000, twoHours))
        assertEquals(0L, SeekPreviewCache.bucketFor(-1, twoHours))
    }

    @Test
    fun `only http progressive files are eligible`() {
        fun eligible(
            url: String,
            mimeType: String? = null,
            isTorrent: Boolean = false,
            isLive: Boolean = false,
            hasClearKeys: Boolean = false
        ) = isSeekPreviewEligible(url, mimeType, isTorrent, isLive, hasClearKeys)

        assertTrue(eligible("https://host.example/video.mkv"))
        assertTrue(eligible("http://host.example/stream", mimeType = "video/mp4"))
        assertFalse(eligible("https://host.example/master.m3u8"))
        assertFalse(eligible("https://host.example/manifest.mpd"))
        assertFalse(eligible("https://host.example/play", mimeType = "application/x-mpegURL"))
        assertFalse(eligible("http://127.0.0.1:8090/stream.mkv"))
        assertFalse(eligible("http://localhost/stream.mkv"))
        assertFalse(eligible("file:///sdcard/video.mkv"))
        assertFalse(eligible("torrent://abc"))
        assertFalse(eligible("https://host.example/video.mkv", isTorrent = true))
        assertFalse(eligible("https://host.example/video.mkv", isLive = true))
        assertFalse(eligible("https://host.example/video.mp4", hasClearKeys = true))
    }
}
