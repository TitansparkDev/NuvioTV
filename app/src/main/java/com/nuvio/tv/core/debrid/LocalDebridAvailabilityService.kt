package com.nuvio.tv.core.debrid

import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamDebridCacheState
import com.nuvio.tv.domain.model.StreamDebridCacheStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LocalDebridAvailabilityService @Inject constructor(
    private val dataStore: DebridSettingsDataStore,
    private val localDebridService: LocalDebridService,
    private val debridAccounts: DebridAccounts
) {
    suspend fun markChecking(groups: List<AddonStreams>): List<AddonStreams> {
        val account = answeringAccounts().firstOrNull() ?: return groups
        return groups.updateAvailabilityStatus { stream ->
            if (stream.localAvailabilityHash() == null || stream.debridCacheStatus?.state == StreamDebridCacheState.CACHED) {
                stream
            } else {
                stream.copy(
                    debridCacheStatus = StreamDebridCacheStatus(
                        providerId = account.provider.id,
                        providerName = account.provider.displayName,
                        state = StreamDebridCacheState.CHECKING
                    )
                )
            }
        }
    }

    /**
     * Fork: asks every connected account at once. TorBox and Premiumize say what they have cached;
     * Real-Debrid, which cannot, says what is already downloaded in the account. A torrent is marked
     * cached with the first account, in the preferred order, that has it. It is marked not cached
     * only when every account that was asked answered no and no connected account is left that
     * could still have it (Real-Debrid's cache can only be found out by playing).
     */
    suspend fun annotateCachedAvailability(groups: List<AddonStreams>): List<AddonStreams> {
        val accounts = localAccounts()
        val asked = accounts.filter { it.canAnswer() }
        if (asked.isEmpty()) return groups
        val hashes = groups.flatMap { group ->
            group.streams.mapNotNull { stream ->
                stream.localAvailabilityHash()
                    ?.takeUnless { stream.debridCacheStatus?.state in FINAL_CACHE_STATES }
            }
        }.distinct()
        if (hashes.isEmpty()) return groups

        val answers = coroutineScope {
            asked.map { account -> async { answer(account, hashes) } }.awaitAll()
        }
        // An account that cannot be asked about torrents outside it may still have them cached.
        val unaskable = accounts.firstOrNull { !it.provider.supports(DebridProviderCapability.LocalTorrentCacheCheck) }
        val first = asked.first()

        return groups.updateAvailabilityStatus { stream ->
            val hash = stream.localAvailabilityHash() ?: return@updateAvailabilityStatus stream
            if (stream.debridCacheStatus?.state in FINAL_CACHE_STATES) return@updateAvailabilityStatus stream
            val cachedAt = asked.indices.firstOrNull { index -> answers[index]?.get(hash) != null }
            val status = when {
                cachedAt != null -> {
                    val account = asked[cachedAt]
                    val item = answers[cachedAt]?.get(hash)
                    StreamDebridCacheStatus(
                        providerId = account.provider.id,
                        providerName = account.provider.displayName,
                        state = StreamDebridCacheState.CACHED,
                        cachedName = item?.name,
                        cachedSize = item?.size
                    )
                }
                unaskable != null -> StreamDebridCacheStatus(
                    providerId = unaskable.provider.id,
                    providerName = unaskable.provider.displayName,
                    state = StreamDebridCacheState.UNKNOWN
                )
                asked.indices.all { index ->
                    val answer = answers[index]
                    !asked[index].provider.supports(DebridProviderCapability.LocalTorrentCacheCheck) ||
                        (answer != null && hash !in answer.unknownHashes)
                } -> StreamDebridCacheStatus(
                    providerId = first.provider.id,
                    providerName = first.provider.displayName,
                    state = StreamDebridCacheState.NOT_CACHED
                )
                else -> StreamDebridCacheStatus(
                    providerId = first.provider.id,
                    providerName = first.provider.displayName,
                    state = StreamDebridCacheState.UNKNOWN
                )
            }
            stream.copy(debridCacheStatus = status)
        }
    }

    /** Cached items by hash; null when [account] could not answer at all. */
    private suspend fun answer(
        account: DebridServiceCredential,
        hashes: List<String>
    ): Map<String, LocalDebridCachedItem>? =
        if (account.provider.supports(DebridProviderCapability.LocalTorrentCacheCheck)) {
            localDebridService.checkCached(account = account, hashes = hashes)
        } else {
            debridAccounts.readyHashes(account.provider.id, account.apiKey, hashes)
                ?.mapValues { (_, item) -> LocalDebridCachedItem(name = item.name, size = item.sizeBytes) }
        }

    /** True when any connected account that can be asked has [hash] cached; null when none could say. */
    suspend fun isCached(hash: String): Boolean? {
        val accounts = localAccounts().filter { it.provider.supports(DebridProviderCapability.LocalTorrentCacheCheck) }
        if (accounts.isEmpty()) return null
        var unknown = false
        for (account in accounts) {
            when (localDebridService.isCached(account, hash)) {
                true -> return true
                null -> unknown = true
                false -> Unit
            }
        }
        return if (unknown) null else false
    }

    private suspend fun localAccounts(): List<DebridServiceCredential> {
        val settings = dataStore.settings.first()
        if (!settings.canResolvePlayableLinks) return emptyList()
        return DebridProviders.localTorrentServices(settings)
    }

    private suspend fun answeringAccounts(): List<DebridServiceCredential> =
        localAccounts().filter { it.canAnswer() }

    private fun DebridServiceCredential.canAnswer(): Boolean =
        provider.supports(DebridProviderCapability.LocalTorrentCacheCheck) ||
            DebridAccounts.supportsAccountList(provider.id)
}

private val FINAL_CACHE_STATES = setOf(
    StreamDebridCacheState.CACHED,
    StreamDebridCacheState.NOT_CACHED
)

fun Stream.localAvailabilityHash(): String? =
    getEffectiveInfoHash()
        ?.trim()
        ?.lowercase()
        ?.takeIf { needsLocalDebridResolve() && it.isNotBlank() }

private fun List<AddonStreams>.updateAvailabilityStatus(
    transform: (Stream) -> Stream
): List<AddonStreams> =
    map { group ->
        var changed = false
        val updatedStreams = group.streams.map { stream ->
            val updated = transform(stream)
            if (updated != stream) changed = true
            updated
        }
        if (changed) group.copy(streams = updatedStreams) else group
    }
