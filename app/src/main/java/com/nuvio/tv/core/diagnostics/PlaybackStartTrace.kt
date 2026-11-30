package com.nuvio.tv.core.diagnostics

import android.os.SystemClock
import android.util.Log

enum class StartEntry { DETAILS, CONTINUE_WATCHING, STREAM_PICKER, NEXT_EPISODE, OTHER }

enum class StartPhase {
    PLAY_PRESSED,
    SEARCH_STARTED,
    FIRST_SOURCE_ANSWERED,
    AUTOPLAY_DECIDED,
    RESOLVE_STARTED,
    RESOLVE_FINISHED,
    PLAYER_PREPARE,
    AFR_FINISHED,
    FIRST_FRAME,
    ERROR,
    RECOVERED
}

/** [deltaMs] is the time since the previous mark, or since `begin` for the first one. */
data class StartPhaseDelta(val phase: StartPhase, val deltaMs: Long, val detail: String? = null)

data class StartTraceSummary(
    val entry: StartEntry,
    val totalMs: Long,
    val phases: List<StartPhaseDelta>
) {
    fun toLogLine(): String = buildString {
        append("entry=").append(entry.name).append(" total=").append(totalMs).append("ms")
        phases.forEach { step ->
            append(' ').append(step.phase.name).append('+').append(step.deltaMs).append("ms")
            step.detail?.let { append('(').append(it).append(')') }
        }
    }
}

/**
 * Times one playback start at a time, from the press to the first frame or the error shown.
 * Kept in memory only: nothing is persisted or uploaded.
 */
object PlaybackStartTrace {
    private const val TAG = "NuvioStartTrace"
    private const val MAX_RECENT = 10
    private const val MAX_DETAIL_LENGTH = 48

    @Volatile
    var clock: () -> Long = { SystemClock.elapsedRealtime() }

    private class Attempt(val entry: StartEntry, val startedAtMs: Long) {
        var lastMarkAtMs = startedAtMs
        val phases = mutableListOf<StartPhaseDelta>()
    }

    private var active: Attempt? = null
    private val finished = ArrayDeque<StartTraceSummary>()

    /** Starts a new attempt, dropping any that never finished. */
    @Synchronized
    fun begin(entry: StartEntry) {
        active = Attempt(entry, clock())
    }

    /** [begin], unless an attempt is already being timed. */
    @Synchronized
    fun beginIfIdle(entry: StartEntry) {
        if (active == null) begin(entry)
    }

    /**
     * Records [phase] once per attempt; FIRST_FRAME and ERROR finish it. [detail] may hold only
     * source names and short reason words. Anything that looks like a link or a secret is dropped.
     */
    @Synchronized
    fun mark(phase: StartPhase, detail: String? = null) {
        val attempt = active ?: return
        if (attempt.phases.any { it.phase == phase }) return
        val now = clock()
        attempt.phases += StartPhaseDelta(phase, now - attempt.lastMarkAtMs, safeDetail(detail))
        attempt.lastMarkAtMs = now
        if (phase != StartPhase.FIRST_FRAME && phase != StartPhase.ERROR) return

        active = null
        val summary = StartTraceSummary(attempt.entry, now - attempt.startedAtMs, attempt.phases.toList())
        finished.addFirst(summary)
        while (finished.size > MAX_RECENT) finished.removeLast()
        Log.i(TAG, summary.toLogLine())
    }

    /** The last finished attempts, newest first. */
    @Synchronized
    fun recent(): List<StartTraceSummary> = finished.toList()

    @Synchronized
    internal fun reset() {
        active = null
        finished.clear()
    }

    private val unsafeDetail = Regex("""(?i)http|magnet:|www\.|[/\\?=\r\n]|[a-z0-9]{32,}""")

    private fun safeDetail(detail: String?): String? =
        detail?.trim()
            ?.takeIf { it.isNotEmpty() && !unsafeDetail.containsMatchIn(it) }
            ?.take(MAX_DETAIL_LENGTH)
}
