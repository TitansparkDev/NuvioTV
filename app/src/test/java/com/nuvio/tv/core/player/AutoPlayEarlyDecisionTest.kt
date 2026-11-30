package com.nuvio.tv.core.player

import com.nuvio.tv.core.player.AutoPlayEarlyDecision.Reason
import com.nuvio.tv.core.player.AutoPlayEarlyDecision.Verdict
import com.nuvio.tv.data.local.AutoPlayWaitMode
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamDebridCacheState
import com.nuvio.tv.domain.model.StreamDebridCacheStatus
import org.junit.Assert.*
import org.junit.Test

class AutoPlayEarlyDecisionTest {
    @Test fun firstAnswerDecidesAndLaterSourceWaitsForEarlierSource() {
        val first = stream("one")
        val second = stream("two")
        assertEquals(Verdict.Play(Reason.SOURCE_ORDER), decide(candidate = first))
        assertEquals(Verdict.Wait, decide(candidate = second))
        assertEquals(Verdict.Play(Reason.SOURCE_ORDER), decide(candidate = second, finished = setOf("one")))
    }

    @Test fun fastStartNeedsCandidateAndThreeSeconds() {
        assertEquals(Verdict.Wait, decide(candidate = stream("two"), elapsedMs = 2_999, fastStart = true))
        assertEquals(
            Verdict.Play(Reason.FAST_START),
            decide(candidate = stream("two"), elapsedMs = 3_000, fastStart = true)
        )
        assertEquals(Verdict.Wait, decide(candidate = null, elapsedMs = 3_000, fastStart = true))
        assertEquals(Verdict.Wait, decide(candidate = stream("two"), elapsedMs = 3_000, fastStart = false))
    }

    @Test fun onlyChosenSourcesAheadOfTheCandidateHoldItBack() {
        val sources = listOf("slow", "one", "two")
        assertEquals(
            Verdict.Play(Reason.SOURCE_ORDER),
            decide(sources, candidate = stream("two"), finished = setOf("one"), waitSources = setOf("one", "two"))
        )
        assertEquals(
            Verdict.Wait,
            decide(sources, candidate = stream("two"), waitSources = setOf("one", "two"))
        )
    }

    @Test fun finishedChosenSourcesPlayACandidateRankedBehindAnUnchosenOne() {
        assertEquals(
            Verdict.Play(Reason.SOURCE_ORDER),
            decide(candidate = stream("two"), finished = setOf("one"), waitSources = setOf("one"))
        )
        // A candidate whose source the search did not list has no rank to wait on.
        assertEquals(Verdict.Wait, decide(candidate = stream("embedded")))
        assertEquals(
            Verdict.Play(Reason.SOURCES_FINISHED),
            decide(candidate = stream("embedded"), finished = setOf("one", "two"))
        )
    }

    @Test fun noCandidateIsNoMatchOnlyOnceEveryChosenSourceIsFinished() {
        assertEquals(Verdict.Wait, decide(candidate = null, finished = setOf("one")))
        assertEquals(Verdict.NoMatch, decide(candidate = null, finished = setOf("one", "two")))
        assertEquals(Verdict.NoMatch, decide(candidate = null, finished = setOf("two"), waitSources = setOf("two")))
    }

    @Test fun searchThatHasNotLaunchedItsSourcesFinishesNothing() {
        assertEquals(Verdict.Wait, decide(emptyList(), candidate = null))
        assertEquals(Verdict.Wait, decide(emptyList(), candidate = stream("one")))
    }

    @Test fun chosenSourcesTheSearchDidNotAskFallBackToAll() {
        assertEquals(setOf("two"), AutoPlayEarlyDecision.waitedSources(listOf("one", "two"), setOf("two", "gone")))
        assertEquals(setOf("one", "two"), AutoPlayEarlyDecision.waitedSources(listOf("one", "two"), setOf("gone")))
        assertEquals(setOf("one", "two"), AutoPlayEarlyDecision.waitedSources(listOf("one", "two"), emptySet()))
    }

    @Test fun unconfirmedCacheCandidateNeverDecides() {
        listOf(
            StreamDebridCacheState.CHECKING,
            StreamDebridCacheState.UNKNOWN,
            StreamDebridCacheState.NOT_CACHED
        ).forEach { state ->
            assertEquals(
                state.name,
                Verdict.Wait,
                decide(
                    candidate = stream("one", state),
                    finished = setOf("one", "two"),
                    elapsedMs = 3_000,
                    fastStart = true
                )
            )
        }
        assertEquals(
            Verdict.Play(Reason.SOURCE_ORDER),
            decide(candidate = stream("one", StreamDebridCacheState.CACHED))
        )
    }

