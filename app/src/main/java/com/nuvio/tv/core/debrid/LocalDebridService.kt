package com.nuvio.tv.core.debrid

import com.nuvio.tv.data.remote.api.PremiumizeApi
import com.nuvio.tv.data.remote.api.TorboxApi
import com.nuvio.tv.data.remote.dto.TorboxCheckCachedRequestDto
import com.nuvio.tv.data.remote.dto.TorboxTorrentFileDto
import android.os.SystemClock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import javax.inject.Inject
import javax.inject.Singleton

data class LocalDebridCachedItem(
    val name: String?,
    val size: Long?,
    /** TorBox's file list, carried only as far as [TorboxTorrentIndex]. */
    val files: List<TorboxTorrentFileDto> = emptyList()
)

/**
 * A cache answer in which [unknownHashes] could not be checked: they are absent from the map without
 * being known to be uncached. It compares equal to the plain map of its cached items.
 */
private class PartialCacheAnswer(
    private val cached: Map<String, LocalDebridCachedItem>,
    val unknownHashes: Set<String>
) : Map<String, LocalDebridCachedItem> by cached {
    override fun equals(other: Any?): Boolean = cached == other
    override fun hashCode(): Int = cached.hashCode()
    override fun toString(): String = cached.toString()
}

internal val Map<String, LocalDebridCachedItem>.unknownHashes: Set<String>
    get() = (this as? PartialCacheAnswer)?.unknownHashes.orEmpty()

private fun Map<String, LocalDebridCachedItem>.withUnknownHashes(
    unknownHashes: Set<String>
): Map<String, LocalDebridCachedItem> =
    if (unknownHashes.isEmpty()) this else PartialCacheAnswer(this, unknownHashes)

private const val TORBOX_BATCH_SIZE = 100
private const val TORBOX_CONCURRENT_BATCHES = 2
private const val TORBOX_ALIAS_CONCURRENCY = 4

