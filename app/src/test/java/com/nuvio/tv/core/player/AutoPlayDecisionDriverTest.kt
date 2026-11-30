package com.nuvio.tv.core.player

import com.nuvio.tv.core.player.AutoPlayDecisionDriver.Outcome
import com.nuvio.tv.core.player.AutoPlayEarlyDecision.Reason
import com.nuvio.tv.data.local.AutoPlayWaitMode
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamAutoPlaySource
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamDebridCacheState
import com.nuvio.tv.domain.model.StreamDebridCacheStatus
import com.nuvio.tv.domain.repository.SOURCE_ANSWER_DEADLINE_MS
import com.nuvio.tv.domain.repository.StreamSearchProgress
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AutoPlayDecisionDriverTest {
    @Test fun waitedSourceAnsweringAMatchDecidesAsItAnswers() = runTest {
        val search = Search("one", "two")
        val one = stream("one")
        answerAt(search, 700, "one", one)

        assertEquals(Outcome.Decision(one, Reason.SOURCE_ORDER), await(search, waitSources = setOf("one")))
        assertEquals(700L, currentTime)
    }

    @Test fun matchFromALaterSourceDecidesWhenTheEarlierWaitedSourceFinishes() = runTest {
        val search = Search("one", "two")
        val two = stream("two")
        answerAt(search, 700, "two", two)
        answerAt(search, 2_000, "one")

        assertEquals(Outcome.Decision(two, Reason.SOURCE_ORDER), await(search))
        assertEquals(2_000L, currentTime)
    }

    @Test fun anyChosenSourcePlaysWhicheverChosenSourceAnswersFirst() = runTest {
        val search = Search("one", "two")
        val two = stream("two")
        answerAt(search, 700, "two", two)
        answerAt(search, 2_000, "one", stream("one"))

        assertEquals(
            Outcome.Decision(two, Reason.ANY_SOURCE),
            await(search, waitMode = AutoPlayWaitMode.ANY_CHOSEN_SOURCE, waitSources = setOf("one", "two"))
        )
        assertEquals(700L, currentTime)
    }

    @Test fun anyChosenSourceIsNotHeldByAStreamStillBeingChecked() = runTest {
        val search = Search("one", "two")
        val two = stream("two")
        answerAt(search, 500, "one", torrent("one", StreamDebridCacheState.CHECKING))
        answerAt(search, 700, "two", two)

        assertEquals(
            Outcome.Decision(two, Reason.ANY_SOURCE),
            await(search, waitMode = AutoPlayWaitMode.ANY_CHOSEN_SOURCE)
        )
        assertEquals(700L, currentTime)
    }

    @Test fun earlierSourceAnsweringAMatchWinsOverALaterAnswer() = runTest {
        val search = Search("one", "two")
        val one = stream("one")
        answerAt(search, 700, "two", stream("two"))
        answerAt(search, 2_000, "one", one)

        assertEquals(Outcome.Decision(one, Reason.SOURCE_ORDER), await(search))
        assertEquals(2_000L, currentTime)
    }

    @Test fun unwaitedSlowSourceNeverDelays() = runTest {
        val search = Search("slow", "two")
        val two = stream("two")
        answerAt(search, 700, "two", two)

        assertEquals(Outcome.Decision(two, Reason.SOURCE_ORDER), await(search, waitSources = setOf("two")))
        assertEquals(700L, currentTime)
    }

    @Test fun silentWaitedSourceStopsCountingAtItsDeadlineWhenTheCapIsLonger() = runTest {
        val search = Search("silent", "two")
        val two = stream("two")
        answerAt(search, 700, "two", two)
        finishAt(search, SOURCE_ANSWER_DEADLINE_MS, "silent")

        assertEquals(Outcome.Decision(two, Reason.SOURCE_ORDER), await(search, capMs = 15_000))
        assertEquals(12_000L, currentTime)
    }

    @Test fun silentWaitedSourceRunsIntoAShorterCap() = runTest {
        val search = Search("silent", "two")
        answerAt(search, 700, "two", stream("two"))
        finishAt(search, SOURCE_ANSWER_DEADLINE_MS, "silent")

        assertEquals(Outcome.TimedOut, await(search, capMs = 10_000))
        assertEquals(10_000L, currentTime)
    }

    @Test fun fastStartPlaysAMatchAtThreeSecondsWithoutAnyNewAnswer() = runTest {
        val search = Search("silent", "two")
        val two = stream("two")
        answerAt(search, 700, "two", two)

        assertEquals(Outcome.Decision(two, Reason.FAST_START), await(search, fastStart = true))
        assertEquals(3_000L, currentTime)
    }

    @Test fun fastStartPlaysAMatchThatArrivesAfterThreeSecondsAtOnce() = runTest {
        val search = Search("silent", "two")
        val two = stream("two")
        answerAt(search, 4_000, "two", two)

        assertEquals(Outcome.Decision(two, Reason.FAST_START), await(search, fastStart = true))
        assertEquals(4_000L, currentTime)
    }

    @Test fun everyWaitedSourceAnsweringNothingPlayableIsNoMatch() = runTest {
        val search = Search("one", "two", "slow")
        answerAt(search, 400, "one")
        answerAt(search, 900, "two")

        assertEquals(Outcome.NoMatch, await(search, waitSources = setOf("one", "two")))
        assertEquals(900L, currentTime)
    }

    @Test fun checkingCandidateWaitsForTheCachedResult() = runTest {
        val search = Search("one")
        val cached = stream("one", StreamDebridCacheState.CACHED)
        answerAt(search, 700, "one", stream("one", StreamDebridCacheState.CHECKING))
        resultAt(search, 1_500, "one", cached)

        assertEquals(Outcome.Decision(cached, Reason.SOURCE_ORDER), await(search))
        assertEquals(1_500L, currentTime)
    }

    @Test fun checkingTorrentKeepsItsRankOverALaterSource() = runTest {
        val search = Search("one", "two")
        val cached = torrent("one", StreamDebridCacheState.CACHED)
        answerAt(search, 500, "two", stream("two"))
        answerAt(search, 700, "one", torrent("one", StreamDebridCacheState.CHECKING))
        resultAt(search, 1_500, "one", cached)

        assertEquals(Outcome.Decision(cached, Reason.SOURCE_ORDER), await(search))
        assertEquals(1_500L, currentTime)
    }

    @Test fun torrentThatTurnsOutUncachedGivesWayToTheNextSource() = runTest {
        val search = Search("one", "two")
        val two = stream("two")
        answerAt(search, 500, "two", two)
        answerAt(search, 700, "one", torrent("one", StreamDebridCacheState.CHECKING))
        resultAt(search, 1_500, "one", torrent("one", StreamDebridCacheState.NOT_CACHED))

        assertEquals(Outcome.Decision(two, Reason.SOURCE_ORDER), await(search))
        assertEquals(1_500L, currentTime)
    }

    @Test fun checkingTorrentOfAnUnwaitedSourceNeverDelays() = runTest {
        val search = Search("one", "two")
        val two = stream("two")
        answerAt(search, 500, "one", torrent("one", StreamDebridCacheState.CHECKING))
        answerAt(search, 700, "two", two)

        assertEquals(Outcome.Decision(two, Reason.SOURCE_ORDER), await(search, waitSources = setOf("two")))
        assertEquals(700L, currentTime)
    }

    @Test fun finishedProgressNeverOvertakesTheStreamsItDescribes() = runTest {
        val search = Search("one")
        val one = stream("one")
        // As in the app: the streams reach the driver through their own collector, which
        // runs after the search has already marked their source finished.
        val delivered = MutableStateFlow<List<AddonStreams>?>(null)
        val published = MutableStateFlow<List<AddonStreams>?>(null)
        val forwarding = launch { published.collect { delivered.value = it } }
        launch {
            delay(700)
            published.value = listOf(AddonStreams("one", null, listOf(one)))
            search.finish("one")
        }

        val outcome = driver().await(delivered, search.progress, ::select)

        assertEquals(Outcome.Decision(one, Reason.SOURCE_ORDER), outcome)
        forwarding.cancel()
    }

    @Test fun searchWithoutProgressWaitsForTheCap() = runTest {
        val search = Search("one")
        answerAt(search, 700, "one", stream("one"))

        assertEquals(Outcome.TimedOut, await(search, progress = emptyFlow()))
        assertEquals(10_000L, currentTime)
    }

    @Test fun timerModeEndsAtTheTimer() = runTest {
        val search = Search("one")
        answerAt(search, 700, "one", stream("one"))

        assertEquals(
            Outcome.TimedOut,
            await(search, waitMode = AutoPlayWaitMode.TIMER, fastStart = true)
        )
        assertEquals(10_000L, currentTime)
    }

    @Test fun manualModeNeverDecides() = runTest {
        val search = Search("one")
        answerAt(search, 700, "one", stream("one"))

        val outcome = async { await(search, autoPlayMode = StreamAutoPlayMode.MANUAL, fastStart = true) }

        assertEquals(Outcome.TimedOut, outcome.await())
        assertEquals(10_000L, currentTime)
    }

    /** What the repository publishes: streams first, then the finished source. */
    private class Search(vararg sources: String) {
        val results = MutableStateFlow<List<AddonStreams>?>(null)
        val progress = MutableStateFlow(StreamSearchProgress(sources.toList(), emptySet(), 0L))

        fun publish(source: String, streams: List<Stream>) {
            if (streams.isEmpty()) return
            val others = results.value.orEmpty().filterNot { it.addonName == source }
            results.value = others + AddonStreams(source, null, streams)
        }

        fun finish(source: String) {
            progress.update { it.copy(finishedSources = it.finishedSources + source) }
        }
    }

    private fun TestScope.answerAt(search: Search, atMs: Long, source: String, vararg streams: Stream) {
        launch {
            delay(atMs)
            search.publish(source, streams.toList())
            search.finish(source)
        }
    }

    private fun TestScope.resultAt(search: Search, atMs: Long, source: String, vararg streams: Stream) {
        launch {
            delay(atMs)
            search.publish(source, streams.toList())
        }
    }

    private fun TestScope.finishAt(search: Search, atMs: Long, source: String) {
        launch {
            delay(atMs)
            search.finish(source)
        }
    }

    private fun TestScope.driver(
        waitMode: AutoPlayWaitMode = AutoPlayWaitMode.CHOSEN_SOURCES,
        autoPlayMode: StreamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM,
        waitSources: Set<String> = emptySet(),
        fastStart: Boolean = false,
        capMs: Long = 10_000
    ) = AutoPlayDecisionDriver(waitMode, autoPlayMode, waitSources, fastStart, capMs) { currentTime }

    private suspend fun TestScope.await(
        search: Search,
        waitMode: AutoPlayWaitMode = AutoPlayWaitMode.CHOSEN_SOURCES,
        autoPlayMode: StreamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM,
        waitSources: Set<String> = emptySet(),
        fastStart: Boolean = false,
        capMs: Long = 10_000,
        progress: Flow<StreamSearchProgress> = search.progress
    ): Outcome = driver(waitMode, autoPlayMode, waitSources, fastStart, capMs)
        .await(search.results, progress, ::select)

    /** The app's selector over the streams in the search's source order. */
    private fun select(groups: List<AddonStreams>): Stream? {
        val order = listOf("silent", "slow", "one", "two")
        return StreamAutoPlaySelector.selectAutoPlayStream(
            streams = StreamAutoPlaySelector.orderAddonStreams(groups, order).flatMap { it.streams },
            mode = StreamAutoPlayMode.FIRST_STREAM,
            regexPattern = "",
            source = StreamAutoPlaySource.ALL_SOURCES,
            installedAddonNames = order.toSet(),
            selectedAddons = emptySet(),
            selectedPlugins = emptySet()
        )
    }

    private fun stream(source: String, cache: StreamDebridCacheState? = null) = Stream(
        name = null, title = null, description = null, url = "https://example.test/$source", ytId = null,
        infoHash = null, fileIdx = null, externalUrl = null, behaviorHints = null,
        addonName = source, addonLogo = null,
        debridCacheStatus = cache?.let { StreamDebridCacheStatus("torbox", "TorBox", it) }
    )

    private fun torrent(source: String, cache: StreamDebridCacheState) =
        stream(source, cache).copy(url = null, infoHash = "abc123")
}
