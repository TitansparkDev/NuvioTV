package com.nuvio.tv.ui.screens.player.seekpreview

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "SeekPreview"
private const val IDLE_RELEASE_MS = 30_000L

/**
 * Runs the requests a [SeekPreviewCache] allows and holds what the seek bar shows. One cache
 * lives as long as one file is played; the grabber is also released whenever it sits idle, so it
 * does not keep a video decoder the main player may need. Main thread only.
 */
internal class SeekPreviewController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val isMainPlayerBuffering: () -> Boolean
) {
    private var target: SeekPreviewTarget? = null
    private var cache = newCache()
    private var source: SeekPreviewFrameSource? = null
    private var worker: Job? = null
    private var idleReleaseJob: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var positionMs = 0L
    private var durationMs = 0L

    /** Whether the seek bar shows a preview: the time, with the frame once one is ready. */
    var isShowing by mutableStateOf(false)
        private set

    var frame by mutableStateOf<ImageBitmap?>(null)
        private set

    fun scrubTo(newTarget: SeekPreviewTarget?, positionMs: Long, durationMs: Long) {
        if (newTarget != target) {
            close()
            target = newTarget
        }
        if (newTarget == null || durationMs <= 0L || cache.isDisabled) {
            endScrub()
            return
        }
        this.positionMs = positionMs
        this.durationMs = durationMs
        idleReleaseJob?.cancel()
        cache.scrubTo(SeekPreviewCache.bucketFor(positionMs, durationMs))
        isShowing = true
        showFrame()
        if (worker == null) worker = scope.launch { runRequests() }
        wake.trySend(Unit)
    }

    fun endScrub() {
        if (!isShowing) return
        isShowing = false
        frame = null
        cache.endScrub()
        idleReleaseJob?.cancel()
        idleReleaseJob = scope.launch {
            delay(IDLE_RELEASE_MS)
            releaseDecoder()
        }
    }

    /** Gives the video decoder back. The decoded frames stay. */
    fun releaseDecoder() {
        worker?.cancel()
        worker = null
        cache.abandon()
        releaseSource()
    }

    /** Releases the decoder and the frames of the current playback. */
    fun close() {
        idleReleaseJob?.cancel()
        releaseDecoder()
        cache.clear()
        cache = newCache()
        target = null
        isShowing = false
        frame = null
    }

    private suspend fun runRequests() {
        while (true) {
            when (val step = cache.nextStep(isMainPlayerBuffering())) {
                is SeekPreviewStep.Request -> decode(step.bucketMs)
                is SeekPreviewStep.Wait -> withTimeoutOrNull(step.delayMs) { wake.receive() }
                SeekPreviewStep.Idle -> wake.receive()
            }
        }
    }

    private suspend fun decode(bucketMs: Long) {
        val requestedFrom = target ?: return
        try {
            val opening = source == null
            val active = source ?: ExoSeekPreviewFrameSource(context, requestedFrom).also { source = it }
            val timeoutMs = if (opening) SeekPreviewCache.OPEN_TIMEOUT_MS else SeekPreviewCache.FRAME_TIMEOUT_MS
            val bitmap = withTimeoutOrNull(timeoutMs) { active.frameAt(bucketMs) }
            if (bitmap == null) {
                fail("no frame within $timeoutMs ms (${if (opening) "opening" else "seeking"})")
            } else {
                cache.completed(bucketMs, bitmap.asImageBitmap())
                showFrame()
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            // The message can carry the stream URL, so only the type is logged.
            fail(error.javaClass.simpleName)
        }
    }

    /**
     * One request went wrong. The grabber is thrown away either way - a stuck or broken one
     * would fail every later request too - and the cache decides whether to try again.
     */
    private fun fail(reason: String) {
        cache.failed()
        releaseSource()
        if (cache.isDisabled) {
            Log.w(TAG, "Seek previews are off for this playback: $reason")
            isShowing = false
            frame = null
        } else {
            Log.i(TAG, "Seek preview request failed, will retry: $reason")
        }
    }

    private fun releaseSource() {
        val active = source ?: return
        source = null
        runCatching { active.release() }
    }

    private fun showFrame() {
        if (isShowing) frame = cache.frameFor(positionMs, SeekPreviewCache.toleranceFor(durationMs))
    }

    private fun newCache() = SeekPreviewCache<ImageBitmap>(nowMs = SystemClock::elapsedRealtime)
}
