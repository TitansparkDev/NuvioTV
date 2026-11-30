package com.nuvio.tv.ui.screens.player

import android.app.Activity
import android.os.SystemClock
import android.util.Log
import com.nuvio.tv.core.diagnostics.PlaybackStartTrace
import com.nuvio.tv.core.diagnostics.StartPhase
import com.nuvio.tv.core.player.FrameRateUtils
import com.nuvio.tv.core.streams.PlaybackWarmupStore
import com.nuvio.tv.data.local.FrameRateMatchingMode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

/**
 * AFR preflight probe budgets.
 *
 * A frame rate that is not cached is probed for at most [AFR_PREFLIGHT_TOTAL_TIMEOUT_MS]; playback
 * then starts without a switch, which follows from the rate the engine reports. The stage ceilings
 * share that total: NextLib/extractor only use whatever remains of it after OkHttp. Cold debrid/CDN
 * TTFB is handled by a tiny Range warmup inside the OkHttp probe.
 */
internal const val AFR_PREFLIGHT_OKHTTP_TIMEOUT_MS = 15_000L
internal const val AFR_PREFLIGHT_NEXTLIB_TIMEOUT_MS = 10_000L
internal const val AFR_PREFLIGHT_FALLBACK_TIMEOUT_MS = 5_000L
internal const val AFR_PREFLIGHT_TOTAL_TIMEOUT_MS = 4_000L
/** Minimum remaining time to attempt NextLib / extractor after OkHttp. */
internal const val AFR_PREFLIGHT_MIN_STAGE_MS = 2_000L
/**
 * How long start-up waits for the whole preflight. The cold probe is bounded on its own; this only
 * guards a display switch that never returns.
 */
internal const val AFR_PREFLIGHT_AWAIT_CEILING_MS = 18_000L

internal object AfrPreflightPolicy {
    private const val MIN_REPORTED_FRAME_RATE = 10f
    private const val MAX_REPORTED_FRAME_RATE = 120f

    /** The time a probe stage may take, or null when too little of the total is left to start it. */
    fun stageBudgetMs(ceilingMs: Long, remainingMs: Long): Long? =
        minOf(ceilingMs, remainingMs).takeIf { it >= AFR_PREFLIGHT_MIN_STAGE_MS }

    /**
     * Runs [probe] for at most [budgetMs]. It runs detached from the caller because the extractor
     * probes block and ignore cancellation: a child coroutine would still be waited for.
     */
    suspend fun <T> probeWithinBudget(
        budgetMs: Long = AFR_PREFLIGHT_TOTAL_TIMEOUT_MS,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        probe: suspend () -> T?
    ): T? {
        val running = CoroutineScope(SupervisorJob() + dispatcher).async { probe() }
        return try {
            withTimeoutOrNull(budgetMs) { running.await() }
        } finally {
            running.cancel()
        }
    }

    fun usableFrameRate(frameRate: Float?): Float? =
        frameRate?.takeIf { it in MIN_REPORTED_FRAME_RATE..MAX_REPORTED_FRAME_RATE }

    /**
     * mpv's `container-fps`, else its `estimated-vf-fps`. The estimate is measured from decoded
     * frames, so it only counts once a frame is on screen.
     */
    fun mpvFrameRate(containerFps: Double?, estimatedFps: Double?, hasRenderedFirstFrame: Boolean): Float? =
        usableFrameRate(containerFps?.toFloat())
            ?: usableFrameRate(estimatedFps?.toFloat()).takeIf { hasRenderedFirstFrame }
}

/** The display switch a missed cold probe still owes: requested once, from the engine's frame rate. */
internal class LateAfrSwitch {
    data class Request(val frameRate: Float, val resolutionMatchingEnabled: Boolean, val preflightToken: Long)

    private var armed: Pair<Long, Boolean>? = null

    val isArmed: Boolean get() = armed != null

    fun arm(preflightToken: Long, resolutionMatchingEnabled: Boolean) {
        armed = preflightToken to resolutionMatchingEnabled
    }

