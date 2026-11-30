package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.core.debrid.DirectDebridIdentity
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.streams.PlaybackLinkWarmup
import com.nuvio.tv.core.streams.PlaybackPrefetchCoordinator
import com.nuvio.tv.core.streams.PrefetchSourceCatalog
import com.nuvio.tv.core.streams.PrefetchTarget
import com.nuvio.tv.data.local.BingeGroupCacheDataStore
import com.nuvio.tv.data.local.CachedStreamLink
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamLinkCacheDataStore
import com.nuvio.tv.domain.model.ContinueWatchingClickAction
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.repository.StreamRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The focus handling against the real coordinator, with the network and storage faked. */
@OptIn(ExperimentalCoroutinesApi::class)
class ContinueWatchingFocusPrefetchTest {

    @Test fun `a dwell on a card with a reusable link warms it once without searching`() = runTest {
        val fixture = Fixture(this)
        fixture.savedLinks["series|show:1:2"] = savedLink()

        fixture.prefetcher.onFocused(inProgress())
        settle(999)
        assertEquals(emptyList<String>(), fixture.warms)
        settle(60_000)

        assertEquals(listOf(SAVED_URL), fixture.warms)
        assertEquals(emptyList<String>(), fixture.searches)
    }

    @Test fun `a dwell on a card without a saved link searches once`() = runTest {
        val fixture = Fixture(this)

        fixture.prefetcher.onFocused(inProgress())
        settle(999)
        assertEquals(emptyList<String>(), fixture.searches)
        settle(60_000)

        assertEquals(listOf("show:1:2"), fixture.searches)
        assertEquals(emptyList<String>(), fixture.warms)
    }

    @Test fun `with the toggle off a card without a saved link is not searched`() = runTest {
        val fixture = Fixture(this, PlayerSettings(prefetchContinueWatching = false))

        fixture.prefetcher.onFocused(inProgress())
        settle(60_000)

        assertEquals(emptyList<String>(), fixture.searches)
    }

    @Test fun `a link Play would not replay is searched for instead`() = runTest {
        val debrid = savedLink().copy(
            directDebrid = DirectDebridIdentity("torbox", "abcdefabcdefabcdefabcdefabcdefabcdefabcd")
        )
        val expired = savedLink().copy(issuedAtMs = START_MS - 48 * 60 * 60 * 1_000L)
        for ((settings, link) in listOf(
            PlayerSettings() to debrid,
            PlayerSettings() to expired,
            PlayerSettings(streamReuseLastLinkEnabled = false) to savedLink()
        )) {
            val fixture = Fixture(this, settings)
            fixture.savedLinks["series|show:1:2"] = link

            fixture.prefetcher.onFocused(inProgress())
            settle(60_000)

            assertEquals(listOf("show:1:2"), fixture.searches)
            assertEquals(emptyList<String>(), fixture.warms)
        }
    }

    @Test fun `losing focus before the dwell does nothing`() = runTest {
        val fixture = Fixture(this)
        fixture.savedLinks["series|show:1:2"] = savedLink()

        fixture.prefetcher.onFocused(inProgress())
        settle(999)
        fixture.prefetcher.onFocused(null)
        settle(60_000)

        assertEquals(emptyList<String>(), fixture.warms)
        assertEquals(emptyList<String>(), fixture.searches)
    }

    @Test fun `moving to another card prepares only that card`() = runTest {
        val fixture = Fixture(this)
        fixture.savedLinks["series|show:1:2"] = savedLink()

        fixture.prefetcher.onFocused(inProgress())
        settle(999)
        fixture.prefetcher.onFocused(nextUp())
        settle(60_000)

        assertEquals(emptyList<String>(), fixture.warms)
        assertEquals(listOf("other:2:3"), fixture.searches)
    }

    @Test fun `a next up card targets its next episode`() = runTest {
        val fixture = Fixture(this)
        // A saved link for the episode already watched must not be taken for the next one.
        fixture.savedLinks["series|other:2:2"] = savedLink()

        fixture.prefetcher.onFocused(nextUp())
        settle(60_000)

        assertEquals(listOf("other:2:3"), fixture.searches)
        assertEquals(emptyList<String>(), fixture.warms)
    }