@Singleton
class LocalDebridService @Inject constructor(
    private val torboxApi: TorboxApi,
    private val premiumizeApi: PremiumizeApi,
    private val torboxIndex: TorboxTorrentIndex
) {
    internal var nowMs: () -> Long = SystemClock::elapsedRealtime

    private data class CacheEntry(val item: LocalDebridCachedItem?, val expiresAt: Long)
    /** A definite answer for one hash; [item] is null when TorBox does not have it cached. */
    private data class Answer(val item: LocalDebridCachedItem?)

    // Guards [answers] and [pending]. Never held across a suspension, so cancellation cannot skip a release.
    private val cacheLock = Any()
    private val answers = LinkedHashMap<String, CacheEntry>(16, 0.75f, true)
    /** Hashes being fetched. A null completion means no answer: the waiter asks for the hash itself. */
    private val pending = mutableMapOf<String, CompletableDeferred<Answer?>>()
    private val batchPermits = Semaphore(TORBOX_CONCURRENT_BATCHES)
    private val aliasPermits = Semaphore(TORBOX_ALIAS_CONCURRENCY)

    suspend fun checkCached(
        account: DebridServiceCredential,
        hashes: List<String>
    ): Map<String, LocalDebridCachedItem>? =
        when (account.provider.id) {
            DebridProviders.TORBOX_ID -> checkTorboxCached(account.apiKey, hashes)
            DebridProviders.PREMIUMIZE_ID -> checkPremiumizeCached(account.apiKey, hashes)
            else -> null
        }

    suspend fun isCached(account: DebridServiceCredential, hash: String): Boolean? {
        val normalizedHash = hash.trim().lowercase().takeIf { it.isNotBlank() } ?: return null
        val answer = checkCached(account, listOf(normalizedHash)) ?: return null
        return if (normalizedHash in answer.unknownHashes) null else answer.containsKey(normalizedHash)
    }

    private suspend fun checkTorboxCached(
        apiKey: String,
        hashes: List<String>
    ): Map<String, LocalDebridCachedItem>? {
        var remaining = hashes.normalizedHashes()
        val fingerprint = apiKey.trim()
        val result = LinkedHashMap<String, LocalDebridCachedItem>()
        val unknown = mutableSetOf<String>()
        while (remaining.isNotEmpty()) {
            val owned = LinkedHashMap<String, CompletableDeferred<Answer?>>()
            val joined = LinkedHashMap<String, CompletableDeferred<Answer?>>()
            synchronized(cacheLock) {
                remaining.forEach { hash ->
                    val key = "$fingerprint:$hash"
                    val entry = answers[key]
                    if (entry != null && entry.expiresAt > nowMs()) {
                        entry.item?.let { result[hash] = it }
                        return@forEach
                    }
                    answers.remove(key)
                    val other = pending[key]
                    if (other != null) {
                        joined[hash] = other
                    } else {
                        owned[hash] = CompletableDeferred<Answer?>().also { pending[key] = it }
                    }
                }
            }
            val fetched = try {
                coroutineScope {
                    owned.keys.chunked(TORBOX_BATCH_SIZE)
                        .map { batch -> async { fetchBatch(apiKey, fingerprint, batch, owned) } }
                        .awaitAll()
                }
            } finally {
                // Failed, unchecked and cancelled hashes are never cached; release anyone waiting on them.
                synchronized(cacheLock) {
                    owned.forEach { (hash, deferred) ->
                        pending.remove("$fingerprint:$hash", deferred)
                        deferred.complete(null)
                    }
                }
            }
            fetched.forEach { answer ->
                if (answer == null) return null
                result.putAll(answer)
                unknown += answer.unknownHashes
            }
            val unanswered = mutableListOf<String>()
            joined.forEach { (hash, deferred) ->
                val answer = deferred.await()
                if (answer == null) unanswered += hash else answer.item?.let { result[hash] = it }
            }
            remaining = unanswered
        }
        return result.withUnknownHashes(unknown)
    }

    /** Fetches and caches one batch, returning the requested hashes' answers, or null when it failed. */
    private suspend fun fetchBatch(
        apiKey: String,
        fingerprint: String,
        batch: List<String>,
        owned: Map<String, CompletableDeferred<Answer?>>
    ): Map<String, LocalDebridCachedItem>? =
        batchPermits.withPermit {
            val found = fetchTorbox(apiKey, batch) ?: return@withPermit null
            val unchecked = found.unknownHashes
            val items = LinkedHashMap<String, LocalDebridCachedItem>()
            batch.forEach { hash ->
                val item = found[hash] ?: return@forEach
                if (item.files.isNotEmpty()) {
                    torboxTorrentKey(apiKey, hash)?.let { torboxIndex.putCachedFiles(it, item.files) }
                }
                items[hash] = item.copy(files = emptyList())
            }
            synchronized(cacheLock) {
                val now = nowMs()
                batch.filterNot { it in unchecked }.forEach { hash ->
                    val key = "$fingerprint:$hash"
                    val item = items[hash]
                    answers[key] = CacheEntry(item, now + if (item == null) 30_000 else 120_000)
                    owned[hash]?.let { deferred ->
                        pending.remove(key, deferred)
                        deferred.complete(Answer(item))
                    }
                }
                while (answers.size > 2048) answers.remove(answers.keys.first())
            }
            items.withUnknownHashes(unchecked)
        }

    /**
     * Aliases are resolved before the answers are cached: TorBox answers an alias under its canonical
     * hash, and a cached miss for the alias would hide it for the whole cache lifetime.
     */
    private suspend fun fetchTorbox(apiKey: String, hashes: List<String>): Map<String, LocalDebridCachedItem>? {
        val cached = requestTorboxCached(apiKey, hashes) ?: return null
        return resolveTorboxAliasMatches(cached, hashes, aliasPermits) { hash ->
            requestTorboxCached(apiKey, listOf(hash))
        }
    }

    private suspend fun requestTorboxCached(
        apiKey: String,
        hashes: List<String>
    ): Map<String, LocalDebridCachedItem>? =
        try {
            val response = retryTorboxRateLimit {
                torboxApi.checkCached(
                    authorization = "Bearer ${apiKey.trim()}",
                    body = TorboxCheckCachedRequestDto(hashes = hashes)
                )
            }
            val body = response.body()
            if (!response.isSuccessful || body?.success == false) {
                null
            } else {
                body?.data.orEmpty().mapKeys { it.key.lowercase() }.mapValues { (_, value) ->
                    LocalDebridCachedItem(
                        name = value.name,
                        size = value.size,
                        files = value.files.orEmpty()
                    )
                }
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        }

    private suspend fun checkPremiumizeCached(
        apiKey: String,
        hashes: List<String>
    ): Map<String, LocalDebridCachedItem>? =
        try {
            val normalizedHashes = hashes.normalizedHashes()
            if (normalizedHashes.isEmpty()) return emptyMap()
            val response = premiumizeApi.checkCache(
                authorization = "Bearer ${apiKey.trim()}",
                items = normalizedHashes.map { hash -> "magnet:?xt=urn:btih:$hash" }
            )
            val body = response.body()
            if (!response.isSuccessful || body?.status.equals("error", ignoreCase = true)) {
                null
            } else {
                normalizedHashes.mapIndexedNotNull { index, hash ->
                    if (body?.response?.getOrNull(index) != true) return@mapIndexedNotNull null
                    hash to LocalDebridCachedItem(
                        name = body.filename?.getOrNull(index),
                        size = body.filesize?.getOrNull(index)
                    )
                }.toMap()
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        }

    private fun List<String>.normalizedHashes(): List<String> =
        map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
            .distinct()
}

/**
 * TorBox matches hashes through its alternative-hash index and answers with the
 * canonical hash as key, so an alias hit would otherwise read as a cache miss.
 * [fetchCached] answers null when a lookup failed; that hash is reported in
 * [unknownHashes] rather than as a miss. [permits] bounds the lookups in flight.
 */
internal suspend fun resolveTorboxAliasMatches(
    cached: Map<String, LocalDebridCachedItem>,
    requestedHashes: List<String>,
    permits: Semaphore = Semaphore(TORBOX_ALIAS_CONCURRENCY),
    fetchCached: suspend (String) -> Map<String, LocalDebridCachedItem>?
): Map<String, LocalDebridCachedItem> {
    if (cached.keys.all { it in requestedHashes }) return cached
    // One requested hash: every returned entry can only be its match.
    if (requestedHashes.size == 1) {
        val item = cached.values.firstOrNull() ?: return cached
        return mapOf(requestedHashes.single() to item)
    }
    val resolved = cached.toMutableMap()
    val matches = coroutineScope {
        requestedHashes
            .filter { it !in resolved }
            .map { hash ->
                async {
                    val answer = permits.withPermit {
                        try {
                            fetchCached(hash)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            null
                        }
                    }
                    hash to answer
                }
            }
            .awaitAll()
    }
    val failed = mutableSetOf<String>()
    matches.forEach { (hash, answer) ->
        if (answer == null) {
            failed += hash
        } else {
            answer.values.firstOrNull()?.let { resolved[hash] = it }
        }
    }
    return resolved.withUnknownHashes(failed)
}