    @Test fun pendingCacheCheckHoldsEverythingButFastStart() {
        assertEquals(
            Verdict.Wait,
            decide(candidate = stream("two"), finished = setOf("one", "two"), awaitingCacheCheck = true)
        )
        assertEquals(
            Verdict.Wait,
            decide(candidate = null, finished = setOf("one", "two"), awaitingCacheCheck = true)
        )
        assertEquals(
            Verdict.Play(Reason.FAST_START),
            decide(candidate = stream("two"), elapsedMs = 3_000, fastStart = true, awaitingCacheCheck = true)
        )
    }

    @Test fun timerModeLeavesEveryDecisionToTheTimer() {
        assertEquals(
            Verdict.Wait,
            decide(
                candidate = stream("one"),
                finished = setOf("one", "two"),
                elapsedMs = 3_000,
                fastStart = true,
                waitMode = AutoPlayWaitMode.TIMER
            )
        )
    }

    @Test fun appliesToSourceWaitsWithAutoPlay() {
        fun applies(
            waitMode: AutoPlayWaitMode = AutoPlayWaitMode.CHOSEN_SOURCES,
            mode: StreamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM
        ) = AutoPlayEarlyDecision.appliesTo(waitMode, mode)

        assertTrue(applies())
        assertTrue(applies(waitMode = AutoPlayWaitMode.ANY_CHOSEN_SOURCE))
        assertTrue(applies(mode = StreamAutoPlayMode.REGEX_MATCH))
        assertFalse(applies(waitMode = AutoPlayWaitMode.TIMER))
        assertFalse(applies(mode = StreamAutoPlayMode.MANUAL))
    }

    @Test fun anInstantLongestWaitStillWaitsForSources() {
        assertEquals(60_000L, AutoPlayEarlyDecision.capMs(0, hardCapMs = 60_000L))
        assertEquals(60_000L, AutoPlayEarlyDecision.capMs(Int.MAX_VALUE, hardCapMs = 60_000L))
        assertEquals(4_000L, AutoPlayEarlyDecision.capMs(4, hardCapMs = 60_000L))
    }

    @Test fun anyChosenSourcePlaysTheFirstChosenAnswer() {
        assertEquals(
            Verdict.Play(AutoPlayEarlyDecision.Reason.ANY_SOURCE),
            decide(
                sources = listOf("one", "two"),
                candidate = stream("two"),
                finished = setOf("two"),
                waitSources = setOf("one", "two"),
                waitMode = AutoPlayWaitMode.ANY_CHOSEN_SOURCE,
                awaitingCacheCheck = true
            )
        )
    }

    @Test fun allChosenSourcesWaitsForTheOneRankedAhead() {
        assertEquals(
            Verdict.Wait,
            decide(
                sources = listOf("one", "two"),
                candidate = stream("two"),
                finished = setOf("two"),
                waitSources = setOf("one", "two")
            )
        )
    }

    @Test fun anyChosenSourceKeepsWaitingWhenTheAnswerIsNotChosen() {
        assertEquals(
            Verdict.Wait,
            decide(
                sources = listOf("one", "two", "three"),
                candidate = stream("three"),
                finished = setOf("three"),
                waitSources = setOf("one", "two"),
                waitMode = AutoPlayWaitMode.ANY_CHOSEN_SOURCE
            )
        )
    }

    private fun decide(
        sources: List<String> = listOf("one", "two"),
        candidate: Stream?,
        finished: Set<String> = emptySet(),
        elapsedMs: Long = 0,
        fastStart: Boolean = false,
        waitSources: Set<String> = emptySet(),
        waitMode: AutoPlayWaitMode = AutoPlayWaitMode.CHOSEN_SOURCES,
        awaitingCacheCheck: Boolean = false
    ) = AutoPlayEarlyDecision.decide(
        sources, finished, candidate, elapsedMs, fastStart, waitSources, waitMode, awaitingCacheCheck
    )

    private fun stream(source: String, cache: StreamDebridCacheState? = null) = Stream(
        name = null, title = null, description = null, url = "https://example.test/$source", ytId = null,
        infoHash = null, fileIdx = null, externalUrl = null, behaviorHints = null,
        addonName = source, addonLogo = null,
        debridCacheStatus = cache?.let { StreamDebridCacheStatus("torbox", "TorBox", it) }
    )
}