    @Test fun `a card that opens details is not prepared and cancels the one before it`() = runTest {
        val fixture = Fixture(this, clickAction = ContinueWatchingClickAction.DETAILS_FOR_UPCOMING)
        fixture.savedLinks["series|show:1:2"] = savedLink()

        fixture.prefetcher.onFocused(inProgress())
        settle(999)
        fixture.prefetcher.onFocused(nextUp(hasAired = false))
        settle(60_000)

        assertEquals(emptyList<String>(), fixture.warms)
        assertEquals(emptyList<String>(), fixture.searches)
    }

    @Test fun `losing focus leaves a target another screen asked for`() = runTest {
        val fixture = Fixture(this)

        fixture.prefetcher.onFocused(inProgress())
        settle(500)
        fixture.coordinator.request(
            PrefetchTarget(1, "movie", "film", "film", kind = PrefetchTarget.Kind.MOVIE_DETAILS)
        )
        fixture.prefetcher.onFocused(null)
        settle(60_000)

        assertEquals(listOf("film"), fixture.searches)
    }

    private fun TestScope.settle(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private class Fixture(
        scope: TestScope,
        settings: PlayerSettings = PlayerSettings(),
        clickAction: ContinueWatchingClickAction = ContinueWatchingClickAction.STREAM
    ) {
        val savedLinks = mutableMapOf<String, CachedStreamLink>()
        val warms = mutableListOf<String>()
        val searches = mutableListOf<String>()
        val coordinator: PlaybackPrefetchCoordinator
        val prefetcher: ContinueWatchingFocusPrefetcher

        init {
            val settingsStore = mockk<PlayerSettingsDataStore> {
                every { playerSettings } returns MutableStateFlow(settings)
            }
            val profiles = mockk<ProfileManager> { every { activeProfileId } returns MutableStateFlow(1) }
            val warmup = mockk<PlaybackLinkWarmup> {
                coEvery { warm(any(), any(), any(), any(), any()) } answers {
                    warms += firstArg<String>()
                    true
                }
            }
            val repository = mockk<StreamRepository> {
                coEvery { getCachedStreamsFromAllAddons(any(), any(), any(), any()) } returns null
                every {
                    getStreamsFromAllAddons(any(), any(), any(), any(), any(), any(), any(), any(), any())
                } answers {
                    searches += secondArg<String>()
                    flowOf(NetworkResult.Success(emptyList()))
                }
            }
            val bingeGroups = mockk<BingeGroupCacheDataStore>()
            coEvery { bingeGroups.get(any()) } returns null
            val catalog = mockk<PrefetchSourceCatalog>()
            coordinator = PlaybackPrefetchCoordinator(
                settingsStore, repository, profiles, warmup, mockk(), mockk(), catalog, bingeGroups,
                scope.backgroundScope, 1_000L
            ) { START_MS + scope.testScheduler.currentTime }
            val linkCache = mockk<StreamLinkCacheDataStore>()
            coEvery { linkCache.get(any()) } answers { savedLinks[firstArg<String>()] }
            prefetcher = ContinueWatchingFocusPrefetcher(
                scope = scope.backgroundScope,
                coordinator = coordinator,
                linkCache = linkCache,
                playerSettings = settingsStore,
                targetFor = { continueWatchingPrefetchTarget(1, it) },
                opensDetails = { clickAction.opensDetails(it) }
            ) { START_MS + scope.testScheduler.currentTime }
        }
    }

    private companion object {
        const val START_MS = 1_000_000_000L
        const val SAVED_URL = "https://addon.test/play"

        fun savedLink() = CachedStreamLink(
            url = SAVED_URL,
            streamName = "Saved",
            headers = emptyMap(),
            cachedAtMs = START_MS,
            issuedAtMs = START_MS
        )

        fun inProgress() = ContinueWatchingItem.InProgress(
            WatchProgress("show", "Series", "Show", null, null, null, "show:1:2", 1, 2, null, 1, 10, 0)
        )

        fun nextUp(hasAired: Boolean = true) = ContinueWatchingItem.NextUp(
            NextUpInfo(
                "other", "series", "Other", null, null, null, "other:2:3", 2, 3, "Next",
                thumbnail = null, hasAired = hasAired, lastWatched = 0, sortTimestamp = 0
            )
        )
    }
}
