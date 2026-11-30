package com.nuvio.tv.core.player

import android.os.SystemClock
import com.nuvio.tv.data.local.AutoPlayWaitMode
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.repository.StreamSearchProgress
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/**
 * Applies [AutoPlayEarlyDecision] to one live search until it can say what autoplay does.
 *
 * Collect it, and the search it watches, on one single-threaded dispatcher.
 *
 * @param capMs the longest wait.
 * @param nowMs the clock fast start is measured on; the waits run on the caller's dispatcher.
 */
class AutoPlayDecisionDriver(
    private val waitMode: AutoPlayWaitMode,
    private val autoPlayMode: StreamAutoPlayMode,
    private val waitSources: Set<String>,
    private val fastStart: Boolean,
    private val capMs: Long,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    sealed interface Outcome {
        data class Decision(val stream: Stream, val reason: AutoPlayEarlyDecision.Reason) : Outcome
        data object NoMatch : Outcome

        /** The longest wait passed; the caller's timeout behaviour takes over. */
        data object TimedOut : Outcome
    }

    /**
     * @param results the streams answered so far, null until the search delivers any.
     * @param progress the same search's progress; it may start emitting late, or never.
     * @param selectCandidate what autoplay would pick from the given results.
     */
    suspend fun await(
        results: StateFlow<List<AddonStreams>?>,
        progress: Flow<StreamSearchProgress>,
        selectCandidate: (List<AddonStreams>) -> Stream?
    ): Outcome {
        val startedAtMs = nowMs()
        return withTimeoutOrNull(capMs) {
            if (waitMode == AutoPlayWaitMode.TIMER || autoPlayMode == StreamAutoPlayMode.MANUAL) {
                awaitCancellation()
            }
            var latestProgress: StreamSearchProgress? = null
            val fastStartPoint = flow {
                if (!fastStart) return@flow
                delay(AutoPlayEarlyDecision.FAST_START_MS)
                emit(Unit)
            }
            merge(
                results.map { },
                progress.onEach { latestProgress = it }.map { },
                fastStartPoint
            ).conflate().mapNotNull {
                // A search lists a source's streams before it marks the source finished, but the
                // two arrive separately. Take progress first and let pending results land, so a
                // finished source is never judged without its streams.
                val seen = latestProgress
                yield()
                evaluate(results.value.orEmpty(), seen, nowMs() - startedAtMs, selectCandidate)
            }.first()
        } ?: Outcome.TimedOut
    }

    private fun evaluate(
        groups: List<AddonStreams>,
        progress: StreamSearchProgress?,
        elapsedMs: Long,
        selectCandidate: (List<AddonStreams>) -> Stream?
    ): Outcome? {
        val requested = progress?.requestedSources.orEmpty()
        val candidate = when {
            groups.isEmpty() -> null
            // "Any chosen add-on" picks among confirmed streams, so a stream still being
            // cache-checked cannot stand in front of one that is ready.
            waitMode == AutoPlayWaitMode.ANY_CHOSEN_SOURCE ->
                selectCandidate(confirmedOnly(groups)) ?: selectCandidate(groups)
            else -> selectCandidate(groups)
        }
        val verdict = AutoPlayEarlyDecision.decide(
            orderedSources = requested,
            finishedSources = progress?.finishedSources.orEmpty(),
            candidate = candidate,
            elapsedMs = elapsedMs,
            fastStart = fastStart,
            waitSources = waitSources,
            waitMode = waitMode,
            awaitingCacheCheck = AutoPlayEarlyDecision.awaitsCacheCheck(
                groups,
                AutoPlayEarlyDecision.waitedSources(requested, waitSources),
                selectCandidate
            )
        )
        return when (verdict) {
            AutoPlayEarlyDecision.Verdict.Wait -> null
            AutoPlayEarlyDecision.Verdict.NoMatch -> Outcome.NoMatch
            is AutoPlayEarlyDecision.Verdict.Play -> candidate?.let { Outcome.Decision(it, verdict.reason) }
        }
    }

    private fun confirmedOnly(groups: List<AddonStreams>): List<AddonStreams> =
        groups.mapNotNull { group ->
            group.copy(streams = group.streams.filterNot(AutoPlayEarlyDecision::hasUnconfirmedCache))
                .takeIf { it.streams.isNotEmpty() }
        }
}