    fun disarm() {
        armed = null
    }

    /** The switch to make now, if one is owed to a stream that is still current. */
    fun take(frameRate: Float?, isCurrent: (Long) -> Boolean): Request? {
        val (token, resolutionMatchingEnabled) = armed ?: return null
        if (!isCurrent(token)) {
            armed = null
            return null
        }
        val usable = AfrPreflightPolicy.usableFrameRate(frameRate) ?: return null
        armed = null
        return Request(usable, resolutionMatchingEnabled, token)
    }
}

/** A stream switch or a player release: a preflight still running for the old stream stands down. */
internal fun PlayerRuntimeController.cancelAfrPreflight() {
    afrPreflightGate.cancel()
    lateAfrSwitch.disarm()
    lateAfrSwitchJob?.cancel()
    lateAfrSwitchJob = null
    _uiState.update { it.copy(afrProbeRunning = false) }
}

internal suspend fun PlayerRuntimeController.runAfrPreflightIfEnabled(
    url: String,
    headers: Map<String, String>,
    frameRateMatchingMode: FrameRateMatchingMode,
    resolutionMatchingEnabled: Boolean,
    mimeType: String? = null,
    preflightToken: Long = afrPreflightGate.token()
) {
    fun isStale() = !afrPreflightGate.isCurrent(preflightToken)
    if (isStale()) return
    mpvAwaitedDisplayMode = null

    if (frameRateMatchingMode == FrameRateMatchingMode.OFF) {
        lateAfrSwitch.disarm()
        _uiState.update {
            it.clearFrameRateDetection().copy(afrProbeRunning = false)
        }
        return
    }

    val activity = currentHostActivity()
    if (activity == null) {
        Log.w(PlayerRuntimeController.TAG, "AFR preflight skipped: host activity unavailable")
        return
    }

    if (_uiState.value.afrProbeRunning || _uiState.value.detectedFrameRateSource != null) {
        Log.d(PlayerRuntimeController.TAG, "AFR preflight: already running or completed, skipping duplicate execution")
        return
    }

    lateAfrSwitch.disarm()
    _uiState.update {
        it.clearFrameRateDetection().copy(afrProbeRunning = true)
    }

    // Original stream headers (without Range) – used for NextLib bypass decision.
    // If these contain auth/custom headers, NextLib is skipped (MediaInfoBuilder cannot forward them).
    val streamHeaders = FrameRateUtils.streamHeadersForAfrProbe(headers)
    // Extractor fallback headers – add Connection: close for proper connection teardown.
    val probeHeaders = FrameRateUtils.extractorProbeHeaders(headers)
    val effectiveMimeType = mimeType ?: currentStreamMimeType
    val filename = currentFilename
    val effectiveUrl = if (!PlayerMediaSourceFactory.isLoopbackUrl(url) && (url.startsWith("http://", true) || url.startsWith("https://", true))) PlaybackWarmupStore.effectiveUrl(url, headers) else url
    var traceDetail = "cache"

    try {
        val cached = FrameRateUtils.getCachedFrameRate(effectiveUrl, headers, filename)
        if (cached != null) {
            Log.d(PlayerRuntimeController.TAG, "AFR preflight: cache hit! Using cached FPS=${cached.snapped}")
            _uiState.update {
                it.copy(
                    detectedFrameRateRaw = cached.raw,
                    detectedFrameRate = cached.snapped,
                    detectedFrameRateSource = FrameRateSource.PROBE
                )
            }
            mpvAwaitedDisplayMode = switchDisplayToDetection(activity, cached, resolutionMatchingEnabled, ::isStale)
            return
        }

        traceDetail = "probe"
        val deadlineElapsedRealtime = SystemClock.elapsedRealtime() + AFR_PREFLIGHT_TOTAL_TIMEOUT_MS
        val detection = AfrPreflightPolicy.probeWithinBudget {
            probeFrameRate(
                url = effectiveUrl,
                streamHeaders = streamHeaders,
                probeHeaders = probeHeaders,
                mimeType = effectiveMimeType,
                filename = filename,
                remainingMs = { (deadlineElapsedRealtime - SystemClock.elapsedRealtime()).coerceAtLeast(0L) },
                isStale = ::isStale
            )
        }
        if (isStale()) return

        if (detection == null) {
            Log.w(
                PlayerRuntimeController.TAG,
                "AFR preflight: no frame rate within ${AFR_PREFLIGHT_TOTAL_TIMEOUT_MS}ms; " +
                    "starting playback, the switch follows the engine's frame rate"
            )
            traceDetail = "deferred"
            lateAfrSwitch.arm(preflightToken, resolutionMatchingEnabled)
            return
        }

        FrameRateUtils.cacheFrameRate(effectiveUrl, headers, detection, currentFilename)
        if (isStale()) return

        _uiState.update {
            it.copy(
                detectedFrameRateRaw = detection.raw,
                detectedFrameRate = detection.snapped,
                detectedFrameRateSource = FrameRateSource.PROBE
            )
        }

        mpvAwaitedDisplayMode = switchDisplayToDetection(activity, detection, resolutionMatchingEnabled, ::isStale)
    } finally {
        // A switch or release already cleared the flag and a newer preflight may own it now.
        if (!isStale()) {
            PlaybackStartTrace.mark(StartPhase.AFR_FINISHED, traceDetail)
            withContext(NonCancellable) {
                _uiState.update { it.copy(afrProbeRunning = false) }
            }
        }
    }
}

