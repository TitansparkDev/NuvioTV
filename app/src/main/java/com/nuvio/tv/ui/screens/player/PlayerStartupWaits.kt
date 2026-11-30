package com.nuvio.tv.ui.screens.player

import androidx.lifecycle.SavedStateHandle
import com.nuvio.tv.domain.model.WatchProgress
import kotlinx.coroutines.withTimeoutOrNull

/** What player start-up waits for before it builds the engine. */
internal object PlayerStartupWaits {
    /** The longest start-up waits for the first saved-progress value before using this device's. */
    const val FIRST_PROGRESS_WAIT_MS = 1_500L
    const val REBUILD_SETTLE_DELAY_MS = 120L

    /** [first]'s answer, including "no progress", or [local] when it takes too long. */
    suspend fun <T> firstProgressOrLocal(first: suspend () -> T?, local: suspend () -> T?): T? {
        var answered = false
        val value = withTimeoutOrNull(FIRST_PROGRESS_WAIT_MS) { first().also { answered = true } }
        return if (answered) value else local()
    }

    /** A launch that brought its own resume point never waits for saved progress. */
    suspend fun resume(
        cardResume: WatchProgress?,
        useCardResume: (WatchProgress) -> Unit,
        loadSaved: suspend () -> Unit
    ) {
        if (cardResume != null) useCardResume(cardResume) else loadSaved()
    }
}

/** The pause before building ExoPlayer, which only a just-released engine needs. */
internal class EngineReleaseSettle {
    private var released = false

    fun onEngineReleased() {
        released = true
    }

    /** How long to wait before the next build; zero when nothing was released since the last one. */
    fun takeSettleDelayMs(): Long {
        val delayMs = if (released) PlayerStartupWaits.REBUILD_SETTLE_DELAY_MS else 0L
        released = false
        return delayMs
    }
}

/**
 * Where a Continue Watching card said playback resumes. It travels with the navigation routes, so
 * the player does not wait for a tracking provider to say the same thing again.
 */
data class LaunchResume(
    val positionMs: Long,
    val durationMs: Long,
    /** 0..100, for provider rows that carry no position. */
    val percent: Float? = null
) {
    fun toWatchProgress(
        contentId: String,
        contentType: String,
        name: String,
        videoId: String,
        season: Int?,
        episode: Int?
    ): WatchProgress = WatchProgress(
        contentId = contentId,
        contentType = contentType,
        name = name,
        poster = null,
        backdrop = null,
        logo = null,
        videoId = videoId,
        season = season,
        episode = episode,
        episodeTitle = null,
        position = positionMs,
        duration = durationMs,
        lastWatched = System.currentTimeMillis(),
        progressPercent = percent
    )

    companion object {
        const val POSITION_ARG = "resumePositionMs"
        const val DURATION_ARG = "resumeDurationMs"
        const val PERCENT_ARG = "resumePercent"

        fun from(progress: WatchProgress): LaunchResume? =
            if (!progress.isInProgress()) {
                null
            } else {
                of(progress.position, progress.duration, progress.progressPercent)
            }

        /** Reads the three route arguments; null when they name no place to resume from. */
        fun fromRoute(argument: (String) -> String?): LaunchResume? = of(
            positionMs = argument(POSITION_ARG)?.toLongOrNull() ?: 0L,
            durationMs = argument(DURATION_ARG)?.toLongOrNull() ?: 0L,
            percent = argument(PERCENT_ARG)?.toFloatOrNull()
        )

        /**
         * The player route's resume point, removed from [savedStateHandle]: a player restored after
         * process death has newer saved progress than the card it was first opened from.
         */
        fun take(savedStateHandle: SavedStateHandle): LaunchResume? =
            fromRoute { savedStateHandle.get<String>(it) }.also {
                listOf(POSITION_ARG, DURATION_ARG, PERCENT_ARG).forEach { key ->
                    savedStateHandle.remove<String>(key)
                }
            }

        private fun of(positionMs: Long, durationMs: Long, percent: Float?): LaunchResume? =
            if (positionMs <= 0L && (percent == null || percent <= 0f)) {
                null
            } else {
                LaunchResume(positionMs.coerceAtLeast(0L), durationMs.coerceAtLeast(0L), percent)
            }
    }
}
