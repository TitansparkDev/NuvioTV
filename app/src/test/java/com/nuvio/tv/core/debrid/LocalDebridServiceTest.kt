package com.nuvio.tv.core.debrid

import com.nuvio.tv.data.remote.api.TorboxApi
import com.nuvio.tv.data.remote.dto.TorboxCachedItemDto
import com.nuvio.tv.data.remote.dto.TorboxCheckCachedRequestDto
import com.nuvio.tv.data.remote.dto.TorboxEnvelopeDto
import com.nuvio.tv.data.remote.dto.TorboxTorrentFileDto
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class LocalDebridServiceTest {
    private val canonical = "7db44b3713094e622246b715de410bb9b6d91230"
    private val requested = "b72ca5570c56c2387526b6aab184f0cf0075cff0"

    @Test
    fun `exact matches stay untouched without extra requests`() = runTest {
        val cached = mapOf("abc123" to LocalDebridCachedItem(name = "exact.mkv", size = 1L))

        val resolved = resolveTorboxAliasMatches(cached, listOf("abc123")) {
            error("no extra request expected")
        }

        assertEquals(cached, resolved)
    }

    @Test
    fun `a single aliased answer maps back to the requested hash`() = runTest {
        val item = LocalDebridCachedItem(name = "aliased.mkv", size = 2L)

        val resolved = resolveTorboxAliasMatches(mapOf(canonical to item), listOf(requested)) {
            error("no extra request expected")
        }

        assertEquals(mapOf(requested to item), resolved)
    }

    @Test
    fun `only the hashes missing from a batch are asked again`() = runTest {
        val exact = LocalDebridCachedItem(name = "exact.mkv", size = 3L)
        val aliased = LocalDebridCachedItem(name = "aliased.mkv", size = 2L)
        val asked = mutableListOf<String>()

        val resolved = resolveTorboxAliasMatches(
            cached = mapOf("abc123" to exact, canonical to aliased),
            requestedHashes = listOf("abc123", requested)
        ) { hash ->
            asked += hash
            mapOf(canonical to aliased)
        }

        assertEquals(listOf(requested), asked)
        assertEquals(mapOf("abc123" to exact, canonical to aliased, requested to aliased), resolved)
    }

    @Test
    fun `two batches of at most 100 hashes run at the same time and never more`() = runTest {
        val torbox = FakeCheckCached()
        val result = service(torbox).checkCached(account, hashes(350))

        assertEquals(emptyMap<String, LocalDebridCachedItem>(), result)
        assertEquals(listOf(100, 100, 100, 50), torbox.requests.map { it.size })
        assertEquals(2, torbox.maxInFlight)
        assertEquals(200L, testScheduler.currentTime)
        assertTrue(torbox.listFiles.all { it })
    }

    @Test
    fun `alias lookups never exceed four at a time across both batches`() = runTest {
        val torbox = FakeCheckCached { requested ->
            // Every batch answers under a canonical hash, so each of its hashes is looked up alone.
            if (requested.size > 1) ok(canonical to TorboxCachedItemDto(name = "aliased")) else ok()
        }

        service(torbox).checkCached(account, hashes(120))

        assertEquals(122, torbox.requests.size)
        assertEquals(4, torbox.maxSingleInFlight)
    }

    @Test
    fun `a failed alias lookup stays unknown and is asked again`() = runTest {
        var failing = true
        val torbox = FakeCheckCached { requested ->
            when {
                requested.size > 1 -> ok(canonical to TorboxCachedItemDto(name = "aliased"))
                requested.single() == "hash1" && failing -> Response.error(500, "{}".toResponseBody(null))
                else -> ok()
            }
        }
        val service = service(torbox)

        val first = requireNotNull(service.checkCached(account, listOf("hash0", "hash1")))

        assertEquals(setOf("hash1"), first.unknownHashes)
        assertNull(first["hash1"])
        failing = false
        torbox.requests.clear()
        assertEquals(false, service.isCached(account, "hash1"))
        assertEquals(listOf(listOf("hash1")), torbox.requests)
        // The definite miss of the other hash was cached.
        assertEquals(false, service.isCached(account, "hash0"))
        assertEquals(1, torbox.requests.size)
    }

    @Test
    fun `a single hash whose check fails is unknown, not uncached`() = runTest {
        val torbox = FakeCheckCached { Response.error(500, "{}".toResponseBody(null)) }

        assertNull(service(torbox).isCached(account, "hash0"))
    }

    @Test
    fun `overlapping requests ask once for each fresh hash`() = runTest {
        val torbox = FakeCheckCached { requested ->
            if ("hash1" in requested) ok("hash1" to TorboxCachedItemDto(name = "one")) else ok()
        }
        val service = service(torbox)

        val first = async { service.checkCached(account, listOf("hash0", "hash1")) }
        val second = async { service.checkCached(account, listOf("hash1", "hash2")) }

        assertEquals(setOf("hash1"), first.await()?.keys)
        assertEquals(setOf("hash1"), second.await()?.keys)
        assertEquals(listOf(listOf("hash0", "hash1"), listOf("hash2")), torbox.requests)
    }

    @Test
    fun `cancelling the caller that is fetching does not strand a waiting one`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val api = mockk<TorboxApi>()
        coEvery { api.checkCached(any(), any(), any(), any()) } coAnswers {
            if (calls++ == 0) gate.await()
            ok("hash0" to TorboxCachedItemDto(name = "zero"))
        }
        val service = LocalDebridService(api, mockk(), TorboxTorrentIndex()).apply { nowMs = { 0L } }
        val owner = async { service.checkCached(account, listOf("hash0")) }
        testScheduler.runCurrent()
        val waiter = async { service.checkCached(account, listOf("hash0")) }
        testScheduler.runCurrent()

        owner.cancel()

        assertEquals(setOf("hash0"), waiter.await()?.keys)
        assertEquals(2, calls)
    }

    @Test
    fun `listed files go to the index, also for an aliased hash`() = runTest {
        val files = listOf(TorboxTorrentFileDto(id = 3, name = "film.mkv", size = 9L))
        val torbox = FakeCheckCached { ok(canonical to TorboxCachedItemDto(name = "aliased", files = files)) }
        val index = TorboxTorrentIndex()

        val result = service(torbox, index).checkCached(account, listOf(requested))

        assertEquals(files, index.get(requireNotNull(torboxTorrentKey("tb_token", requested)))?.files)
        assertEquals(LocalDebridCachedItem(name = "aliased", size = null), result?.get(requested))
    }

    @Test
    fun `a rate limited check waits for a short Retry-After and retries once`() = runTest {
        var calls = 0
        val torbox = FakeCheckCached {
            if (calls++ == 0) rateLimited() else ok("hash0" to TorboxCachedItemDto(name = "zero"))
        }

        val result = service(torbox).checkCached(account, listOf("hash0"))

        assertEquals(setOf("hash0"), result?.keys)
        assertEquals(2, calls)
    }

    private val account = DebridServiceCredential(DebridProviders.Torbox, "tb_token")

    private fun hashes(count: Int) = List(count) { "hash$it" }

    private fun service(torbox: FakeCheckCached, index: TorboxTorrentIndex = TorboxTorrentIndex()) =
        LocalDebridService(torbox.api, mockk(), index).apply { nowMs = { 0L } }

    private fun ok(
        vararg items: Pair<String, TorboxCachedItemDto>
    ): Response<TorboxEnvelopeDto<Map<String, TorboxCachedItemDto>>> =
        Response.success(TorboxEnvelopeDto(success = true, data = mapOf(*items)))

    private fun rateLimited(): Response<TorboxEnvelopeDto<Map<String, TorboxCachedItemDto>>> = Response.error(
        "{}".toResponseBody(null),
        okhttp3.Response.Builder()
            .request(okhttp3.Request.Builder().url("https://api.torbox.app/").build())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(429)
            .message("Too Many Requests")
            .header("Retry-After", "1")
            .build()
    )

    /** A `checkcached` that takes 100 virtual ms per request and records how many overlap. */
    private inner class FakeCheckCached(
        answer: (List<String>) -> Response<TorboxEnvelopeDto<Map<String, TorboxCachedItemDto>>> = { ok() }
    ) {
        val requests = mutableListOf<List<String>>()
        val listFiles = mutableListOf<Boolean>()
        var maxInFlight = 0
        var maxSingleInFlight = 0
        private var inFlight = 0
        private var singleInFlight = 0
        val api = mockk<TorboxApi>()

        init {
            coEvery { api.checkCached(any(), any(), any(), any()) } coAnswers {
                val hashes = arg<TorboxCheckCachedRequestDto>(3).hashes
                requests += hashes
                listFiles += arg<Boolean>(2)
                val single = if (hashes.size == 1) 1 else 0
                inFlight++
                singleInFlight += single
                maxInFlight = maxOf(maxInFlight, inFlight)
                maxSingleInFlight = maxOf(maxSingleInFlight, singleInFlight)
                delay(100)
                inFlight--
                singleInFlight -= single
                answer(hashes)
            }
        }
    }
}
