package com.nuvio.tv.core.player

import com.nuvio.tv.data.local.AutoPlayWaitMode
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamDebridCacheState

/** Decides whether an answered autoplay candidate is safe to start before the search ends. */
object AutoPlayEarlyDecision {
    const val FAST_START_MS = 3_000L

    /** [traceWord] is what the playback start trace records for the decision. */
    enum class Reason(val traceWord: String) {
        /** No source autoplay waits for ranks ahead of the candidate's source. */
        SOURCE_ORDER("source_order"),

        /** Every source autoplay waits for is finished. */
        SOURCES_FINISHED("sources_done"),

        /** One chosen source answered with the candidate ("Wait for: any chosen add-on"). */
        ANY_SOURCE("any_source"),

        FAST_START("fast_start")
    }

    sealed interface Verdict {
        data object Wait : Verdict
        data class Play(val reason: Reason) : Verdict

        /** Every source autoplay waits for is finished and none of the answers can be played. */
        data object NoMatch : Verdict
    }

    /**
     * Whether an autoplay start waits for sources at all. Otherwise its timer runs it: TIMER mode
     * and MANUAL mode (which only follows a binge group). The longest wait never turns it off: an
     * instant (zero second) longest wait means no limit beyond [hardCapMs].
     */
    fun appliesTo(
        waitMode: AutoPlayWaitMode,
        autoPlayMode: StreamAutoPlayMode
    ): Boolean = waitMode.waitsForSources && autoPlayMode != StreamAutoPlayMode.MANUAL

    /** Whether a source wait with this longest wait runs until [hardCapMs] rather than a set time. */
    fun waitsWithoutLimit(timeoutSeconds: Int): Boolean =
        timeoutSeconds <= 0 || timeoutSeconds == PlayerSettings.STREAM_AUTOPLAY_TIMEOUT_UNLIMITED

    /** The longest a source wait runs. */
    fun capMs(timeoutSeconds: Int, hardCapMs: Long): Long =
        if (waitsWithoutLimit(timeoutSeconds)) hardCapMs else timeoutSeconds * 1_000L

    /** The chosen sources this search asked. With none chosen, or none of them asked, all of them. */
    fun waitedSources(requestedSources: List<String>, waitSources: Set<String>): Set<String> {
        val requested = requestedSources.toSet()
        return requested.intersect(waitSources).ifEmpty { requested }
    }

    /**
     * Whether the stream autoplay would pick, were every pending cache check in a waited source to
     * come back cached, is still being checked. Its source has answered, but its place in the
     * ranking is not settled until the check is.
     */
    fun awaitsCacheCheck(
        groups: List<AddonStreams>,
        waitedSources: Set<String>,
        selectCandidate: (List<AddonStreams>) -> Stream?
    ): Boolean {
        val assumedCached = mutableListOf<Stream>()
        val optimistic = groups.map { group ->
            if (group.addonName !in waitedSources) return@map group
            group.copy(
                streams = group.streams.map { stream ->
                    val status = stream.debridCacheStatus
                    if (status?.state != StreamDebridCacheState.CHECKING) {
                        stream
                    } else {
                        stream.copy(debridCacheStatus = status.copy(state = StreamDebridCacheState.CACHED))
                            .also { assumedCached += it }
                    }
                }
            )
        }
        if (assumedCached.isEmpty()) return false
        val pick = selectCandidate(optimistic) ?: return false
        return assumedCached.any { it === pick }
    }

    /** A candidate in one of these states never decides: its next answer may settle it. */
    fun hasUnconfirmedCache(stream: Stream): Boolean = when (stream.debridCacheStatus?.state) {
        StreamDebridCacheState.CHECKING,
        StreamDebridCacheState.UNKNOWN,
        StreamDebridCacheState.NOT_CACHED -> true
        StreamDebridCacheState.CACHED,
        null -> false
    }

    /**
     * The CHOSEN_SOURCES and ANY_CHOSEN_SOURCE rules. ANY_CHOSEN_SOURCE also plays as soon as
     * one chosen source has finished and the pick is its stream; a chosen source that answers
     * nothing playable leaves the wait to the others, and a stream still being cache-checked does
     * not hold it. The longest wait is not part of it: the caller's timer ends the wait.
     *
     * @param orderedSources every source the search asked, in the order autoplay ranks their streams.
     * Empty while the search has not launched them, which finishes nothing.
     * @param candidate what autoplay would pick from the streams answered so far.
     * @param awaitingCacheCheck see [awaitsCacheCheck]; only fast start goes ahead of such a check.
     */
    fun decide(
        orderedSources: List<String>,
        finishedSources: Set<String>,
        candidate: Stream?,
        elapsedMs: Long,
        fastStart: Boolean,
        waitSources: Set<String> = emptySet(),
        waitMode: AutoPlayWaitMode = AutoPlayWaitMode.CHOSEN_SOURCES,
        awaitingCacheCheck: Boolean = false
    ): Verdict {
        if (waitMode == AutoPlayWaitMode.TIMER) return Verdict.Wait
        val playable = candidate?.takeUnless(::hasUnconfirmedCache)
        if (playable != null && fastStart && elapsedMs >= FAST_START_MS) return Verdict.Play(Reason.FAST_START)
        val waited = waitedSources(orderedSources, waitSources)
        // "Any chosen add-on" takes the first confirmed answer; a better stream still being
        // cache-checked elsewhere does not hold it.
        if (waitMode == AutoPlayWaitMode.ANY_CHOSEN_SOURCE && playable != null &&
            playable.addonName in waited && playable.addonName in finishedSources
        ) {
            return Verdict.Play(Reason.ANY_SOURCE)
        }
        if (awaitingCacheCheck || (candidate != null && playable == null)) return Verdict.Wait

        val allWaitedFinished = waited.isNotEmpty() && waited.all { it in finishedSources }
        if (playable == null) return if (allWaitedFinished) Verdict.NoMatch else Verdict.Wait

        val index = orderedSources.indexOf(playable.addonName)
        return when {
            index >= 0 && orderedSources.take(index).all { it !in waited || it in finishedSources } ->
                Verdict.Play(Reason.SOURCE_ORDER)
            allWaitedFinished -> Verdict.Play(Reason.SOURCES_FINISHED)
            else -> Verdict.Wait
        }
    }
}
