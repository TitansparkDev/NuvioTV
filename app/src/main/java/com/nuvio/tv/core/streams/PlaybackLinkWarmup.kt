package com.nuvio.tv.core.streams

import android.content.Context
import android.net.Uri
import com.nuvio.tv.core.player.FrameRateUtils
import com.nuvio.tv.ui.screens.player.ParallelRangeDataSource
import com.nuvio.tv.ui.screens.player.PlayerMediaSourceFactory
import com.nuvio.tv.ui.screens.player.PlayerPlaybackNetworking
import com.nuvio.tv.ui.screens.player.PrefetchWindowStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

@Singleton
class PlaybackLinkWarmup @Inject constructor(@ApplicationContext private val context: Context) {
    /** Replaced by tests, whose server is on the loopback address warm-up otherwise skips. */
    internal var client: () -> OkHttpClient = { PlayerPlaybackNetworking.playbackHttpClient }
    internal var excludedMarkers: List<String> = EXCLUDED_URL_MARKERS

    /**
     * Reads the start of [url] (and the end of a large Matroska file) ahead of playback, and the
     * frame rate when [frameRateMatchingEnabled]. Everything is kept under the URL and a hash of
     * [headers], as the player will request it. True when the link was warmed.
     */
    suspend fun warm(
        url: String,
        headers: Map<String, String>,
        filename: String?,
        mimeType: String?,
        frameRateMatchingEnabled: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isWarmableUrl(url, excludedMarkers)) return@withContext false
        val playback = PlayerMediaSourceFactory.normalizePlaybackRequest(url, headers)
        val head = try {
            readRange(playback.url, playback.headers, "bytes=0-${HEAD_BYTES - 1}") { response ->
                val bytes = response.body?.bytes()
                val total = response.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L
                if (bytes == null || bytes.isEmpty() || total < 0) null
                else Head(response.request.url.toString(), total, bytes)
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            // A URL or header OkHttp refuses.
            null
        } ?: return@withContext false

        PlaybackWarmupStore.put(
            playback.url,
            playback.headers,
            PlaybackWarmupEntry(head.finalUrl, head.totalLength, System.currentTimeMillis())
        )
        val headerHash = PlaybackWarmupStore.headerFingerprint(playback.headers)
        val uri = Uri.parse(head.finalUrl)
        PrefetchWindowStore.putHead(window(uri, 0L, head.totalLength, head.bytes, headerHash))

        val isMkv = head.bytes.take(4).toByteArray().contentEquals(MATROSKA_MAGIC) ||
            mimeType?.contains("matroska", true) == true ||
            filename?.endsWith(".mkv", true) == true
        if (isMkv && head.totalLength > MIN_LENGTH_FOR_TAIL) {
            currentCoroutineContext().ensureActive()
            val start = (head.totalLength - PrefetchWindowStore.TAIL_WINDOW_BYTES).coerceAtLeast(0L)
            try {
                readRange(head.finalUrl, playback.headers, "bytes=$start-${head.totalLength - 1}") { response ->
                    response.body?.bytes()?.takeIf { it.isNotEmpty() }?.let { tail ->
                        PrefetchWindowStore.putTail(window(uri, start, head.totalLength, tail, headerHash))
                    }
                }
            } catch (_: IOException) {
                // The head and the link are warm; the player reads the end itself.
            }
        }

        if (frameRateMatchingEnabled) warmFrameRate(head.finalUrl, playback.headers, mimeType, filename)
        currentCoroutineContext().ensureActive()
        true
    }

    /** Fills the cache the player's frame-rate preflight reads before it prepares playback. */
    private suspend fun warmFrameRate(url: String, headers: Map<String, String>, mimeType: String?, filename: String?) {
        val job = currentCoroutineContext().job
        job.ensureActive()
        if (FrameRateUtils.getCachedFrameRate(url, headers, filename) != null) return
        val detection = FrameRateUtils.detectFrameRateWithOkHttpProbe(context, url, headers, mimeType, filename) {
            job.isCancelled
        }
        if (detection != null) FrameRateUtils.cacheFrameRate(url, headers, detection, filename)
    }

    /** [read] of a partial response, or null for any other response. */
    private suspend fun <T> readRange(
        url: String,
        headers: Map<String, String>,
        range: String,
        read: (Response) -> T?
    ): T? {
        val job: Job = currentCoroutineContext().job
        job.ensureActive()
        val request = Request.Builder().url(url)
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .header("Range", range)
            .build()
        val call = client().newCall(request)
        val cancel = job.invokeOnCompletion { if (job.isCancelled) call.cancel() }
        try {
            return call.execute().use { response -> if (response.code == 206) read(response) else null }
        } finally {
            cancel.dispose()
        }
    }

    private fun window(uri: Uri, start: Long, totalLength: Long, bytes: ByteArray, headerHash: String) =
        ParallelRangeDataSource.BootstrapCacheEntry(
            requestUri = uri,
            startPosition = start,
            resolvedUri = uri,
            totalFileLength = totalLength,
            bootstrapData = bytes,
            bootstrapSize = bytes.size,
            createdAtUptimeMs = android.os.SystemClock.uptimeMillis(),
            headerHash = headerHash
        )

    private class Head(val finalUrl: String, val totalLength: Long, val bytes: ByteArray)

    internal companion object {
        private const val HEAD_BYTES = 256 * 1024
        private const val MIN_LENGTH_FOR_TAIL = 16L * 1024 * 1024
        private val MATROSKA_MAGIC = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())

        /** Playlists, local engines and magnets are not warmed. */
        val EXCLUDED_URL_MARKERS = listOf(".m3u8", ".mpd", "127.0.0.1", "localhost", "magnet:")

        fun isWarmableUrl(url: String, excludedMarkers: List<String> = EXCLUDED_URL_MARKERS): Boolean {
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return false
            val lower = url.lowercase()
            return excludedMarkers.none(lower::contains)
        }
    }
}
