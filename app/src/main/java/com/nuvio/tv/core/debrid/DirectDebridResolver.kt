package com.nuvio.tv.core.debrid

import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.domain.model.StreamBehaviorHints
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamClientResolve
import com.nuvio.tv.domain.model.StreamDebridCacheState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DirectDebridResolver @Inject constructor(
    private val dataStore: DebridSettingsDataStore,
    private val torboxResolver: TorboxDirectDebridResolver,
    private val realDebridResolver: RealDebridDirectDebridResolver,
    private val premiumizeResolver: PremiumizeDirectDebridResolver,
    private val localDebridService: LocalDebridService
) {
    internal var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    // Writes hold [mutex]; reads that must not suspend (see [hasPreparedTorboxDeliveryUrl]) rely on this map being concurrent.
    private val resolvedCache = ConcurrentHashMap<String, CachedDirectDebridResolve>()
    private val inFlightResolves = mutableMapOf<String, Deferred<DirectDebridResolveResult>>()

    /**
     * [forceRefresh] drops the in-memory resolved link first, so a new one is requested from the
     * provider. A [speculative] resolve is one nobody asked to play yet: a torrent it adds to TorBox
     * is deleted again unless a later non-speculative request for it arrives within ten minutes.
     */
    suspend fun resolve(
        stream: Stream,
        season: Int?,
        episode: Int?,
        forceRefresh: Boolean = false,
        speculative: Boolean = false
    ): DirectDebridResolveResult = resolveInternal(
        stream = stream,
        season = season,
        episode = episode,
        refreshed = false,
        forceRefresh = forceRefresh,
        speculative = speculative
    )

    /**
     * A new link for [identity], never the one held in memory. TorBox asks only for the link when it
     * still knows the ids; other providers resolve as usual.
     */
    suspend fun renew(identity: DirectDebridIdentity): DirectDebridResolveResult {
        val providerId = DebridProviders.byId(identity.provider)?.id ?: return DirectDebridResolveResult.Error
        if (identity.infoHash.isBlank()) return DirectDebridResolveResult.Stale
        val stream = identity.toDirectDebridStream(providerId)
        if (providerId != DebridProviders.TORBOX_ID) {
            return resolve(stream, identity.season, identity.episode, forceRefresh = true)
        }

        val settings = dataStore.settings.first()
        if (!settings.canResolvePlayableLinks) return DirectDebridResolveResult.Error
        val torrentKey = torboxTorrentKey(settings.torboxApiKey, identity.infoHash)
        mutex.withLock {
            resolvedCache.values.removeAll { cached ->
                cached.torboxTorrentKey == torrentKey && cached.isForEpisode(identity.season, identity.episode)
            }
        }
        val result = torboxResolver.renew(identity, stream)
        val cacheIdentity = stream.directDebridResolveIdentity(identity.season, identity.episode)
        if (cacheIdentity != null && result is DirectDebridResolveResult.Success) {
            remember(cacheIdentity, result, stream, identity.season, identity.episode, torrentKey, refreshed = false)
        }
        return result
    }

    private suspend fun resolveInternal(
        stream: Stream,
        season: Int?,
        episode: Int?,
        refreshed: Boolean,
        forceRefresh: Boolean = false,
        speculative: Boolean = false
    ): DirectDebridResolveResult {
        if (!shouldResolveToPlayableStream(stream)) {
            return DirectDebridResolveResult.Stale
        }
        val torrentKey = stream.torboxIndexKey()
        // Before the cache is read: this request may join or reuse a speculative resolve.
        if (!speculative && torrentKey != null) torboxResolver.keepPlayed(torrentKey)
        val identity = stream.directDebridResolveIdentity(season, episode)
        if (identity == null) {
            return resolveUncached(stream, season, episode, speculative)
        }
        val cacheKey = identity.key
        if (forceRefresh) {
            mutex.withLock { resolvedCache.remove(cacheKey) }
        }
        getCachedResult(cacheKey)?.let {
            return it
        }

        var ownsResolve = false
        val newResolve = scope.async(start = CoroutineStart.LAZY) {
            resolveUncached(stream, season, episode, speculative)
        }
        val activeResolve = mutex.withLock {
            getCachedResultLocked(cacheKey)?.let { cached ->
                return@withLock null to cached
            }
            val existing = inFlightResolves[cacheKey]
            if (existing != null) {
                existing to null
            } else {
                inFlightResolves[cacheKey] = newResolve
                ownsResolve = true
                newResolve to null
            }
        }
        activeResolve.second?.let {
            newResolve.cancel()
            return it
        }
        val deferred = activeResolve.first ?: return DirectDebridResolveResult.Error
        if (!ownsResolve) newResolve.cancel()
        if (ownsResolve) deferred.start()

        return try {
            val result = deferred.await()
            if (ownsResolve && result is DirectDebridResolveResult.Success) {
                remember(identity, result, stream, season, episode, torrentKey, refreshed)
            }
            result
        } finally {
            if (ownsResolve) {
                // A cancelled caller must still release the slot, or later callers join a finished resolve.
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (inFlightResolves[cacheKey] === deferred) {
                            inFlightResolves.remove(cacheKey)
                        }
                    }
                }
            }
        }
    }

    private suspend fun remember(
        identity: DirectDebridResolveIdentity,
        result: DirectDebridResolveResult.Success,
        stream: Stream,
        season: Int?,
        episode: Int?,
        torrentKey: String?,
        refreshed: Boolean
    ) {
        mutex.withLock {
            resolvedCache[identity.key] = CachedDirectDebridResolve(
                result = result,
                cachedAtMs = System.currentTimeMillis(),
                original = DirectDebridOriginal(
                    stream = stream,
                    season = season,
                    episode = episode,
                    providerId = identity.providerId,
                    credentialFingerprint = identity.credentialFingerprint
                ),
                torboxTorrentKey = torrentKey,
                refreshed = refreshed
            )
        }
    }

    /** The TorBox index key of the torrent this stream resolves to, or null when TorBox would not resolve it. */
    private suspend fun Stream.torboxIndexKey(): String? {
        val settings = dataStore.settings.first()
        return if (needsLocalDebridResolve()) {
            val account = primaryLocalAccount(settings, this)
                ?.takeIf { it.provider.id == DebridProviders.TORBOX_ID }
                ?: return null
            torboxTorrentKey(account.apiKey, getEffectiveInfoHash(), torrentMagnetUri())
        } else {
            val resolve = clientResolve
                ?.takeIf { DebridProviders.byId(it.service)?.id == DebridProviders.TORBOX_ID }
                ?: return null
            torboxTorrentKey(settings.torboxApiKey, resolve.infoHash, resolve.magnetUri)
        }
    }

    /**
     * Re-resolves the stored original of the prepared TorBox link [url] once, for a link the player
     * saw rejected. Only that entry is invalidated; other episodes and accounts keep their links.
     *
     * Returns null when [url] is not a prepared TorBox link of the current account, and when [url]
     * is itself a refreshed link that was rejected again (its entry is dropped, so the next playback
     * resolves afresh rather than replaying the rejected link).
     */
    suspend fun refreshPreparedTorboxUrl(url: String): DirectDebridResolveResult? {
        val (cacheKey, prepared) = mutex.withLock {
            resolvedCache.entries
                .firstOrNull { (_, cached) -> cached.isPreparedTorboxDelivery(url) }
                ?.let { entry -> entry.key to entry.value }
        } ?: return null

        val original = prepared.original
        val current = original.stream.directDebridResolveIdentity(original.season, original.episode)
        if (current == null ||
            current.key != cacheKey ||
            current.providerId != DebridProviders.TORBOX_ID ||
            current.credentialFingerprint != original.credentialFingerprint
        ) {
            return null
        }

        mutex.withLock {
            resolvedCache.remove(cacheKey, prepared)
        }
        if (prepared.refreshed) return null
        return resolveInternal(original.stream, original.season, original.episode, refreshed = true)
    }

    /**
     * Synchronous check for the player's error path: whether [url] is a TorBox delivery link this
     * resolver prepared in memory. It does not check the account; [refreshPreparedTorboxUrl] does.
     */
    fun hasPreparedTorboxDeliveryUrl(url: String): Boolean =
        resolvedCache.values.any { cached -> cached.isPreparedTorboxDelivery(url) }

    /**
     * The file behind [url] when it is a delivery link this resolver handed out, so that a new link
     * for it can be asked for with [renew]. Synchronous, for the player.
     */
    fun identityOfDeliveryUrl(url: String): DirectDebridIdentity? {
        val cached = resolvedCache.values.firstOrNull { it.result.url == url } ?: return null
        val original = cached.original
        return directDebridIdentityOf(
            stream = original.stream,
            providerId = original.providerId,
            season = original.season,
            episode = original.episode,
            filename = cached.result.filename
        )
    }

    /**
     * What must be saved to resolve [stream]'s file again later, or null when it names no torrent or
     * no provider. [filename] is the resolved file's name, when known.
     */
    suspend fun identityOf(
        stream: Stream,
        season: Int?,
        episode: Int?,
        filename: String? = null
    ): DirectDebridIdentity? {
        val providerId = DebridProviders.byId(stream.clientResolve?.service)?.id
            ?: primaryLocalAccount(dataStore.settings.first(), stream)?.provider?.id
            ?: return null
        return directDebridIdentityOf(stream, providerId, season, episode, filename)
    }

    suspend fun cachedPlayableStream(stream: Stream, season: Int?, episode: Int?): Stream? {
        if (!shouldResolveToPlayableStream(stream)) return null
        val cacheKey = stream.directDebridResolveIdentity(season, episode)?.key ?: return null
        if (getCachedResult(cacheKey) == null) return null
        // The link is about to be handed to playback, so its torrent must survive speculative cleanup.
        stream.torboxIndexKey()?.let { torboxResolver.keepPlayed(it) }
        return getCachedResult(cacheKey)?.let { result -> stream.withResolvedDebridUrl(result) }
    }

    suspend fun resolveToPlayableStream(
        stream: Stream,
        season: Int?,
        episode: Int?,
        forceRefresh: Boolean = false
    ): DirectDebridPlayableResult {
        if (!shouldResolveToPlayableStream(stream)) {
            return DirectDebridPlayableResult.Success(stream)
        }
        return when (val result = resolve(stream, season, episode, forceRefresh)) {
            is DirectDebridResolveResult.Success -> DirectDebridPlayableResult.Success(stream.withResolvedDebridUrl(result))
            DirectDebridResolveResult.MissingApiKey -> DirectDebridPlayableResult.MissingApiKey
            DirectDebridResolveResult.NotCached -> DirectDebridPlayableResult.NotCached
            DirectDebridResolveResult.Stale -> DirectDebridPlayableResult.Stale
            DirectDebridResolveResult.Error -> DirectDebridPlayableResult.Error
        }
    }

    suspend fun shouldResolveToPlayableStream(stream: Stream): Boolean {
        val settings = dataStore.settings.first()
        if (!settings.canResolvePlayableLinks) return false
        if (stream.needsLocalDebridResolve()) {
            return DebridProviders.localTorrentServices(settings).isNotEmpty()
        }
        if (!stream.isDirectDebrid() || stream.getStreamUrl() != null) return false
        val providerId = DebridProviders.byId(stream.clientResolve?.service)?.id ?: return false
        // Fork: every connected account is used, not only the preferred one.
        return DebridProviders.isVisible(providerId) && settings.apiKeyFor(providerId).isNotBlank()
    }

    private suspend fun getCachedResult(cacheKey: String): DirectDebridResolveResult.Success? =
        mutex.withLock { getCachedResultLocked(cacheKey) }

    private fun getCachedResultLocked(cacheKey: String): DirectDebridResolveResult.Success? {
        val cached = resolvedCache[cacheKey] ?: return null
        val age = System.currentTimeMillis() - cached.cachedAtMs
        return if (age in 0..DIRECT_DEBRID_RESOLVE_CACHE_TTL_MS) {
            cached.result
        } else {
            resolvedCache.remove(cacheKey)
            null
        }
    }

    private suspend fun resolveUncached(
        stream: Stream,
        season: Int?,
        episode: Int?,
        speculative: Boolean
    ): DirectDebridResolveResult {
        if (stream.needsLocalDebridResolve()) {
            return resolveLocalTorrentStream(stream, season, episode, speculative)
        }
        return when (DebridProviders.byId(stream.clientResolve?.service)?.id) {
            DebridProviders.TORBOX_ID -> torboxResolver.resolve(stream, season, episode, cleanupFor(speculative))
            DebridProviders.PREMIUMIZE_ID -> premiumizeResolver.resolve(stream, season, episode)
            DebridProviders.REAL_DEBRID_ID -> realDebridResolver.resolve(stream, season, episode)
            else -> DirectDebridResolveResult.Error
        }
    }

    private fun cleanupFor(speculative: Boolean): TorboxSpeculativeCleanup? {
        if (!speculative) return null
        return TorboxSpeculativeCleanup(scope) { torrentKey ->
            // A link to a deleted torrent must not be played from memory.
            mutex.withLock { resolvedCache.values.removeAll { it.torboxTorrentKey == torrentKey } }
        }
    }

    /**
     * The cache identity of [this] stream under the current account, or null when it cannot be
     * resolved under that account. [DirectDebridResolveIdentity.key] is the cache key.
     */
    private suspend fun Stream.directDebridResolveIdentity(season: Int?, episode: Int?): DirectDebridResolveIdentity? {
        if (needsLocalDebridResolve()) {
            val settings = dataStore.settings.first()
            val account = primaryLocalAccount(settings, this) ?: return null
            val apiKey = account.apiKey.trim().takeIf { it.isNotBlank() } ?: return null
            val identity = getEffectiveInfoHash() ?: torrentMagnetUri() ?: behaviorHints?.filename ?: return null
            val fingerprint = apiKey.stableFingerprint()
            val key = listOf(
                account.provider.id,
                fingerprint,
                identity.trim().lowercase(),
                getEffectiveFileIdx()?.toString().orEmpty(),
                behaviorHints?.filename.orEmpty().trim().lowercase(),
                season?.toString().orEmpty(),
                episode?.toString().orEmpty()
            ).joinToString("|")
            return DirectDebridResolveIdentity(key, account.provider.id, fingerprint)
        }
        val resolve = clientResolve ?: return null
        val providerId = DebridProviders.byId(resolve.service)?.id ?: return null
        val settings = dataStore.settings.first()
        if (!settings.canResolvePlayableLinks || !DebridProviders.isVisible(providerId)) return null
        val apiKey = settings.apiKeyFor(providerId).trim().takeIf { it.isNotBlank() } ?: return null
        val identity = resolve.infoHash
            ?: resolve.magnetUri
            ?: resolve.torrentName
            ?: resolve.filename
            ?: return null
        val fingerprint = apiKey.stableFingerprint()

        val key = listOf(
            providerId,
            fingerprint,
            identity.trim().lowercase(),
            resolve.fileIdx?.toString().orEmpty(),
            (resolve.filename ?: behaviorHints?.filename).orEmpty().trim().lowercase(),
            (season ?: resolve.season)?.toString().orEmpty(),
            (episode ?: resolve.episode)?.toString().orEmpty()
        ).joinToString("|")
        return DirectDebridResolveIdentity(key, providerId, fingerprint)
    }

    private suspend fun resolveLocalTorrentStream(
        stream: Stream,
        season: Int?,
        episode: Int?,
        speculative: Boolean
    ): DirectDebridResolveResult {
        val settings = dataStore.settings.first()
        val accounts = localAccountsInTryOrder(settings, stream)
        if (accounts.isEmpty()) return DirectDebridResolveResult.MissingApiKey
        val hash = stream.getEffectiveInfoHash()?.trim()?.lowercase()
        // NOT_CACHED is only given when every connected account was asked and said no.
        if (stream.debridCacheStatus?.state == StreamDebridCacheState.NOT_CACHED) {
            return DirectDebridResolveResult.NotCached
        }
        val magnet = DebridMagnetBuilder.fromStream(stream)
            ?: return DirectDebridResolveResult.Stale
        val markedCachedOn = stream.debridCacheStatus
            ?.takeIf { it.state == StreamDebridCacheState.CACHED }
            ?.providerId
            ?.let { DebridProviders.byId(it)?.id }

        // Fork: every connected account, the one the list found it on first. Each later account
        // is tried only when the one before could not play it.
        var outcome: DirectDebridResolveResult = DirectDebridResolveResult.NotCached
        for (account in accounts) {
            if (
                !hash.isNullOrBlank() &&
                account.provider.id != markedCachedOn &&
                account.provider.supports(DebridProviderCapability.LocalTorrentCacheCheck) &&
                localDebridService.isCached(account, hash) == false
            ) {
                continue
            }
            val result = resolveLocalTorrentWith(account, stream, magnet, season, episode, speculative)
            when (result) {
                is DirectDebridResolveResult.Success -> return result
                // A refused or missing key, a busy service or a torrent this account cannot play:
                // the next account may still have it.
                else -> if (outcome == DirectDebridResolveResult.NotCached) outcome = result
            }
        }
        return outcome
    }

    private suspend fun resolveLocalTorrentWith(
        account: DebridServiceCredential,
        stream: Stream,
        magnet: String,
        season: Int?,
        episode: Int?,
        speculative: Boolean
    ): DirectDebridResolveResult {
        val resolveStream = stream.copy(
            clientResolve = StreamClientResolve(
                type = "torrent",
                infoHash = stream.getEffectiveInfoHash(),
                fileIdx = stream.getEffectiveFileIdx(),
                magnetUri = magnet,
                sources = stream.sources,
                torrentName = null,
                filename = stream.behaviorHints?.filename,
                mediaType = null,
                mediaId = null,
                mediaOnlyId = null,
                title = stream.title ?: stream.name,
                season = season,
                episode = episode,
                service = account.provider.id,
                serviceIndex = null,
                serviceExtension = null,
                isCached = stream.debridCacheStatus?.state == StreamDebridCacheState.CACHED &&
                    DebridProviders.byId(stream.debridCacheStatus.providerId)?.id == account.provider.id,
                stream = null
            )
        )

        return when (account.provider.id) {
            DebridProviders.TORBOX_ID ->
                torboxResolver.resolve(resolveStream, season, episode, cleanupFor(speculative))
            DebridProviders.PREMIUMIZE_ID -> premiumizeResolver.resolve(resolveStream, season, episode)
            // A speculative resolve never adds to Real-Debrid: only what is already in the account.
            DebridProviders.REAL_DEBRID_ID ->
                realDebridResolver.resolve(resolveStream, season, episode, mayAddToAccount = !speculative)
            else -> DirectDebridResolveResult.Error
        }
    }

    /**
     * The connected accounts that can play a plain torrent, in the order they are tried: the one the
     * stream list found it cached on, then the others in the preferred order.
     */
    private fun localAccountsInTryOrder(
        settings: com.nuvio.tv.domain.model.DebridSettings,
        stream: Stream
    ): List<DebridServiceCredential> {
        val services = DebridProviders.localTorrentServices(settings)
        val status = stream.debridCacheStatus
        val cachedOn = DebridProviders.byId(status?.providerId)?.id
            ?.takeIf { status?.state == StreamDebridCacheState.CACHED }
            ?: return services
        val first = services.firstOrNull { it.provider.id == cachedOn } ?: return services
        return listOf(first) + services.filter { it !== first }
    }

    /** The account a plain torrent is expected to play from, which names its cached link. */
    private fun primaryLocalAccount(
        settings: com.nuvio.tv.domain.model.DebridSettings,
        stream: Stream
    ): DebridServiceCredential? = localAccountsInTryOrder(settings, stream).firstOrNull()
}

