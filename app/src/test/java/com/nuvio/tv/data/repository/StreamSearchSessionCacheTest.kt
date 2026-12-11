package com.nuvio.tv.data.repository

import com.nuvio.tv.core.debrid.LocalDebridAvailabilityService
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.core.plugin.PluginManager
import com.nuvio.tv.core.usenet.BuiltInUsenetService
import com.nuvio.tv.core.usenet.UsenetSourceConfiguration
import com.nuvio.tv.data.mediaserver.ServerStreamSource
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.data.remote.dto.StreamDto
import com.nuvio.tv.data.remote.dto.StreamResponseDto
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonResource
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.DebridSettings
import com.nuvio.tv.domain.model.LocalScraperResult
import com.nuvio.tv.domain.model.PluginRepository
import com.nuvio.tv.domain.model.RepositoryType
import com.nuvio.tv.domain.model.ScraperInfo
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.SOURCE_ANSWER_DEADLINE_MS
import com.nuvio.tv.domain.repository.StreamSearchProgress
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class StreamSearchSessionCacheTest {

    @Test
    fun `full search leaves an in-flight plugin continuation running`() = runTest {
        val cache = StreamSearchSessionCache()
        val pluginCancelled = AtomicBoolean(false)
        val pluginStarted = CompletableDeferred<Unit>()
        val releasePlugin = CompletableDeferred<Unit>()
        val key = StreamSearchRequestKey(
            profileId = 1,
            type = "series",
            videoId = "tt1",
            season = 1,
            episode = 5,
            sourceConfiguration = "config",
            searchMode = "continuePluginOnly"
        )

        val pluginJob = launch {
            cache.observe(key, forceRefresh = false) {
                flow {
                    emit(NetworkResult.Loading)
                    pluginStarted.complete(Unit)
                    try {
                        releasePlugin.await()
                        emit(NetworkResult.Success(emptyList()))
                    } catch (error: CancellationException) {
                        pluginCancelled.set(true)
                        throw error
                    }
                }
            }.collect { }
        }
        pluginStarted.await()

        cache.observe(key.copy(searchMode = ""), forceRefresh = false) {
            flow { emit(NetworkResult.Success(emptyList())) }
        }.first { it is NetworkResult.Success }

        withContext(Dispatchers.IO) { delay(200) }
        assertFalse(pluginCancelled.get())
        releasePlugin.complete(Unit)
        pluginJob.cancel()
    }

    @Test
    fun `a different plugin priority starts its own search`() = runTest {
        val cache = StreamSearchSessionCache()
        val producers = AtomicInteger(0)
        val key = mediaKey(searchMode = "preferredPluginOnly", priorityBingeGroup = "local-plugin-a")

        cache.observe(key, forceRefresh = false, producer = { countedResult(producers, "A") })
            .first { it is NetworkResult.Success }
        cache.observe(
            key.copy(priorityBingeGroup = "local-plugin-b"),
            forceRefresh = false,
            producer = { countedResult(producers, "B") }
        ).first { it is NetworkResult.Success }

        assertEquals(2, producers.get())
    }

    @Test
    fun `peek finds a plugin continuation stored under another search mode`() = runTest {
        val cache = StreamSearchSessionCache()
        val key = mediaKey(searchMode = "continuePluginOnly", priorityBingeGroup = "local-plugin-a")

        cache.observe(key, forceRefresh = false) {
            flow { emit(NetworkResult.Success(listOf(AddonStreams("Example", null, emptyList())))) }
        }.first { it is NetworkResult.Success }

        val peeked = cache.peek(mediaKey(searchMode = "", priorityBingeGroup = ""))
        assertEquals("Example", peeked?.single()?.addonName)
        assertNull(
            cache.peek(
                mediaKey(searchMode = "", priorityBingeGroup = "")
                    .copy(sourceConfiguration = "updated-config")
            )
        )
    }

    @Test
    fun `peek keeps the requested plugin when another priority is cached`() = runTest {
        val cache = StreamSearchSessionCache()
        cache.observe(mediaKey(searchMode = "continuePluginOnly", priorityBingeGroup = "local-plugin-a"), forceRefresh = false) {
            flow { emit(NetworkResult.Success(listOf(AddonStreams("A", null, emptyList())))) }
        }.first { it is NetworkResult.Success }
        cache.observe(mediaKey(searchMode = "continuePluginOnly", priorityBingeGroup = "local-plugin-b"), forceRefresh = false) {
            flow { emit(NetworkResult.Success(listOf(AddonStreams("B", null, emptyList())))) }
        }.first { it is NetworkResult.Success }

        assertNull(cache.peek(mediaKey(searchMode = "", priorityBingeGroup = "")))
        assertEquals(
            "A",
            cache.peek(mediaKey(searchMode = "", priorityBingeGroup = "local-plugin-a"))?.single()?.addonName
        )
    }

    @Test
    fun `requested sources follow the autoplay stream order, before and after answers`() = runTest {
        val search = searchHarness(
            addons = listOf(
                FakeAddon("Beta", answerAfterMs = 2_000),
                FakeAddon("Alpha", answerAfterMs = 1_000)
            ),
            servers = listOf(
                fakeServer("Slow server", answerAfterMs = 4_000),
                fakeServer("Fast server", answerAfterMs = 500),
                fakeServer("Preferred server", answerAfterMs = 3_000, preferred = true)
            )
        )
        assertNull(search.progress())

        val results = search.start(this)
        runCurrent()
        assertEquals(
            listOf("Preferred server", "Beta", "Alpha", "Slow server", "Fast server"),
            search.progress()!!.value.requestedSources
        )
        assertEquals(emptySet<String>(), search.progress()!!.value.finishedSources)

        advanceTimeBy(5_000)
        runCurrent()
        val finalGroups = (results.last() as NetworkResult.Success).data
        assertEquals(
            StreamAutoPlaySelector.orderAddonStreams(
                finalGroups, listOf("Beta", "Alpha", BuiltInUsenetService.GROUP_NAME), setOf("Preferred server")
            ).map { it.addonName },
            search.progress()!!.value.requestedSources
        )
    }

    @Test
    fun `answered, answered-empty and failed sources are finished as they end`() = runTest {
        val search = searchHarness(
            addons = listOf(
                FakeAddon("Answering", answerAfterMs = 1_000),
                FakeAddon("Empty", answerAfterMs = 2_000, streamCount = 0),
                FakeAddon("Broken", answerAfterMs = 3_000, fails = true),
                FakeAddon("Pending", answerAfterMs = 8_000)
            )
        )
        val results = search.start(this)

        advanceTimeBy(1_001)
        assertEquals(setOf("Answering"), search.progress()!!.value.finishedSources)
        // A source's streams are listed by the time it is reported finished.
        assertEquals(listOf("Answering"), (results.last() as NetworkResult.Success).data.map { it.addonName })
        advanceTimeBy(1_000)
        assertEquals(setOf("Answering", "Empty"), search.progress()!!.value.finishedSources)
        advanceTimeBy(1_000)
        assertEquals(setOf("Answering", "Empty", "Broken"), search.progress()!!.value.finishedSources)
        advanceTimeBy(5_000)
        assertEquals(setOf("Answering", "Empty", "Broken", "Pending"), search.progress()!!.value.finishedSources)
    }

    @Test
    fun `a silent source is finished at its deadline and its late answer is still listed`() = runTest {
        val search = searchHarness(
            addons = listOf(FakeAddon("Quick", answerAfterMs = 100), FakeAddon("Silent", answerAfterMs = 20_000)),
            servers = listOf(fakeServer("Silent server", answerAfterMs = 25_000))
        )
        val results = search.start(this)

        advanceTimeBy(SOURCE_ANSWER_DEADLINE_MS)
        assertEquals(setOf("Quick"), search.progress()!!.value.finishedSources)
        advanceTimeBy(1)
        assertEquals(setOf("Quick", "Silent", "Silent server"), search.progress()!!.value.finishedSources)
        assertEquals(listOf("Quick"), (results.last() as NetworkResult.Success).data.map { it.addonName })

        advanceTimeBy(13_000)
        runCurrent()
        assertEquals(
            listOf("Quick", "Silent", "Silent server"),
            (results.last() as NetworkResult.Success).data.map { it.addonName }
        )
    }

    @Test
    fun `the search ends with its last answer, not with the deadline timers`() = runTest {
        val search = searchHarness(addons = listOf(FakeAddon("Quick", answerAfterMs = 100)))
        val results = mutableListOf<NetworkResult<List<AddonStreams>>>()
        val collection = backgroundScope.launch { search.streams().toList(results) }

        advanceTimeBy(101)

        assertTrue(collection.isCompleted)
    }

    @Test
    fun `a replayed search exposes the same progress without asking again`() = runTest {
        val search = searchHarness(addons = listOf(FakeAddon("Quick", answerAfterMs = 100)))
        search.start(this)
        advanceTimeBy(101)
        val first = search.progress()!!
        advanceTimeBy(30_000)

        search.start(this)
        runCurrent()

        assertSame(first, search.progress())
        assertEquals(StreamSearchProgress(listOf("Quick"), setOf("Quick"), startedAtMs = 0), first.value)
        coVerify(exactly = 1) { search.api.getStreams(any()) }
        assertNull(search.repository.searchProgress("movie", "tt999", null, null))
    }

    @Test
    fun `each plugin is finished by its own result, even an empty one`() = runTest {
        val scrapers = listOf(fakeScraper("Found"), fakeScraper("Nothing"), fakeScraper("Hanging"))
        val search = searchHarness(
            scrapers = scrapers,
            pluginResults = flow {
                delay(1_000)
                emit(scrapers[0] to listOf(LocalScraperResult(title = "Hit", url = "https://stream.test/hit.m3u8")))
                delay(1_000)
                emit(scrapers[1] to emptyList())
                delay(3_000)
            }
        )
        search.start(this)
        runCurrent()
        assertEquals(listOf("Found", "Nothing", "Hanging"), search.progress()!!.value.requestedSources)

        advanceTimeBy(1_001)
        assertEquals(setOf("Found"), search.progress()!!.value.finishedSources)
        advanceTimeBy(1_000)
        assertEquals(setOf("Found", "Nothing"), search.progress()!!.value.finishedSources)
        // The plugin run ending finishes whatever it never reported.
        advanceTimeBy(3_000)
        assertEquals(setOf("Found", "Nothing", "Hanging"), search.progress()!!.value.finishedSources)
    }

    @Test
    fun `plugins grouped by repository finish when all of its plugins have`() = runTest {
        val scrapers = listOf(fakeScraper("First"), fakeScraper("Second"))
        val search = searchHarness(
            scrapers = scrapers,
            groupPluginsByRepository = true,
            pluginResults = flow {
                delay(1_000)
                emit(scrapers[0] to emptyList())
                delay(1_000)
                emit(scrapers[1] to emptyList())
                delay(1_000)
            }
        )
        search.start(this)

        advanceTimeBy(1_001)
        assertEquals(listOf("Repository"), search.progress()!!.value.requestedSources)
        assertEquals(emptySet<String>(), search.progress()!!.value.finishedSources)
        advanceTimeBy(1_000)
        assertEquals(setOf("Repository"), search.progress()!!.value.finishedSources)
    }

    private class FakeAddon(
        val name: String,
        val answerAfterMs: Long,
        val streamCount: Int = 1,
        val fails: Boolean = false
    )

    private fun fakeServer(name: String, answerAfterMs: Long, preferred: Boolean = false) =
        ServerStreamSource(name, preferred) {
            delay(answerAfterMs)
            listOf(
                Stream(
                    name = name, title = name, description = null, url = "https://server.test/video",
                    ytId = null, infoHash = null, fileIdx = null, externalUrl = null, behaviorHints = null,
                    addonName = name, addonLogo = null
                )
            )
        }

    private fun fakeScraper(name: String) = ScraperInfo(
        id = name.lowercase(), name = name, description = "", version = "1", filename = "$name.js",
        supportedTypes = listOf("movie"), enabled = true, manifestEnabled = true, logo = null,
        contentLanguage = emptyList(), repositoryId = "repo", formats = null, type = RepositoryType.NUVIO_JS
    )

    private class SearchHarness(
        val repository: StreamRepositoryImpl,
        val api: AddonApi,
        private val backgroundScope: CoroutineScope
    ) {
        fun streams() = repository.getStreamsFromAllAddons("movie", "tt1", null, null)

        fun progress() = repository.searchProgress("movie", "tt1", null, null)

        fun start(test: TestScope): List<NetworkResult<List<AddonStreams>>> {
            val results = mutableListOf<NetworkResult<List<AddonStreams>>>()
            backgroundScope.launch { streams().toList(results) }
            test.runCurrent()
            return results
        }
    }

    /** The real repository on virtual time, with the network and device services faked. */
    private fun TestScope.searchHarness(
        addons: List<FakeAddon> = emptyList(),
        servers: List<ServerStreamSource> = emptyList(),
        scrapers: List<ScraperInfo> = emptyList(),
        groupPluginsByRepository: Boolean = false,
        pluginResults: Flow<Pair<ScraperInfo, List<LocalScraperResult>>> = emptyFlow()
    ): SearchHarness {
        val api = mockk<AddonApi>()
        addons.forEach { addon ->
            coEvery { api.getStreams("https://${addon.name.lowercase()}.test/stream/movie/tt1.json") } coAnswers {
                delay(addon.answerAfterMs)
                if (addon.fails) throw IllegalStateException("offline")
                Response.success(
                    StreamResponseDto(
                        streams = List(addon.streamCount) {
                            StreamDto(name = addon.name, url = "https://stream.test/${addon.name}")
                        }
                    )
                )
            }
        }
        coEvery { api.getMeta(any()) } returns Response.success(mockk(relaxed = true))
        val addonRepository = mockk<AddonRepository> {
            every { getInstalledAddons() } returns flowOf(
                addons.map { addon ->
                    Addon(
                        id = addon.name, name = addon.name, version = "1", description = null, logo = null,
                        baseUrl = "https://${addon.name.lowercase()}.test", catalogs = emptyList(),
                        types = emptyList(),
                        resources = listOf(AddonResource("stream", listOf("movie"), listOf("tt")))
                    )
                }
            )
        }
        val pluginManager = mockk<PluginManager>(relaxed = true) {
            every { pluginsEnabled } returns flowOf(scrapers.isNotEmpty())
            every { enabledScrapers } returns flowOf(scrapers)
            every { this@mockk.groupStreamsByRepository } returns flowOf(groupPluginsByRepository)
            every { repositories } returns flowOf(
                listOf(PluginRepository(id = "repo", name = "Repository", url = "https://repo.test"))
            )
            every { executeScrapersStreaming(any(), any(), any(), any(), any(), any()) } returns pluginResults
        }
        val availability = mockk<LocalDebridAvailabilityService> {
            coEvery { markChecking(any()) } coAnswers { firstArg<List<AddonStreams>>() }
            coEvery { annotateCachedAvailability(any()) } coAnswers { firstArg<List<AddonStreams>>() }
        }
        val repository = StreamRepositoryImpl(
            context = mockk(relaxed = true),
            api = api,
            addonRepository = addonRepository,
            pluginManager = pluginManager,
            profileManager = mockk(relaxed = true) { every { activeProfileId } returns MutableStateFlow(1) },
            debridSettingsDataStore = mockk { every { settings } returns flowOf(DebridSettings()) },
            tmdbService = mockk(relaxed = true) { coEvery { ensureTmdbId(any(), any()) } returns "123" },
            debridStreamPresentation = mockk {
                every { apply(any(), any<DebridSettings>(), any(), any()) } answers {
                    firstArg<List<AddonStreams>>()
                }
            },
            localDebridAvailabilityService = availability,
            addonSpeedLog = mockk(relaxed = true),
            usenetSourceSettings = mockk { every { read(any()) } returns UsenetSourceConfiguration() },
            builtInUsenetService = mockk(),
            serverStreams = mockk {
                every { isNativeRequest(any()) } returns false
                every { revision } returns 0
                every { sources(any(), any(), any(), any(), any(), any()) } returns servers
            }
        )
        repository.keystoreDispatcher = StandardTestDispatcher(testScheduler)
        repository.streamSearchSessions =
            StreamSearchSessionCache(scope = backgroundScope, nowMs = { testScheduler.currentTime })
        return SearchHarness(repository, api, backgroundScope)
    }

    private fun mediaKey(searchMode: String, priorityBingeGroup: String) = StreamSearchRequestKey(
        profileId = 1,
        type = "series",
        videoId = "tt1",
        season = 1,
        episode = 6,
        sourceConfiguration = "config",
        searchMode = searchMode,
        priorityBingeGroup = priorityBingeGroup
    )

    private fun countedResult(producers: AtomicInteger, name: String) = flow {
        producers.incrementAndGet()
        emit(NetworkResult.Success(listOf(AddonStreams(name, null, emptyList()))))
    }
}
