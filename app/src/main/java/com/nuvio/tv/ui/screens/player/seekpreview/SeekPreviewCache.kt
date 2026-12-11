package com.nuvio.tv.ui.screens.player.seekpreview

/** What the owner of a [SeekPreviewCache] does next. */
internal sealed interface SeekPreviewStep {
    /** Decode the frame of this bucket, then report it with `completed` or `failed`. */
    data class Request(val bucketMs: Long) : SeekPreviewStep

    /** Ask again after this long, or sooner if the scrub position changes. */
    data class Wait(val delayMs: Long) : SeekPreviewStep

    /** Nothing to do until the scrub position changes or the running request ends. */
    data object Idle : SeekPreviewStep
}

/**
 * The seek preview rules of one playback: which frame to decode and when, and the decoded frames.
 * At most one request runs at a time and none starts while the main player is buffering. A
 * failed request is retried after a short pause; only [MAX_FAILURES] failures in a row turn
 * previews off for the playback, since one slow open over a debrid link is common and says
 * little about the rest. Not thread safe.
 */
internal class SeekPreviewCache<F : Any>(private val nowMs: () -> Long) {

    private val frames = LinkedHashMap<Long, F>(16, 0.75f, true)

    private var wantedMs: Long? = null
    private var movedAtMs = 0L

    /** When the position first moved after the last request started. */
    private var waitingSinceMs: Long? = null
    private var inFlightMs: Long? = null
    private var inFlightSinceMs = 0L

    /** The last frame decoded for the current scrub; shown while the position runs ahead of it. */
    private var scrubFrameMs: Long? = null

    private var consecutiveFailures = 0
    private var retryNotBeforeMs = 0L

    var isDisabled = false
        private set

    val size: Int get() = frames.size

    fun scrubTo(bucketMs: Long) {
        if (isDisabled || wantedMs == bucketMs) return
        val now = nowMs()
        wantedMs = bucketMs
        movedAtMs = now
        if (waitingSinceMs == null) waitingSinceMs = now
    }

    fun endScrub() {
        wantedMs = null
        waitingSinceMs = null
        scrubFrameMs = null
    }

    fun nextStep(mainPlayerBuffering: Boolean): SeekPreviewStep {
        if (isDisabled || inFlightMs != null) return SeekPreviewStep.Idle
        val wanted = wantedMs ?: return SeekPreviewStep.Idle
        if (frames.containsKey(wanted)) {
            waitingSinceMs = null
            return SeekPreviewStep.Idle
        }
        val now = nowMs()
        // A held D-pad key never goes quiet, so the debounce also has a longest wait.
        val dueAtMs = minOf(movedAtMs + DEBOUNCE_MS, (waitingSinceMs ?: movedAtMs) + MAX_DEBOUNCE_MS)
        if (now < dueAtMs) return SeekPreviewStep.Wait(dueAtMs - now)
        if (mainPlayerBuffering) return SeekPreviewStep.Wait(BUFFERING_RECHECK_MS)
        if (now < retryNotBeforeMs) return SeekPreviewStep.Wait(retryNotBeforeMs - now)
        inFlightMs = wanted
        inFlightSinceMs = now
        waitingSinceMs = null
        return SeekPreviewStep.Request(wanted)
    }

    fun completed(bucketMs: Long, frame: F) {
        if (isDisabled || inFlightMs != bucketMs) return
        inFlightMs = null
        consecutiveFailures = 0
        frames[bucketMs] = frame
        while (frames.size > CAPACITY) frames.remove(frames.keys.first())
        if (wantedMs != null) scrubFrameMs = bucketMs
    }

    /** The decoder failed or a frame was overdue. Frames already decoded are kept. */
    fun failed() {
        if (isDisabled) return
        inFlightMs = null
        consecutiveFailures++
        if (consecutiveFailures >= MAX_FAILURES) {
            isDisabled = true
            clear()
        } else {
            retryNotBeforeMs = nowMs() + RETRY_BACKOFF_MS
        }
    }

    /** The running request was dropped because the decoder was released; not a failure. */
    fun abandon() {
        inFlightMs = null
    }

    /**
     * The frame to show at [positionMs]: the nearest one within [toleranceMs], else the last one
     * decoded for this scrub, else none.
     */
    fun frameFor(positionMs: Long, toleranceMs: Long): F? {
        val nearest = frames.keys.minByOrNull { kotlin.math.abs(it - positionMs) }
            ?.takeIf { kotlin.math.abs(it - positionMs) <= toleranceMs }
        val key = nearest ?: scrubFrameMs ?: return null
        return frames[key]
    }

    fun clear() {
        frames.clear()
        inFlightMs = null
        endScrub()
    }

    companion object {
        const val CAPACITY = 40
        const val DEBOUNCE_MS = 150L
        const val MAX_DEBOUNCE_MS = 500L
        const val FRAME_TIMEOUT_MS = 8_000L

        /** The first frame also opens the file (headers, MKV cues), which takes longer. */
        const val OPEN_TIMEOUT_MS = 20_000L
        const val MAX_FAILURES = 3
        const val RETRY_BACKOFF_MS = 2_000L
        const val BUFFERING_RECHECK_MS = 100L

        private const val MIN_BUCKET_MS = 1_000L
        private const val MAX_BUCKET_MS = 5_000L
        private const val BUCKETS_PER_TITLE = 1_000L
        private const val MIN_TOLERANCE_MS = 10_000L
        private const val TOLERANCES_PER_TITLE = 200L

        /** Nearby positions share a bucket, and so a frame. */
        fun bucketFor(positionMs: Long, durationMs: Long): Long {
            val width = (durationMs / BUCKETS_PER_TITLE).coerceIn(MIN_BUCKET_MS, MAX_BUCKET_MS)
            val position = positionMs.coerceIn(0L, durationMs.coerceAtLeast(0L))
            return ((position + width / 2) / width * width).coerceAtMost(durationMs.coerceAtLeast(0L))
        }

        /** How far from the scrub position a frame may be and still stand for it. */
        fun toleranceFor(durationMs: Long): Long =
            (durationMs / TOLERANCES_PER_TITLE).coerceAtLeast(MIN_TOLERANCE_MS)
    }
}
