package com.nuvio.tv.core.debrid

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.data.local.applyInstantPreparationDefaultMigration
import com.nuvio.tv.data.remote.api.TorboxApi
import com.nuvio.tv.data.remote.dto.TorboxCloudItemDto
import com.nuvio.tv.data.remote.dto.TorboxCachedItemDto
import com.nuvio.tv.data.remote.dto.TorboxCheckCachedRequestDto
import com.nuvio.tv.data.remote.dto.TorboxControlTorrentRequestDto
import com.nuvio.tv.data.remote.dto.TorboxCreateTorrentDataDto
import com.nuvio.tv.data.remote.dto.TorboxDeviceAuthorizationDto
import com.nuvio.tv.data.remote.dto.TorboxDeviceTokenDto
import com.nuvio.tv.data.remote.dto.TorboxDeviceTokenRequestDto
import com.nuvio.tv.data.remote.dto.TorboxEnvelopeDto
import com.nuvio.tv.data.remote.dto.TorboxTorrentDataDto
import com.nuvio.tv.data.remote.dto.TorboxTorrentFileDto
import com.nuvio.tv.domain.model.DebridSettings
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamClientResolve
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class TorboxDirectDebridResolverTest {
    @Test
    fun `resolve creates cached torrent then requests selected file link`() = runTest {
        val api = FakeTorboxApi(
            createResponse = Response.success(
                TorboxEnvelopeDto(
                    success = true,
                    data = TorboxCreateTorrentDataDto(torrentId = 44)
                )
            ),
            torrentResponse = Response.success(
                TorboxEnvelopeDto(
                    success = true,
                    data = TorboxTorrentDataDto(
                        id = 44,
                        files = listOf(
                            TorboxTorrentFileDto(id = 1, name = "wrong.mkv", size = 10),
                            TorboxTorrentFileDto(id = 7, name = "right.mkv", size = 20)
                        )
                    )
                )
            ),
            linkResponse = Response.success(TorboxEnvelopeDto(success = true, data = "https://cdn.example/right.mkv"))
        )
        val resolver = resolver(api)

        val result = resolver.resolve(stream(fileIdx = 7), season = null, episode = null)

        assertTrue(result is DirectDebridResolveResult.Success)
        result as DirectDebridResolveResult.Success
        assertEquals("https://cdn.example/right.mkv", result.url)
        assertEquals("right.mkv", result.filename)
        assertEquals(20L, result.videoSize)
        assertEquals(1, api.createCalls)
        assertEquals(1, api.torrentCalls)
        assertEquals(1, api.requestCalls)
        assertEquals(true, api.lastAddOnlyIfCached)
        assertEquals(false, api.lastAllowZip)
        assertEquals(7, api.lastFileId)
    }

    @Test
    fun `resolve treats non cached create response as stale`() = runTest {
        val api = FakeTorboxApi(
            createResponse = Response.error(
                400,
                """{"success":false}""".toResponseBody("application/json".toMediaType())
            )
        )
        val resolver = resolver(api)

        val result = resolver.resolve(stream(fileIdx = 1), season = null, episode = null)

        assertTrue(result is DirectDebridResolveResult.Stale)
        assertEquals(1, api.createCalls)
        assertEquals(0, api.torrentCalls)
        assertEquals(0, api.requestCalls)
    }

    @Test
    fun `PMR episode two requests its provider file id in either file order`() = runTest {
        for (files in listOf(pmrFiles, pmrFiles.reversed())) {
            val api = cachedApi(files)

            val result = resolver(api).resolve(pmrStream(), season = 1, episode = 2)

            assertTrue(result is DirectDebridResolveResult.Success)
            result as DirectDebridResolveResult.Success
            assertEquals(pmrFilename, result.filename)
            assertEquals(4_817_912_734L, result.videoSize)
            assertEquals(4, api.lastFileId)
            assertEquals(1, api.requestCalls)
        }
    }

    @Test
    fun `missing PMR episode does not request another episode link`() = runTest {
        val api = cachedApi(pmrFiles.take(1))

        val result = resolver(api).resolve(pmrStream(), season = 1, episode = 2)

        assertTrue(result is DirectDebridResolveResult.Stale)
        assertEquals(0, api.requestCalls)
    }

    @Test
    fun `torbox api exposes checkcached endpoint for local torrent availability`() {
        val hasCheckCached = TorboxApi::class.java.methods.any {
            it.name.contains("checkcached", ignoreCase = true) ||
                it.name.contains("checkCached", ignoreCase = true)
        }

        assertTrue(hasCheckCached)
    }

    @Test
    fun `failure kinds separate authentication rate limit cached refusal stale and server failures`() {
        assertEquals(TorboxFailureKind.UNAUTHORIZED, torboxFailureKind(401, ""))
        assertEquals(TorboxFailureKind.UNAUTHORIZED, torboxFailureKind(200, "Invalid API key"))
        assertEquals(TorboxFailureKind.RATE_LIMITED, torboxFailureKind(429, ""))
        assertEquals(TorboxFailureKind.RATE_LIMITED, torboxFailureKind(400, "RATE_LIMIT_EXCEEDED"))
        assertEquals(TorboxFailureKind.NOT_CACHED, torboxFailureKind(400, "Torrent is not cached"))
        assertEquals(TorboxFailureKind.NOT_CACHED, torboxFailureKind(409, ""))
        assertEquals(TorboxFailureKind.STALE, torboxFailureKind(400, ""))
        assertEquals(TorboxFailureKind.STALE, torboxFailureKind(404, "File not found"))
        assertEquals(TorboxFailureKind.UNKNOWN, torboxFailureKind(503, ""))
    }

    @Test
    fun `cached only refusal is read from the error envelope whatever its status`() = runTest {
        val api = FakeTorboxApi(
            createResponse = Response.error(
                400,
                """{"success":false,"error":"TORRENT_NOT_CACHED","detail":"Torrent is not cached"}""".toResponseBody(JSON)
            )
        )

        val result = resolver(api).resolve(stream(fileIdx = 1), season = null, episode = null)

        assertTrue(result is DirectDebridResolveResult.NotCached)
        assertEquals(0, api.torrentCalls)
    }

    @Test
    fun `rate limit and rejected api key are errors and never stale links`() = runTest {
        val rateLimited = FakeTorboxApi(createResponse = Response.error(429, "{}".toResponseBody(JSON)))
        assertTrue(resolver(rateLimited).resolve(stream(fileIdx = 1), season = null, episode = null) is DirectDebridResolveResult.Error)

        val keyRejected = cachedApi(pmrFiles).apply {
            linkUrlFor = null
            linkResponse = Response.error(
                401,
                """{"success":false,"error":"UNAUTHORIZED","detail":"Invalid API key"}""".toResponseBody(JSON)
            )
        }
        assertTrue(resolver(keyRejected).resolve(pmrStream(), season = 1, episode = 2) is DirectDebridResolveResult.Error)
    }

    @Test
    fun `prepared link refresh re-resolves only its own episode once`() = runTest {
        val settings = MutableStateFlow(torboxSettings("tb_token"))
        val api = cachedApi(pmrFiles).apply { linkUrlFor = { fileId -> linkSuccess("file-$fileId-v1.mkv") } }
        val resolver = directResolver(api, settings)
        val episodeOne = resolver.resolve(episodeStream(1), season = 1, episode = 1) as DirectDebridResolveResult.Success
        val episodeTwo = resolver.resolve(episodeStream(2), season = 1, episode = 2) as DirectDebridResolveResult.Success
        // Episode two is in the same torrent, so the index answers it with a link request alone.
        assertEquals(1, api.createCalls)
        assertEquals(2, api.requestCalls)

        api.linkUrlFor = { fileId -> linkSuccess("file-$fileId-v2.mkv") }
        val refreshed = resolver.refreshPreparedTorboxUrl(episodeOne.url) as DirectDebridResolveResult.Success

        assertEquals("https://cdn.example/file-3-v2.mkv", refreshed.url)
        assertEquals(1, api.createCalls)
        assertEquals(3, api.requestCalls)
        assertEquals(3, api.lastFileId)
        // Episode two keeps its own link and needs no TorBox call to read it back.
        assertEquals(episodeTwo.url, resolver.cachedPlayableStream(episodeStream(2), 1, 2)?.url)
        assertEquals(3, api.requestCalls)
    }

    @Test
    fun `refreshed link rejected again is not refreshed a second time`() = runTest {
        val settings = MutableStateFlow(torboxSettings("tb_token"))
        val api = cachedApi(pmrFiles).apply { linkUrlFor = { fileId -> linkSuccess("file-$fileId-v1.mkv") } }
        val resolver = directResolver(api, settings)
        val original = resolver.resolve(episodeStream(1), season = 1, episode = 1) as DirectDebridResolveResult.Success
        api.linkUrlFor = { fileId -> linkSuccess("file-$fileId-v2.mkv") }
        val refreshed = resolver.refreshPreparedTorboxUrl(original.url) as DirectDebridResolveResult.Success
        assertTrue(resolver.hasPreparedTorboxDeliveryUrl(refreshed.url))

        assertNull(resolver.refreshPreparedTorboxUrl(refreshed.url))
        assertEquals(2, api.requestCalls)
        assertFalse(resolver.hasPreparedTorboxDeliveryUrl(refreshed.url))

        // The next playback of that file resolves afresh rather than replaying the rejected link.
        api.linkUrlFor = { fileId -> linkSuccess("file-$fileId-v3.mkv") }
        val afresh = resolver.resolve(episodeStream(1), season = 1, episode = 1) as DirectDebridResolveResult.Success
        assertEquals("https://cdn.example/file-3-v3.mkv", afresh.url)
        assertEquals(1, api.createCalls)
        assertEquals(3, api.requestCalls)
    }

    @Test
    fun `refresh returns null for unknown links and for another account`() = runTest {
        val settings = MutableStateFlow(torboxSettings("tb_token"))
        val api = cachedApi(pmrFiles).apply { linkUrlFor = { fileId -> linkSuccess("file-$fileId-v1.mkv") } }
        val resolver = directResolver(api, settings)
        val original = resolver.resolve(episodeStream(1), season = 1, episode = 1) as DirectDebridResolveResult.Success

        assertNull(resolver.refreshPreparedTorboxUrl("https://cdn.example/never-prepared.mkv"))
        assertEquals(1, api.createCalls)

        settings.value = torboxSettings("other_token")
        assertNull(resolver.refreshPreparedTorboxUrl(original.url))
        assertEquals(1, api.createCalls)
        assertEquals(1, api.requestCalls)
        // The other account's entry is left alone, not cleared as a side effect.
        assertTrue(resolver.hasPreparedTorboxDeliveryUrl(original.url))
    }

    @Test
    fun `authentication failure while refreshing is an error and drops only the rejected link`() = runTest {
        val settings = MutableStateFlow(torboxSettings("tb_token"))
        val api = cachedApi(pmrFiles).apply { linkUrlFor = { fileId -> linkSuccess("file-$fileId-v1.mkv") } }
        val resolver = directResolver(api, settings)
        val original = resolver.resolve(episodeStream(1), season = 1, episode = 1) as DirectDebridResolveResult.Success
        api.linkUrlFor = null
        api.linkResponse = Response.error(
            401,
            """{"success":false,"error":"UNAUTHORIZED","detail":"Invalid API key"}""".toResponseBody(JSON)
        )

        val result = resolver.refreshPreparedTorboxUrl(original.url)

        assertTrue(result is DirectDebridResolveResult.Error)
        assertEquals(1, api.createCalls)
        assertEquals(2, api.requestCalls)
        assertFalse(resolver.hasPreparedTorboxDeliveryUrl(original.url))
    }

    @Test
    fun `an index hit makes exactly one requestdl call`() = runTest {
        val api = cachedApi(pmrFiles)
        val resolver = resolver(api)
        resolver.resolve(pmrStream(), season = 1, episode = 2)
        val before = api.calls()

        val result = resolver.resolve(pmrStream(), season = 1, episode = 2)

        assertTrue(result is DirectDebridResolveResult.Success)
        assertEquals(before.copy(request = before.request + 1), api.calls())
        assertEquals(4, api.lastFileId)
    }

    @Test
    fun `the library listing fills the index and is repeated at most every ten minutes`() = runTest {
        var now = 0L
        val api = cachedApi(pmrFiles).apply { library = listOf(libraryTorrent(PMR_HASH, id = 9, files = pmrFiles)) }
        val resolver = resolver(api).apply { nowMs = { now } }

        val owned = resolver.resolve(pmrStream(), season = 1, episode = 2)

        assertTrue(owned is DirectDebridResolveResult.Success)
        assertEquals(Calls(list = 1, request = 1), api.calls())
        assertEquals(9, api.lastTorrentId)
        assertEquals(false, api.lastListBypassCache)

        now = TEN_MINUTES_MS - 1
        resolver.resolve(stream(fileIdx = 7), season = null, episode = null)
        assertEquals(1, api.listCalls)

        now = TEN_MINUTES_MS
        resolver.resolve(stream(fileIdx = 7), season = null, episode = null)
        assertEquals(1, api.listCalls)
        // That hash is now in the index; only a hash the index does not know asks for the listing again.
        resolver.resolve(otherStream(), season = null, episode = null)
        assertEquals(2, api.listCalls)
    }

    @Test
    fun `a stale id falls back to the cold path once`() = runTest {
        val api = cachedApi(pmrFiles).apply {
            library = listOf(libraryTorrent(PMR_HASH, id = 9, files = pmrFiles))
            linkFor = { torrentId, fileId -> if (torrentId == 9) notFound() else linkSuccess("fresh-$fileId.mkv") }
        }

        val result = resolver(api).resolve(pmrStream(), season = 1, episode = 2)

        assertEquals("https://cdn.example/fresh-4.mkv", (result as DirectDebridResolveResult.Success).url)
        assertEquals(Calls(list = 1, create = 1, torrent = 1, request = 2), api.calls())
    }

    @Test
    fun `ids that stay unknown end after one cold attempt`() = runTest {
        val api = cachedApi(pmrFiles).apply {
            library = listOf(libraryTorrent(PMR_HASH, id = 9, files = pmrFiles))
            linkFor = { _, _ -> notFound() }
        }

        val result = resolver(api).resolve(pmrStream(), season = 1, episode = 2)

        assertTrue(result is DirectDebridResolveResult.Stale)
        assertEquals(Calls(list = 1, create = 1, torrent = 1, request = 2), api.calls())
    }

    @Test
    fun `a rejected key on an index hit does not run the cold path`() = runTest {
        val api = cachedApi(pmrFiles).apply {
            library = listOf(libraryTorrent(PMR_HASH, id = 9, files = pmrFiles))
            linkFor = { _, _ -> Response.error(401, "{}".toResponseBody(JSON)) }
        }

        val result = resolver(api).resolve(pmrStream(), season = 1, episode = 2)

        assertTrue(result is DirectDebridResolveResult.Error)
        assertEquals(Calls(list = 1, request = 1), api.calls())
    }

    @Test
    fun `checkcached with list_files fills the index so a cold resolve skips mylist`() = runTest {
        val index = TorboxTorrentIndex()
        val api = cachedApi(pmrFiles).apply {
            cachedAnswer = mapOf(PMR_HASH to TorboxCachedItemDto(name = "PMR", size = 1L, files = pmrFiles))
        }
        val availability = LocalDebridService(api, mockk(), index)
        availability.checkCached(DebridServiceCredential(DebridProviders.Torbox, "tb_token"), listOf(PMR_HASH))
        assertEquals(true, api.lastListFiles)

        val result = resolver(api, index).resolve(pmrStream(), season = 1, episode = 2)

        assertTrue(result is DirectDebridResolveResult.Success)
        assertEquals(Calls(list = 1, create = 1, torrent = 0, request = 1), api.calls())
        assertEquals(44, api.lastTorrentId)
        assertEquals(4, api.lastFileId)
    }

    @Test
    fun `checkcached file ids that TorBox rejects are replaced by one mylist`() = runTest {
        val index = TorboxTorrentIndex()
        index.putCachedFiles(
            requireNotNull(torboxTorrentKey("tb_token", PMR_HASH)),
            pmrFiles.map { it.copy(id = requireNotNull(it.id) + 100) }
        )
        val api = cachedApi(pmrFiles).apply {
            linkFor = { _, fileId -> if (fileId == 104) notFound() else linkSuccess("fresh-$fileId.mkv") }
        }

        val result = resolver(api, index).resolve(pmrStream(), season = 1, episode = 2)

        assertEquals("https://cdn.example/fresh-4.mkv", (result as DirectDebridResolveResult.Success).url)
        assertEquals(Calls(list = 1, create = 1, torrent = 1, request = 2), api.calls())
    }

    @Test
    fun `files in the createtorrent answer make mylist unnecessary`() = runTest {
        val api = cachedApi(emptyList()).apply {
            createResponse = Response.success(
                TorboxEnvelopeDto(success = true, data = TorboxCreateTorrentDataDto(torrentId = 44, files = pmrFiles))
            )
        }

        val result = resolver(api).resolve(pmrStream(), season = 1, episode = 2)

        assertTrue(result is DirectDebridResolveResult.Success)
        assertEquals(Calls(list = 1, create = 1, torrent = 0, request = 1), api.calls())
    }

    @Test
    fun `429 with a short Retry-After retries once`() = runTest {
        val api = cachedApi(pmrFiles)
        var attempts = 0
        api.linkFor = { _, _ -> if (attempts++ == 0) rateLimited("1") else linkSuccess("after-wait.mkv") }

        val result = resolver(api).resolve(pmrStream(), season = 1, episode = 2)

        assertTrue(result is DirectDebridResolveResult.Success)
        assertEquals(2, api.requestCalls)
        assertEquals(1_000L, testScheduler.currentTime)
    }

    @Test
    fun `429 is retried only once and never after a long or missing Retry-After`() = runTest {
        for ((retryAfter, expectedCalls) in listOf("1" to 2, "3" to 2, "4" to 1, null to 1)) {
            val api = cachedApi(pmrFiles).apply { linkFor = { _, _ -> rateLimited(retryAfter) } }

            val result = resolver(api).resolve(pmrStream(), season = 1, episode = 2)

            assertTrue(result is DirectDebridResolveResult.Error)
            assertEquals("Retry-After $retryAfter", expectedCalls, api.requestCalls)
        }
    }

    @Test
    fun `a speculative add that is never played is deleted after ten minutes`() = runTest {
        val api = cachedApi(pmrFiles)
        val resolver = directResolver(api).apply { scope = backgroundScope }

        resolver.resolve(episodeStream(1), season = 1, episode = 1, speculative = true)
        assertEquals(true, api.lastAddOnlyIfCached)
        advanceTimeBy(TEN_MINUTES_MS - 1)
        runCurrent()
        assertEquals(emptyList<Pair<Int, String>>(), api.controlled)

        advanceTimeBy(2)
        runCurrent()

        assertEquals(listOf(44 to "delete"), api.controlled)
        // Neither the link nor the ids of the deleted torrent are reused.
        assertNull(resolver.cachedPlayableStream(episodeStream(1), 1, 1))
        resolver.resolve(episodeStream(1), season = 1, episode = 1)
        assertEquals(2, api.createCalls)
    }

    @Test
    fun `a speculative add played within ten minutes is kept`() = runTest {
        val playedBy: List<suspend (DirectDebridResolver) -> Unit> = listOf(
            // The same file, answered from memory.
            { it.resolve(episodeStream(1), season = 1, episode = 1) },
            // Another episode of the same torrent.
            { it.resolve(episodeStream(2), season = 1, episode = 2) },
            // A prepared link handed to the player without a resolve.
            { it.cachedPlayableStream(episodeStream(1), 1, 1) },
            { it.renew(pmrIdentity(episode = 1)) }
        )
        for (play in playedBy) {
            val api = cachedApi(pmrFiles)
            val resolver = directResolver(api).apply { scope = backgroundScope }
            resolver.resolve(episodeStream(1), season = 1, episode = 1, speculative = true)
            advanceTimeBy(TEN_MINUTES_MS / 2)

            play(resolver)
            advanceTimeBy(TEN_MINUTES_MS * 2)
            runCurrent()

            assertEquals(emptyList<Pair<Int, String>>(), api.controlled)
        }
    }

    @Test
    fun `a foreground resolve joining a speculative one keeps the torrent`() = runTest {
        val api = cachedApi(pmrFiles)
        val gate = CompletableDeferred<Unit>()
        api.createGate = gate
        val resolver = directResolver(api).apply { scope = backgroundScope }
        val speculative = async { resolver.resolve(episodeStream(1), 1, 1, speculative = true) }
        runCurrent()
        val foreground = async { resolver.resolve(episodeStream(1), 1, 1) }
        runCurrent()

        gate.complete(Unit)

        assertEquals(speculative.await(), foreground.await())
        assertEquals(1, api.createCalls)
        advanceTimeBy(TEN_MINUTES_MS * 2)
        runCurrent()
        assertEquals(emptyList<Pair<Int, String>>(), api.controlled)
    }

    @Test
    fun `a torrent that may have been in the library already is never deleted`() = runTest {
        val listed = cachedApi(pmrFiles).apply { library = listOf(libraryTorrent(PMR_HASH, id = 44, files = pmrFiles)) }
        // Listed under another hash, but createtorrent answers with its id.
        val knownId = cachedApi(pmrFiles).apply { library = listOf(libraryTorrent("0000", id = 44, files = pmrFiles)) }
        val listingFailed = cachedApi(pmrFiles).apply { listFails = true }
        val listingTruncated = cachedApi(pmrFiles).apply {
            library = (1..1_000).map { libraryTorrent("hash$it", id = 1_000 + it, files = emptyList()) }
        }
        for (api in listOf(listed, knownId, listingFailed, listingTruncated)) {
            val resolver = directResolver(api).apply { scope = backgroundScope }

            val result = resolver.resolve(episodeStream(1), 1, 1, speculative = true)
            advanceTimeBy(TEN_MINUTES_MS * 2)
            runCurrent()

            assertTrue(result is DirectDebridResolveResult.Success)
            assertEquals(emptyList<Pair<Int, String>>(), api.controlled)
        }
    }

    @Test
    fun `a delivery link the resolver handed out names the file to renew`() = runTest {
        val api = cachedApi(pmrFiles)
        val resolver = directResolver(api)

        val result = resolver.resolve(episodeStream(2), season = 1, episode = 2) as DirectDebridResolveResult.Success
        val identity = requireNotNull(resolver.identityOfDeliveryUrl(result.url))

        assertEquals(DebridProviders.TORBOX_ID, identity.provider)
        assertEquals(1, identity.season)
        assertEquals(2, identity.episode)
        assertEquals(result.filename, identity.filename)
        assertTrue(identity.infoHash.isNotBlank())
        assertNull(resolver.identityOfDeliveryUrl("https://addon.example/stream.mkv"))
    }

    @Test
    fun `renew asks only for a new link when the index knows the file`() = runTest {
        val api = cachedApi(pmrFiles).apply { linkUrlFor = { fileId -> linkSuccess("file-$fileId-v1.mkv") } }
        val resolver = directResolver(api)
        resolver.resolve(episodeStream(1), 1, 1)
        val before = api.calls()
        api.linkUrlFor = { fileId -> linkSuccess("file-$fileId-v2.mkv") }

        val result = resolver.renew(pmrIdentity(episode = 1))

        assertEquals("https://cdn.example/file-3-v2.mkv", (result as DirectDebridResolveResult.Success).url)
        assertEquals(before.copy(request = before.request + 1), api.calls())
    }

    @Test
    fun `renew uses the identity ids when the index is empty`() = runTest {
        val api = cachedApi(pmrFiles)

        val result = directResolver(api).renew(pmrIdentity(episode = 2, torrentId = 9L, fileId = 4L))

        assertTrue(result is DirectDebridResolveResult.Success)
        assertEquals(Calls(request = 1), api.calls())
        assertEquals(9, api.lastTorrentId)
        assertEquals(4, api.lastFileId)
    }

    @Test
    fun `renew with stale identity ids runs the cold path once`() = runTest {
        val api = cachedApi(pmrFiles).apply {
            linkFor = { torrentId, fileId -> if (torrentId == 9) notFound() else linkSuccess("cold-$fileId.mkv") }
        }

        val result = directResolver(api).renew(pmrIdentity(episode = 2, torrentId = 9L, fileId = 4L))

        assertEquals("https://cdn.example/cold-4.mkv", (result as DirectDebridResolveResult.Success).url)
        assertEquals(Calls(create = 1, torrent = 1, request = 2), api.calls())
    }

    @Test
    fun `renew without any ids resolves from the info hash`() = runTest {
        val api = cachedApi(pmrFiles)

        val result = directResolver(api).renew(pmrIdentity(episode = 2))

        assertTrue(result is DirectDebridResolveResult.Success)
        assertEquals(Calls(list = 1, create = 1, torrent = 1, request = 1), api.calls())
        assertEquals(4, api.lastFileId)
    }

    @Test
    fun `the preparation default migration sets the limit to one once`() {
        val limit = intPreferencesKey("instant_playback_preparation_limit")
        for (stored in listOf(null, 0)) {
            val prefs = mutablePreferencesOf()
            stored?.let { prefs[limit] = it }

            applyInstantPreparationDefaultMigration(prefs)
            assertEquals(1, prefs[limit])
            assertEquals(true, prefs[booleanPreferencesKey("migration_instant_prep_default_done")])

            // Turned off afterwards, it stays off.
            prefs[limit] = 0
            applyInstantPreparationDefaultMigration(prefs)
            assertEquals(0, prefs[limit])
        }

        val chosen = mutablePreferencesOf(limit to 3)
        applyInstantPreparationDefaultMigration(chosen)
        assertEquals(3, chosen[limit])
    }

    private fun torboxSettings(apiKey: String) = DebridSettings(enabled = true, torboxApiKey = apiKey)

    private fun episodeStream(episode: Int): Stream {
        val base = pmrStream()
        // Clear the filename so file selection matches the episode, not the single file named on the stream.
        return base.copy(clientResolve = base.clientResolve?.copy(filename = null, episode = episode))
    }

    private fun linkSuccess(name: String): Response<TorboxEnvelopeDto<String>> =
        Response.success(TorboxEnvelopeDto(success = true, data = "https://cdn.example/$name"))

    private fun pmrIdentity(episode: Int, torrentId: Long? = null, fileId: Long? = null) = DirectDebridIdentity(
        provider = DebridProviders.TORBOX_ID,
        infoHash = PMR_HASH,
        season = 1,
        episode = episode,
        torrentId = torrentId,
        fileId = fileId
    )

    private fun otherStream(): Stream {
        val base = stream(fileIdx = 7)
        return base.copy(
            clientResolve = base.clientResolve?.copy(infoHash = "123456", magnetUri = "magnet:?xt=urn:btih:123456")
        )
    }

    private fun libraryTorrent(hash: String, id: Int, files: List<TorboxTorrentFileDto>) =
        TorboxTorrentDataDto(id = id, hash = hash, files = files)

    private fun notFound(): Response<TorboxEnvelopeDto<String>> = Response.error(
        404,
        """{"success":false,"error":"ITEM_NOT_FOUND","detail":"Torrent not found"}""".toResponseBody(JSON)
    )

    private fun rateLimited(retryAfter: String?): Response<TorboxEnvelopeDto<String>> {
        val raw = okhttp3.Response.Builder()
            .request(okhttp3.Request.Builder().url("https://api.torbox.app/").build())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(429)
            .message("Too Many Requests")
        retryAfter?.let { raw.header("Retry-After", it) }
        return Response.error("{}".toResponseBody(JSON), raw.build())
    }

    private fun directResolver(
        api: TorboxApi,
        settings: MutableStateFlow<DebridSettings> = MutableStateFlow(torboxSettings("tb_token"))
    ): DirectDebridResolver {
        val dataStore = mockk<DebridSettingsDataStore>()
        every { dataStore.settings } returns settings
        return DirectDebridResolver(
            dataStore = dataStore,
            torboxResolver = TorboxDirectDebridResolver(
                dataStore = dataStore,
                api = api,
                fileSelector = TorboxFileSelector(),
                index = TorboxTorrentIndex()
            ),
            realDebridResolver = mockk(relaxed = true),
            premiumizeResolver = mockk(relaxed = true),
            localDebridService = mockk(relaxed = true)
        )
    }

    private val JSON = "application/json".toMediaType()
    private val PMR_HASH = "439733a4816b34543c33f010c98b098aa916dca2"
    private val TEN_MINUTES_MS = 10L * 60L * 1000L
    private val pmrFilename = "Sentenced to Be a Hero - S01E02 (BD 1080p x265 Opus) [Dual Audio] [PMR].mkv"
    private val pmrFiles = listOf(
        TorboxTorrentFileDto(
            id = 3,
            name = "Sentenced to Be a Hero - S01E01 (BD 1080p x265 Opus) [Dual Audio] [PMR].mkv",
            size = 12_359_794_201L,
        ),
        TorboxTorrentFileDto(id = 4, name = pmrFilename, size = 4_817_912_734L),
    )

    private fun pmrStream(): Stream {
        val stream = stream(fileIdx = 1)
        return stream.copy(
            clientResolve = stream.clientResolve?.copy(
                infoHash = PMR_HASH,
                magnetUri = "magnet:?xt=urn:btih:$PMR_HASH",
                torrentName = "[PMR] Sentenced to Be a Hero Season 1\n$pmrFilename\nDubbed / Dual Audio",
                filename = pmrFilename,
                mediaType = "series",
                season = 1,
                episode = 2,
            )
        )
    }

    private fun cachedApi(files: List<TorboxTorrentFileDto>) = FakeTorboxApi(
        createResponse = Response.success(
            TorboxEnvelopeDto(success = true, data = TorboxCreateTorrentDataDto(torrentId = 44))
        ),
        torrentResponse = Response.success(
            TorboxEnvelopeDto(success = true, data = TorboxTorrentDataDto(id = 44, files = files))
        ),
        linkResponse = Response.success(
            TorboxEnvelopeDto(success = true, data = "https://cdn.example/episode-two.mkv")
        ),
    )

    private fun resolver(api: TorboxApi, index: TorboxTorrentIndex = TorboxTorrentIndex()): TorboxDirectDebridResolver {
        val dataStore = mockk<DebridSettingsDataStore>()
        every { dataStore.settings } returns flowOf(
            DebridSettings(
                enabled = true,
                torboxApiKey = "tb_token"
            )
        )
        return TorboxDirectDebridResolver(
            dataStore = dataStore,
            api = api,
            fileSelector = TorboxFileSelector(),
            index = index
        )
    }

    private fun stream(fileIdx: Int?): Stream = Stream(
        name = "Direct Debrid",
        title = "Title",
        description = "Description",
        url = null,
        ytId = null,
        infoHash = null,
        fileIdx = null,
        externalUrl = null,
        behaviorHints = null,
        addonName = DebridProviders.instantName(DebridProviders.TORBOX_ID),
        addonLogo = null,
        clientResolve = StreamClientResolve(
            type = "debrid",
            infoHash = "abcdef",
            fileIdx = fileIdx,
            magnetUri = "magnet:?xt=urn:btih:abcdef",
            sources = null,
            torrentName = "Torrent",
            filename = "right.mkv",
            mediaType = "movie",
            mediaId = "tt1",
            mediaOnlyId = "tt1",
            title = "Title",
            season = null,
            episode = null,
            service = "torbox",
            serviceIndex = 0,
            serviceExtension = null,
            isCached = true
        )
    )

    private data class Calls(val list: Int = 0, val create: Int = 0, val torrent: Int = 0, val request: Int = 0)

    private class FakeTorboxApi(
        var createResponse: Response<TorboxEnvelopeDto<TorboxCreateTorrentDataDto>>,
        private val torrentResponse: Response<TorboxEnvelopeDto<TorboxTorrentDataDto>> = Response.success(
            TorboxEnvelopeDto(success = true, data = TorboxTorrentDataDto(files = emptyList()))
        ),
        var linkResponse: Response<TorboxEnvelopeDto<String>> = Response.success(
            TorboxEnvelopeDto(success = true, data = "")
        )
    ) : TorboxApi {
        var createCalls = 0
        var torrentCalls = 0
        var requestCalls = 0
        var lastAddOnlyIfCached: Boolean? = null
        var lastAllowZip: Boolean? = null
        var lastFileId: Int? = null
        var lastTorrentId: Int? = null
        var listCalls = 0
        var lastListBypassCache: Boolean? = null
        var library: List<TorboxTorrentDataDto> = emptyList()
        var listFails = false
        var cachedAnswer: Map<String, TorboxCachedItemDto> = emptyMap()
        var lastListFiles: Boolean? = null
        var createGate: CompletableDeferred<Unit>? = null
        val controlled = mutableListOf<Pair<Int, String>>()
        /** When set, answers each link request by torrent and file id, ahead of [linkUrlFor]. */
        var linkFor: ((Int, Int?) -> Response<TorboxEnvelopeDto<String>>)? = null

        fun calls() = Calls(list = listCalls, create = createCalls, torrent = torrentCalls, request = requestCalls)

        override suspend fun listTorrents(
            authorization: String,
            bypassCache: Boolean
        ): Response<TorboxEnvelopeDto<List<TorboxTorrentDataDto>>> {
            listCalls++
            lastListBypassCache = bypassCache
            if (listFails) return Response.error(500, "{}".toResponseBody("application/json".toMediaType()))
            return Response.success(TorboxEnvelopeDto(success = true, data = library))
        }

        override suspend fun controlTorrent(
            authorization: String,
            body: TorboxControlTorrentRequestDto
        ): Response<TorboxEnvelopeDto<Any>> {
            controlled += body.torrentId to body.operation
            return Response.success(TorboxEnvelopeDto(success = true))
        }
        /** When set, answers each link request by file id instead of [linkResponse]. */
        var linkUrlFor: ((Int?) -> Response<TorboxEnvelopeDto<String>>)? = null

        override suspend fun getUser(authorization: String): Response<ResponseBody> {
            return Response.success("{}".toResponseBody("application/json".toMediaType()))
        }

        override suspend fun startDeviceAuthorization(
            appName: String
        ): Response<TorboxEnvelopeDto<TorboxDeviceAuthorizationDto>> {
            return Response.success(TorboxEnvelopeDto(success = true, data = TorboxDeviceAuthorizationDto()))
        }

        override suspend fun redeemDeviceAuthorization(
            body: TorboxDeviceTokenRequestDto
        ): Response<TorboxEnvelopeDto<TorboxDeviceTokenDto>> {
            return Response.success(TorboxEnvelopeDto(success = true, data = TorboxDeviceTokenDto()))
        }

        override suspend fun checkCached(
            authorization: String,
            format: String,
            listFiles: Boolean,
            body: TorboxCheckCachedRequestDto
        ): Response<TorboxEnvelopeDto<Map<String, TorboxCachedItemDto>>> {
            lastListFiles = listFiles
            return Response.success(TorboxEnvelopeDto(success = true, data = cachedAnswer))
        }

        override suspend fun createTorrent(
            authorization: String,
            magnet: RequestBody,
            addOnlyIfCached: RequestBody,
            allowZip: RequestBody
        ): Response<TorboxEnvelopeDto<TorboxCreateTorrentDataDto>> {
            createCalls++
            lastAddOnlyIfCached = addOnlyIfCached.readUtf8().toBooleanStrictOrNull()
            lastAllowZip = allowZip.readUtf8().toBooleanStrictOrNull()
            createGate?.await()
            return createResponse
        }

        override suspend fun getTorrent(
            authorization: String,
            id: Int,
            bypassCache: Boolean
        ): Response<TorboxEnvelopeDto<TorboxTorrentDataDto>> {
            torrentCalls++
            return torrentResponse
        }

        override suspend fun requestDownloadLink(
            authorization: String,
            token: String,
            torrentId: Int,
            fileId: Int?,
            zipLink: Boolean,
            redirect: Boolean,
            appendName: Boolean
        ): Response<TorboxEnvelopeDto<String>> {
            requestCalls++
            lastFileId = fileId
            lastTorrentId = torrentId
            return linkFor?.invoke(torrentId, fileId) ?: linkUrlFor?.invoke(fileId) ?: linkResponse
        }

        override suspend fun listCloudTorrents(
            authorization: String
        ): Response<TorboxEnvelopeDto<List<TorboxCloudItemDto>>> {
            return Response.success(TorboxEnvelopeDto(success = true, data = emptyList()))
        }

        override suspend fun listCloudUsenet(
            authorization: String
        ): Response<TorboxEnvelopeDto<List<TorboxCloudItemDto>>> {
            return Response.success(TorboxEnvelopeDto(success = true, data = emptyList()))
        }

        override suspend fun listCloudWebDownloads(
            authorization: String
        ): Response<TorboxEnvelopeDto<List<TorboxCloudItemDto>>> {
            return Response.success(TorboxEnvelopeDto(success = true, data = emptyList()))
        }

        override suspend fun requestCloudTorrentDownloadLink(
            authorization: String,
            token: String,
            torrentId: String,
            fileId: String?,
            zipLink: Boolean,
            redirect: Boolean,
            appendName: Boolean
        ): Response<TorboxEnvelopeDto<String>> {
            return Response.success(TorboxEnvelopeDto(success = true, data = ""))
        }

        override suspend fun requestCloudUsenetDownloadLink(
            authorization: String,
            token: String,
            usenetId: String,
            fileId: String?,
            zipLink: Boolean,
            redirect: Boolean,
            appendName: Boolean
        ): Response<TorboxEnvelopeDto<String>> {
            return Response.success(TorboxEnvelopeDto(success = true, data = ""))
        }

        override suspend fun requestCloudWebDownloadLink(
            authorization: String,
            token: String,
            webId: String,
            fileId: String?,
            zipLink: Boolean,
            redirect: Boolean,
            appendName: Boolean
        ): Response<TorboxEnvelopeDto<String>> {
            return Response.success(TorboxEnvelopeDto(success = true, data = ""))
        }

        private fun RequestBody.readUtf8(): String {
            val buffer = okio.Buffer()
            writeTo(buffer)
            return buffer.readUtf8()
        }
    }
}