/** The cold probe: OkHttp first, then NextLib and the platform extractor with the time left. */
private suspend fun PlayerRuntimeController.probeFrameRate(
    url: String,
    streamHeaders: Map<String, String>,
    probeHeaders: Map<String, String>,
    mimeType: String?,
    filename: String?,
    remainingMs: () -> Long,
    isStale: () -> Boolean
): FrameRateUtils.FrameRateDetection? {
    val okHttpBudget = AfrPreflightPolicy.stageBudgetMs(AFR_PREFLIGHT_OKHTTP_TIMEOUT_MS, remainingMs())
    val okHttpDetection = okHttpBudget?.let { budget ->
        withTimeoutOrNull(budget) {
            withContext(Dispatchers.IO) {
                // Blocking OkHttp calls ignore coroutine cancellation; hand the probe a
                // signal tied to this job so timeout/cancel actually stops the downloads.
                val probeJob = coroutineContext[Job]
                FrameRateUtils.detectFrameRateWithOkHttpProbe(
                    context = context,
                    sourceUrl = url,
                    headers = streamHeaders,
                    mimeType = mimeType,
                    filename = filename,
                    isCancelled = { probeJob?.isActive != true || isStale() }
                )
            }
        }
    }
    if (isStale()) return null
    if (okHttpDetection != null) {
        Log.d(PlayerRuntimeController.TAG, "AFR preflight: OkHttp probe succeeded! FPS=${okHttpDetection.snapped}")
        return okHttpDetection
    }

    val nextLibDetection = AfrPreflightPolicy.stageBudgetMs(AFR_PREFLIGHT_NEXTLIB_TIMEOUT_MS, remainingMs())
        ?.let { budget ->
            withTimeoutOrNull(budget) {
                withContext(Dispatchers.IO) {
                    FrameRateUtils.detectFrameRateFromNextLib(
                        context = context,
                        sourceUrl = url,
                        headers = streamHeaders,
                        mimeType = mimeType,
                        filename = filename
                    )
                }
            }
        }
    if (nextLibDetection != null) return nextLibDetection
    if (isStale()) return null

    val fallbackBudget = AfrPreflightPolicy.stageBudgetMs(AFR_PREFLIGHT_FALLBACK_TIMEOUT_MS, remainingMs())
    if (fallbackBudget == null) {
        Log.w(
            PlayerRuntimeController.TAG,
            "AFR preflight: no time left for extractor fallback (remaining=${remainingMs()}ms)"
        )
        return null
    }
    Log.w(
        PlayerRuntimeController.TAG,
        "AFR preflight NextLib probe failed/timed out; trying extractor fallback (${fallbackBudget}ms)"
    )
    return withTimeoutOrNull(fallbackBudget) {
        withContext(Dispatchers.IO) {
            FrameRateUtils.detectFrameRateFromExtractor(
                context = context,
                sourceUrl = url,
                headers = probeHeaders
            )
        }
    }
}