private const val DIRECT_DEBRID_RESOLVE_CACHE_TTL_MS = 15L * 60L * 1000L

/** A stream's cache identity under one account: the cache [key], its provider, and a fingerprint of its API key. */
private data class DirectDebridResolveIdentity(
    val key: String,
    val providerId: String,
    val credentialFingerprint: String
)

/** The unresolved stream a prepared link was made from, so it can be resolved again. */
private data class DirectDebridOriginal(
    val stream: Stream,
    val season: Int?,
    val episode: Int?,
    val providerId: String,
    val credentialFingerprint: String
)

private data class CachedDirectDebridResolve(
    val result: DirectDebridResolveResult.Success,
    val cachedAtMs: Long,
    val original: DirectDebridOriginal,
    val torboxTorrentKey: String?,
    /** True for a link produced by [DirectDebridResolver.refreshPreparedTorboxUrl]; such a link is not refreshed again. */
    val refreshed: Boolean
)

private fun CachedDirectDebridResolve.isForEpisode(season: Int?, episode: Int?): Boolean =
    (original.season ?: original.stream.clientResolve?.season) == season &&
        (original.episode ?: original.stream.clientResolve?.episode) == episode

private fun CachedDirectDebridResolve.isPreparedTorboxDelivery(url: String): Boolean =
    original.providerId == DebridProviders.TORBOX_ID && result.url == url

