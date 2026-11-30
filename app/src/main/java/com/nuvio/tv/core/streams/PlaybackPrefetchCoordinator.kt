package com.nuvio.tv.core.streams

import com.nuvio.tv.core.debrid.DirectDebridResolveResult
import com.nuvio.tv.core.debrid.DirectDebridResolver
import com.nuvio.tv.core.debrid.DirectDebridStreamPreparer
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.BingeGroupCacheDataStore
import com.nuvio.tv.data.local.CachedStreamLink
import com.nuvio.tv.data.local.FrameRateMatchingMode
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamLinkReusePolicy
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamDebridCacheState
import com.nuvio.tv.domain.repository.StreamRepository
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns speculative searches and the warm-up of their top source; callers replace the pending
 * target as focus changes.
 */
@Singleton
class PlaybackPrefetchCoordinator @Inject constructor(
    private val playerSettings: PlayerSettingsDataStore,
    private val streamRepository: StreamRepository,
    private val profileManager: ProfileManager,
    private val linkWarmup: PlaybackLinkWarmup,
    private val directDebridResolver: DirectDebridResolver,
    private val directDebridPreparer: DirectDebridStreamPreparer,
    private val sourceCatalog: PrefetchSourceCatalog,
    private val bingeGroupCache: BingeGroupCacheDataStore
) {
    internal constructor(
        playerSettings: PlayerSettingsDataStore,
        streamRepository: StreamRepository,
        profileManager: ProfileManager,
        linkWarmup: PlaybackLinkWarmup,
        directDebridResolver: DirectDebridResolver,
        directDebridPreparer: DirectDebridStreamPreparer,
        sourceCatalog: PrefetchSourceCatalog,
        bingeGroupCache: BingeGroupCacheDataStore,
        scope: CoroutineScope,
        dwellMs: Long = 1_000L,
        nowMs: () -> Long = System::currentTimeMillis
    ) : this(
        playerSettings, streamRepository, profileManager, linkWarmup,
        directDebridResolver, directDebridPreparer, sourceCatalog, bingeGroupCache
    ) {
        this.scope = scope
        this.dwellMs = dwellMs
        this.nowMs = nowMs
    }

    private var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var dwellMs: Long = 1_000L
    private var nowMs: () -> Long = System::currentTimeMillis
    private var pending: Job? = null
    private var pendingTarget: PrefetchTarget? = null
    private val searchBudget = HourlyBudget(MAX_SEARCHES_PER_HOUR)
    private val warmupBudget = HourlyBudget(MAX_WARMUPS_PER_HOUR)

    /** Searches for [target] after the dwell, then warms the source Play would start. */
    fun request(target: PrefetchTarget) {
        if (target.kind == PrefetchTarget.Kind.NEXT_EPISODE) return
        replacePending(target) { settings -> searchAndWarm(target, settings) }
    }

    /**
     * For an item with a saved [link]. While [StreamLinkReusePolicy] lets Play open that link
     * again, it is warmed without any search. A link Play would not open (expired, reuse off, or
     * a debrid link, which is resolved anew) is handled like [request]. A saved torrent or Usenet
     * release has nothing to warm and needs no search.
     */
    fun warmCachedLink(target: PrefetchTarget, link: CachedStreamLink) {
        if (target.kind == PrefetchTarget.Kind.NEXT_EPISODE) return
        replacePending(target) { settings ->
            val decision = if (settings.streamReuseLastLinkEnabled) {
                StreamLinkReusePolicy.decide(link, settings.streamReuseLastLinkCacheHours * HOUR_MS, nowMs())
            } else {
                null
            }
            if (decision !is StreamLinkReusePolicy.Decision.Replay) {
                searchAndWarm(target, settings)
            } else if (decision.url.isNotBlank() && warmupBudget.tryAcquire(nowMs())) {
                linkWarmup.warm(decision.url, link.headers, link.filename, null, settings.matchesFrameRate())
            }
        }
    }

    /** Cancels the pending work if it is still for [target]; a newer target belongs to its caller. */
    fun cancelPending(target: PrefetchTarget) {
        if (target == pendingTarget) pending?.cancel()
    }

    fun onProfileChanged() {
        pending?.cancel()
        pending = null
    }

    /** Runs [work] once [target] has stayed current for the dwell, unless its kind is turned off. */
    private fun replacePending(target: PrefetchTarget, work: suspend (PlayerSettings) -> Unit) {
        pending?.cancel()
        pendingTarget = target
        pending = scope.launch {
            if (target.profileId != profileManager.activeProfileId.value) return@launch
            val job = coroutineContext.job
            val profileWatch = launch {
                profileManager.activeProfileId.first { it != target.profileId }
                job.cancel()
            }
            try {
                val settings = playerSettings.playerSettings.first()
                if (!settings.allowsPrefetch(target.kind)) return@launch
                delay(dwellMs)
                work(settings)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Speculative work: Play does it again and reports what fails. Nothing is logged,
                // since the message may hold a URL.
            } finally {
                profileWatch.cancel()
            }
        }
    }

    private suspend fun searchAndWarm(target: PrefetchTarget, settings: PlayerSettings) {
        val cached = streamRepository.getCachedStreamsFromAllAddons(target.type, target.videoId, target.season, target.episode)
        if (cached != null) {
            if (settings.prefetchPrepareTopSource) {
                topSource(target, settings, bingeGroup(target, settings), cached)?.let { warm(target, settings, it) }
            }
            return
        }
        if (!searchBudget.tryAcquire(nowMs())) return
        // The arguments Play passes, so that it joins this search.
        val bingeGroup = bingeGroup(target, settings)
        coroutineScope {
            // Read at the three second mark while the collector may still be writing.
            val results = AtomicReference<List<AddonStreams>>(emptyList())
            // Only the waiting ends with this collector; the shared search carries on.
            val search = launch {
                withTimeoutOrNull(SEARCH_WAIT_MS) {
                    streamRepository.getStreamsFromAllAddons(
                        type = target.type,
                        videoId = target.videoId,
                        season = target.season,
                        episode = target.episode,
                        forceRefresh = false,
                        priorityBingeGroup = bingeGroup,
                        contentId = target.contentId
                    ).collect { result ->
                        if (result is NetworkResult.Success) results.set(result.data)
                    }
                }
            }
            if (!settings.prefetchPrepareTopSource) return@coroutineScope
            withTimeoutOrNull(RESULTS_WAIT_MS) { search.join() }
            var source = topSource(target, settings, bingeGroup, results.get())
            if (source == null) {
                // Nothing to warm yet: choose once more from everything the search returns.
                search.join()
                source = topSource(target, settings, bingeGroup, results.get())
            }
            source?.let { warm(target, settings, it) }
        }
    }

    private suspend fun bingeGroup(target: PrefetchTarget, settings: PlayerSettings): String? =
        StreamSearchBingeGroup.resolve(settings, bingeGroupCache, target.contentId)

    /** The source Play would start from [groups], when it is one that can be warmed. */
    private suspend fun topSource(
        target: PrefetchTarget,
        settings: PlayerSettings,
        bingeGroup: String?,
        groups: List<AddonStreams>
    ): TopSource? {
        if (groups.isEmpty()) return null
        val ordering = sourceCatalog.ordering(target.type, target.videoId)
        val streams = StreamAutoPlaySelector
            .orderAddonStreams(groups, ordering.sourceOrder, ordering.preferredNames)
            .flatMap { it.streams }
        if (settings.streamAutoPlayMode == StreamAutoPlayMode.MANUAL) {
            return streams.firstNotNullOfOrNull { warmable(it) }
        }
        return StreamAutoPlaySelector.selectAutoPlayStream(
            streams = streams,
            mode = settings.streamAutoPlayMode,
            regexPattern = settings.streamAutoPlayRegex,
            source = settings.streamAutoPlaySource,
            installedAddonNames = ordering.installedAddonNames,
            selectedAddons = settings.streamAutoPlaySelectedAddons,
            selectedPlugins = settings.streamAutoPlaySelectedPlugins,
            preferredBingeGroup = bingeGroup,
            preferBingeGroupInSelection = bingeGroup != null
        )?.let { warmable(it) }
    }

    /** A plain http(s) file, or a cached debrid file that can be resolved; anything else is null. */
    private suspend fun warmable(stream: Stream): TopSource? {
        if (stream.serverTarget != null || stream.isExternal() || stream.isUsenet()) return null
        val url = stream.getStreamUrl()
        if (url != null) {
            return if (PlaybackLinkWarmup.isWarmableUrl(url)) TopSource.Link(stream, url) else null
        }
        val cachedDebrid = stream.isDirectDebrid() ||
            (stream.needsLocalDebridResolve() && stream.debridCacheStatus?.state == StreamDebridCacheState.CACHED)
        return if (cachedDebrid && directDebridResolver.shouldResolveToPlayableStream(stream)) {
            TopSource.Debrid(stream)
        } else {
            null
        }
    }

    private suspend fun warm(target: PrefetchTarget, settings: PlayerSettings, source: TopSource) {
        if (!warmupBudget.tryAcquire(nowMs())) return
        val filename = source.stream.behaviorHints?.filename
        when (source) {
            is TopSource.Link -> linkWarmup.warm(
                source.url,
                source.stream.behaviorHints?.proxyHeaders?.request.orEmpty(),
                filename,
                null,
                settings.matchesFrameRate()
            )
            is TopSource.Debrid -> {
                if (!directDebridPreparer.consumeBackgroundBudget()) return
                // Outside the pending job: a Play that has joined, or is about to, still gets the
                // link after this target is replaced.
                val result = scope.async {
                    directDebridResolver.resolve(source.stream, target.season, target.episode, speculative = true)
                }.await()
                if (result !is DirectDebridResolveResult.Success) return
                val url = result.url ?: return
                // A debrid link is played without the add-on's headers.
                linkWarmup.warm(url, emptyMap(), result.filename ?: filename, null, settings.matchesFrameRate())
            }
        }
    }

    private fun PlayerSettings.allowsPrefetch(kind: PrefetchTarget.Kind): Boolean = when (kind) {
        PrefetchTarget.Kind.MOVIE_DETAILS -> prefetchMovieOnDetails
        PrefetchTarget.Kind.EPISODE_DETAILS -> prefetchEpisodeOnDetails
        PrefetchTarget.Kind.CONTINUE_WATCHING -> prefetchContinueWatching
        PrefetchTarget.Kind.NEXT_EPISODE -> false
    }

    private fun PlayerSettings.matchesFrameRate(): Boolean = frameRateMatchingMode != FrameRateMatchingMode.OFF

    private sealed interface TopSource {
        val stream: Stream

        data class Link(override val stream: Stream, val url: String) : TopSource
        data class Debrid(override val stream: Stream) : TopSource
    }

    /** At most [limit] uses in any rolling hour. */
    private class HourlyBudget(private val limit: Int) {
        private val uses = ArrayDeque<Long>()

        @Synchronized fun tryAcquire(now: Long): Boolean {
            while (uses.isNotEmpty() && now - uses.first() >= HOUR_MS) uses.removeFirst()
            if (uses.size >= limit) return false
            uses.addLast(now)
            return true
        }
    }

    private companion object {
        const val HOUR_MS = 60 * 60 * 1_000L
        const val MAX_SEARCHES_PER_HOUR = 20
        const val MAX_WARMUPS_PER_HOUR = 30

        /** How long after the search starts the top source is chosen from the answers so far. */
        const val RESULTS_WAIT_MS = 3_000L
        const val SEARCH_WAIT_MS = 60_000L
    }
}
