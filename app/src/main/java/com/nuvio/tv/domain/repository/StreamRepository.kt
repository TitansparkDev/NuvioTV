package com.nuvio.tv.domain.repository

import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** How long after its request started a silent source counts as finished for autoplay. */
const val SOURCE_ANSWER_DEADLINE_MS = 12_000L

/**
 * Which sources one search asked and which of them autoplay no longer waits for.
 *
 * @property requestedSources add-on, plugin and server display names, in the order autoplay ranks
 * their streams. Empty only until the search has launched its sources, so an empty list never
 * means that every source is finished.
 * @property finishedSources sources that answered (with any number of streams), failed, or stayed
 * silent for [SOURCE_ANSWER_DEADLINE_MS]. A later answer is still listed. A source's streams are in
 * the search results before it is listed here because it answered.
 * @property startedAtMs when the search started, in wall-clock milliseconds.
 */
data class StreamSearchProgress(
    val requestedSources: List<String>,
    val finishedSources: Set<String>,
    val startedAtMs: Long
)

interface StreamRepository {
    /**
     * Live progress of the active profile's shared search for this video, the one most recently
     * started or joined. Null when no search is held. Never starts a search.
     */
    fun searchProgress(type: String, videoId: String, season: Int?, episode: Int?): StateFlow<StreamSearchProgress>? = null

    /** Suspends local plugin work while playback owns the device, then resumes the same search. */
    fun setLocalPluginSearchPaused(paused: Boolean)

    /**
     * Fetches streams from all installed addons for a given video ID
     * @param type The content type (movie, series, etc.)
     * @param videoId The video ID (for movies: IMDB ID, for series: IMDB_ID:season:episode)
     * @param season Optional season number for TV shows (used by local plugins)
     * @param episode Optional episode number for TV shows (used by local plugins)
     * @param contentId The title's own id (its meta's), when known; built-in Usenet reads it when
     * the video id is an anime catalog's
     * @return Flow of AddonStreams grouped by addon
     */
    fun getStreamsFromAllAddons(
        type: String,
        videoId: String,
        season: Int? = null,
        episode: Int? = null,
        forceRefresh: Boolean = false,
        priorityBingeGroup: String? = null,
        preferredPluginOnly: Boolean = false,
        continuePluginOnly: Boolean = false,
        contentId: String? = null
    ): Flow<NetworkResult<List<AddonStreams>>>

    /**
     * Returns streams a recent search already holds for this video, including a plugin
     * continuation stored under a different search mode. Never starts a search.
     */
    suspend fun getCachedStreamsFromAllAddons(
        type: String,
        videoId: String,
        season: Int? = null,
        episode: Int? = null
    ): List<AddonStreams>?

    /**
     * Fetches streams from a specific addon.
     *
     * Takes the installed [Addon] rather than a bare base URL so the display name and logo
     * stamped onto the returned streams come from the manifest already held in memory.
     *
     * @param addon The installed addon to query
     * @param type The content type
     * @param videoId The video ID
     * @return NetworkResult containing list of streams
     */
    suspend fun getStreamsFromAddon(
        addon: Addon,
        type: String,
        videoId: String
    ): NetworkResult<List<Stream>>
}