sealed class DirectDebridPlayableResult {
    data class Success(val stream: Stream) : DirectDebridPlayableResult()
    data object MissingApiKey : DirectDebridPlayableResult()
    data object NotCached : DirectDebridPlayableResult()
    data object Stale : DirectDebridPlayableResult()
    data object Error : DirectDebridPlayableResult()
}

private fun String.stableFingerprint(): String {
    val hash = fold(1125899906842597L) { acc, char -> (acc * 31L) + char.code }
    return hash.toULong().toString(16)
}

private fun Stream.withResolvedDebridUrl(result: DirectDebridResolveResult.Success): Stream =
    copy(
        url = result.url,
        externalUrl = null,
        behaviorHints = behaviorHints.mergeResolvedDebridHints(result),
        debridResolved = true
    )

private fun StreamBehaviorHints?.mergeResolvedDebridHints(
    result: DirectDebridResolveResult.Success
): StreamBehaviorHints {
    val current = this
    if (current != null) {
        return current.copy(
            filename = result.filename ?: current.filename,
            videoSize = result.videoSize ?: current.videoSize
        )
    }
    return StreamBehaviorHints(
        notWebReady = null,
        bingeGroup = null,
        countryWhitelist = null,
        proxyHeaders = null,
        filename = result.filename,
        videoSize = result.videoSize
    )
}