/** Switches the display for [detection]; returns the mode asked for when that needed a switch. */
private suspend fun PlayerRuntimeController.switchDisplayToDetection(
    activity: Activity,
    detection: FrameRateUtils.FrameRateDetection,
    resolutionMatchingEnabled: Boolean,
    isStale: () -> Boolean
): FrameRateUtils.RequestedDisplayMode? {
    val prefer23976ProbeBias = detection.raw in 23.95f..23.999f
    val targetFrameRate = FrameRateUtils.refineFrameRateForDisplay(
        activity = activity,
        detectedFps = detection.snapped,
        prefer23976Near24 = prefer23976ProbeBias
    )

    if (isStale()) return null
    val result = FrameRateUtils.matchFrameRateAndWait(
        activity = activity,
        frameRate = targetFrameRate,
        videoWidth = detection.videoWidth,
        videoHeight = detection.videoHeight,
        resolutionMatchingEnabled = resolutionMatchingEnabled
    )
    if (isStale() || result == null) return null

    _uiState.update {
        it.copy(
            displayModeInfo = DisplayModeInfo(
                width = result.appliedMode.physicalWidth,
                height = result.appliedMode.physicalHeight,
                refreshRate = result.appliedMode.refreshRate
            ),
            showDisplayModeInfo = true
        )
    }
    return result.requestedMode
}

/** The engine's frame rate for the playing video: makes the switch a missed cold probe still owes. */
internal fun PlayerRuntimeController.onEngineVideoFrameRate(frameRate: Float?, videoWidth: Int?, videoHeight: Int?) {
    val request = lateAfrSwitch.take(frameRate, afrPreflightGate::isCurrent) ?: return
    if (_uiState.value.frameRateMatchingMode == FrameRateMatchingMode.OFF) return
    val activity = currentHostActivity() ?: return
    val detection = FrameRateUtils.FrameRateDetection(
        raw = request.frameRate,
        snapped = FrameRateUtils.snapToStandardRate(request.frameRate),
        videoWidth = videoWidth?.takeIf { it > 0 },
        videoHeight = videoHeight?.takeIf { it > 0 }
    )
    Log.d(PlayerRuntimeController.TAG, "AFR late switch from the engine's frame rate: FPS=${detection.snapped}")
    _uiState.update {
        it.copy(
            detectedFrameRateRaw = detection.raw,
            detectedFrameRate = detection.snapped,
            detectedFrameRateSource = FrameRateSource.TRACK
        )
    }
    lateAfrSwitchJob = scope.launch {
        switchDisplayToDetection(
            activity = activity,
            detection = detection,
            resolutionMatchingEnabled = request.resolutionMatchingEnabled,
            isStale = { !afrPreflightGate.isCurrent(request.preflightToken) }
        )
    }
}

internal fun PlayerRuntimeController.applyMpvLateAfrSwitch(view: NuvioMpvSurfaceView) {
    // mpv keeps reporting the previous file's properties until the requested one starts.
    if (!lateAfrSwitch.isArmed || !view.isPositionFromRequestedMedia()) return
    onEngineVideoFrameRate(
        frameRate = AfrPreflightPolicy.mpvFrameRate(
            containerFps = view.containerFrameRate(),
            estimatedFps = view.estimatedFrameRate(),
            hasRenderedFirstFrame = hasRenderedFirstFrame
        ),
        videoWidth = view.videoWidthPx(),
        videoHeight = view.videoHeightPx()
    )
}
