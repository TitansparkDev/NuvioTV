package com.nuvio.tv.core.streams

import com.nuvio.tv.core.debrid.DirectDebridResolveResult
import com.nuvio.tv.core.debrid.DirectDebridResolver
import com.nuvio.tv.core.debrid.DirectDebridStreamPreparer
import com.nuvio.tv.core.debrid.TorboxDirectDebridResolver
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.BingeGroupCacheDataStore
import com.nuvio.tv.data.local.CachedStreamLink
import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.data.local.FrameRateMatchingMode
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.DebridSettings
import com.nuvio.tv.domain.model.ProxyHeaders
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import com.nuvio.tv.domain.model.StreamClientResolve
import com.nuvio.tv.domain.model.StreamDebridCacheState
import com.nuvio.tv.domain.model.StreamDebridCacheStatus
import com.nuvio.tv.domain.repository.StreamRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackPrefetchCoordinatorTest {

    @Test fun `one dwell searches once, resolves speculatively once and warms once`() = runTest {
        val debrid = debridStream()
        val fixture = Fixture(this, PlayerSettings(frameRateMatchingMode = FrameRateMatchingMode.START))
        fixture.searchReturns(debrid)

        fixture.coordinator.request(fixture.target(0))
        settle(999)
        assertEquals(0, fixture.searches)
        settle(2)

        assertEquals(1, fixture.searches)
        coVerify(exactly = 1) { fixture.resolver.resolve(debrid, null, null, false, true) }
        assertEquals(listOf(Warm(RESOLVED_URL, emptyMap(), "resolved.mkv", true)), fixture.warms)
    }

    @Test fun `a series target searches with Play's arguments and resolves its episode`() = runTest {
        val debrid = debridStream()
        val fixture = Fixture(
            this,
            PlayerSettings(
                streamAutoPlayPreferBingeGroupForNextEpisode = true,
                streamAutoPlayReuseBingeGroup = true
            )
        )
        coEvery { fixture.bingeGroups.get("show") } returns "group"
        fixture.searchReturns(debrid)

        fixture.coordinator.request(
            PrefetchTarget(1, "series", "show:2:3", "show", 2, 3, PrefetchTarget.Kind.EPISODE_DETAILS)
        )
        settle(1_001)

        verify(exactly = 1) {
            fixture.repository.getStreamsFromAllAddons("series", "show:2:3", 2, 3, false, "group", false, false, "show")
        }
        coVerify(exactly = 1) { fixture.resolver.resolve(debrid, 2, 3, false, true) }
    }

    @Test fun `top source toggle off searches without resolving or warming`() = runTest {
        val fixture = Fixture(this, PlayerSettings(prefetchPrepareTopSource = false))
        fixture.searchReturns(debridStream())

        fixture.coordinator.request(fixture.target(0))
        settle(70_000)

        assertEquals(1, fixture.searches)
        coVerify(exactly = 0) { fixture.resolver.resolve(any(), any(), any(), any(), any()) }
        assertEquals(emptyList<Warm>(), fixture.warms)
    }

    @Test fun `an exhausted warm-up budget neither resolves nor warms`() = runTest {
        val fixture = Fixture(this)
        // Results already held cost no search, so only the warm-up budget is spent.
        fixture.cachedSearch = groups(linkStream("https://example.test/movie.mkv"))
        repeat(30) { index ->
            fixture.coordinator.request(fixture.target(index))
            settle(1_001)
        }
        assertEquals(30, fixture.warms.size)

        fixture.cachedSearch = groups(debridStream())
        fixture.coordinator.request(fixture.target(30))
        settle(1_001)

        assertEquals(30, fixture.warms.size)
        coVerify(exactly = 0) { fixture.resolver.resolve(any(), any(), any(), any(), any()) }
        assertEquals(0, fixture.searches)

        settle(60 * 60 * 1_000L)
        fixture.coordinator.request(fixture.target(31))
        settle(1_001)
        assertEquals(31, fixture.warms.size)
    }

    @Test fun `a later Play joins the speculative resolve even after the target is replaced`() = runTest {
        val debrid = debridStream()
        val answer = CompletableDeferred<DirectDebridResolveResult>()
        val torbox = mockk<TorboxDirectDebridResolver>(relaxed = true)
        var backendResolves = 0
        coEvery { torbox.resolve(any(), any(), any(), any()) } coAnswers { backendResolves++; answer.await() }
        val debridSettings = mockk<DebridSettingsDataStore> {
            every { settings } returns flowOf(DebridSettings(enabled = true, torboxApiKey = "key"))
        }
        val resolver = DirectDebridResolver(debridSettings, torbox, mockk(), mockk(), mockk())
        resolver.scope = backgroundScope
        val fixture = Fixture(this, resolver = resolver)
        fixture.searchReturns(debrid)

        fixture.coordinator.request(fixture.target(0))
        settle(1_001)
        assertEquals(1, backendResolves)
        fixture.coordinator.cancelPending(fixture.target(0))
        val play = async { resolver.resolve(debrid, null, null) }
        runCurrent()
        answer.complete(DirectDebridResolveResult.Success(RESOLVED_URL, "resolved.mkv", 1L))

        assertEquals(RESOLVED_URL, (play.await() as DirectDebridResolveResult.Success).url)
        assertEquals(1, backendResolves)
        assertEquals(emptyList<Warm>(), fixture.warms)
    }

    @Test fun `the top source is chosen three seconds into a slow search`() = runTest {
        val fixture = Fixture(this)
        fixture.search = flow {
            emit(NetworkResult.Success(groups(linkStream("https://example.test/early.mkv"))))
            delay(30_000)
        }

        fixture.coordinator.request(fixture.target(0))
        settle(3_999)
        assertEquals(0, fixture.warms.size)
        settle(2)

        assertEquals(listOf("https://example.test/early.mkv"), fixture.warms.map { it.url })
    }

    @Test fun `with nothing to warm after three seconds it chooses again when the search ends`() = runTest {
        val fixture = Fixture(this)
        fixture.search = flow {
            delay(10_000)
            emit(NetworkResult.Success(groups(linkStream("https://example.test/late.mkv"))))
        }

        fixture.coordinator.request(fixture.target(0))
        settle(10_999)
        assertEquals(0, fixture.warms.size)
        settle(2)

        assertEquals(listOf("https://example.test/late.mkv"), fixture.warms.map { it.url })
    }

    @Test fun `manual mode warms the first file that can be warmed with the headers Play sends`() = runTest {
        val fixture = Fixture(this, PlayerSettings(streamAutoPlayMode = StreamAutoPlayMode.MANUAL))
        val headers = mapOf("Authorization" to "token")
        fixture.searchReturns(
            torrentStream(StreamDebridCacheState.CHECKING),
            linkStream("https://example.test/playlist.m3u8"),
            linkStream("magnet:?xt=urn:btih:0123456789012345678901234567890123456789"),
            linkStream("https://example.test/file.mkv", headers),
            debridStream()
        )

        fixture.coordinator.request(fixture.target(0))
        settle(1_001)

        assertEquals(listOf(Warm("https://example.test/file.mkv", headers, "file.mkv", false)), fixture.warms)
        coVerify(exactly = 0) { fixture.resolver.resolve(any(), any(), any(), any(), any()) }
    }

    @Test fun `autoplay's choice is not swapped for another when it cannot be warmed`() = runTest {
        val fixture = Fixture(this, PlayerSettings(streamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM))
        fixture.searchReturns(
            linkStream("https://example.test/playlist.m3u8"),
            linkStream("https://example.test/file.mkv")
        )

        fixture.coordinator.request(fixture.target(0))
        settle(1_001)

        assertEquals(emptyList<Warm>(), fixture.warms)
    }

    @Test fun `a reusable saved link is warmed from its add-on URL without searching`() = runTest {
        val fixture = Fixture(this)
        val link = savedLink(url = "https://addon.test/resolved", originalUrl = "https://addon.test/play")

        fixture.coordinator.warmCachedLink(fixture.target(0, PrefetchTarget.Kind.CONTINUE_WATCHING), link)
        settle(1_001)

        assertEquals(0, fixture.searches)
        assertEquals(listOf(Warm("https://addon.test/play", link.headers, "saved.mkv", false)), fixture.warms)
    }

    @Test fun `a saved link Play would not reopen is searched for instead`() = runTest {
        val expired = savedLink(url = "https://cdn.test/file", originalUrl = "https://addon.test/play")
            .copy(issuedAtMs = 0L)
        for ((settings, link) in listOf(
            PlayerSettings(streamReuseLastLinkEnabled = false) to savedLink("https://addon.test/play"),
            PlayerSettings() to expired
        )) {
            val fixture = Fixture(this, settings)
            fixture.searchReturns(linkStream("https://example.test/fresh.mkv"))

            fixture.coordinator.warmCachedLink(fixture.target(0, PrefetchTarget.Kind.CONTINUE_WATCHING), link)
            settle(1_001)

            assertEquals(1, fixture.searches)
            assertEquals(listOf("https://example.test/fresh.mkv"), fixture.warms.map { it.url })
        }
    }

    @Test fun `a profile change stops the pending warm-up`() = runTest {
        val fixture = Fixture(this)
        fixture.search = flow {
            delay(2_000)
            emit(NetworkResult.Success(groups(linkStream("https://example.test/file.mkv"))))
        }

        fixture.coordinator.request(fixture.target(0))
        settle(1_500)
        fixture.profileId.value = 2
        settle(60_000)

        assertEquals(emptyList<Warm>(), fixture.warms)
    }

    @Test fun `a failing warm-up leaves the coordinator working`() = runTest {
        val fixture = Fixture(this)
        fixture.cachedSearch = groups(linkStream("https://example.test/file.mkv"))
        fixture.warmFailure = IOException("offline")
        fixture.coordinator.request(fixture.target(0))
        settle(1_001)

        fixture.warmFailure = null
        fixture.coordinator.request(fixture.target(1))
        settle(1_001)

        assertEquals(1, fixture.warms.size)
    }

    private fun TestScope.settle(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private data class Warm(
        val url: String,
        val headers: Map<String, String>,
        val filename: String?,
        val frameRate: Boolean
    )

    private class Fixture(
        scope: TestScope,
        settings: PlayerSettings = PlayerSettings(),
        val resolver: DirectDebridResolver = fakeResolver()
    ) {
        val repository = mockk<StreamRepository>()
        val bingeGroups = mockk<BingeGroupCacheDataStore>()
        val profileId = MutableStateFlow(1)
        val warms = mutableListOf<Warm>()
        var warmFailure: Exception? = null
        var searches = 0
        var cachedSearch: List<AddonStreams>? = null
        var search: Flow<NetworkResult<List<AddonStreams>>> = flowOf(NetworkResult.Success(emptyList()))
        val coordinator: PlaybackPrefetchCoordinator

        init {
            val settingsStore = mockk<PlayerSettingsDataStore> {
                every { playerSettings } returns MutableStateFlow(settings)
            }
            val profiles = mockk<ProfileManager> { every { activeProfileId } returns profileId }
            val warmup = mockk<PlaybackLinkWarmup>()
            coEvery { warmup.warm(any(), any(), any(), any(), any()) } answers {
                warmFailure?.let { throw it }
                @Suppress("UNCHECKED_CAST")
                warms += Warm(firstArg(), secondArg<Map<String, String>>(), thirdArg(), arg(4))
                true
            }
            coEvery { bingeGroups.get(any()) } returns null
            val catalog = mockk<PrefetchSourceCatalog> {
                coEvery { ordering(any(), any()) } returns
                    PrefetchSourceOrdering(setOf(ADDON), listOf(ADDON), emptySet())
            }
            coEvery { repository.getCachedStreamsFromAllAddons(any(), any(), any(), any()) } answers { cachedSearch }
            every {
                repository.getStreamsFromAllAddons(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } answers {
                searches++
                search
            }
            coordinator = PlaybackPrefetchCoordinator(
                settingsStore, repository, profiles, warmup, resolver,
                DirectDebridStreamPreparer(mockk(), resolver), catalog, bingeGroups,
                scope.backgroundScope, 1_000L
            ) { START_MS + scope.testScheduler.currentTime }
        }

        fun searchReturns(vararg streams: Stream) {
            search = flowOf(NetworkResult.Success(groups(*streams)))
        }

        fun target(index: Int, kind: PrefetchTarget.Kind = PrefetchTarget.Kind.MOVIE_DETAILS) =
            PrefetchTarget(1, "movie", "video$index", "content$index", kind = kind)
    }

    private companion object {
        const val ADDON = "Addon"
        const val RESOLVED_URL = "https://cdn.test/resolved.mkv"
        const val START_MS = 1_000_000L

        fun fakeResolver(): DirectDebridResolver = mockk {
            coEvery { shouldResolveToPlayableStream(any()) } returns true
            coEvery { resolve(any(), any(), any(), any(), any()) } returns
                DirectDebridResolveResult.Success(RESOLVED_URL, "resolved.mkv", 1L)
        }

        fun groups(vararg streams: Stream) = listOf(AddonStreams(ADDON, null, streams.toList()))

        fun savedLink(url: String, originalUrl: String? = null) = CachedStreamLink(
            url = url,
            streamName = "Saved",
            headers = mapOf("Referer" to "https://addon.test"),
            cachedAtMs = START_MS,
            filename = "saved.mkv",
            issuedAtMs = START_MS,
            originalUrl = originalUrl
        )

        fun linkStream(url: String, headers: Map<String, String>? = null) = Stream(
            name = "Link",
            title = null,
            description = null,
            url = url,
            ytId = null,
            infoHash = null,
            fileIdx = null,
            externalUrl = null,
            behaviorHints = StreamBehaviorHints(
                notWebReady = null,
                bingeGroup = null,
                countryWhitelist = null,
                proxyHeaders = headers?.let { ProxyHeaders(request = it, response = null) },
                filename = "file.mkv"
            ),
            addonName = ADDON,
            addonLogo = null
        )

        fun torrentStream(state: StreamDebridCacheState) = linkStream("https://unused.test").copy(
            url = null,
            infoHash = "0123456789012345678901234567890123456789",
            debridCacheStatus = StreamDebridCacheStatus("torbox", "TorBox", state)
        )

        fun debridStream() = linkStream("https://unused.test").copy(
            url = null,
            behaviorHints = null,
            clientResolve = StreamClientResolve(
                type = "debrid",
                infoHash = "abcdefabcdefabcdefabcdefabcdefabcdefabcd",
                fileIdx = 0,
                magnetUri = null,
                sources = null,
                torrentName = null,
                filename = "movie.mkv",
                mediaType = "movie",
                mediaId = "tt1",
                mediaOnlyId = "tt1",
                title = "Movie",
                season = null,
                episode = null,
                service = "torbox",
                serviceIndex = 0,
                serviceExtension = null,
                isCached = true
            )
        )
    }
}
