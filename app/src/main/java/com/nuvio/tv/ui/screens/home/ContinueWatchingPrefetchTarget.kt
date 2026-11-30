package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.core.streams.PlaybackPrefetchCoordinator
import com.nuvio.tv.core.streams.PrefetchTarget
import com.nuvio.tv.data.local.CachedStreamLink
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamLinkCacheDataStore
import com.nuvio.tv.data.local.StreamLinkReusePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal fun continueWatchingPrefetchTarget(profileId: Int, item: ContinueWatchingItem): PrefetchTarget = when (item) {
    is ContinueWatchingItem.InProgress -> PrefetchTarget(
        profileId, item.progress.contentType, item.progress.videoId, item.progress.contentId,
        item.progress.season, item.progress.episode, PrefetchTarget.Kind.CONTINUE_WATCHING
    )
    is ContinueWatchingItem.NextUp -> PrefetchTarget(
        profileId, item.info.contentType, item.info.videoId, item.info.contentId,
        item.info.season, item.info.episode, PrefetchTarget.Kind.CONTINUE_WATCHING
    )
}

/**
 * Turns Continue Watching card focus into the coordinator's pending target. The coordinator applies
 * the dwell, the settings toggles and the budgets; this only chooses what to ask it for and cancels
 * that when focus moves away. Call it from one thread.
 */
internal class ContinueWatchingFocusPrefetcher(
    private val scope: CoroutineScope,
    private val coordinator: PlaybackPrefetchCoordinator,
    private val linkCache: StreamLinkCacheDataStore,
    private val playerSettings: PlayerSettingsDataStore,
    private val targetFor: (ContinueWatchingItem) -> PrefetchTarget,
    private val opensDetails: (ContinueWatchingItem) -> Boolean,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private var focused: PrefetchTarget? = null
    private var lookup: Job? = null

    /** [item] is the card that took focus, or null when the focused card lost it or left the screen. */
    fun onFocused(item: ContinueWatchingItem?) {
        // A card whose click opens Details does not play, so nothing is prepared for it.
        val target = item?.takeUnless(opensDetails)?.let(targetFor)
        if (target == focused) return
        lookup?.cancel()
        focused?.let(coordinator::cancelPending)
        focused = target
        if (target == null) return
        lookup = scope.launch {
            val link = replayableLink(target)
            ensureActive()
            if (link != null) coordinator.warmCachedLink(target, link) else coordinator.request(target)
        }
    }

    /** The saved link Play would open again as it is; a debrid or expired one is searched for. */
    private suspend fun replayableLink(target: PrefetchTarget): CachedStreamLink? = try {
        val settings = playerSettings.playerSettings.first()
        if (!settings.streamReuseLastLinkEnabled) {
            null
        } else {
            // StreamScreenViewModel's cache key. Read with get(): focusing a card changes nothing.
            linkCache.get("${target.type.lowercase()}|${target.videoId}")?.takeIf {
                val maxAgeMs = settings.streamReuseLastLinkCacheHours * 60L * 60L * 1_000L
                StreamLinkReusePolicy.decide(it, maxAgeMs, nowMs()) is StreamLinkReusePolicy.Decision.Replay
            }
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        // Nothing is logged, since the message may hold a URL.
        null
    }
}
