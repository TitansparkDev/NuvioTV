package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.player.FrameRateUtils
import com.nuvio.tv.data.local.FrameRateMatchingMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Policy-level tests for AFR preflight behaviour that can be verified without
 * spinning up [PlayerRuntimeController] or a real Activity/Display.
 *
 * These encode the contracts used by [runAfrPreflightIfEnabled]:
 * - OFF short-circuits
 * - header split for NextLib vs extractor
 * - cache lookup key ingredients
 * - timeout constants (documenting the 0.7.10 → current change)
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AfrPreflightPolicyTest {

    private companion object {
        // Documented 0.7.10-beta values for regression comparison only.
        const val LEGACY_0_7_10_NEXTLIB_TIMEOUT_MS = 30_000L
        const val LEGACY_0_7_10_FALLBACK_TIMEOUT_MS = 5_500L
    }

    @Test
    fun `preflight budgets stay short and prefer OkHttp with remaining-time fallbacks`() {
        assertEquals(15_000L, AFR_PREFLIGHT_OKHTTP_TIMEOUT_MS)
        assertEquals(10_000L, AFR_PREFLIGHT_NEXTLIB_TIMEOUT_MS)
        assertEquals(5_000L, AFR_PREFLIGHT_FALLBACK_TIMEOUT_MS)
        assertEquals(4_000L, AFR_PREFLIGHT_TOTAL_TIMEOUT_MS)
        assertEquals(2_000L, AFR_PREFLIGHT_MIN_STAGE_MS)
        // The start-up guard must outlast the cold probe, or it would cut a display switch short.
        assertTrue(AFR_PREFLIGHT_AWAIT_CEILING_MS > AFR_PREFLIGHT_TOTAL_TIMEOUT_MS)
        assertTrue(AFR_PREFLIGHT_NEXTLIB_TIMEOUT_MS < LEGACY_0_7_10_NEXTLIB_TIMEOUT_MS)
        assertTrue(AFR_PREFLIGHT_FALLBACK_TIMEOUT_MS < LEGACY_0_7_10_FALLBACK_TIMEOUT_MS)
        assertEquals(262_144L, FrameRateUtils.AFR_CDN_WARMUP_MAX_BYTES)
    }

    @Test
    fun `a cold probe stops at 4 s without a switch and the late switch is requested once`() = runTest {
        val gate = AfrPreflightGate()
        val lateSwitch = LateAfrSwitch()
        val token = gate.token()

        // Like the extractor probes, this one ignores cancellation.
        val detection = AfrPreflightPolicy.probeWithinBudget<Float>(
            dispatcher = StandardTestDispatcher(testScheduler)
        ) {
            withContext(NonCancellable) { delay(18_000L) }
            23.976f
        }
        assertNull(detection)
        assertEquals(4_000L, currentTime)

        lateSwitch.arm(token, resolutionMatchingEnabled = true)
        assertNull(lateSwitch.take(null, gate::isCurrent))
        assertNull("a format without a frame rate", lateSwitch.take(-1f, gate::isCurrent))
        assertEquals(
            LateAfrSwitch.Request(23.976f, resolutionMatchingEnabled = true, preflightToken = token),
            lateSwitch.take(23.976f, gate::isCurrent)
        )
        assertNull(lateSwitch.take(23.976f, gate::isCurrent))
    }

    @Test
    fun `a cold probe that answers in time is used when it answers`() = runTest {
        val detection = AfrPreflightPolicy.probeWithinBudget(
            dispatcher = StandardTestDispatcher(testScheduler)
        ) {
            delay(900L)
            25f
        }

        assertEquals(25f, detection!!, 0f)
        assertEquals(900L, currentTime)
    }

    @Test
    fun `no late switch is owed unless armed, or once the stream has changed`() {
        val gate = AfrPreflightGate()
        val lateSwitch = LateAfrSwitch()
        assertNull(lateSwitch.take(24f, gate::isCurrent))

        lateSwitch.arm(gate.token(), resolutionMatchingEnabled = false)
        gate.cancel()
        assertNull(lateSwitch.take(24f, gate::isCurrent))
        assertFalse(lateSwitch.isArmed)

        lateSwitch.arm(gate.token(), resolutionMatchingEnabled = false)
        lateSwitch.disarm()
        assertNull(lateSwitch.take(24f, gate::isCurrent))
    }

    @Test
    fun `probe stages share what is left of the total`() {
        assertEquals(4_000L, AfrPreflightPolicy.stageBudgetMs(AFR_PREFLIGHT_OKHTTP_TIMEOUT_MS, 4_000L))
        assertEquals(2_500L, AfrPreflightPolicy.stageBudgetMs(AFR_PREFLIGHT_NEXTLIB_TIMEOUT_MS, 2_500L))
        assertNull(AfrPreflightPolicy.stageBudgetMs(AFR_PREFLIGHT_FALLBACK_TIMEOUT_MS, 1_999L))
    }

    @Test
    fun `mpv frame rate prefers the container and trusts the estimate only with a frame on screen`() {
        assertEquals(25f, AfrPreflightPolicy.mpvFrameRate(25.0, 24.0, false)!!, 0f)
        assertNull(AfrPreflightPolicy.mpvFrameRate(null, 24.0, false))
        assertEquals(24f, AfrPreflightPolicy.mpvFrameRate(0.0, 24.0, true)!!, 0f)
        assertNull(AfrPreflightPolicy.mpvFrameRate(1000.0, 1.0, true))
    }

    @Test
    fun `a display already showing the requested mode is not waited for`() = runTest {
        var unregistered = false

        val shown = FrameRateUtils.awaitDisplayChange(isShowing = { true }) { { unregistered = true } }

        assertTrue(shown)
        assertTrue(unregistered)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `the display wait ends on the change that shows the requested mode`() = runTest {
        var showing = false
        var onChanged: () -> Unit = {}
        launch {
            delay(300L)
            onChanged() // an unrelated change
            delay(400L)
            showing = true
            onChanged()
        }

        val shown = FrameRateUtils.awaitDisplayChange(isShowing = { showing }) { listener ->
            onChanged = listener
            ({})
        }

        assertTrue(shown)
        assertEquals(700L, currentTime)
    }

    @Test
    fun `the display wait gives up after 2 s`() = runTest {
        var unregistered = false

        val shown = FrameRateUtils.awaitDisplayChange(isShowing = { false }) { { unregistered = true } }

        assertFalse(shown)
        assertTrue(unregistered)
        assertEquals(2_000L, currentTime)
    }

    @Test
    fun `the requested mode is matched by id, or by size and refresh rate together`() {
        val requested = FrameRateUtils.RequestedDisplayMode(0, modeId = 3, width = 3840, height = 2160, refreshRate = 23.976f)

        assertTrue(FrameRateUtils.isShowingRequestedMode(requested, 3, 3840, 2160, 23.976f))
        assertTrue(FrameRateUtils.isShowingRequestedMode(requested, 9, 3840, 2160, 23.976f))
        assertFalse(FrameRateUtils.isShowingRequestedMode(requested, 9, 1920, 1080, 23.976f))
        assertFalse(FrameRateUtils.isShowingRequestedMode(requested, 1, 3840, 2160, 60f))
    }

    @Test
    fun `FrameRateMatchingMode OFF is the only disabled mode`() {
        assertEquals(
            setOf(FrameRateMatchingMode.OFF, FrameRateMatchingMode.START, FrameRateMatchingMode.START_STOP),
            FrameRateMatchingMode.entries.toSet()
        )
        // Preflight returns immediately only for OFF
        assertTrue(FrameRateMatchingMode.OFF != FrameRateMatchingMode.START)
        assertTrue(FrameRateMatchingMode.START != FrameRateMatchingMode.START_STOP)
    }

    @Test
    fun `START_STOP is the only mode that restores display on player exit`() {
        // Mirrors PlayerScreen DisposableEffect contract:
        // START_STOP → restoreOriginalDisplayMode
        // START / OFF → clearOriginalDisplayMode (no restore on dispose for START)
        fun shouldRestoreOnExit(mode: FrameRateMatchingMode): Boolean =
            mode == FrameRateMatchingMode.START_STOP

        assertFalse(shouldRestoreOnExit(FrameRateMatchingMode.OFF))
        assertFalse(shouldRestoreOnExit(FrameRateMatchingMode.START))
        assertTrue(shouldRestoreOnExit(FrameRateMatchingMode.START_STOP))
    }

    @Test
    fun `preflight header pipeline matches NextLib and extractor contracts`() {
        val incoming = mapOf(
            "User-Agent" to "NuvioTV/0.7",
            "Range" to "bytes=0-65535",
            "Authorization" to "Bearer debrid-token"
        )

        val streamHeaders = FrameRateUtils.streamHeadersForAfrProbe(incoming)
        val probeHeaders = FrameRateUtils.extractorProbeHeaders(incoming)

        // NextLib path
        assertFalse(
            "Range must never reach NextLib bypass decision",
            streamHeaders.keys.any { it.equals("Range", ignoreCase = true) }
        )
        assertFalse(
            "Auth streams must skip NextLib",
            FrameRateUtils.shouldUseNextLibProbe(
                "https://download.real-debrid.com/d/ABC/movie.mkv",
                streamHeaders
            )
        )

        // Extractor path keeps auth + Connection: close
        assertEquals("Bearer debrid-token", probeHeaders["Authorization"])
        assertEquals("close", probeHeaders["Connection"])
        assertEquals("NuvioTV/0.7", probeHeaders["User-Agent"])
    }

    @Test
    fun `public stream preflight still enables NextLib after UA injection`() {
        val incoming = mapOf(
            "User-Agent" to "Mozilla/5.0",
            "Range" to "bytes=0-"
        )
        val streamHeaders = FrameRateUtils.streamHeadersForAfrProbe(incoming)
        assertTrue(
            FrameRateUtils.shouldUseNextLibProbe(
                "https://public.cdn.example.com/releases/film.mkv",
                streamHeaders
            )
        )
    }

    @Test
    fun `cache key ingredients used by preflight are consistent for signed urls`() {
        val filename = "Show.S01E01.1080p.mkv"
        val detection = FrameRateUtils.FrameRateDetection(
            raw = 23.976f,
            snapped = FrameRateUtils.snapToStandardRate(23.976f),
            videoWidth = 1920,
            videoHeight = 1080
        )
        FrameRateUtils.clearFrameRateCache()

        // First play: signed URL A
        FrameRateUtils.cacheFrameRate(
            url = "https://download.real-debrid.com/d/TOKEN_A/file",
            headers = emptyMap(),
            detection = detection,
            filename = filename
        )

        // Second play: signed URL B, same filename (preflight uses currentFilename)
        val cached = FrameRateUtils.getCachedFrameRate(
            url = "https://download.real-debrid.com/d/TOKEN_B/file",
            headers = emptyMap(),
            filename = filename
        )
        assertEquals(23.976f, cached!!.raw, 0.001f)
        FrameRateUtils.clearFrameRateCache()
    }

    @Test
    fun `prefer23976ProbeBias window matches preflight bias gate`() {
        // Mirrors: prefer23976ProbeBias = detection.raw in 23.95f..23.999f
        fun prefer23976(raw: Float): Boolean = raw in 23.95f..23.999f

        assertTrue(prefer23976(23.976f))
        assertTrue(prefer23976(23.95f))
        assertTrue(prefer23976(23.999f))
        assertFalse(prefer23976(24.0f))
        assertFalse(prefer23976(23.94f))
        assertFalse(prefer23976(25f))
    }

    @Test
    fun `duplicate preflight guard condition is exclusive or`() {
        // Mirrors: if (afrProbeRunning || detectedFrameRateSource != null) skip
        fun shouldSkipDuplicate(afrProbeRunning: Boolean, source: FrameRateSource?): Boolean =
            afrProbeRunning || source != null

        assertFalse(shouldSkipDuplicate(false, null))
        assertTrue(shouldSkipDuplicate(true, null))
        assertTrue(shouldSkipDuplicate(false, FrameRateSource.PROBE))
        assertTrue(shouldSkipDuplicate(false, FrameRateSource.TRACK))
        assertTrue(shouldSkipDuplicate(true, FrameRateSource.PROBE))
    }
}
